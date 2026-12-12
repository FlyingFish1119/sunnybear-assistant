package com.fishsunny.assistant.plug.qq.tool;

/*
 * @Usage QQ 邮箱主动通知工具 —— 走 SMTP 465 SSL 发送邮件，无需登录 QQ 客户端，适合定时任务结果上报与稳定提醒
 *
 * @Project sunnybear-assistant
 * @Author FlyingFish-SunnyBear
 * @Date 2026/12/13
 */

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fishsunny.assistant.engine.tool.ToolExecutor;
import com.fishsunny.assistant.engine.tool.framework.ToolHandler;
import com.fishsunny.assistant.engine.tool.framework.ToolRegister;
import com.fishsunny.assistant.engine.tool.framework.annotation.ToolKitComponent;
import com.fishsunny.assistant.plug.qq.service.QQMailService;
import lombok.Data;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.context.annotation.Lazy;
import org.springframework.util.StringUtils;

import java.util.List;
import java.util.Map;

@ToolKitComponent(QQToolKit.class)
@ConditionalOnExpression("${plug.qq.tool.enable:true} && ${plug.qq.tool.send_email.enable:true}")
public class QQSendEmailTool implements ToolHandler {

    public static final String NAME = "qq_send_email";

    private final ToolRegister register;
    private final ObjectMapper objectMapper;
    private final QQMailService qqMailService;

    public QQSendEmailTool(ObjectMapper objectMapper, @Lazy QQMailService qqMailService) {
        this.objectMapper = objectMapper;
        this.qqMailService = qqMailService;

        this.register = new ToolRegister()
                .setName(NAME)
                .setDescription("""
                        主动通过 QQ 邮箱（SMTP）发送通知邮件，无需挂着 QQ 客户端，稳定可靠，适合定时任务汇报、长文报告与提醒通知。
                        不填 to 时默认发给白名单中的第一个邮箱（即用户自己的邮箱），且仅允许向白名单内的邮箱发送。
                        正文默认按纯文本发送；如需排版样式，可将 html 设为 true 并传入 HTML 正文。""")
                .setRequired(List.of("subject", "content"))
                .setParameters(List.of(
                        param("subject", "string", "邮件主题（标题），简明概括通知内容"),
                        param("content", "string", "邮件正文内容（纯文本，或当 html=true 时为 HTML 字符串）"),
                        param("to", "string", "收件人邮箱地址（或纯数字 QQ 号）；留空时默认发给白名单中的第一个邮箱"),
                        param("html", "boolean", "正文是否按 HTML 格式渲染，默认 false（纯文本）")
                ));
    }

    @Override
    public ToolExecutor.ToolExecuteResponse action(String argumentsJson, Map<String, Object> context)
            throws ToolExecutor.ToolExecuteException {
        Arguments arguments;
        try {
            arguments = objectMapper.readValue(argumentsJson, Arguments.class);
        } catch (Exception e) {
            throw new ToolExecutor.ToolExecuteException("参数解析错误: " + e.getMessage());
        }

        if (!StringUtils.hasText(arguments.getSubject())) {
            throw new ToolExecutor.ToolExecuteException("参数 subject（邮件主题）不能为空");
        }
        if (!StringUtils.hasText(arguments.getContent())) {
            throw new ToolExecutor.ToolExecuteException("参数 content（邮件正文）不能为空");
        }

        String toEmail = resolveRecipient(arguments.getTo());
        boolean isHtml = Boolean.TRUE.equals(arguments.getHtml());
        String subject = arguments.getSubject().strip();

        try {
            qqMailService.sendEmail(toEmail, subject, arguments.getContent(), isHtml);
            return new ToolExecutor.ToolExecuteResponse(NAME,
                    "已通过 QQ 邮箱发送通知至 " + toEmail + "，主题：「" + subject + "」");
        } catch (Exception e) {
            throw new ToolExecutor.ToolExecuteException("QQ 邮箱发送失败: " + e.getMessage());
        }
    }

    /** 解析并校验收件人是否在白名单内；未传时默认取白名单第一个邮箱 */
    private String resolveRecipient(String rawTo) throws ToolExecutor.ToolExecuteException {
        List<String> whitelist = qqMailService.resolveWhitelist();
        if (whitelist == null || whitelist.isEmpty()) {
            throw new ToolExecutor.ToolExecuteException(
                    "未配置 QQ 邮箱白名单（plug.qq.mail.whitelist 或 plug.qq.bot.replay-ids），无法确定收件人");
        }

        if (!StringUtils.hasText(rawTo)) {
            return whitelist.getFirst();
        }

        String normalized = qqMailService.normalizeAddress(rawTo);
        if (!whitelist.contains(normalized)) {
            throw new ToolExecutor.ToolExecuteException(
                    "收件邮箱 " + normalized + " 不在白名单内，拒绝发送。可在 plug.qq.mail.whitelist 中追加");
        }
        return normalized;
    }

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public ToolRegister getRegister() {
        return register;
    }

    private static ToolRegister.Parameters param(String name, String type, String desc) {
        return new ToolRegister.Parameters().setParameterName(name).setType(type).setDescription(desc);
    }

    @Data
    private static class Arguments {
        private String subject;
        private String content;
        private String to;
        private Boolean html;
    }
}
