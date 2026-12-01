package cn.ray.agent.controller;

import cn.ray.agent.common.AuthInterceptor;
import cn.ray.agent.common.Result;
import cn.ray.agent.entity.SysUser;
import cn.ray.agent.service.auth.AuthService;
import jakarta.servlet.http.HttpServletRequest;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.Map;

@RestController
@RequestMapping("/api/auth")
@RequiredArgsConstructor
public class AuthController {

    private final AuthService authService;

    @PostMapping("/login")
    public Result<Map<String, Object>> login(@RequestBody LoginRequest req) {
        String account = (req.getAccount() != null && !req.getAccount().isBlank())
                ? req.getAccount() : req.getEmail();
        AuthService.LoginResult res = authService.login(account, req.getPassword());
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("userId", res.user().getId());
        data.put("username", res.user().getUsername());
        data.put("email", res.user().getEmail());
        data.put("token", res.token());
        data.put("expiresIn", res.expiresInSeconds());
        return Result.success(data);
    }

    @PostMapping("/logout")
    public Result<Void> logout(HttpServletRequest request) {
        authService.logout(AuthInterceptor.resolveRawToken(request));
        return Result.success();
    }

    @GetMapping("/me")
    public Result<Map<String, Object>> me(HttpServletRequest request) {
        SysUser user = authService.getById(AuthInterceptor.currentUserId(request));
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("userId", user.getId());
        data.put("username", user.getUsername());
        data.put("email", user.getEmail());
        return Result.success(data);
    }

    @Data
    public static class LoginRequest {
        private String account;
        private String email;
        private String password;
    }
}
