package com.fishsunny.assistant.plug.qq.service;

/*
 * @Usage QQ 邮箱（SMTP）发送服务接口
 *
 * @Project sunnybear-assistant
 * @Author FlyingFish-SunnyBear
 * @Date 2026/12/13
 */

import java.util.List;

public interface QQMailService {

    /**
     * 通过 QQ 邮箱 SMTP 发送一封通知邮件
     *
     * @param toEmail 收件人邮箱地址（已归一化）
     * @param subject 邮件主题
     * @param content 邮件正文
     * @param html    true 表示按 HTML 渲染正文，false 表示纯文本
     */
    void sendEmail(String toEmail, String subject, String content, boolean html);

    /**
     * 获取当前生效的收件邮箱白名单（已归一化为小写邮箱地址）。
     * 若 plug.qq.mail.whitelist 未配置，自动回退使用 plug.qq.bot.replay-ids 拼接 @qq.com。
     */
    List<String> resolveWhitelist();

    /**
     * 将收件人输入（完整邮箱或纯数字 QQ 号）归一化为标准小写邮箱地址
     */
    String normalizeAddress(String raw);
}
