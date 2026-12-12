package com.fishsunny.assistant.plug.qq.config;

/*
 * @Usage QQ 邮箱（SMTP）配置属性
 *
 * @Project sunnybear-assistant
 * @Author FlyingFish-SunnyBear
 * @Date 2026/12/13
 */

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

@Data
@Component
@ConfigurationProperties(prefix = "plug.qq.mail")
public class QQMailOption {

    /** SMTP 服务器地址，QQ 邮箱固定为 smtp.qq.com */
    private String host = "smtp.qq.com";

    /** SMTP 端口，SSL 默认 465 */
    private int port = 465;

    /** 是否启用 SSL 加密连接 */
    private boolean ssl = true;

    /** 发件人 QQ 邮箱（支持直接填 QQ 号自动补 @qq.com；未填时默认取白名单第一个邮箱） */
    private String from;

    /** 发件人显示名称（可选） */
    private String senderName = "SunnyBear-Assistant";

    /** QQ 邮箱 16 位 SMTP 授权码 */
    private String authCode;

    /**
     * 允许发送通知的收件邮箱白名单（支持完整邮箱如 xxx@qq.com 或纯数字 QQ 号自动补 @qq.com）。
     * 若未配置，自动回退使用 plug.qq.bot.replay-ids 中的 QQ 号。
     */
    private List<String> whitelist = new ArrayList<>();
}
