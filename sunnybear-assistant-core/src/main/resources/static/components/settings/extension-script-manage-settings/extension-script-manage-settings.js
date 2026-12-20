/**
 * 扩展脚本启用管理设置组件
 *
 * 白名单粒度控制「哪些扩展脚本注入 AI 的 extension_script_tool 描述」。
 * 未配置 / 新放入 tool-extension/ 目录的脚本默认关闭，显式调用不受影响。
 *
 * 后端数据：GET settings/extension-scripts/list
 *   [{ name, description, type, category, filePath, enabled, parameters: [{ name, type, description, required }] }]
 * 保存：POST settings/extension-scripts/save { enabled: [scriptName, ...] }，全量白名单覆盖，热生效。
 */
const ExtensionScriptManageSettings = {
    name: 'ExtensionScriptManageSettings',

    mixins: [SettingsCommon],

    props: {
        scripts: { type: Array, default: () => [] }
    },

    emits: ['saved'],

    template: `
    <div>
        <div class="settings-item" style="cursor: default">
            <div class="settings-item-left">
                <div class="settings-item-icon"><i data-lucide="puzzle" style="width:16px;height:16px"></i></div>
                <div class="settings-item-info">
                    <span class="settings-item-label">AI 工具描述注入</span>
                    <span class="settings-item-desc">仅已启用的脚本会暴露给 AI；新放入目录的脚本默认关闭，手动指使调用仍可放行</span>
                </div>
            </div>
            <div class="settings-item-right" style="gap: 8px">
                <span class="settings-item-value">{{ enabledCount }} / {{ scripts.length }} 已启用</span>
                <button v-if="scripts.length" type="button"
                        :disabled="saving.extensionScripts || enabledCount === scripts.length"
                        @click="setAll(true)"
                        style="padding: 3px 8px; font-size: 11px; border: 1px solid #dcdfe6; border-radius: 5px; background: #fff; color: #606266; cursor: pointer">
                    全开
                </button>
                <button v-if="scripts.length" type="button"
                        :disabled="saving.extensionScripts || enabledCount === 0"
                        @click="setAll(false)"
                        style="padding: 3px 8px; font-size: 11px; border: 1px solid #dcdfe6; border-radius: 5px; background: #fff; color: #606266; cursor: pointer">
                    全关
                </button>
            </div>
        </div>

        <div v-if="!scripts.length" class="settings-item" style="cursor: default; justify-content: center; color: var(--text-muted); font-size: 13px">
            tool-extension/ 目录下暂未扫描到扩展脚本
        </div>

        <template v-for="group in groupedScripts" :key="group.category">
            <div v-if="hasCategories"
                 style="padding: 8px 20px 4px; font-size: 11px; font-weight: 600; color: var(--text-muted); background: #fafbfc; border-top: 1px solid #f0f2f5; letter-spacing: 0.4px; text-transform: uppercase">
                {{ group.label }}（{{ group.items.length }}）
            </div>

            <div v-for="script in group.items" :key="script.name" class="settings-item"
                 style="flex-direction: column; align-items: stretch"
                 @click="toggle(script.name)">
                <div style="display: flex; align-items: center; justify-content: space-between; gap: 12px">
                    <div class="settings-item-left" style="min-width: 0; flex: 1">
                        <div class="settings-item-icon"><i data-lucide="file-code-2" style="width:16px;height:16px"></i></div>
                        <div class="settings-item-info" style="min-width: 0">
                            <span class="settings-item-label" style="display: flex; align-items: center; gap: 6px; flex-wrap: wrap">
                                <span>{{ script.name }}</span>
                                <code style="font-size: 11px; font-weight: 500; background: #f0f2f5; color: #606266; padding: 0 6px; border-radius: 4px">{{ script.type }}</code>
                                <span v-if="script.category && !hasCategories"
                                      style="font-size: 11px; color: var(--text-muted)">{{ script.category }}</span>
                            </span>
                            <span class="settings-item-desc" style="overflow: hidden; text-overflow: ellipsis; white-space: nowrap">
                                {{ script.description || '暂无描述' }}
                            </span>
                        </div>
                    </div>
                    <div class="settings-item-right" style="flex-shrink: 0">
                        <el-switch v-model="draft[script.name]"
                                   :disabled="saving.extensionScripts"
                                   @click.stop
                                   @change="saveEnabled($event, script)"></el-switch>
                        <span style="display:inline-flex;cursor:pointer;transition:transform 0.25s"
                              :style="{ transform: expanded[script.name] ? 'rotate(180deg)' : '' }"
                              @click.stop="toggle(script.name)">
                            <i data-lucide="chevron-down" style="width:14px;height:14px;color:#c0c4cc"></i>
                        </span>
                    </div>
                </div>

                <div class="advanced-params" :class="{ expanded: expanded[script.name] }">
                    <div class="advanced-params-inner" style="display: flex; flex-direction: column; gap: 6px; font-size: 12px">
                        <div v-if="script.description" style="color: var(--text-secondary); line-height: 1.5">
                            {{ script.description }}
                        </div>
                        <div style="color: var(--text-muted)">
                            文件：<code style="background: #f0f0f0; padding: 1px 6px; border-radius: 3px">{{ script.filePath || '-' }}</code>
                        </div>
                        <div v-if="script.parameters && script.parameters.length" style="display: flex; flex-direction: column; gap: 4px; margin-top: 2px">
                            <div style="color: var(--text-muted); font-weight: 600">参数：</div>
                            <div v-for="param in script.parameters" :key="param.name"
                                 style="display: flex; gap: 8px; align-items: baseline; padding-left: 8px">
                                <code style="flex-shrink: 0; background: #f0f0f0; padding: 1px 6px; border-radius: 3px">{{ param.name }}</code>
                                <span style="flex-shrink: 0; color: #909399">{{ param.type }}<span v-if="param.required" style="color: #e6a23c; font-weight: 600"> · 必填</span></span>
                                <span style="color: var(--text-muted); line-height: 1.5">{{ param.description || '—' }}</span>
                            </div>
                        </div>
                        <div v-else style="color: var(--text-muted)">参数：无</div>
                    </div>
                </div>
            </div>
        </template>
    </div>`,

    data() {
        return {
            // scriptName → 开关状态
            draft: {},
            // scriptName → 详情是否展开
            expanded: {}
        };
    },

    computed: {
        enabledCount() {
            return this.scripts.filter(s => this.draft[s.name]).length;
        },

        hasCategories() {
            return this.scripts.some(s => s.category && s.category.length > 0);
        },

        groupedScripts() {
            const map = new Map();
            (this.scripts || []).forEach(s => {
                const key = s.category || '';
                if (!map.has(key)) map.set(key, []);
                map.get(key).push(s);
            });
            const groups = [];
            map.forEach((items, key) => {
                groups.push({
                    category: key,
                    label: key || '根目录',
                    items
                });
            });
            return groups;
        }
    },

    watch: {
        scripts: {
            handler(list) {
                const next = {};
                (list || []).forEach(s => {
                    next[s.name] = !!s.enabled;
                });
                this.draft = next;
            },
            immediate: true
        }
    },

    methods: {
        toggle(name) {
            this.expanded[name] = !this.expanded[name];
        },

        currentEnabledList() {
            return this.scripts
                .filter(s => this.draft[s.name])
                .map(s => s.name);
        },

        async saveEnabled(val, script) {
            this.saving.extensionScripts = true;
            try {
                const r = await API.settings.extensionScripts.save({ enabled: this.currentEnabledList() });
                if (r.status === 200) {
                    ElementPlus.ElMessage.success('保存成功');
                    this.$emit('saved');
                } else {
                    ElementPlus.ElMessage.error(r.message || '保存失败');
                    this.draft[script.name] = !val;
                }
            } catch (e) {
                ElementPlus.ElMessage.error('网络请求失败');
                this.draft[script.name] = !val;
                console.error(e);
            } finally {
                this.saving.extensionScripts = false;
            }
        },

        async setAll(flag) {
            const snapshot = { ...this.draft };
            this.scripts.forEach(s => {
                this.draft[s.name] = flag;
            });
            this.saving.extensionScripts = true;
            try {
                const r = await API.settings.extensionScripts.save({ enabled: this.currentEnabledList() });
                if (r.status === 200) {
                    ElementPlus.ElMessage.success(flag ? '已全部启用' : '已全部关闭');
                    this.$emit('saved');
                } else {
                    ElementPlus.ElMessage.error(r.message || '保存失败');
                    this.draft = snapshot;
                }
            } catch (e) {
                ElementPlus.ElMessage.error('网络请求失败');
                this.draft = snapshot;
                console.error(e);
            } finally {
                this.saving.extensionScripts = false;
            }
        }
    },

    updated() {
        this.$nextTick(() => lucide.createIcons());
    }
};
