package net.hasht.app;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;

import java.security.KeyStoreException;
import java.security.ProviderException;
import javax.crypto.AEADBadTagException;
import org.junit.Test;

public class PushStoreTest {
    @Test public void onlyADefinitelyLostBlobMayBeReplaced() throws Exception {
        byte[] plain = { 1, 2 };
        assertArrayEquals(plain, PushStore.unseal(() -> plain));
        assertNull(PushStore.unseal(() -> null));
        assertNull(PushStore.unseal(() -> { throw new AEADBadTagException(); }));
    }

    @Test public void aKeystoreFailureIsNotAnEmptyStore() {
        assertThrows(PushStore.UnreadableException.class,
            () -> PushStore.unseal(() -> { throw new KeyStoreException("busy"); }));
        assertThrows(PushStore.UnreadableException.class,
            () -> PushStore.unseal(() -> { throw new ProviderException("keystore died"); }));
    }
}
