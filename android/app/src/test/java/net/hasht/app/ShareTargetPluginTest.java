package net.hasht.app;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class ShareTargetPluginTest {
    @Rule public TemporaryFolder cache = new TemporaryFolder();

    @Test public void metadataAndStreamsUseTheRemainingShareBudget() throws Exception {
        ShareTargetPlugin.ByteBudget budget = new ShareTargetPlugin.ByteBudget(5, 7);
        assertFalse(budget.accepts(6));
        assertTrue(budget.accepts(-1));
        ByteArrayOutputStream first = new ByteArrayOutputStream();
        byte[] bytes = {1, 2, 3, 4};
        budget.commit(budget.copy(new ByteArrayInputStream(bytes), first));
        assertArrayEquals(bytes, first.toByteArray());
        assertFalse(budget.accepts(4));

        ByteArrayOutputStream overflow = new ByteArrayOutputStream();
        assertThrows(IOException.class, () -> budget.copy(new ByteArrayInputStream(bytes), overflow));
        assertEquals(0, overflow.size());
        assertTrue(budget.accepts(3));
        budget.commit(budget.copy(new ByteArrayInputStream(new byte[3]), new ByteArrayOutputStream()));
        assertFalse(budget.accepts(1));
        assertEquals(0, budget.copy(new ByteArrayInputStream(new byte[0]), new ByteArrayOutputStream()));
    }

    @Test public void hungCopyTimesOutAndDoesNotBlockTheNextShare() throws Exception {
        ThreadPoolExecutor copier = new ThreadPoolExecutor(0, 2, 1, TimeUnit.SECONDS, new SynchronousQueue<>());
        ScheduledExecutorService deadlines = Executors.newSingleThreadScheduledExecutor();
        CountDownLatch writing = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ShareTargetPlugin.CopyJob<String> hung = new ShareTargetPlugin.CopyJob<>(new File(cache.getRoot(), "hung"));
        File partial = new File(hung.dir, "0");
        try {
            hung.start(copier, deadlines, () -> {
                try (FileOutputStream output = hung.openOutput(partial)) {
                    output.write(1);
                    writing.countDown();
                    while (release.getCount() != 0) {
                        try {
                            release.await();
                        } catch (InterruptedException ignored) {
                        }
                    }
                }
                return "late";
            }, 1, TimeUnit.SECONDS);
            assertTrue(writing.await(1, TimeUnit.SECONDS));
            ExecutionException expired = assertThrows(ExecutionException.class,
                () -> hung.result.get(5, TimeUnit.SECONDS));
            assertTrue(expired.getCause() instanceof TimeoutException);
            assertFalse(partial.exists());
            assertThrows(IOException.class, () -> hung.openOutput(partial));
            assertFalse(hung.dir.exists());

            ShareTargetPlugin.CopyJob<String> next = new ShareTargetPlugin.CopyJob<>(new File(cache.getRoot(), "next"));
            next.start(copier, deadlines, () -> "ready", 5, TimeUnit.SECONDS);
            assertEquals("ready", next.result.get(5, TimeUnit.SECONDS));
        } finally {
            release.countDown();
            deadlines.shutdownNow();
            copier.shutdownNow();
        }
    }

    @Test public void saturatedWorkersRejectInsteadOfQueueing() throws Exception {
        ScheduledExecutorService deadlines = Executors.newSingleThreadScheduledExecutor();
        try {
            ShareTargetPlugin.CopyJob<String> job = new ShareTargetPlugin.CopyJob<>(new File(cache.getRoot(), "busy"));
            job.start(command -> { throw new RejectedExecutionException(); }, deadlines, () -> "unused",
                1, TimeUnit.DAYS);
            ExecutionException busy = assertThrows(ExecutionException.class,
                () -> job.result.get(1, TimeUnit.SECONDS));
            assertTrue(busy.getCause() instanceof RejectedExecutionException);
        } finally {
            deadlines.shutdownNow();
        }
    }

    @Test public void textShareCompletesWhileAllCopyWorkersAreBusy() throws Exception {
        ThreadPoolExecutor copier = new ThreadPoolExecutor(0, 4, 1, TimeUnit.SECONDS, new SynchronousQueue<>());
        CountDownLatch release = new CountDownLatch(1);
        try {
            for (int i = 0; i < 4; i++) {
                copier.execute(() -> {
                    try {
                        release.await();
                    } catch (InterruptedException ignored) {
                    }
                });
            }
            assertThrows(RejectedExecutionException.class, () -> copier.execute(() -> {}));

            File dir = new File(cache.getRoot(), "text-share");
            ShareTargetPlugin.CopyJob<ShareTargetPlugin.Share> job = new ShareTargetPlugin.CopyJob<>(dir);
            ShareTargetPlugin.startShare(job, "https://example.test", false, copier, () -> {
                throw new AssertionError("Text shares do not copy attachments");
            });
            assertTrue(job.result.isDone());
            ShareTargetPlugin.Share share = job.result.get(1, TimeUnit.SECONDS);
            assertEquals("https://example.test", share.text);
            assertEquals("text-share", share.token);
            assertTrue(share.files.isEmpty());
            assertEquals(0, share.skipped);
            assertFalse(dir.exists());
        } finally {
            release.countDown();
            copier.shutdownNow();
        }
    }
}
