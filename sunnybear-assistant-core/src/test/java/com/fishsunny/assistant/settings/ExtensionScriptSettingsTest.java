package com.fishsunny.assistant.settings;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fishsunny.assistant.dto.RestResponse;
import com.fishsunny.assistant.engine.tool.service.extension.ExtensionScriptMeta;
import com.fishsunny.assistant.engine.tool.service.extension.ExtensionScriptService;
import com.fishsunny.assistant.settings.controller.ExtensionScriptSettingsController;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class ExtensionScriptSettingsTest {

    @TempDir
    Path tempDir;

    private ExtensionScriptService createServiceWithFixtures(ExtensionScriptSettings settings) throws Exception {
        Path extDir = tempDir.resolve("tool-extension");
        Files.createDirectories(extDir.resolve("dev"));
        Files.createDirectories(extDir.resolve("system"));

        Files.writeString(extDir.resolve("dev/alpha.yaml"), """
                name: alpha
                description: Alpha 脚本
                type: python
                parameters:
                  - name: target
                    type: string
                    description: 目标路径
                    required: true
                script: |
                  print("{{target}}")
                """, StandardCharsets.UTF_8);

        Files.writeString(extDir.resolve("system/beta.yaml"), """
                name: beta
                description: Beta 脚本
                type: powershell
                script: |
                  Write-Host "ok"
                """, StandardCharsets.UTF_8);

        Files.writeString(extDir.resolve("root-tool.yaml"), """
                name: root-tool
                description: 根目录脚本
                type: cmd
                script: |
                  echo hi
                """, StandardCharsets.UTF_8);

        ExtensionScriptService service = new ExtensionScriptService(settings);
        ReflectionTestUtils.setField(service, "extensionDir", extDir.toString());
        return service;
    }

    @Test
    void defaultWhitelistHidesFromDescriptionButAllowsExecutionLookup() throws Exception {
        ExtensionScriptSettings settings = new ExtensionScriptSettings();
        ExtensionScriptService service = createServiceWithFixtures(settings);

        assertEquals(3, service.getAvailableScripts().size());
        assertTrue(service.getEnabledScripts().isEmpty());
        assertEquals("当前无已启用的扩展脚本。", service.buildScriptSection());

        // 仅隐藏描述，显式调用查找仍放行
        ExtensionScriptMeta alpha = service.requireScript("alpha");
        assertNotNull(alpha);
        assertEquals("dev", service.getScriptCategory(alpha));
        assertEquals("dev/alpha.yaml", service.getScriptRelativePath(alpha));

        ExtensionScriptMeta rootTool = service.requireScript("root-tool");
        assertEquals("", service.getScriptCategory(rootTool));
        assertEquals("root-tool.yaml", service.getScriptRelativePath(rootTool));
    }

    @Test
    void controllerListAndSavePersistsAndUpdatesPromptImmediately() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        ExtensionScriptSettings settings = new ExtensionScriptSettings();
        ExtensionScriptService service = createServiceWithFixtures(settings);
        Path settingsFile = tempDir.resolve("settings/extension_script_settings.json");

        ExtensionScriptSettingsController controller = new ExtensionScriptSettingsController(
                mapper, settingsFile.toString(), settings, service);

        // 保存时包含一个未知脚本名，应被静默忽略
        RestResponse saveRes = controller.saveExtensionScriptSettings(
                new ExtensionScriptSettings().setEnabled(Set.of("alpha", "ghost-script")));
        assertEquals(200, saveRes.getStatus());
        assertTrue(Files.exists(settingsFile));
        assertEquals(Set.of("alpha"), settings.getEnabled());

        // 校验落盘内容可重新反序列化
        ExtensionScriptSettings reloaded = mapper.readValue(settingsFile.toFile(), ExtensionScriptSettings.class);
        assertEquals(Set.of("alpha"), reloaded.getEnabled());

        // buildScriptSection 热生效：只含 alpha，不含 beta 和 root-tool
        String section = service.buildScriptSection();
        assertTrue(section.contains("alpha"));
        assertFalse(section.contains("beta"));
        assertFalse(section.contains("root-tool"));

        // list 返回全部脚本且按 category + name 排序，enabled 准确
        RestResponse listRes = controller.listExtensionScripts();
        assertEquals(200, listRes.getStatus());
        @SuppressWarnings("unchecked")
        List<ExtensionScriptSettingsController.ExtensionScriptView> views =
                (List<ExtensionScriptSettingsController.ExtensionScriptView>) listRes.getData();
        assertEquals(3, views.size());
        assertEquals("root-tool", views.get(0).name());
        assertFalse(views.get(0).enabled());
        assertEquals("alpha", views.get(1).name());
        assertTrue(views.get(1).enabled());
        assertEquals("dev", views.get(1).category());
        assertEquals("beta", views.get(2).name());
        assertFalse(views.get(2).enabled());
    }
}
