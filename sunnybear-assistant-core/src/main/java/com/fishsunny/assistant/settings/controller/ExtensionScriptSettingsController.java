package com.fishsunny.assistant.settings.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fishsunny.assistant.dto.RestResponse;
import com.fishsunny.assistant.engine.tool.service.extension.ExtensionScriptMeta;
import com.fishsunny.assistant.engine.tool.service.extension.ExtensionScriptService;
import com.fishsunny.assistant.settings.ExtensionScriptSettings;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.*;

import java.io.File;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 扩展脚本启用配置控制器
 * <p>
 * 提供已扫描扩展脚本列表查询与启用白名单保存接口，保存后热生效。
 *
 * @author FlyingFish-SunnyBear
 * @date 2026/12/20
 */
@RestController
@RequestMapping("/settings")
public class ExtensionScriptSettingsController {

    private static final Logger log = LoggerFactory.getLogger(ExtensionScriptSettingsController.class);

    private final ObjectMapper objectMapper;
    private final String settingsPath;
    private final ExtensionScriptSettings extensionScriptSettings;
    private final ExtensionScriptService extensionScriptService;

    public ExtensionScriptSettingsController(
            ObjectMapper objectMapper,
            @Value("${extension-script-settings.path:data/settings/extension_script_settings.json}") String settingsPath,
            ExtensionScriptSettings extensionScriptSettings,
            ExtensionScriptService extensionScriptService) {
        this.objectMapper = objectMapper;
        this.settingsPath = settingsPath;
        this.extensionScriptSettings = extensionScriptSettings;
        this.extensionScriptService = extensionScriptService;
    }

    /**
     * 列出 tool-extension/ 目录下所有扫描到的扩展脚本及其当前启用状态。
     */
    @RequestMapping("/extension-scripts/list")
    public RestResponse listExtensionScripts() {
        List<ExtensionScriptMeta> scripts = extensionScriptService.getAvailableScripts();
        List<ExtensionScriptView> views = scripts.stream()
                .map(script -> new ExtensionScriptView(
                        script.getName(),
                        script.getDescription(),
                        StringUtils.hasText(script.getType()) ? script.getType() : "cmd",
                        extensionScriptService.getScriptCategory(script),
                        extensionScriptService.getScriptRelativePath(script),
                        extensionScriptService.isEnabled(script.getName()),
                        script.getParameters() == null ? List.of() : script.getParameters().stream()
                                .map(p -> new ParameterView(
                                        p.getName(),
                                        StringUtils.hasText(p.getType()) ? p.getType() : "string",
                                        p.getDescription(),
                                        p.isRequired()))
                                .toList()))
                .sorted(Comparator.comparing(ExtensionScriptView::category)
                        .thenComparing(ExtensionScriptView::name))
                .toList();
        return new RestResponse().success(views);
    }

    /**
     * 保存扩展脚本启用白名单（全量覆盖），落盘后热生效。
     * <p>
     * 未知脚本名直接忽略并记日志，避免删除某脚本文件后残留名阻断保存。
     */
    @PostMapping("/extension-scripts/save")
    public RestResponse saveExtensionScriptSettings(@RequestBody(required = false) ExtensionScriptSettings settings) {
        if (settings == null) {
            return new RestResponse().error("Invalid settings");
        }
        Set<String> knownNames = extensionScriptService.getAvailableScripts().stream()
                .map(ExtensionScriptMeta::getName)
                .collect(Collectors.toSet());

        Set<String> sanitized = new LinkedHashSet<>();
        Set<String> unknown = new LinkedHashSet<>();
        for (String name : settings.getEnabled()) {
            if (knownNames.contains(name)) {
                sanitized.add(name);
            } else {
                unknown.add(name);
            }
        }
        if (!unknown.isEmpty()) {
            log.warn("扩展脚本启用配置里出现未知脚本，已忽略: {}", unknown);
        }

        extensionScriptSettings.setEnabled(sanitized);

        File settingsFile = new File(settingsPath);
        File parent = settingsFile.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            log.error("创建扩展脚本启用配置目录失败: {}", parent.getAbsolutePath());
            return new RestResponse().error("保存失败");
        }
        try {
            objectMapper.writerWithDefaultPrettyPrinter().writeValue(settingsFile, extensionScriptSettings);
        } catch (Exception e) {
            log.error("保存扩展脚本启用配置失败: {}", e.getMessage());
            return new RestResponse().error("保存失败");
        }
        return new RestResponse().success("保存成功");
    }

    public record ExtensionScriptView(String name,
                                      String description,
                                      String type,
                                      String category,
                                      String filePath,
                                      boolean enabled,
                                      List<ParameterView> parameters) {
    }

    public record ParameterView(String name,
                                String type,
                                String description,
                                boolean required) {
    }
}
