package cn.ray.runtime.trigger.http.identity;

import cn.ray.application.identity.service.AuthService;
import cn.ray.domain.identity.model.SysUser;
import cn.ray.runtime.trigger.http.common.auth.AuthAttributes;
import cn.ray.runtime.trigger.http.identity.dto.EmailChangeRequest;
import cn.ray.runtime.trigger.http.identity.dto.ProfileRequest;
import cn.ray.domain.types.result.Result;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.*;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 账号资料控制器（设置页）
 *
 * <p>路径在 {@code /api/account/**}，不在 {@code /api/auth/**} 白名单内，
 * 由 AuthTokenInterceptor 统一强制登录；用户身份一律取令牌写入的
 * {@link AuthAttributes#AUTH_USER_ID}，不接受请求参数指定——避免越权改他人资料。
 *
 * <p>能力：查资料 / 改昵称头像 / 给新邮箱发换绑码 / 换绑邮箱。
 */
@RestController
@RequestMapping("/api/account")
@RequiredArgsConstructor
public class AccountController {

    private final AuthService authService;
    private final cn.ray.application.identity.port.LlmProbePort llmProbePort;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private cn.ray.application.admin.service.SystemConfigService systemConfigService;

    /**
     * 模型白名单（逗号分隔的完整模型名，如 {@code deepseek-ai/DeepSeek-V4.1-Flash,zai-org/GLM-5.3-Flash}）。
     *
     * <p>空 = 不过滤，原样返回服务商的全部模型。设置白名单后，设置页与输入框的模型下拉只显示这些，
     * 避免在一百多个模型里挑花眼；白名单按完整 ID 精确匹配（大小写不敏感），
     * 这样同一服务商下不同系列的模型不会被前缀误伤。
     */
    @Value("${llm.allowed-models:}")
    private String allowedModels; 

    /** 当前用户资料 */
    @GetMapping("/profile")
    public Result<Map<String, Object>> profile(HttpServletRequest request) {
        Long uid = AuthAttributes.currentUserId(request, null);
        return Result.success(toDto(authService.getCurrentUser(uid)));
    }

    /** 更新昵称 / 头像（null 字段不改动） */
    @PostMapping("/profile")
    public Result<Map<String, Object>> updateProfile(HttpServletRequest request,
                                                     @RequestBody ProfileRequest req) {
        Long uid = AuthAttributes.currentUserId(request, null);
        try {
            SysUser user = authService.updateProfile(uid, req.nickname(), req.avatar());
            return Result.success(toDto(user));
        } catch (IllegalArgumentException e) {
            return Result.fail(400, e.getMessage());
        }
    }

    /** 给新邮箱发送换绑验证码 */
    @PostMapping("/email/code")
    public Result<Void> sendEmailChangeCode(HttpServletRequest request,
                                            @RequestBody EmailChangeRequest req) {
        AuthAttributes.currentUserId(request, null);
        try {
            authService.sendEmailChangeCode(req.email());
            return Result.success();
        } catch (IllegalStateException e) {
            return Result.fail(503, e.getMessage());
        } catch (IllegalArgumentException e) {
            return Result.fail(400, e.getMessage());
        }
    }

    /** 校验验证码并完成换绑 */
    @PostMapping("/email/change")
    public Result<Map<String, Object>> changeEmail(HttpServletRequest request,
                                                   @RequestBody EmailChangeRequest req) {
        Long uid = AuthAttributes.currentUserId(request, null);
        try {
            SysUser user = authService.changeEmail(uid, req.email(), req.code());
            return Result.success(toDto(user));
        } catch (IllegalArgumentException e) {
            return Result.fail(400, e.getMessage());
        }
    }

    /** 已登录用户修改自身密码（校验当前密码 + 新密码策略） */
    @PostMapping("/password")
    public Result<Boolean> changePassword(HttpServletRequest request,
                                          @RequestBody Map<String, String> body) {
        Long uid = AuthAttributes.currentUserId(request, null);
        String currentPassword = body == null ? null : body.get("currentPassword");
        String newPassword = body == null ? null : body.get("newPassword");
        try {
            authService.changePassword(uid, currentPassword, newPassword);
            return Result.success(true);
        } catch (IllegalArgumentException e) {
            return Result.fail(400, e.getMessage());
        }
    }

    // ─────────────────────── BYOK 模型服务（用户自带对话模型 url/key/模型名） ───────────────────────

    /** 当前模型配置（key 只回脱敏值；未配个人 BYOK 但存在平台默认模型时返回 usingSystemDefault=true） */
    @GetMapping("/llm")
    public Result<Map<String, Object>> llmConfig(HttpServletRequest request) {
        Long uid = AuthAttributes.currentUserId(request, null);
        return Result.success(resolveLlmView(uid));
    }

    /**
     * 保存模型配置。body: { baseUrl, apiKey, model, reset? }
     * apiKey 留空 = 沿用已存 key；reset=true 清空三项。
     */
    @PostMapping("/llm")
    public Result<Map<String, Object>> saveLlmConfig(HttpServletRequest request,
                                                     @RequestBody Map<String, Object> body) {
        Long uid = AuthAttributes.currentUserId(request, null);
        try {
            authService.saveLlmConfig(uid,
                    text(body.get("baseUrl")), text(body.get("apiKey")),
                    text(body.get("model")), Boolean.TRUE.equals(body.get("reset")));
            return Result.success(resolveLlmView(uid));
        } catch (IllegalArgumentException e) {
            return Result.fail(400, e.getMessage());
        }
    }

    /**
     * 测试连通性：优先用 body 里刚填的值；apiKey 留空时用已存个人 key；
     * 若未填写个人 URL/Key 且存在平台默认对话模型，则探测平台默认模型。
     */
    @PostMapping("/llm/test")
    public Result<Map<String, Object>> testLlmConfig(HttpServletRequest request,
                                                     @RequestBody Map<String, Object> body) {
        Long uid = AuthAttributes.currentUserId(request, null);
        String baseUrl = text(body.get("baseUrl"));
        String apiKey = text(body.get("apiKey"));
        String model = text(body.get("model"));
        boolean inputUrlAndKeyBlank = baseUrl.isBlank() && apiKey.isBlank();
        if (baseUrl.isBlank() || apiKey.isBlank()) {
            AuthService.LlmConfig saved = authService.getLlmConfigRaw(uid);
            if (saved != null) {
                if (baseUrl.isBlank()) baseUrl = saved.baseUrl() == null ? "" : saved.baseUrl();
                if (apiKey.isBlank()) apiKey = saved.apiKey() == null ? "" : saved.apiKey();
                if (model.isBlank()) model = saved.model() == null ? "" : saved.model();
            } else if (inputUrlAndKeyBlank && systemConfigService != null && systemConfigService.hasConfiguredDefaultLlm()) {
                baseUrl = systemConfigService.getDefaultLlmBaseUrl();
                apiKey = systemConfigService.getDefaultLlmApiKey();
                if (model.isBlank()) model = systemConfigService.getDefaultLlmModel();
            } else if (inputUrlAndKeyBlank) {
                return Result.fail(400, "尚未配置模型服务");
            }
        }
        String missing = missingChatConfig(baseUrl, apiKey, model);
        if (missing != null) return Result.fail(400, missing);
        var probe = llmProbePort.probe(baseUrl, apiKey, model);
        return Result.success(Map.of("ok", probe.ok(), "message", probe.message()));
    }

    /** 拉取该服务可用的模型列表（供设置页点选模型名）；key 留空时用已存 key */
    @PostMapping("/llm/models")
    public Result<Map<String, Object>> llmModels(HttpServletRequest request,
                                                 @RequestBody Map<String, Object> body) {
        Long uid = AuthAttributes.currentUserId(request, null);
        String baseUrl = text(body.get("baseUrl"));
        String apiKey = text(body.get("apiKey"));
        boolean inputUrlAndKeyBlank = baseUrl.isBlank() && apiKey.isBlank();
        if (baseUrl.isBlank() || apiKey.isBlank()) {
            AuthService.LlmConfig saved = authService.getLlmConfigRaw(uid);
            if (saved != null) {
                if (baseUrl.isBlank()) baseUrl = saved.baseUrl() == null ? "" : saved.baseUrl();
                if (apiKey.isBlank()) apiKey = saved.apiKey() == null ? "" : saved.apiKey();
            } else if (inputUrlAndKeyBlank && systemConfigService != null && systemConfigService.hasConfiguredDefaultLlm()) {
                baseUrl = systemConfigService.getDefaultLlmBaseUrl();
                apiKey = systemConfigService.getDefaultLlmApiKey();
            } else if (inputUrlAndKeyBlank) {
                return Result.fail(400, "尚未配置模型服务");
            }
        }
        if (baseUrl.isBlank()) return Result.fail(400, "请填写 API URL");
        if (apiKey.isBlank()) return Result.fail(400, "请填写 API Key");
        var result = llmProbePort.models(baseUrl, apiKey);
        if (!result.ok()) {
            return Result.fail(400, result.message());
        }
        return Result.success(Map.of("models", applyModelWhitelist(result.models())));
    }

    private Map<String, Object> resolveLlmView(Long uid) {
        Map<String, Object> view = new LinkedHashMap<>(authService.getLlmConfigView(uid));
        boolean personalConfigured = Boolean.TRUE.equals(view.get("configured"));
        boolean systemDefaultAvailable = systemConfigService != null && systemConfigService.hasConfiguredDefaultLlm();
        view.put("personalConfigured", personalConfigured);
        view.put("systemDefaultAvailable", systemDefaultAvailable);
        view.put("usingSystemDefault", !personalConfigured && systemDefaultAvailable);
        if (!personalConfigured && systemDefaultAvailable) {
            view.put("configured", true);
            view.put("systemDefaultModel", systemConfigService.getDefaultLlmModel());
        }
        return view;
    }

    /** 白名单非空时只保留名单内的模型；空名单原样返回（对其它服务商保持旧行为） */
    private List<String> applyModelWhitelist(List<String> models) {
        Set<String> allowed = Arrays.stream(allowedModels == null ? new String[0] : allowedModels.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .map(s -> s.toLowerCase(java.util.Locale.ROOT))
                .collect(Collectors.toSet());
        if (allowed.isEmpty() || models == null) {
            return models;
        }
        List<String> filtered = models.stream()
                .filter(m -> m != null && allowed.contains(m.toLowerCase(java.util.Locale.ROOT)))
                .toList();
        // 白名单是给特定服务商配的：换成别家（如 DeepSeek 官方）时一个都对不上，
        // 此时退回完整列表，避免用户看到"拉取成功但一个模型都没有"的假故障
        return filtered.isEmpty() ? models : filtered;
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private static String missingChatConfig(String baseUrl, String apiKey, String model) {
        if (baseUrl.isBlank()) return "请填写 API URL";
        if (apiKey.isBlank()) return "请填写 API Key";
        if (model.isBlank()) return "请填写模型名";
        return null;
    }

    private Map<String, Object> toDto(SysUser user) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("userId", user.getId());
        data.put("username", user.getUsername());
        data.put("email", user.getEmail());
        data.put("nickname", user.getNickname());
        data.put("avatar", user.getAvatar());
        data.put("role", user.getRole());
        return data;
    }
}
