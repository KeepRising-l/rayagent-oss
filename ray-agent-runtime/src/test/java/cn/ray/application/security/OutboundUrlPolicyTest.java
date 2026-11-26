package cn.ray.application.security;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class OutboundUrlPolicyTest {

    @Test
    void rejectsLoopbackAndPrivateAddressesByDefault() {
        assertThrows(IllegalArgumentException.class,
                () -> OutboundUrlPolicy.requireAllowed("http://127.0.0.1:11434/v1", false, ""));
        assertThrows(IllegalArgumentException.class,
                () -> OutboundUrlPolicy.requireAllowed("http://192.168.1.10/v1", false, ""));
        assertThrows(IllegalArgumentException.class,
                () -> OutboundUrlPolicy.requireAllowed("http://169.254.169.254/latest", false, ""));
    }

    @Test
    void allowsPublicHttpsAddress() {
        assertEquals("https://1.1.1.1/v1",
                OutboundUrlPolicy.requireAllowed("https://1.1.1.1/v1", false, ""));

    }

    @Test
    void privateAddressRequiresExplicitLocalOverride() {
        assertEquals("http://127.0.0.1:11434/v1",
                OutboundUrlPolicy.requireAllowed("http://127.0.0.1:11434/v1", true, ""));
    }

    @Test
    void rejectsCredentialBearingOrUnsupportedUrl() {
        assertThrows(IllegalArgumentException.class,
                () -> OutboundUrlPolicy.requireAllowed("https://user:pass@1.1.1.1/v1", false, ""));
        assertThrows(IllegalArgumentException.class,
                () -> OutboundUrlPolicy.requireAllowed("file:///etc/passwd", false, ""));
        assertThrows(IllegalArgumentException.class,
                () -> OutboundUrlPolicy.requireAllowed("https://1.1.1.1:8443/v1", false, ""));
        assertThrows(IllegalArgumentException.class,
                () -> OutboundUrlPolicy.requireAllowed(
                        "https://untrusted.example/v1", false, "api.example.com"));
        assertThrows(IllegalArgumentException.class,
                () -> OutboundUrlPolicy.requireAllowed(
                        "https://1.1.1.1/v1", false, "api.example.com"));
        assertThrows(IllegalArgumentException.class,
                () -> OutboundUrlPolicy.requireAllowed("http://1.1.1.1/v1", false, ""));
    }

    /** 部署者显式放行端口后，自建中转站等非常规端口可用；未放行的端口仍然拒绝 */
    @Test
    void extraPortsRequireExplicitAllowlist() {
        // 用公网 IP 字面量（203.0.113.0/24 是保留测试段，非私网），绕开域名白名单与 DNS 依赖
        assertEquals("https://203.0.113.10:2026/v1",
                OutboundUrlPolicy.requireAllowed("https://203.0.113.10:2026/v1", false, "", "2026,3000"));
        assertThrows(IllegalArgumentException.class,
                () -> OutboundUrlPolicy.requireAllowed("https://203.0.113.10:8443/v1", false, "", "2026,3000"));
        // 非法端口配置被忽略，等价于未放行
        assertThrows(IllegalArgumentException.class,
                () -> OutboundUrlPolicy.requireAllowed("https://203.0.113.10:2026/v1", false, "", "abc,99999"));
    }
}
