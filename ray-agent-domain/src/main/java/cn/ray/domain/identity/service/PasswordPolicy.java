package cn.ray.domain.identity.service;

import java.util.Set;

/**
 * 密码强度策略（注册 / 重置密码共用）
 *
 * <p>规则：8~32 位，不允许空白字符，至少同时包含字母与数字，且不在常见弱口令表内。
 * 规则集中在这里，前端 {@code ray-agent-fronted} 的强度提示与之保持一致。
 */
public final class PasswordPolicy {

    public static final int MIN_LENGTH = 8;
    public static final int MAX_LENGTH = 32;

    /** 常见弱口令（小写比较），命中即拒绝 */
    private static final Set<String> WEAK_PASSWORDS = Set.of(
            "12345678", "123456789", "1234567890", "password", "password1", "password123",
            "qwerty123", "abc12345", "admin123", "iloveyou", "11111111", "88888888",
            "a1234567", "test1234", "rayagent");

    private PasswordPolicy() {
    }

    /**
     * 校验密码强度，不合规直接抛出可展示给用户的中文原因
     *
     * @throws IllegalArgumentException 不合规原因
     */
    public static void validate(String password) {
        if (password == null || password.isBlank()) {
            throw new IllegalArgumentException("请输入密码");
        }
        String pwd = password.trim();
        if (pwd.length() < MIN_LENGTH) {
            throw new IllegalArgumentException("密码至少 " + MIN_LENGTH + " 位");
        }
        if (pwd.length() > MAX_LENGTH) {
            throw new IllegalArgumentException("密码最多 " + MAX_LENGTH + " 位");
        }
        if (!pwd.equals(password)) {
            throw new IllegalArgumentException("密码首尾不能包含空格");
        }
        boolean hasLetter = pwd.chars().anyMatch(Character::isLetter);
        boolean hasDigit = pwd.chars().anyMatch(Character::isDigit);
        if (!hasLetter || !hasDigit) {
            throw new IllegalArgumentException("密码需同时包含字母和数字");
        }
        if (WEAK_PASSWORDS.contains(pwd.toLowerCase())) {
            throw new IllegalArgumentException("密码过于常见，请更换更复杂的密码");
        }
    }

    /**
     * 返回 0~4 的强度分（供前端强度条使用，同一套规则）
     */
    public static int strength(String password) {
        if (password == null || password.length() < MIN_LENGTH) {
            return 0;
        }
        int score = 1;
        boolean hasLetter = password.chars().anyMatch(Character::isLetter);
        boolean hasDigit = password.chars().anyMatch(Character::isDigit);
        boolean hasSymbol = password.chars().anyMatch(c -> !Character.isLetterOrDigit(c));
        boolean hasUpper = password.chars().anyMatch(Character::isUpperCase);
        if (hasLetter && hasDigit) {
            score++;
        }
        if (hasSymbol) {
            score++;
        }
        if (hasUpper && password.length() >= 12) {
            score++;
        }
        if (WEAK_PASSWORDS.contains(password.toLowerCase())) {
            return 1;
        }
        return Math.min(score, 4);
    }
}
