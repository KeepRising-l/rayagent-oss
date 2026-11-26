package cn.ray.application.security;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.Arrays;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 用户提供的出站 HTTP 地址安全策略，防止 BYOK 被用于探测本机或内网服务。
 */
public final class OutboundUrlPolicy {

    private OutboundUrlPolicy() {
    }

    /** 兼容旧签名：不允许额外端口 */
    public static String requireAllowed(String value, boolean allowPrivateEndpoints,
                                        String allowedHosts) {
        return requireAllowed(value, allowPrivateEndpoints, allowedHosts, "");
    }

    /**
     * @param allowedPorts 额外放行的端口，逗号分隔（如 {@code "3000,8080"}）；空 = 仅 80/443。
     *                     供部署者放行自建中转站等非常规端口，与域名白名单一样属于显式运维动作。
     */
    public static String requireAllowed(String value, boolean allowPrivateEndpoints,
                                        String allowedHosts, String allowedPorts) {
        URI uri;
        try {
            uri = URI.create(value == null ? "" : value.trim());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("API URL 格式不正确");
        }
        String scheme = uri.getScheme();
        if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) {
            throw new IllegalArgumentException("API URL 必须以 http:// 或 https:// 开头");
        }
        if (!allowPrivateEndpoints && !"https".equalsIgnoreCase(scheme)) {
            throw new IllegalArgumentException("公网模型服务必须使用 HTTPS，避免 API Key 明文传输");
        }
        if (uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null) {
            throw new IllegalArgumentException("API URL 不能包含账号信息、查询参数或片段");
        }
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new IllegalArgumentException("API URL 缺少有效主机名");
        }
        int port = uri.getPort();
        if (!allowPrivateEndpoints && port != -1 && port != 80 && port != 443
                && !parsePorts(allowedPorts).contains(port)) {
            throw new IllegalArgumentException("API URL 仅允许使用 80 或 443 端口");
        }
        if (!allowPrivateEndpoints) {
            requireAllowedHostname(host, allowedHosts);
            rejectPrivateHost(host);
        }
        return value.trim();
    }

    /**
     * 公开网页抓取（web_fetch）专用 SSRF 校验：允许 http/https 及常规查询参数，
     * 禁止账号信息、非 80/443 端口、本机回环/私网/链路本地 IP（如 169.254.169.254）。
     */
    public static String requireSafePublicWebUrl(String value, boolean allowPrivateEndpoints) {
        String trimmed = value == null ? "" : value.trim();
        if (trimmed.isEmpty() || trimmed.length() > 2048 || trimmed.matches("(?s).*[\\s\\p{Cntrl}].*")) {
            throw new IllegalArgumentException("网页 URL 格式不正确或包含非法字符");
        }
        URI uri;
        try {
            uri = URI.create(trimmed);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("网页 URL 格式不正确");
        }
        String scheme = uri.getScheme();
        if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) {
            throw new IllegalArgumentException("网页 URL 仅支持 http:// 或 https:// 协议");
        }
        if (uri.getRawUserInfo() != null) {
            throw new IllegalArgumentException("网页 URL 不能包含账号凭据");
        }
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new IllegalArgumentException("网页 URL 缺少有效主机名");
        }
        int port = uri.getPort();
        if (!allowPrivateEndpoints && port != -1 && port != 80 && port != 443) {
            throw new IllegalArgumentException("公开网页抓取仅允许使用 80 或 443 端口");
        }
        if (!allowPrivateEndpoints) {
            rejectPrivateHost(host);
        }
        return trimmed;
    }

    /** 解析逗号分隔的端口列表；非法项忽略 */
    private static Set<Integer> parsePorts(String allowedPorts) {
        return Arrays.stream((allowedPorts == null ? "" : allowedPorts).split(","))
                .map(String::trim)
                .filter(value -> value.matches("\\d{1,5}"))
                .map(Integer::valueOf)
                .filter(port -> port > 0 && port <= 65535)
                .collect(Collectors.toUnmodifiableSet());
    }

    private static void requireAllowedHostname(String host, String allowedHosts) {
        Set<String> allowed = Arrays.stream((allowedHosts == null ? "" : allowedHosts).split(","))
                .map(String::trim)
                .filter(value -> !value.isEmpty())
                .map(value -> value.toLowerCase(Locale.ROOT))
                .collect(Collectors.toUnmodifiableSet());
        // 未配置域名白名单且为公网 IP 字面量时仅做私网拦截；一旦配置了白名单，IP 字面量同样必须在允许列表中。
        if (allowed.isEmpty() && isIpLiteral(host)) return;
        if (!allowed.contains(host.toLowerCase(Locale.ROOT))) {
            throw new IllegalArgumentException("该模型服务域名不在允许列表中，请联系管理员配置");
        }
    }

    private static boolean isIpLiteral(String host) {
        if (host.indexOf(':') >= 0) return true;
        return host.matches("(?:\\d{1,3}\\.){3}\\d{1,3}");
    }

    private static void rejectPrivateHost(String host) {
        String normalized = host.toLowerCase(Locale.ROOT);
        if ("localhost".equals(normalized) || normalized.endsWith(".localhost")) {
            throw blocked();
        }
        try {
            for (InetAddress address : InetAddress.getAllByName(host)) {
                if (isPrivate(address)) {
                    throw blocked();
                }
            }
        } catch (UnknownHostException e) {
            throw new IllegalArgumentException("API URL 域名无法解析");
        }
    }

    private static boolean isPrivate(InetAddress address) {
        if (address.isAnyLocalAddress() || address.isLoopbackAddress()
                || address.isLinkLocalAddress() || address.isSiteLocalAddress()
                || address.isMulticastAddress()) {
            return true;
        }
        byte[] bytes = address.getAddress();
        if (bytes.length == 4) {
            int first = Byte.toUnsignedInt(bytes[0]);
            int second = Byte.toUnsignedInt(bytes[1]);
            return first == 0
                    || (first == 100 && second >= 64 && second <= 127)
                    || (first == 198 && (second == 18 || second == 19));
        }
        // IPv6 Unique Local Address: fc00::/7
        return bytes.length == 16 && (Byte.toUnsignedInt(bytes[0]) & 0xfe) == 0xfc;
    }

    private static IllegalArgumentException blocked() {
        return new IllegalArgumentException("API URL 不允许指向本机、私网或链路本地地址");
    }
}
