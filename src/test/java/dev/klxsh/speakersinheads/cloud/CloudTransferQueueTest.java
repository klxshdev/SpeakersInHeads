package dev.klxsh.speakersinheads.cloud;

import org.junit.jupiter.api.Test;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.*;

class CloudTransferQueueTest {
    @Test void saturationStaysBoundedAndDrainsWithoutLeakingWorkers() throws Exception {
        CloudTransferQueue queue = new CloudTransferQueue();
        CountDownLatch started = new CountDownLatch(2), release = new CountDownLatch(1), completed = new CountDownLatch(40);
        try {
            for (int i = 0; i < 2; i++) queue.execute(() -> {
                started.countDown();
                try { release.await(); } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
            });
            assertTrue(started.await(5, TimeUnit.SECONDS));
            for (int i = 0; i < 40; i++) queue.execute(completed::countDown);
            for (int i = 0; i < 1000; i++) assertThrows(RejectedExecutionException.class, () -> queue.execute(() -> {}));
            assertEquals(40, queue.getQueue().size());
            assertEquals(2, queue.getPoolSize());
            release.countDown();
            assertTrue(completed.await(5, TimeUnit.SECONDS));
            assertEquals(42, queue.submit(() -> 42).get(5, TimeUnit.SECONDS));
        } finally { release.countDown(); queue.shutdownNow(); }
        assertTrue(queue.awaitTermination(5, TimeUnit.SECONDS));
    }
}
