package com.fishsunny.assistant.settings.loader;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fishsunny.assistant.settings.ExtensionScriptSettings;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.io.File;
import java.io.IOException;

/**
 * 扩展脚本启用配置加载器
 * <p>
 * 在程序启动时自动读取 data/settings/extension_script_settings.json 文件，
 * 并将其反序列化为 {@link ExtensionScriptSettings} 对象装配到 Spring 容器中。
 * 文件缺失或解析失败时返回空白名单 —— 默认不向 AI 注入任何脚本，由用户按需开启。
 *
 * @author FlyingFish-SunnyBear
 * @date 2026/12/20
 */
@Configuration
@Slf4j
public class ExtensionScriptSettingsLoader {

    private static final String EXTENSION_SCRIPT_SETTINGS_JSON = "extension_script_settings.json";

    @Value("${assistant.settings.base-path:data/settings/}")
    private String basePath;

    private final ObjectMapper objectMapper;

    public ExtensionScriptSettingsLoader(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    @Bean
    public ExtensionScriptSettings extensionScriptSettings() {
        File settingsFile = new File(basePath + "/" + EXTENSION_SCRIPT_SETTINGS_JSON);

        if (!settingsFile.exists()) {
            log.warn("扩展脚本启用配置文件不存在: {}，将使用默认空白名单（全部关闭）",
                    settingsFile.getAbsolutePath());
            return new ExtensionScriptSettings();
        }
        if (!settingsFile.isFile()) {
            log.warn("扩展脚本启用配置路径不是一个有效的文件: {}，将使用默认空白名单（全部关闭）",
                    settingsFile.getAbsolutePath());
            return new ExtensionScriptSettings();
        }

        try {
            ExtensionScriptSettings settings = objectMapper.readValue(settingsFile, ExtensionScriptSettings.class);
            if (settings == null) {
                return new ExtensionScriptSettings();
            }
            // 经由 setter 清洗一次空白项
            settings.setEnabled(settings.getEnabled());
            log.info("扩展脚本启用配置文件加载成功: {}，已启用 {} 个脚本: {}",
                    settingsFile.getAbsolutePath(), settings.getEnabled().size(), settings.getEnabled());
            return settings;
        } catch (IOException e) {
            log.error("读取扩展脚本启用配置文件失败: {}，原因: {}，将使用默认空白名单（全部关闭）",
                    settingsFile.getAbsolutePath(), e.getMessage(), e);
            return new ExtensionScriptSettings();
        }
    }
}
