package tech.serod.scrapbook.api;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Feeds "Upload old screenshots" into the queue a chunk at a time, as the queue drains,
 * so a folder with thousands of files never runs into the queue's capacity and is never
 * written to disk in one go. Files still waiting here are not persisted: after a restart
 * the player clicks the button again and already uploaded files are skipped.
 */
public final class BulkFeeder {
    private final UploadQueue queue;
    private final int chunk;
    private final Deque<UploadQueue.Entry> pending = new ArrayDeque<>();
    private final Set<String> pendingFiles = new HashSet<>();

    /** @param chunk how many entries to add at a time; must leave room in the queue */
    public BulkFeeder(UploadQueue queue, int chunk) {
        this.queue = queue;
        this.chunk = Math.max(1, Math.min(chunk, queue.capacity() / 2));
    }

    /** Adds files to feed and tops up the queue. Can be called from any thread. */
    public void add(List<UploadQueue.Entry> entries) {
        synchronized (this) {
            for (UploadQueue.Entry e : entries) {
                if (pendingFiles.add(e.file)) {
                    pending.add(e);
                }
            }
        }
        refill();
    }

    /**
     * Tops up the queue when its bulk entries run low. Call it after every queue outcome.
     * Can be called from any thread, including the queue's.
     */
    public void refill() {
        List<UploadQueue.Entry> batch = new ArrayList<>();
        synchronized (this) {
            if (pending.isEmpty() || queue.count(UploadQueue.Source.BULK) > chunk / 2) {
                return;
            }
            int room = Math.min(chunk, queue.capacity() - queue.size());
            while (batch.size() < room && !pending.isEmpty()) {
                UploadQueue.Entry e = pending.poll();
                pendingFiles.remove(e.file);
                batch.add(e);
            }
        }
        if (!batch.isEmpty()) {
            queue.enqueueAll(batch);
        }
    }

    /** Files not yet handed to the queue. */
    public synchronized int remaining() {
        return pending.size();
    }
}
