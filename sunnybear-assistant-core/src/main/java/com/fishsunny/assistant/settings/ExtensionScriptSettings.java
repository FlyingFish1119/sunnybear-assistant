package com.fishsunny.assistant.settings;

/*
 * @Usage 扩展脚本启用配置（settings/extension_script_settings.json）
 *        白名单语义：仅 enabled 集合里的脚本会注入 AI 的 extension_script_tool 描述；
 *        未配置/新放入目录的脚本默认关闭，不会自动暴露给 AI。
 *        调用执行（requireScript）不受此白名单限制，保留手动指使调用的口子。
 *
 * @Project sunnybear-assistant-core
 * @Author FlyingFish-SunnyBear
 * @Date 2026/12/20
 */

import lombok.Data;
import lombok.experimental.Accessors;
import org.springframework.util.StringUtils;

import java.util.LinkedHashSet;
import java.util.Set;

@Data
@Accessors(chain = true)
public class ExtensionScriptSettings {

    /** 已启用的扩展脚本名称白名单（对应 YAML 里的 name 字段） */
    private Set<String> enabled = new LinkedHashSet<>();

    /** 未配置时返回空集合，调用方不必判 null */
    public Set<String> getEnabled() {
        return enabled == null ? Set.of() : enabled;
    }

    public ExtensionScriptSettings setEnabled(Set<String> enabled) {
        Set<String> cleaned = new LinkedHashSet<>();
        if (enabled != null) {
            for (String name : enabled) {
                if (StringUtils.hasText(name)) {
                    cleaned.add(name.trim());
                }
            }
        }
        this.enabled = cleaned;
        return this;
    }
}
