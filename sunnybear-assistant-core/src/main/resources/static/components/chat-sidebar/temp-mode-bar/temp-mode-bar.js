/**
 * 临时对话切换栏（侧边栏 header 槽组件，锚点 'sidebar-header'，key 'temp-mode'）。
 *
 * 位于「新对话」按钮下方，提供：
 *   - 正式对话 ↔ 临时对话（type='temp'）视图切换；
 *   - 临时对话视图下的一键清空全部临时会话（弹确认框后清理库记录与沙箱目录）。
 *
 * 加载时自注册进 ChatSidebarPlugins 的 'sidebar-header' 槽（需在 chat-sidebar.js 之后引入）；
 * 未引入本文件的插件页（角色页 / 世界页）不会渲染，无需 hideBuiltin。
 *
 * 样式见同目录 temp-mode-bar.css。
 *
 * Injects:
 *   sessionStore — 会话仓库（核心聊天页提供）
 */
const TempModeBar = {
    name: 'TempModeBar',

    template: `
    <div class="sidebar-temp-bar">
        <button class="sidebar-temp-toggle"
                :class="{ 'is-active': isTempMode }"
                :disabled="sessionSelectLoading"
                @click="toggleTempView"
                :title="isTempMode ? '返回正式对话列表' : '切换到临时对话视图'">
            <i v-if="!isTempMode" key="icon-temp" data-lucide="message-square-dashed"></i>
            <i v-else key="icon-back" data-lucide="arrow-left"></i>
            <span>{{ isTempMode ? '返回正式对话' : '临时对话' }}</span>
        </button>
        <button v-if="isTempMode"
                class="sidebar-temp-clear"
                :disabled="sessions.length === 0 || sessionSelectLoading"
                @click="clearTempSessions"
                title="清空全部临时会话">
            <i data-lucide="trash-2"></i>
            <span>清空</span>
        </button>
        <confirm-dialog ref="confirmDialog"></confirm-dialog>
    </div>`,

    inject: {
        sessionStore: { default: null }
    },

    computed: {
        isTempMode: function () {
            return this.sessionStore ? this.sessionStore.isTempMode : false;
        },
        sessions: function () {
            return this.sessionStore ? this.sessionStore.sessions : [];
        },
        sessionSelectLoading: function () {
            return this.sessionStore ? this.sessionStore.sessionSelectLoading : false;
        }
    },

    methods: {
        /** 切换「正式对话 ↔ 临时对话」侧边栏视图 */
        toggleTempView: function () {
            if (this.sessionSelectLoading || !this.sessionStore) return;
            var nextMode = this.isTempMode ? 'chat' : 'temp';
            this.sessionStore.setSessionListMode(nextMode);
        },

        /** 一键清空全部临时会话：弹确认框后委托 store 清理 */
        clearTempSessions: function () {
            var self = this;
            if (!this.sessionStore || this.sessions.length === 0) return;
            this.$refs.confirmDialog.show({
                title: '清空临时会话',
                message: '确定要清空全部临时会话及其文件吗？此操作不可恢复。',
                confirmText: '清空',
                cancelText: '取消',
                type: 'warning'
            }).then(function () {
                self.sessionStore.clearTempSessions();
            }).catch(function () { /* 用户取消 */ });
        },

        renderIcons: function () {
            if (typeof lucide !== 'undefined' && this.$el) {
                lucide.createIcons({ root: this.$el });
            }
        }
    },

    mounted: function () {
        this.renderIcons();
    },

    updated: function () {
        var self = this;
        this.$nextTick(function () { self.renderIcons(); });
    }
};

// 自注册进侧边栏 header 槽（ChatSidebarPlugins 定义于 chat-sidebar.js，须先于本文件加载）
if (typeof ChatSidebarPlugins !== 'undefined') {
    ChatSidebarPlugins.registerSlot('sidebar-header', TempModeBar, 0, 'temp-mode');
}
