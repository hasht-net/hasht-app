package net.hasht.app;

import android.content.Context;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.SecureRandom;
import java.security.interfaces.ECPublicKey;
import java.util.List;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;

/**
 * Talks to the Hasht push relay. Blocking: call off the main thread.
 */
final class PushRelay {
    private PushRelay() {}

    private static final Object storageLock = new Object();
    private static final Object deleteLock = new Object();
    private static final Object refreshLock = new Object();
    private static final ScheduledExecutorService refreshExecutor = Executors.newSingleThreadScheduledExecutor();
    private static ScheduledFuture<?> pendingRefresh;
    private static long refreshGeneration;
    private static long retrySeconds = 5;
    private static final String DELETES_PREFS = "hasht_push_relay_deletes";
    private static final String DELETES_KEY = "pending";
    private static final int MAX_RESPONSE_BYTES = 16 * 1024;
    private static final int MAX_PENDING_DELETES = 64;
    private static final long DELETE_MAX_AGE = TimeUnit.DAYS.toMillis(7);
    private static final java.util.concurrent.ExecutorService deleteExecutor = Executors.newSingleThreadExecutor();
    private static boolean deleting;
    private static final RegistrationGenerations generations = new RegistrationGenerations();

    static final class RegistrationGenerations {
        private final Map<String, Long> values = new HashMap<>();

        long current(String scope) { return values.getOrDefault(scope, 0L); }
        void revoke(String scope) { values.put(scope, current(scope) + 1); }
        void requireCurrent(String scope, long generation) {
            if (current(scope) != generation) throw new IllegalStateException("push registration was cancelled");
        }
    }

    static long registrationGeneration(String scope) {
        synchronized (storageLock) { return generations.current(scope); }
    }

    private static final class Response {
        final int status;
        final JSONObject body;

        Response(int status, JSONObject body) {
            this.status = status;
            this.body = body;
        }
    }

    /**
     * The registration for `origin`, created if needed. An existing one is
     * refreshed with the current token; if the relay forgot it (pruned, or
     * its token died) a new one replaces it and the page re-subscribes with
     * the new endpoint.
     */
    static synchronized PushStore.Registration register(Context context, String origin, String relay, String token,
                                                         String backendOrigin, String previousToken, long generation)
        throws Exception {
        synchronized (storageLock) { generations.requireCurrent(origin, generation); }
        synchronized (refreshLock) {
            String latest = PushStore.token(context);
            if (latest != null && !latest.equals(previousToken)) token = latest;
            else PushStore.setToken(context, token);
        }
        try {
            return registerExistingOrCreate(context, origin, relay, token, backendOrigin, null, generation);
        } finally {
            retryRefresh(context);
        }
    }

    private static PushStore.Registration registerExistingOrCreate(Context context, String origin, String relay,
                                                                     String token, String backendOrigin, String expectedId,
                                                                     long generation)
        throws Exception {
        String base = relay.endsWith("/") ? relay.substring(0, relay.length() - 1) : relay;
        PushStore.Registration existing = null;
        synchronized (storageLock) {
            generations.requireCurrent(origin, generation);
            for (PushStore.Registration reg : PushStore.load(context)) {
                if (reg.scope().equals(origin)) { existing = reg; break; }
            }
            if (expectedId != null && (existing == null || !expectedId.equals(existing.id))) return null;
        }
        if (existing != null) {
            if (existing.relayUrl.equals(base)) {
                Response response = request("PUT", base + "/v1/register/" + existing.id, body(context, token));
                if (refreshExisting(response.status)) {
                    synchronized (storageLock) {
                        generations.requireCurrent(origin, generation);
                        if (!token.equals(existing.refreshedToken)) {
                            List<PushStore.Registration> regs = PushStore.load(context);
                            regs.removeIf(saved -> saved.scope().equals(origin));
                            existing.refreshedToken = token;
                            regs.add(existing);
                            PushStore.save(context, regs);
                        }
                        return existing;
                    }
                }
            } else {
                delete(context, existing.relayUrl + "/v1/register/" + existing.id);
            }
        }
        synchronized (storageLock) { generations.requireCurrent(origin, generation); }
        Response r = request("POST", base + "/v1/register", body(context, token));
        if (r.status != 201 || r.body == null) throw new IllegalStateException("relay answered " + r.status);

        KeyPair keys = WebPushCrypto.generate();
        byte[] auth = new byte[16];
        new SecureRandom().nextBytes(auth);
        PushStore.Registration reg = new PushStore.Registration(
            backendOrigin, base, r.body.getString("id"), r.body.getString("endpoint"),
            keys.getPrivate().getEncoded(), WebPushCrypto.encodePublic((ECPublicKey) keys.getPublic()), auth);
        reg.accountKey = origin.equals(backendOrigin) ? null : origin;
        reg.refreshedToken = token;
        boolean cancelled;
        synchronized (storageLock) {
            cancelled = generations.current(origin) != generation;
            if (!cancelled) {
                try {
                    // Other instances may have registered while the network was busy.
                    List<PushStore.Registration> regs = PushStore.load(context);
                    regs.removeIf(saved -> saved.scope().equals(origin));
                    regs.add(reg);
                    PushStore.save(context, regs);
                } catch (PushStore.UnreadableException | IllegalStateException failure) {
                    delete(context, base + "/v1/register/" + reg.id);
                    throw failure;
                }
            }
        }
        if (cancelled) {
            delete(context, base + "/v1/register/" + reg.id);
            throw new IllegalStateException("push registration was cancelled");
        }
        return reg;
    }

    static boolean refreshExisting(int status) {
        if (status == 204) return true;
        // Only a missing row justifies replacing its endpoint and keys.
        if (status == 404) return false;
        throw new IllegalStateException("relay answered " + status);
    }

    /** Revoke decryption keys synchronously; relay deletion can wait for the network. */
    static List<PushStore.Registration> dropLocal(Context context, String origin) {
        synchronized (storageLock) {
            generations.revoke(origin);
            List<PushStore.Registration> gone = new java.util.ArrayList<>();
            try {
                List<PushStore.Registration> regs = PushStore.load(context);
                for (int i = regs.size() - 1; i >= 0; i--) {
                    if (regs.get(i).scope().equals(origin)) gone.add(regs.remove(i));
                }
                if (!gone.isEmpty()) PushStore.save(context, regs);
            } catch (PushStore.UnreadableException | IllegalStateException failure) {
                android.util.Log.w("NativePush", "revoking without rewriting registrations", failure);
                PushStore.revoke(context, origin);
            }
            return gone;
        }
    }

    static void deleteRegistrations(Context context, List<PushStore.Registration> registrations) {
        if (registrations.isEmpty()) return;
        enqueueDeletes(context, registrations.stream()
            .map(reg -> reg.relayUrl + "/v1/register/" + reg.id).collect(java.util.stream.Collectors.toList()));
    }

    /**
     * A relay row whose keys are gone keeps delivering pushes nothing can
     * decrypt. So a delete is kept until the relay confirms it, and retried on
     * later launches.
     */
    private static void delete(Context context, String url) {
        enqueueDeletes(context, java.util.Collections.singletonList(url));
    }

    private static void enqueueDeletes(Context context, List<String> urls) {
        synchronized (deleteLock) {
            long now = System.currentTimeMillis();
            Map<String, Long> pending = pendingDeletes(context, now);
            for (String url : urls) pending.putIfAbsent(url, now);
            boundDeletes(pending, now);
            saveDeletes(context, pending);
        }
        flushDeletes(context);
    }

    static void flushDeletes(Context context) {
        synchronized (deleteLock) {
            if (deleting) return;
            deleting = true;
        }
        Context app = context.getApplicationContext();
        deleteExecutor.execute(() -> {
            Set<String> attempted = new HashSet<>();
            boolean released = false;
            try {
                synchronized (deleteLock) {
                    saveDeletes(app, pendingDeletes(app, System.currentTimeMillis()));
                }
                while (attempted.size() < MAX_PENDING_DELETES) {
                    String url;
                    Long queuedAt;
                    synchronized (deleteLock) {
                        Map<String, Long> pending = pendingDeletes(app, System.currentTimeMillis());
                        url = pending.keySet().stream().filter(key -> !attempted.contains(key))
                            .min(java.util.Comparator.comparingLong(pending::get)).orElse(null);
                        if (url == null) {
                            deleting = false;
                            released = true;
                            return;
                        }
                        queuedAt = pending.get(url);
                    }
                    attempted.add(url);
                    try {
                        if (request("DELETE", url, null).status != 204) continue;
                    } catch (Exception e) {
                        continue;
                    }
                    synchronized (deleteLock) {
                        Map<String, Long> pending = pendingDeletes(app, System.currentTimeMillis());
                        pending.remove(url, queuedAt);
                        saveDeletes(app, pending);
                    }
                }
            } finally {
                if (!released) synchronized (deleteLock) { deleting = false; }
            }
        });
    }

    private static Map<String, Long> pendingDeletes(Context context, long now) {
        var prefs = deletePrefs(context);
        Map<String, Long> pending = new HashMap<>();
        for (var entry : prefs.getAll().entrySet()) {
            if (entry.getValue() instanceof Long) pending.put(entry.getKey(), (Long) entry.getValue());
        }
        for (String legacy : prefs.getStringSet(DELETES_KEY, java.util.Collections.emptySet())) {
            if (pending.size() >= MAX_PENDING_DELETES) break;
            pending.putIfAbsent(legacy, now);
        }
        boundDeletes(pending, now);
        return pending;
    }

    static void boundDeletes(Map<String, Long> pending, long now) {
        pending.values().removeIf(at -> at <= now - DELETE_MAX_AGE);
        while (pending.size() > MAX_PENDING_DELETES) {
            String oldest = pending.keySet().stream().min(java.util.Comparator.comparingLong(pending::get)).get();
            pending.remove(oldest);
        }
    }

    private static void saveDeletes(Context context, Map<String, Long> pending) {
        var edit = deletePrefs(context).edit().clear();
        pending.forEach(edit::putLong);
        edit.commit();
    }

    private static android.content.SharedPreferences deletePrefs(Context context) {
        return context.getSharedPreferences(DELETES_PREFS, Context.MODE_PRIVATE);
    }

    static void tokenChanged(Context context, String token) {
        Context app = context.getApplicationContext();
        long generation;
        synchronized (refreshLock) {
            PushStore.setToken(app, token);
            if (pendingRefresh != null) pendingRefresh.cancel(false);
            pendingRefresh = null;
            retrySeconds = 5;
            generation = ++refreshGeneration;
        }
        // Keep the first attempt inside FirebaseMessagingService's worker callback.
        if (!refreshRegistrations(app)) scheduleRetry(app, generation);
    }

    static void retryRefresh(Context context) {
        synchronized (refreshLock) {
            if (pendingRefresh != null) pendingRefresh.cancel(false);
            retrySeconds = 5;
            scheduleRefresh(context.getApplicationContext(), 0);
        }
    }

    private static void scheduleRefresh(Context context, long delay) {
        long generation = ++refreshGeneration;
        pendingRefresh = refreshExecutor.schedule(() -> {
            synchronized (refreshLock) {
                if (generation != refreshGeneration) return;
                pendingRefresh = null;
            }
            if (!refreshRegistrations(context)) scheduleRetry(context, generation);
        }, delay, TimeUnit.SECONDS);
    }

    private static void scheduleRetry(Context context, long generation) {
        synchronized (refreshLock) {
            if (generation == refreshGeneration) {
                scheduleRefresh(context, retrySeconds);
                retrySeconds = Math.min(300, retrySeconds * 2);
            }
        }
    }

    private static synchronized boolean refreshRegistrations(Context context) {
        String token = PushStore.token(context);
        if (token == null) return true;
        List<PushStore.Registration> regs;
        try {
            regs = PushStore.load(context);
        } catch (PushStore.UnreadableException e) {
            return false;
        }
        boolean done = true;
        for (PushStore.Registration reg : regs) {
            if (token.equals(reg.refreshedToken)) continue;
            try {
                registerExistingOrCreate(context, reg.scope(), reg.relayUrl, token, reg.origin, reg.id,
                    registrationGeneration(reg.scope()));
            } catch (Exception e) {
                done = false;
            }
        }
        return done;
    }

    private static JSONObject body(Context context, String token) throws Exception {
        return new JSONObject()
            .put("platform", "android")
            .put("token", token)
            // Only APNs has environments; the relay ignores this for FCM.
            .put("environment", "production")
            .put("app_version", appVersion(context));
    }

    private static String appVersion(Context context) {
        try {
            android.content.pm.PackageInfo info =
                context.getPackageManager().getPackageInfo(context.getPackageName(), 0);
            long code = android.os.Build.VERSION.SDK_INT >= 28 ? info.getLongVersionCode() : info.versionCode;
            return info.versionName + "+" + code;
        } catch (android.content.pm.PackageManager.NameNotFoundException e) {
            return "unknown";
        }
    }

    private static Response request(String method, String url, JSONObject body) throws Exception {
        HttpURLConnection conn = InstanceRequest.open(url, true);
        try {
            conn.setRequestMethod(method);
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(15000);
            if (body != null) {
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/json");
                try (OutputStream out = conn.getOutputStream()) {
                    out.write(body.toString().getBytes(StandardCharsets.UTF_8));
                }
            }
            int status = conn.getResponseCode();
            if (conn.getContentLength() > MAX_RESPONSE_BYTES) throw new IOException("relay response too large");
            InputStream in = status < 400 ? conn.getInputStream() : conn.getErrorStream();
            JSONObject json = null;
            if (in != null) {
                try (InputStream stream = in) {
                    String text = new String(readResponse(stream), StandardCharsets.UTF_8);
                    if (text.startsWith("{")) json = new JSONObject(text);
                }
            }
            return new Response(status, json);
        } finally {
            conn.disconnect();
        }
    }

    static byte[] readResponse(InputStream stream) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        byte[] chunk = new byte[4096];
        int n;
        while ((n = stream.read(chunk, 0, Math.min(chunk.length, MAX_RESPONSE_BYTES - buffer.size() + 1))) != -1) {
            if (n > MAX_RESPONSE_BYTES - buffer.size()) throw new IOException("relay response too large");
            buffer.write(chunk, 0, n);
        }
        return buffer.toByteArray();
    }
}
