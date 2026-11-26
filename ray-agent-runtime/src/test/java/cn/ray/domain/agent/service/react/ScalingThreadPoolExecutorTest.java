package cn.ray.domain.agent.service.react;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class ScalingThreadPoolExecutorTest {

    @Test
    void legacyQueueFirstPoolSuffersFalseQueueTimeoutWhileScalingPoolRunsConcurrently() throws Exception {
        int concurrency = 8;
        long taskMillis = 160L;
        long perTaskTimeoutMillis = 260L;

        ThreadPoolExecutor legacyPool = new ThreadPoolExecutor(
                2, 8, 60L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(64),
                r -> {
                    Thread t = new Thread(r, "legacy-tool-test");
                    t.setDaemon(true);
                    return t;
                },
                new ThreadPoolExecutor.AbortPolicy());

        ScalingThreadPoolExecutor scalingPool = new ScalingThreadPoolExecutor(
                2, 8, 60L, TimeUnit.SECONDS,
                64,
                r -> {
                    Thread t = new Thread(r, "scaling-tool-test");
                    t.setDaemon(true);
                    return t;
                });

        try {
            int legacyTimeouts = runBurstAndCountTimeouts(legacyPool, concurrency, taskMillis, perTaskTimeoutMillis);
            int scalingTimeouts = runBurstAndCountTimeouts(scalingPool, concurrency, taskMillis, perTaskTimeoutMillis);

            assertTrue(legacyTimeouts >= 4, "旧队列优先池在并发超 core 时排队等待应触发假超时，实际超时数=" + legacyTimeouts);
            assertEquals(2, legacyPool.getLargestPoolSize(), "旧队列未满 64 前不会扩容超过 core=2");

            assertEquals(0, scalingTimeouts, "先扩容线程池应立即扩容并行完成全部任务，0 超时");
            assertEquals(8, scalingPool.getLargestPoolSize(), "先扩容线程池应按并发需求扩容至 8 线程");
        } finally {
            legacyPool.shutdownNow();
            scalingPool.shutdownNow();
        }
    }

    @Test
    void idleCoreThreadsAreReusedRemovedTasksKeepCounterExactAndOverflowRejects() throws Exception {
        ScalingThreadPoolExecutor pool = new ScalingThreadPoolExecutor(
                2, 4, 60L, TimeUnit.SECONDS, 2,
                r -> {
                    Thread t = new Thread(r, "scaling-bound-test");
                    t.setDaemon(true);
                    return t;
                });
        try {
            // 先预热 2 个核心线程并验证串行提交复用空闲线程而不盲目扩容
            for (int i = 0; i < 6; i++) {
                FutureTask<String> task = new FutureTask<>(() -> "ok");
                pool.execute(task);
                assertEquals("ok", task.get(1, TimeUnit.SECONDS));
            }
            assertEquals(0, pool.getSubmittedCount());
            assertTrue(pool.getLargestPoolSize() <= 2, "空闲核心线程足够时不应扩容非核心线程");

            // 占满 max(4) + queue(2) = 6 个槽位，验证第 7 个被有界拒绝，且移除排队任务后计数精确归零
            CountDownLatch allWorkersEntered = new CountDownLatch(4);
            CountDownLatch holdWorkers = new CountDownLatch(1);
            List<FutureTask<String>> tasks = new ArrayList<>();
            for (int i = 0; i < 6; i++) {
                int idx = i;
                FutureTask<String> task = new FutureTask<>(() -> {
                    if (idx < 4) allWorkersEntered.countDown();
                    holdWorkers.await(3, TimeUnit.SECONDS);
                    return "done";
                });
                tasks.add(task);
                pool.execute(task);
            }
            assertTrue(allWorkersEntered.await(1, TimeUnit.SECONDS));
            assertEquals(6, pool.getSubmittedCount());

            assertThrows(RejectedExecutionException.class, () -> pool.execute(() -> {}));
            assertEquals(6, pool.getSubmittedCount(), "被拒绝任务不得污染 submittedCount");

            // 移除 1 个仍在队列中的任务，计数应同步减 1
            FutureTask<String> queuedTask = tasks.get(5);
            assertTrue(pool.remove(queuedTask));
            queuedTask.cancel(false);
            assertEquals(5, pool.getSubmittedCount());

            holdWorkers.countDown();
            for (int i = 0; i < 5; i++) {
                assertEquals("done", tasks.get(i).get(2, TimeUnit.SECONDS));
            }
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
            while (pool.getSubmittedCount() != 0 && System.nanoTime() < deadline) {
                Thread.sleep(5);
            }
            assertEquals(0, pool.getSubmittedCount());
        } finally {
            pool.shutdownNow();
        }
    }

    private static int runBurstAndCountTimeouts(ThreadPoolExecutor pool, int count,
                                                long taskMillis, long timeoutMillis) throws Exception {
        List<FutureTask<String>> futures = new ArrayList<>();
        long deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        for (int i = 0; i < count; i++) {
            FutureTask<String> task = new FutureTask<>(() -> {
                Thread.sleep(taskMillis);
                return "ok";
            });
            futures.add(task);
            pool.execute(task);
        }
        AtomicInteger timeouts = new AtomicInteger();
        for (FutureTask<String> future : futures) {
            long remainingNs = Math.max(1L, deadlineNs - System.nanoTime());
            try {
                future.get(remainingNs, TimeUnit.NANOSECONDS);
            } catch (TimeoutException timedOut) {
                timeouts.incrementAndGet();
                future.cancel(true);
            }
        }
        return timeouts.get();
    }
}
