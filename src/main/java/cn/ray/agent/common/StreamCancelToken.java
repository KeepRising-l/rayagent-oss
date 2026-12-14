package cn.ray.agent.common;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 跨层流式取消信号（连接 Controller/心跳写检测 与 底层 LlmClient 阻塞 socket 读流）。
 *
 * 为什么要包装 AtomicBoolean 并额外持有 activeStreamRef？
 * 当上游大模型处于首字静默思考期（数十秒不吐字）时，工作线程正死等在 BufferedReader.readLine() 上。
 * 仅设置 AtomicBoolean=true 无法唤醒阻塞的 readLine()；通过 cancel() 同步 close() 底层 InputStream，
 * 可让阻塞读取在毫秒级立即中断退出，释放线程池工作线程并掐断上游计费。
 */
public final class StreamCancelToken {

    private final AtomicBoolean cancelled;
    private final AtomicReference<AutoCloseable> activeStreamRef = new AtomicReference<>();

    public StreamCancelToken() {
        this(new AtomicBoolean(false));
    }

    public StreamCancelToken(AtomicBoolean cancelled) {
        this.cancelled = cancelled == null ? new AtomicBoolean(false) : cancelled;
    }

    public boolean isCancelled() {
        return cancelled.get();
    }

    public AtomicBoolean flag() {
        return cancelled;
    }

    /**
     * 绑定当前正在读取的上游流句柄；若绑定瞬间已经被并发取消，则立即关闭它以防竞态泄漏。
     */
    public void attachStream(AutoCloseable stream) {
        if (stream == null) {
            return;
        }
        activeStreamRef.set(stream);
        if (cancelled.get() && activeStreamRef.compareAndSet(stream, null)) {
            closeQuietly(stream);
        }
    }

    public void detachStream(AutoCloseable stream) {
        if (stream != null) {
            activeStreamRef.compareAndSet(stream, null);
        }
    }

    /**
     * 标记取消并立即关闭当前持有的底层输入流，幂等可重入。
     */
    public void cancel() {
        cancelled.set(true);
        AutoCloseable stream = activeStreamRef.getAndSet(null);
        if (stream != null) {
            closeQuietly(stream);
        }
    }

    private static void closeQuietly(AutoCloseable closeable) {
        try {
            closeable.close();
        } catch (Exception ignored) {
        }
    }
}
