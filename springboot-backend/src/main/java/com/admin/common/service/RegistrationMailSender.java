package com.admin.common.service;

import java.nio.charset.StandardCharsets;
import java.util.Properties;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.stereotype.Component;

@Component
class RegistrationMailSender {
    private final RegistrationSettings settings;
    private final JavaMailSenderImpl sender;

    RegistrationMailSender(RegistrationSettings settings) {
        this.settings = settings;
        sender = new JavaMailSenderImpl();
        sender.setHost(settings.host);
        sender.setPort(settings.port);
        sender.setUsername(settings.username);
        sender.setPassword(settings.password);
        sender.setDefaultEncoding(StandardCharsets.UTF_8.name());
        Properties properties = sender.getJavaMailProperties();
        properties.setProperty("mail.smtp.auth", "true");
        properties.setProperty("mail.smtp.connectiontimeout", "5000");
        properties.setProperty("mail.smtp.timeout", "5000");
        properties.setProperty("mail.smtp.writetimeout", "5000");
        properties.setProperty("mail.smtp.ssl.checkserveridentity", "true");
        properties.setProperty("mail.smtp.ssl.protocols", "TLSv1.2 TLSv1.3");
        if ("tls".equals(settings.security)) {
            properties.setProperty("mail.smtp.ssl.enable", "true");
        } else {
            properties.setProperty("mail.smtp.starttls.enable", "true");
            properties.setProperty("mail.smtp.starttls.required", "true");
        }
    }

    void sendCode(String email, String code) {
        SimpleMailMessage message = new SimpleMailMessage();
        message.setFrom(settings.from);
        message.setTo(email);
        message.setSubject("Lunaris 注册验证码");
        message.setText("你的 Lunaris 注册验证码是 " + code
                + "，10 分钟内有效。请勿向他人提供验证码。如果你没有申请注册，可以忽略此邮件。");
        sender.send(message);
    }
}
