package net.hasht.app;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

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

    @Test public void onlyMissingRelayRowsAreReplacedDuringRefresh() {
        assertTrue(PushRelay.refreshExisting(204));
        assertFalse(PushRelay.refreshExisting(404));
        assertThrows(IllegalStateException.class, () -> PushRelay.refreshExisting(429));
        assertThrows(IllegalStateException.class, () -> PushRelay.refreshExisting(503));
    }
}
