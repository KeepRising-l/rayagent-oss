package cn.ray.application.identity.service;

import jakarta.mail.Authenticator;
import jakarta.mail.Message;
import jakarta.mail.MessagingException;
import jakarta.mail.PasswordAuthentication;
import jakarta.mail.Session;
import jakarta.mail.Transport;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.Properties;

/**
 * SMTP 发信（QQ 邮箱）
 *
 * <p>配置 application.yml → mail.*，或环境变量 MAIL_USERNAME / MAIL_PASSWORD。
 */
@Service
public class MailService {

    @Value("${mail.host:smtp.qq.com}")
    private String host;

    @Value("${mail.port:587}")
    private String port;

    @Value("${mail.username:}")
    private String username;

    @Value("${mail.password:}")
    private String password;

    /**
     * SMTP 是否已配置（账号与授权码齐备）。
     * 验证码降级打印用它区分两种情况：未配置时控制台输出是唯一投递通道（打印全码）；
     * 已配置但发送失败时只打印打码（验证码不应进日志）。
     */
    public boolean isConfigured() {
        String user = firstNonBlank(System.getenv("MAIL_USERNAME"), username);
        String pass = firstNonBlank(System.getenv("MAIL_PASSWORD"), password);
        return user != null && !user.isBlank() && pass != null && !pass.isBlank();
    }

    public void sendText(String to, String subject, String text) {
        String user = firstNonBlank(System.getenv("MAIL_USERNAME"), username);
        String pass = firstNonBlank(System.getenv("MAIL_PASSWORD"), password);
        if (user == null || user.isBlank() || pass == null || pass.isBlank()) {
            throw new IllegalStateException("mail.username/mail.password 未配置");
        }

        Properties props = new Properties();
        props.put("mail.smtp.auth", "true");
        props.put("mail.smtp.starttls.enable", "true");
        props.put("mail.smtp.host", host);
        props.put("mail.smtp.port", port);

        final String u = user;
        final String p = pass;
        Session session = Session.getInstance(props, new Authenticator() {
            @Override
            protected PasswordAuthentication getPasswordAuthentication() {
                return new PasswordAuthentication(u, p);
            }
        });

        try {
            Message msg = new MimeMessage(session);
            msg.setFrom(new InternetAddress(u));
            msg.setRecipients(Message.RecipientType.TO, InternetAddress.parse(to));
            msg.setSubject(subject);
            msg.setText(text);
            Transport.send(msg);
        } catch (MessagingException e) {
            throw new IllegalStateException("发信失败: " + e.getMessage(), e);
        }
    }

    private static String firstNonBlank(String a, String b) {
        if (a != null && !a.isBlank()) {
            return a;
        }
        return b;
    }
}
