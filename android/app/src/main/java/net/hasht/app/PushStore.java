package net.hasht.app;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.ProviderException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import javax.crypto.AEADBadTagException;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The device's push registrations, one per instance, each with its own
 * keypair. Stored as one blob encrypted under an Android Keystore AES key: the
 * ECDH keys have to be exportable software keys (Keystore EC keys can't do
 * ECDH on every supported API level), so the Keystore wraps them instead.
 */
final class PushStore {
    private PushStore() {}

    private static final String PREFS = "net.hasht.app.push";
    private static final String KEY_BLOB = "registrations";
    private static final String KEY_TOKEN = "fcmToken";
    private static final String KEY_REVOKED = "revokedScopes";
    private static final String WRAP_ALIAS = "net.hasht.app.push.wrap";

    static final class Registration {
        final String origin;
        String accountKey;
        String scope() { return accountKey == null ? origin : accountKey; }
        final String relayUrl;
        final String id;
        final String endpoint;
        final byte[] privateKey; // PKCS#8
        final byte[] publicKey; // X9.62 uncompressed
        final byte[] auth;
        String refreshedToken;

        Registration(String origin, String relayUrl, String id, String endpoint,
                     byte[] privateKey, byte[] publicKey, byte[] auth) {
            this.origin = origin;
            this.relayUrl = relayUrl;
            this.id = id;
            this.endpoint = endpoint;
            this.privateKey = privateKey;
            this.publicKey = publicKey;
            this.auth = auth;
        }

        PrivateKey key() throws GeneralSecurityException {
            return WebPushCrypto.privateKey(privateKey);
        }

        JSONObject toJson() throws JSONException {
            return new JSONObject()
                .put("origin", origin).put("accountKey", accountKey)
                .put("relayUrl", relayUrl)
                .put("id", id)
                .put("endpoint", endpoint)
                .put("refreshedToken", refreshedToken)
                .put("privateKey", b64(privateKey))
                .put("publicKey", b64(publicKey))
                .put("auth", b64(auth));
        }

        static Registration fromJson(JSONObject o) throws JSONException {
            Registration registration = new Registration(
                o.getString("origin"), o.getString("relayUrl"), o.getString("id"),
                o.getString("endpoint"), unb64(o.getString("privateKey")),
                unb64(o.getString("publicKey")), unb64(o.getString("auth")));
            registration.accountKey = o.isNull("accountKey") ? null : o.optString("accountKey", null);
            registration.refreshedToken = o.optString("refreshedToken", null);
            return registration;
        }
    }

    static String b64(byte[] bytes) {
        return Base64.encodeToString(bytes, Base64.URL_SAFE | Base64.NO_PADDING | Base64.NO_WRAP);
    }

    static byte[] unb64(String s) {
        return Base64.decode(s, Base64.URL_SAFE | Base64.NO_PADDING | Base64.NO_WRAP);
    }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /** The registrations are there but can't be read now; saving over them would lose them. */
    static final class UnreadableException extends IOException {
        UnreadableException(Throwable cause) {
            super("could not read push registrations", cause);
        }
    }

    interface Unseal {
        /** Null if the wrapping key no longer exists. */
        byte[] open() throws GeneralSecurityException;
    }

    /**
     * Null when the blob is lost for good (its key is gone, or isn't the one
     * that sealed it), so that registering again can replace it. Any other
     * Keystore failure may pass, and throws.
     */
    static byte[] unseal(Unseal unseal) throws UnreadableException {
        try {
            return unseal.open();
        } catch (AEADBadTagException lost) {
            return null;
        } catch (GeneralSecurityException | ProviderException e) {
            throw new UnreadableException(e);
        }
    }

    static synchronized List<Registration> load(Context context) throws UnreadableException {
        List<Registration> out = new ArrayList<>();
        String blob = prefs(context).getString(KEY_BLOB, null);
        if (blob == null) return out;
        try {
            byte[] raw = unb64(blob);
            byte[] json = unseal(() -> {
                SecretKey key = wrapKey(false);
                if (key == null) return null;
                Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
                cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, Arrays.copyOf(raw, 12)));
                return cipher.doFinal(raw, 12, raw.length - 12);
            });
            if (json == null) {
                // The page registers again and the relay prunes the orphans.
                android.util.Log.w("NativePush", "dropping undecryptable registrations");
                return out;
            }
            JSONArray all = new JSONArray(new String(json, StandardCharsets.UTF_8));
            for (int i = 0; i < all.length(); i++) out.add(Registration.fromJson(all.getJSONObject(i)));
        } catch (JSONException | IllegalArgumentException e) {
            android.util.Log.w("NativePush", "dropping corrupt registrations", e);
        }
        Set<String> revoked = revoked(context);
        out.removeIf(saved -> revoked.contains(saved.scope()));
        return out;
    }

    private static Set<String> revoked(Context context) {
        return prefs(context).getStringSet(KEY_REVOKED, Collections.emptySet());
    }

    /**
     * For when `scope` can't be cut out of the blob: `load` hides it until a
     * later `save` rewrites the blob without it.
     */
    static synchronized void revoke(Context context, String scope) {
        Set<String> revoked = new HashSet<>(revoked(context));
        revoked.add(scope);
        if (!prefs(context).edit().putStringSet(KEY_REVOKED, revoked).commit()) {
            throw new IllegalStateException("could not revoke push registration");
        }
    }

    @android.annotation.SuppressLint("ApplySharedPref") // see the commit() below
    static synchronized void save(Context context, List<Registration> regs) {
        if (regs.isEmpty()) {
            prefs(context).edit().remove(KEY_BLOB).remove(KEY_REVOKED).apply();
            return;
        }
        try {
            JSONArray all = new JSONArray();
            for (Registration r : regs) all.put(r.toJson());
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, wrapKey(true));
            byte[] sealed = cipher.doFinal(all.toString().getBytes(StandardCharsets.UTF_8));
            // commit, not apply: the caller hands the keys to the page next,
            // and a lost write would leave the instance unable to reach us.
            if (!prefs(context).edit().putString(KEY_BLOB, b64(WebPushCrypto.concat(cipher.getIV(), sealed)))
                    .remove(KEY_REVOKED).commit()) {
                throw new IllegalStateException("could not store push registrations");
            }
        } catch (GeneralSecurityException | ProviderException | JSONException e) {
            throw new IllegalStateException("could not store push registrations", e);
        }
    }

    static String token(Context context) {
        return prefs(context).getString(KEY_TOKEN, null);
    }

    static void setToken(Context context, String token) {
        prefs(context).edit().putString(KEY_TOKEN, token).commit();
    }

    /** Only sealing may create the key: a new one can't open what's already stored. */
    private static SecretKey wrapKey(boolean create) throws GeneralSecurityException {
        KeyStore keyStore = KeyStore.getInstance("AndroidKeyStore");
        try {
            keyStore.load(null);
        } catch (java.io.IOException e) {
            throw new GeneralSecurityException(e);
        }
        KeyStore.Entry entry = keyStore.getEntry(WRAP_ALIAS, null);
        if (entry instanceof KeyStore.SecretKeyEntry) return ((KeyStore.SecretKeyEntry) entry).getSecretKey();
        // An alias with no entry is the Keystore misbehaving, not a missing key.
        if (keyStore.containsAlias(WRAP_ALIAS)) throw new GeneralSecurityException("wrapping key unavailable");
        if (!create) return null;

        KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        // No user authentication: pushes are decrypted while the phone is locked.
        generator.init(new KeyGenParameterSpec.Builder(
            WRAP_ALIAS, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build());
        return generator.generateKey();
    }
}
