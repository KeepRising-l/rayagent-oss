package cn.ray.domain.agent.service.react;

import java.util.List;
import java.util.Objects;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.RejectedExecutionHandler;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 面向 I/O 密集型并发任务的先扩容有界线程池：
 * 空闲核心线程优先复用 -> 并发超出当前线程数时立即扩容至 maximumPoolSize -> 达上限后进入有界队列 -> 队列满按拒绝策略快速失败。
 */
public final class ScalingThreadPoolExecutor extends ThreadPoolExecutor {

    private final AtomicInteger submittedCount = new AtomicInteger(0);
    private final ScalingQueue scalingQueue;

    public ScalingThreadPoolExecutor(int corePoolSize, int maximumPoolSize,
                                     long keepAliveTime, TimeUnit unit,
                                     int queueCapacity, ThreadFactory threadFactory) {
        this(corePoolSize, maximumPoolSize, keepAliveTime, unit,
                new ScalingQueue(queueCapacity), threadFactory, new AbortPolicy());
    }

    public ScalingThreadPoolExecutor(int corePoolSize, int maximumPoolSize,
                                     long keepAliveTime, TimeUnit unit,
                                     int queueCapacity, ThreadFactory threadFactory,
                                     RejectedExecutionHandler handler) {
        this(corePoolSize, maximumPoolSize, keepAliveTime, unit,
                new ScalingQueue(queueCapacity), threadFactory, handler);
    }

    private ScalingThreadPoolExecutor(int corePoolSize, int maximumPoolSize,
                                      long keepAliveTime, TimeUnit unit,
                                      ScalingQueue queue, ThreadFactory threadFactory,
                                      RejectedExecutionHandler handler) {
        super(corePoolSize, maximumPoolSize, keepAliveTime, unit, queue,
                Objects.requireNonNull(threadFactory, "threadFactory"),
                Objects.requireNonNull(handler, "handler"));
        this.scalingQueue = queue;
        queue.bind(this);
    }

    public int getSubmittedCount() {
        return submittedCount.get();
    }

    @Override
    public void execute(Runnable command) {
        Objects.requireNonNull(command, "command");
        submittedCount.incrementAndGet();
        try {
            super.execute(command);
        } catch (RejectedExecutionException rejected) {
            if (!isShutdown() && scalingQueue.forceOffer(command)) {
                if (isShutdown() && super.remove(command)) {
                    submittedCount.decrementAndGet();
                    getRejectedExecutionHandler().rejectedExecution(command, this);
                }
                return;
            }
            submittedCount.decrementAndGet();
            throw rejected;
        } catch (RuntimeException failure) {
            submittedCount.decrementAndGet();
            throw failure;
        }
    }

    @Override
    protected void afterExecute(Runnable r, Throwable t) {
        submittedCount.decrementAndGet();
        super.afterExecute(r, t);
    }

    @Override
    public boolean remove(Runnable task) {
        boolean removed = super.remove(task);
        if (removed) {
            submittedCount.decrementAndGet();
        }
        return removed;
    }

    @Override
    public List<Runnable> shutdownNow() {
        List<Runnable> drained = super.shutdownNow();
        submittedCount.addAndGet(-drained.size());
        return drained;
    }

    static final class ScalingQueue extends LinkedBlockingQueue<Runnable> {
        private volatile ScalingThreadPoolExecutor executor;

        ScalingQueue(int capacity) {
            super(capacity);
        }

        void bind(ScalingThreadPoolExecutor executor) {
            this.executor = executor;
        }

        boolean forceOffer(Runnable runnable) {
            return super.offer(runnable);
        }

        @Override
        public boolean offer(Runnable runnable) {
            ScalingThreadPoolExecutor pool = this.executor;
            if (pool == null) {
                return super.offer(runnable);
            }
            int currentPoolSize = pool.getPoolSize();
            if (pool.getSubmittedCount() <= currentPoolSize) {
                return super.offer(runnable);
            }
            if (currentPoolSize < pool.getMaximumPoolSize()) {
                return false;
            }
            return super.offer(runnable);
        }
    }
}
