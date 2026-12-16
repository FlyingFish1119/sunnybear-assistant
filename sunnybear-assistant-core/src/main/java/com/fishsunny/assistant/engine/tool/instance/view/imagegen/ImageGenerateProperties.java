package com.fishsunny.assistant.engine.tool.instance.view.imagegen;

/*
 * @Usage 闭源图像生成服务配置绑定（application.yml）。
 *        providers map 的 key 即组件名称（如 gemini / openai）；
 *        api-key 与 model 均为必填，缺任一项则视为未启用，不会暴露到工具路由表；
 *        base-url 选填，留空时各组件回落到官方默认地址。
 *
 * @Project sunnybear-assistant-core
 * @Author FlyingFish-SunnyBear
 */

import com.fishsunny.assistant.utils.EnvResolver;
import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.util.LinkedHashMap;
import java.util.Map;

@Data
@Component
@ConfigurationProperties(prefix = "engine.tool.view.image-gen")
public class ImageGenerateProperties {

    /** 闭源生图工具总开关 */
    private Boolean enable = true;

    /** 单次生图/编辑 HTTP 超时秒数，默认 180 秒 */
    private Integer timeoutSeconds = 180;

    /**
     * 各生图服务商配置：key 为组件名（如 gemini / openai）。
     * api-key 与 model 必填；base-url 选填。
     */
    private Map<String, ProviderConfig> providers = new LinkedHashMap<>();

    /**
     * 获取指定服务商的可用配置（已完成 env: 前缀解析）。
     * 若未配置，或 api-key / model 任一缺失，返回 null 表示该服务商未启用。
     */
    public ResolvedProviderConfig resolveAvailable(String providerName) {
        if (providers == null || !StringUtils.hasText(providerName)) {
            return null;
        }
        ProviderConfig raw = providers.get(providerName);
        if (raw == null) {
            return null;
        }
        String resolvedKey = EnvResolver.resolve(raw.getApiKey());
        String resolvedModel = EnvResolver.resolve(raw.getModel());
        if (!StringUtils.hasText(resolvedKey) || !StringUtils.hasText(resolvedModel)) {
            return null;
        }
        String resolvedBaseUrl = EnvResolver.resolve(raw.getBaseUrl());
        return new ResolvedProviderConfig(
                resolvedKey.trim(),
                resolvedModel.trim(),
                StringUtils.hasText(resolvedBaseUrl) ? resolvedBaseUrl.trim() : null
        );
    }

    @Data
    public static class ProviderConfig {
        /** 必填：API Key（支持 ${ENV} 与 env:ENV） */
        private String apiKey;
        /** 必填：默认模型名称（如 gemini-2.5-flash-image、gpt-image-1） */
        private String model;
        /** 选填：自定义接口基地址，留空则使用组件默认官方地址 */
        private String baseUrl;
    }

    public record ResolvedProviderConfig(String apiKey, String model, String baseUrl) {
    }
}
