package net.hasht.app;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.security.KeyStoreException;
import java.security.ProviderException;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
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

    @Test public void aRegistrationQueuedBeforeTokenAcquisitionCannotOutliveRevocation() {
        var generations = new PushRelay.RegistrationGenerations();
        long queued = generations.current("removed");
        long other = generations.current("other");
        generations.revoke("removed");
        assertThrows(IllegalStateException.class, () -> generations.requireCurrent("removed", queued));
        generations.requireCurrent("other", other);
        generations.requireCurrent("removed", generations.current("removed"));
    }

    @Test public void relayBodiesMustFitEvenWithoutAContentLength() throws Exception {
        byte[] limit = new byte[16 * 1024];
        assertArrayEquals(limit, PushRelay.readResponse(new ByteArrayInputStream(limit)));
        assertEquals(0, PushRelay.readResponse(new ByteArrayInputStream(new byte[0])).length);
        assertThrows(IOException.class, () -> PushRelay.readResponse(new ByteArrayInputStream(new byte[limit.length + 1])));
    }

    @Test public void pendingDeletesExpireAndKeepAtMostTheNewest64() {
        long now = TimeUnit.DAYS.toMillis(10);
        Map<String, Long> pending = new HashMap<>();
        pending.put("expired", now - TimeUnit.DAYS.toMillis(7));
        PushRelay.boundDeletes(pending, now);
        assertTrue(pending.isEmpty());
        for (int i = 0; i < 70; i++) pending.put("relay-" + i, now - 70 + i);
        PushRelay.boundDeletes(pending, now);
        assertEquals(64, pending.size());
        assertFalse(pending.containsKey("relay-5"));
        assertTrue(pending.containsKey("relay-6"));
    }
}
