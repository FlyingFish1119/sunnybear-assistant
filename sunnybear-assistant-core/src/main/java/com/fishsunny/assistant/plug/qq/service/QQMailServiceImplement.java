package com.fishsunny.assistant.plug.qq.service;

/*
 * @Usage QQ 邮箱（SMTP）发送服务实现 —— 走 465 SSL + SMTP 授权码，无需登录 QQ 客户端
 *
 * @Project sunnybear-assistant
 * @Author FlyingFish-SunnyBear
 * @Date 2026/12/13
 */

import com.fishsunny.assistant.plug.qq.config.QQBotOption;
import com.fishsunny.assistant.plug.qq.config.QQMailOption;
import jakarta.mail.internet.MimeMessage;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.mail.javamail.MimeMessageHelper;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Properties;

@Slf4j
@Service
@RequiredArgsConstructor
public class QQMailServiceImplement implements QQMailService {

    private static final String QQ_MAIL_SUFFIX = "@qq.com";
    private static final int SMTP_TIMEOUT_MS = 15000;

    private final QQMailOption qqMailOption;
    private final QQBotOption qqBotOption;

    @Override
    public void sendEmail(String toEmail, String subject, String content, boolean html) {
        if (!StringUtils.hasText(qqMailOption.getAuthCode())) {
            throw new IllegalStateException(
                    "未配置 QQ 邮箱 SMTP 授权码（请配置 plug.qq.mail.auth-code 或环境变量 QQ_MAIL_AUTH_CODE）");
        }

        String fromEmail = resolveFromAddress();
        JavaMailSenderImpl mailSender = buildMailSender(fromEmail, qqMailOption.getAuthCode().strip());

        try {
            MimeMessage mimeMessage = mailSender.createMimeMessage();
            MimeMessageHelper helper = new MimeMessageHelper(mimeMessage, false, StandardCharsets.UTF_8.name());
            if (StringUtils.hasText(qqMailOption.getSenderName())) {
                helper.setFrom(fromEmail, qqMailOption.getSenderName().strip());
            } else {
                helper.setFrom(fromEmail);
            }
            helper.setTo(toEmail);
            helper.setSubject(subject);
            helper.setText(content, html);

            mailSender.send(mimeMessage);
            log.info("QQ 邮箱通知发送成功: from={} -> to={}, subject={}", fromEmail, toEmail, subject);
        } catch (Exception e) {
            log.error("QQ 邮箱通知发送失败: to={}, subject={}, error={}", toEmail, subject, e.getMessage(), e);
            throw new RuntimeException(e.getMessage(), e);
        }
    }

    @Override
    public List<String> resolveWhitelist() {
        List<String> result = new ArrayList<>();
        List<String> configured = qqMailOption.getWhitelist();
        if (configured != null && !configured.isEmpty()) {
            for (String item : configured) {
                String normalized = normalizeAddress(item);
                if (StringUtils.hasText(normalized) && !result.contains(normalized)) {
                    result.add(normalized);
                }
            }
        }
        // 未单独配置邮箱白名单时，自动回退复用 plug.qq.bot.replay-ids 中的 QQ 号
        if (result.isEmpty() && qqBotOption.getReplayIds() != null) {
            for (Long qqId : qqBotOption.getReplayIds()) {
                if (qqId != null) {
                    String addr = qqId + QQ_MAIL_SUFFIX;
                    if (!result.contains(addr)) {
                        result.add(addr);
                    }
                }
            }
        }
        return result;
    }

    @Override
    public String normalizeAddress(String raw) {
        if (!StringUtils.hasText(raw)) {
            return "";
        }
        String trimmed = raw.strip().toLowerCase(Locale.ROOT);
        if (trimmed.contains("@")) {
            return trimmed;
        }
        // 纯数字视作 QQ 号，自动补齐 @qq.com
        if (trimmed.matches("\\d+")) {
            return trimmed + QQ_MAIL_SUFFIX;
        }
        return trimmed;
    }

    private String resolveFromAddress() {
        String configuredFrom = normalizeAddress(qqMailOption.getFrom());
        if (StringUtils.hasText(configuredFrom)) {
            return configuredFrom;
        }
        List<String> whitelist = resolveWhitelist();
        if (!whitelist.isEmpty()) {
            return whitelist.getFirst();
        }
        throw new IllegalStateException("未配置发件人 QQ 邮箱（plug.qq.mail.from）");
    }

    private JavaMailSenderImpl buildMailSender(String fromEmail, String authCode) {
        JavaMailSenderImpl sender = new JavaMailSenderImpl();
        sender.setHost(StringUtils.hasText(qqMailOption.getHost()) ? qqMailOption.getHost().strip() : "smtp.qq.com");
        sender.setPort(qqMailOption.getPort() > 0 ? qqMailOption.getPort() : 465);
        sender.setUsername(fromEmail);
        sender.setPassword(authCode);
        sender.setDefaultEncoding(StandardCharsets.UTF_8.name());

        Properties props = sender.getJavaMailProperties();
        props.put("mail.transport.protocol", "smtp");
        props.put("mail.smtp.auth", "true");
        props.put("mail.smtp.ssl.enable", String.valueOf(qqMailOption.isSsl()));
        props.put("mail.smtp.connectiontimeout", String.valueOf(SMTP_TIMEOUT_MS));
        props.put("mail.smtp.timeout", String.valueOf(SMTP_TIMEOUT_MS));
        props.put("mail.smtp.writetimeout", String.valueOf(SMTP_TIMEOUT_MS));
        return sender;
    }
}
