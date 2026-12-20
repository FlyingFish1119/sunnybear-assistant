/**
 * 扩展脚本面板 —— 单层抽屉（目录分组 + switch 实时开关 + 就地展开详情）
 *
 * 与定时任务 / MCP / 知识库同一套门户：导航轨「扩展脚本」按钮 → 贴左滑出单层抽屉。
 * 语义：白名单控制哪些脚本注入 AI 的 extension_script_tool 描述；开关切换即保存热生效。
 *
 * 公开方法（与其它导轨面板同一约定）：
 *   toggle() — 开 / 关整个面板
 *   open()   — 打开并刷新脚本列表
 *   close()  — 关闭面板
 *
 * Emits:
 *   visible-change(visible) — 供导航轨对齐高亮
 */
const ExtensionPanel = {
    name: 'ExtensionPanel',

    template: `
    <div v-if="visible" class="ep-overlay" @click.self="close">
        <aside class="ep-drawer">
            <div class="ep-head">
                <div class="ep-title">
                    <i data-lucide="puzzle"></i>
                    <span class="ep-title-text">扩展脚本</span>
                    <span v-if="scripts.length" class="ep-count">{{ enabledCount }}/{{ scripts.length }}</span>
                </div>
                <button class="ep-btn" title="刷新" :disabled="loading" @click="refresh()">
                    <i data-lucide="refresh-cw"></i>
                </button>
                <button class="ep-btn" title="关闭" @click="close">
                    <i data-lucide="x"></i>
                </button>
            </div>

            <div class="ep-toolbar" v-if="scripts.length">
                <span class="ep-toolbar-tip">仅已启用脚本会注入 AI</span>
                <div class="ep-toolbar-actions">
                    <button type="button" class="ep-mini-btn"
                            :disabled="saving || enabledCount === scripts.length"
                            @click="setAll(true)">全开</button>
                    <button type="button" class="ep-mini-btn"
                            :disabled="saving || enabledCount === 0"
                            @click="setAll(false)">全关</button>
                </div>
            </div>

            <div class="ep-body">
                <div v-if="loading" class="ep-hint">加载中…</div>
                <div v-else-if="scripts.length === 0" class="ep-empty">
                    还没有扩展脚本<br>在 <code>tool-extension/</code> 放入 .yaml 文件即可发现
                </div>
                <template v-else>
                    <div v-for="group in groupedScripts" :key="group.category" class="ep-group">
                        <div v-if="hasCategories" class="ep-group-head">
                            <span>{{ group.label }}</span>
                            <span class="ep-group-count">{{ group.enabledCount }}/{{ group.items.length }}</span>
                        </div>

                        <div v-for="script in group.items"
                             :key="script.name"
                             class="ep-item"
                             :class="{ 'is-open': !!expanded[script.name], 'is-disabled': !draft[script.name] }">
                            <div class="ep-item-head" @click="toggleExpand(script.name)">
                                <span class="ep-item-caret" :class="{ 'is-open': !!expanded[script.name] }">
                                    <i data-lucide="chevron-right"></i>
                                </span>
                                <span class="ep-item-main">
                                    <span class="ep-item-title-row">
                                        <span class="ep-item-name" :title="script.name">{{ script.name }}</span>
                                        <span class="ep-type-badge">{{ script.type }}</span>
                                    </span>
                                    <span class="ep-item-desc" :title="script.description || ''">{{ script.description || '暂无描述' }}</span>
                                </span>
                                <span class="ep-item-switch" @click.stop>
                                    <el-switch v-model="draft[script.name]"
                                               size="small"
                                               :disabled="saving"
                                               @change="onToggleScript($event, script)"></el-switch>
                                </span>
                            </div>

                            <div v-if="expanded[script.name]" class="ep-detail">
                                <div v-if="script.description" class="ep-detail-desc">{{ script.description }}</div>
                                <div class="ep-detail-path">
                                    文件：<code>{{ script.filePath || '-' }}</code>
                                </div>
                                <div v-if="script.parameters && script.parameters.length" class="ep-params">
                                    <div class="ep-params-title">参数（{{ script.parameters.length }}）</div>
                                    <div v-for="param in script.parameters" :key="param.name" class="ep-param">
                                        <div class="ep-param-head">
                                            <code class="ep-param-name">{{ param.name }}</code>
                                            <span class="ep-param-type">{{ param.type }}</span>
                                            <span v-if="param.required" class="ep-param-req">必填</span>
                                        </div>
                                        <div v-if="param.description" class="ep-param-desc">{{ param.description }}</div>
                                    </div>
                                </div>
                                <div v-else class="ep-params-title">参数：无</div>
                            </div>
                        </div>
                    </div>
                </template>
            </div>
        </aside>
    </div>
    `,

    emits: ['visible-change'],

    inject: {
        appSettings: { default: null }
    },

    data() {
        return {
            visible: false,
            loading: false,
            saving: false,
            scripts: [],
            /** scriptName → 开关状态 */
            draft: {},
            /** scriptName → 详情是否展开 */
            expanded: {}
        };
    },

    computed: {
        mainColor() {
            if (this.appSettings && this.appSettings.mainColor) return this.appSettings.mainColor;
            return '';
        },

        enabledCount() {
            return this.scripts.filter(s => this.draft[s.name]).length;
        },

        hasCategories() {
            return this.scripts.some(s => s.category && s.category.length > 0);
        },

        groupedScripts() {
            const map = new Map();
            this.scripts.forEach(s => {
                const key = s.category || '';
                if (!map.has(key)) map.set(key, []);
                map.get(key).push(s);
            });
            const groups = [];
            map.forEach((items, key) => {
                groups.push({
                    category: key,
                    label: key || '根目录',
                    items,
                    enabledCount: items.filter(s => this.draft[s.name]).length
                });
            });
            return groups;
        }
    },

    watch: {
        visible(val) {
            this.$emit('visible-change', val);
        }
    },

    methods: {
        /* ==================== 开合 ==================== */

        toggle() {
            if (this.visible) {
                this.close();
            } else {
                this.open();
            }
        },

        async open() {
            this.visible = true;
            await this.refresh();
        },

        close() {
            this.visible = false;
        },

        /* ==================== 数据与保存 ==================== */

        async refresh() {
            this.loading = true;
            try {
                const res = await API.settings.extensionScripts.list();
                if (res.status === 200) {
                    const list = Array.isArray(res.data) ? res.data : [];
                    this.scripts = list;
                    const next = {};
                    list.forEach(s => {
                        next[s.name] = !!s.enabled;
                    });
                    this.draft = next;
                } else if (window.SbToast) {
                    window.SbToast.error(res.message || '获取扩展脚本列表失败');
                }
            } catch (e) {
                if (window.SbToast) window.SbToast.error('获取扩展脚本列表失败: ' + e.message);
            } finally {
                this.loading = false;
                this.scheduleIcons();
            }
        },

        toggleExpand(name) {
            this.expanded[name] = !this.expanded[name];
            this.scheduleIcons();
        },

        currentEnabledList() {
            return this.scripts
                .filter(s => this.draft[s.name])
                .map(s => s.name);
        },

        async onToggleScript(val, script) {
            this.saving = true;
            try {
                const res = await API.settings.extensionScripts.save({ enabled: this.currentEnabledList() });
                if (res.status === 200) {
                    script.enabled = !!val;
                    if (window.SbToast) {
                        window.SbToast.success(val ? ('已启用 ' + script.name) : ('已关闭 ' + script.name));
                    }
                } else {
                    this.draft[script.name] = !val;
                    if (window.SbToast) window.SbToast.error(res.message || '保存失败');
                }
            } catch (e) {
                this.draft[script.name] = !val;
                if (window.SbToast) window.SbToast.error('保存失败: ' + e.message);
            } finally {
                this.saving = false;
            }
        },

        async setAll(flag) {
            const snapshot = { ...this.draft };
            this.scripts.forEach(s => {
                this.draft[s.name] = flag;
            });
            this.saving = true;
            try {
                const res = await API.settings.extensionScripts.save({ enabled: this.currentEnabledList() });
                if (res.status === 200) {
                    this.scripts.forEach(s => { s.enabled = flag; });
                    if (window.SbToast) {
                        window.SbToast.success(flag ? '已全部启用' : '已全部关闭');
                    }
                } else {
                    this.draft = snapshot;
                    if (window.SbToast) window.SbToast.error(res.message || '保存失败');
                }
            } catch (e) {
                this.draft = snapshot;
                if (window.SbToast) window.SbToast.error('保存失败: ' + e.message);
            } finally {
                this.saving = false;
            }
        },

        /* ==================== 辅助 ==================== */

        onKeydown(e) {
            if (!this.visible || e.key !== 'Escape') return;
            this.close();
        },

        scheduleIcons() {
            if (this._iconScheduled) return;
            this._iconScheduled = true;
            requestAnimationFrame(() => {
                this._iconScheduled = false;
                if (window.lucide) window.lucide.createIcons();
            });
        }
    },

    mounted() {
        document.addEventListener('keydown', this.onKeydown);
    },

    beforeUnmount() {
        document.removeEventListener('keydown', this.onKeydown);
    },

    updated() {
        this.scheduleIcons();
    }
};

// 自注册进左侧导航轨（registry 定义于 nav-rail.js，须先于本文件加载）
if (typeof RailPlugins !== 'undefined') {
    RailPlugins.register('extension', { icon: 'puzzle', label: '扩展脚本', component: ExtensionPanel, order: 55 });
}
