package dev.klxsh.speakersinheads.cloud;

import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Bounded background work shared by cloud transfers and metadata lookups. */
final class CloudTransferQueue extends ThreadPoolExecutor {
    CloudTransferQueue() {
        super(2, 2, 0, TimeUnit.SECONDS, new LinkedBlockingQueue<>(40),
                action -> Thread.ofVirtual().name("sih-cloud").unstarted(action));
    }
}
