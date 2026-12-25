package cn.ray.agent.controller;

import cn.ray.agent.common.AuthInterceptor;
import cn.ray.agent.common.Result;
import cn.ray.agent.service.llm.LlmProbeClient;
import cn.ray.agent.service.llm.UserLlmConfigService;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 账号级模型服务配置（BYOK）：设置页「模型服务」读写 / 测试连通性 / 拉取模型列表。
 */
@RestController
@RequestMapping("/api/account")
@RequiredArgsConstructor
public class AccountController {

    private final UserLlmConfigService userLlmConfigService;
    private final LlmProbeClient llmProbeClient;

    @GetMapping("/llm")
    public Result<Map<String, Object>> llmConfig(HttpServletRequest request) {
        long userId = AuthInterceptor.currentUserId(request);
        return Result.success(userLlmConfigService.view(userId));
    }

    @PostMapping("/llm")
    public Result<Map<String, Object>> saveLlmConfig(HttpServletRequest request,
                                                     @RequestBody(required = false) Map<String, Object> body) {
        long userId = AuthInterceptor.currentUserId(request);
        userLlmConfigService.save(userId,
                text(body, "baseUrl"),
                text(body, "apiKey"),
                text(body, "model"),
                Boolean.TRUE.equals(body == null ? null : body.get("reset")));
        return Result.success(userLlmConfigService.view(userId));
    }

    @PostMapping("/llm/test")
    public Result<Map<String, Object>> testLlmConfig(HttpServletRequest request,
                                                     @RequestBody(required = false) Map<String, Object> body) {
        long userId = AuthInterceptor.currentUserId(request);
        String baseUrl = text(body, "baseUrl");
        String apiKey = text(body, "apiKey");
        String model = text(body, "model");
        boolean inputUrlAndKeyBlank = baseUrl.isBlank() && apiKey.isBlank();
        if (baseUrl.isBlank() || apiKey.isBlank()) {
            UserLlmConfigService.LlmConfig saved = userLlmConfigService.raw(userId);
            if (saved != null && (hasText(saved.baseUrl()) || hasText(saved.apiKey()))) {
                if (baseUrl.isBlank()) baseUrl = saved.baseUrl() == null ? "" : saved.baseUrl();
                if (apiKey.isBlank()) apiKey = saved.apiKey() == null ? "" : saved.apiKey();
                if (model.isBlank()) model = saved.model() == null ? "" : saved.model();
            } else if (inputUrlAndKeyBlank && userLlmConfigService.systemDefault().complete()) {
                UserLlmConfigService.LlmConfig defaults = userLlmConfigService.systemDefault();
                baseUrl = defaults.baseUrl();
                apiKey = defaults.apiKey();
                if (model.isBlank()) model = defaults.model();
            } else if (inputUrlAndKeyBlank) {
                return Result.fail(400, "尚未配置模型服务");
            }
        }
        String missing = missingChatConfig(baseUrl, apiKey, model);
        if (missing != null) {
            return Result.fail(400, missing);
        }
        LlmProbeClient.ProbeResult probe = llmProbeClient.probe(baseUrl, apiKey, model);
        return Result.success(Map.of("ok", probe.ok(), "message", probe.message()));
    }

    @PostMapping("/llm/models")
    public Result<Map<String, Object>> llmModels(HttpServletRequest request,
                                                 @RequestBody(required = false) Map<String, Object> body) {
        long userId = AuthInterceptor.currentUserId(request);
        String baseUrl = text(body, "baseUrl");
        String apiKey = text(body, "apiKey");
        boolean inputUrlAndKeyBlank = baseUrl.isBlank() && apiKey.isBlank();
        if (baseUrl.isBlank() || apiKey.isBlank()) {
            UserLlmConfigService.LlmConfig saved = userLlmConfigService.raw(userId);
            if (saved != null && (hasText(saved.baseUrl()) || hasText(saved.apiKey()))) {
                if (baseUrl.isBlank()) baseUrl = saved.baseUrl() == null ? "" : saved.baseUrl();
                if (apiKey.isBlank()) apiKey = saved.apiKey() == null ? "" : saved.apiKey();
            } else if (inputUrlAndKeyBlank && userLlmConfigService.systemDefault().complete()) {
                UserLlmConfigService.LlmConfig defaults = userLlmConfigService.systemDefault();
                baseUrl = defaults.baseUrl();
                apiKey = defaults.apiKey();
            } else if (inputUrlAndKeyBlank) {
                return Result.fail(400, "尚未配置模型服务");
            }
        }
        if (baseUrl.isBlank()) {
            return Result.fail(400, "请填写 API URL");
        }
        if (apiKey.isBlank()) {
            return Result.fail(400, "请填写 API Key");
        }
        LlmProbeClient.ModelsResult result = llmProbeClient.models(baseUrl, apiKey);
        if (!result.ok()) {
            return Result.fail(400, result.message());
        }
        return Result.success(Map.of("models", result.models()));
    }

    private static String text(Map<String, Object> body, String key) {
        if (body == null) {
            return "";
        }
        Object value = body.get(key);
        return value == null ? "" : String.valueOf(value).trim();
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    private static String missingChatConfig(String baseUrl, String apiKey, String model) {
        if (baseUrl.isBlank()) return "请填写 API URL";
        if (apiKey.isBlank()) return "请填写 API Key";
        if (model.isBlank()) return "请填写模型名";
        return null;
    }
}
