package cn.ray.agent.service.chat.tool;

import org.springframework.stereotype.Component;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.Locale;
import java.util.Set;

/**
 * SSRF（服务端请求伪造）纵深防护组件。
 *
 * 防护边界（涵盖协议、域名、全部 DNS 解析 IP 与特殊内网段）：
 * 1. 仅放行 http / https 协议，拦截 file://、gopher://、内嵌认证信息（user@host）；
 * 2. 解析域名返回的所有 IPv4/IPv6 地址，逐个拦截回环（127.0.0.0/8, ::1）、私网（10/8, 172.16/12, 192.168/16）、
 *    云元数据链路本地网段（169.254.0.0/16, fe80::/10）、CGNAT（100.64.0.0/10）、0.0.0.0/8、多播及 IPv6 ULA（fc00::/7）；
 * 3. 与 WebFetchTool 的 Redirect.NEVER + 手工逐跳验证配合，彻底封堵 302 跳转内网攻击。
 */
@Component
public class SsrfGuard {

    @FunctionalInterface
    public interface HostResolver {
        InetAddress[] resolve(String host) throws UnknownHostException;
    }

    private static final Set<String> BLOCKED_EXACT_HOSTS = Set.of(
            "localhost",
            "localhost.localdomain",
            "ip6-localhost",
            "ip6-loopback",
            "metadata.google.internal",
            "metadata"
    );

    private final HostResolver hostResolver;

    public SsrfGuard() {
        this(InetAddress::getAllByName);
    }

    public SsrfGuard(HostResolver hostResolver) {
        this.hostResolver = hostResolver == null ? InetAddress::getAllByName : hostResolver;
    }

    public URI validateUrl(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            throw new IllegalArgumentException("抓取 URL 不能为空");
        }
        URI uri;
        try {
            uri = URI.create(rawUrl.trim());
        } catch (Exception e) {
            throw new IllegalArgumentException("URL 格式非法: " + e.getMessage());
        }
        return validateUri(uri);
    }

    public URI validateUri(URI uri) {
        if (uri == null) {
            throw new IllegalArgumentException("URI 不能为空");
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            throw new IllegalArgumentException("SSRF 防护拦截：仅允许 http/https 协议，当前=" + scheme);
        }
        if (uri.getRawUserInfo() != null && !uri.getRawUserInfo().isEmpty()) {
            throw new IllegalArgumentException("SSRF 防护拦截：禁止 URL 携带认证凭据");
        }
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new IllegalArgumentException("SSRF 防护拦截：缺少合法目标主机名");
        }
        String normalizedHost = unwrapIpv6Host(host).toLowerCase(Locale.ROOT);
        if (BLOCKED_EXACT_HOSTS.contains(normalizedHost)
                || normalizedHost.endsWith(".local")
                || normalizedHost.endsWith(".internal")
                || normalizedHost.endsWith(".localhost")) {
            throw new IllegalArgumentException("SSRF 防护拦截：禁止访问本地或内网保留域名 " + normalizedHost);
        }

        int port = uri.getPort();
        if (port != -1 && (port < 1 || port > 65535)) {
            throw new IllegalArgumentException("SSRF 防护拦截：端口非法 " + port);
        }

        InetAddress[] resolved;
        try {
            resolved = hostResolver.resolve(normalizedHost);
        } catch (UnknownHostException e) {
            throw new IllegalArgumentException("目标主机 DNS 解析失败: " + normalizedHost);
        }
        if (resolved == null || resolved.length == 0) {
            throw new IllegalArgumentException("目标主机无可用解析地址: " + normalizedHost);
        }
        for (InetAddress addr : resolved) {
            if (isUnsafeAddress(addr)) {
                throw new IllegalArgumentException("SSRF 防护拦截：禁止访问内网、回环或保留地址 (" + addr.getHostAddress() + ")");
            }
        }
        return uri;
    }

    public static boolean isUnsafeAddress(InetAddress addr) {
        if (addr == null
                || addr.isAnyLocalAddress()
                || addr.isLoopbackAddress()
                || addr.isLinkLocalAddress()
                || addr.isSiteLocalAddress()
                || addr.isMulticastAddress()) {
            return true;
        }
        byte[] bytes = addr.getAddress();
        if (addr instanceof Inet4Address || bytes.length == 4) {
            return isUnsafeIpv4Bytes(bytes);
        }
        if (bytes.length == 16) {
            // IPv4-mapped IPv6 (::ffff:a.b.c.d)
            if (isIpv4MappedIpv6(bytes)) {
                byte[] v4 = new byte[]{bytes[12], bytes[13], bytes[14], bytes[15]};
                return isUnsafeIpv4Bytes(v4);
            }
            // IPv6 Unique Local Addresses fc00::/7
            int first = bytes[0] & 0xFF;
            if ((first & 0xFE) == 0xFC) {
                return true;
            }
            // fe80::/10 link-local double check
            int second = bytes[1] & 0xFF;
            if (first == 0xFE && (second & 0xC0) == 0x80) {
                return true;
            }
        }
        return false;
    }

    private static boolean isUnsafeIpv4Bytes(byte[] bytes) {
        int b0 = bytes[0] & 0xFF;
        int b1 = bytes[1] & 0xFF;
        // 0.0.0.0/8 ("this host")
        if (b0 == 0) {
            return true;
        }
        // 127.0.0.0/8 loopback
        if (b0 == 127) {
            return true;
        }
        // 10.0.0.0/8 private
        if (b0 == 10) {
            return true;
        }
        // 172.16.0.0/12 private
        if (b0 == 172 && b1 >= 16 && b1 <= 31) {
            return true;
        }
        // 192.168.0.0/16 private
        if (b0 == 192 && b1 == 168) {
            return true;
        }
        // 169.254.0.0/16 link-local / cloud metadata
        if (b0 == 169 && b1 == 254) {
            return true;
        }
        // 100.64.0.0/10 Carrier-Grade NAT (RFC 6598)
        if (b0 == 100 && (b1 & 0xC0) == 64) {
            return true;
        }
        // 198.18.0.0/15 benchmark private
        if (b0 == 198 && (b1 == 18 || b1 == 19)) {
            return true;
        }
        return false;
    }

    private static boolean isIpv4MappedIpv6(byte[] b) {
        for (int i = 0; i < 10; i++) {
            if (b[i] != 0) {
                return false;
            }
        }
        return (b[10] & 0xFF) == 0xFF && (b[11] & 0xFF) == 0xFF;
    }

    private static String unwrapIpv6Host(String host) {
        if (host.startsWith("[") && host.endsWith("]") && host.length() > 2) {
            return host.substring(1, host.length() - 1);
        }
        return host;
    }
}
