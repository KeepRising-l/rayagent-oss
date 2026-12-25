package cn.ray.agent.client;

/**
 * 当前执行线程上的用户级模型覆盖（BYOK）。
 *
 * <p>为什么用 ThreadLocal 而不是改所有调用签名：对话/复盘链路里 LlmClient 的调用点很多，
 * 但一次对话/一次复盘任务总是在同一个线程里同步跑完；在入口处 set 一次、finally 里 clear，
 * 就能让整条链路（ReAct、RAG 指代改写、Wiki 编译、每日复盘）统一使用该用户自己配置的模型。
 * 没有设置或配置不完整时，自动回退到 application.yml / 环境变量里的平台默认模型。
 */
public final class LlmRuntimeContext {

    public record Override(String baseUrl, String apiKey, String model) {
        public boolean complete() {
            return notBlank(baseUrl) && notBlank(apiKey) && notBlank(model);
        }

        private static boolean notBlank(String value) {
            return value != null && !value.isBlank();
        }
    }

    private static final ThreadLocal<Override> HOLDER = new ThreadLocal<>();

    private LlmRuntimeContext() {
    }

    public static void set(Override override) {
        if (override == null || !override.complete()) {
            HOLDER.remove();
        } else {
            HOLDER.set(override);
        }
    }

    public static Override get() {
        return HOLDER.get();
    }

    public static void clear() {
        HOLDER.remove();
    }
}
