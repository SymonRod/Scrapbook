package tech.serod.scrapbook.server;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionHandler;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

/**
 * Thread pools of the service: daemon threads, bounded queues. The priority given here is
 * only a hint (HotSpot ignores it on Linux without {@code -XX:ThreadPriorityPolicy}): never
 * count on it to protect the game.
 */
final class Threads {
    private Threads() {
    }

    static ThreadFactory factory(String name, int priority) {
        return factory(name, priority, Thread::new);
    }

    static ThreadFactory factory(String name, int priority, Function<Runnable, Thread> create) {
        AtomicInteger n = new AtomicInteger();
        ClassLoader loader = Threads.class.getClassLoader();
        return r -> {
            Thread t = create.apply(r);
            t.setName(name + "-" + n.incrementAndGet());
            t.setDaemon(true);
            t.setPriority(priority);
            // ImageIO's plugin registry and ServiceLoader use it; keep it pointing at the mod.
            t.setContextClassLoader(loader);
            return t;
        };
    }

    static ThreadPoolExecutor pool(String name, int threads, int queue, int priority, RejectedExecutionHandler rejected) {
        return pool(threads, queue, factory(name, priority), rejected);
    }

    static ThreadPoolExecutor pool(int threads, int queue, ThreadFactory factory, RejectedExecutionHandler rejected) {
        ThreadPoolExecutor p = new ThreadPoolExecutor(threads, threads, 30, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(queue), factory, rejected);
        p.allowCoreThreadTimeOut(true);
        return p;
    }
}
