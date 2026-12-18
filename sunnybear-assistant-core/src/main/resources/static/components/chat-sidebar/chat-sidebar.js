/**
 * 聊天页侧边栏组件（会话列表 + 右键菜单 + 桌面折叠 / 移动端抽屉）
 *
 * 纯视图：会话列表与分页状态默认由 SessionStore 持有，本组件只负责渲染与交互，
 * 数据操作（刷新/翻页/增删/Pro/无审查）一律调用 store 方法。
 *
 * 插件扩展：通过全局注册表 ChatSidebarPlugins 可让插件「完全接管」会话列表的
 * 数据来源与分页能力（见 provider 契约）；未注册时一律回退 sessionStore。
 *
 * 开合由 WsBus 本地事件驱动：订阅 'sidebar:toggle'（顶部菜单按钮）与
 * 'sidebar:close'（store 切/新建会话时）。桌面端的折叠态仍通过 emit 交父级布局。
 *
 * Props:
 *   mainColor         — String   主题色
 *   collapsed         — Boolean  桌面端侧边栏是否折叠
 *
 * Injects:
 *   sessionStore      — 会话/消息仓库（可选，插件页降级）
 *   wsBus             — WebSocket 消息总线（可选）
 *
 * Emits:
 *   toggle-collapsed()  — 桌面端折叠 / 移动端滑出
 *
 * 公开方法（通过 ref 调用）：
 *   toggle()               — 切换侧边栏（桌面折叠 or 移动抽屉）
 *   close()                — 关闭移动端抽屉
 */

/**
 * 侧边栏插件注册表（全局单例）。
 *
 * 插件在任意时机（脚本加载后即可）调用 registerProvider 声明一个「会话列表提供者」，
 * 侧边栏会优先用它取数据；未注册时回退 sessionStore。多个 provider 时取最后一个
 * （后注册者覆盖先前，便于插件按加载顺序决定优先级）。
 *
 * provider 契约（全部可选，缺省字段自动回退 store）：
 *   {
 *     sessions()                         -> Array   会话数组（必填，否则本 provider 视为无效）
 *     hasMore()                          -> Boolean 是否还有下一页
 *     loadingMore()                      -> Boolean 是否正在加载下一页
 *     loadMore()                         -> Promise 触底加载下一页
 *     refresh()                          -> Promise 首次刷新（侧边栏挂载时调用）
 *     selectSession(session)             -> void    点击会话
 *     createSession()                    -> void    新建对话
 *     deleteSession(session)             -> void    删除会话
 *     toggleProMode(session)             -> void    切换 Pro
 *     toggleUnreviewed(session)          -> void    切换无审查
 *   }
 * provider 内的响应式数据自行保证可被 Vue 追踪（例如其内部用 reactive/ref）。
 */
const ChatSidebarPlugins = (function () {
    var provider = null;
    /** 被隐藏的内置元素 key 集合 */
    var hiddenBuiltins = Object.create(null);
    /** 锚点名 → 槽条目数组（{ component, order, key }） */
    var slotsByAnchor = Object.create(null);

    return {
        /**
         * 注册会话列表提供者（完全接管数据来源）。
         * @param {object} p - provider 契约对象
         */
        registerProvider: function (p) {
            if (p && typeof p.sessions === 'function') provider = p;
        },
        /** 注销当前提供者，回退 sessionStore */
        unregisterProvider: function () {
            provider = null;
        },
        /** 取当前提供者（可能为 null） */
        getProvider: function () {
            return provider;
        },
        /**
         * 注册一个侧边栏扩展组件。锚点：
         *   'sidebar-footer'  footer 左侧按钮区（设置/刷新/导航按钮旁）
         * 组件会收到 prop: { mainColor }，可 inject sessionStore / wsBus。
         *
         * 传入 key 时按 key 去重：已存在同名槽则就地「覆盖」（用于替换核心默认设置
         * 按钮，如角色/世界页），避免再调 hideBuiltin('settings-button')。
         */
        registerSlot: function (anchor, component, order, key) {
            if (!anchor || !component) return;
            if (!slotsByAnchor[anchor]) slotsByAnchor[anchor] = [];
            var arr = slotsByAnchor[anchor];
            var entry = { component: component, order: order || 0, key: key || null };
            if (key) {
                for (var i = 0; i < arr.length; i++) {
                    if (arr[i].key === key) {
                        arr[i] = entry;
                        arr.sort(function (a, b) { return a.order - b.order; });
                        return;
                    }
                }
            }
            arr.push(entry);
            arr.sort(function (a, b) { return a.order - b.order; });
        },
        /**
         * 移除锚点上 key 对应的槽条目（用于只想「去掉」内置项而不替换的场景）。
         */
        removeSlot: function (anchor, key) {
            if (!anchor || !key || !slotsByAnchor[anchor]) return;
            slotsByAnchor[anchor] = slotsByAnchor[anchor].filter(function (s) {
                return s.key !== key;
            });
        },
        /** 供组件挂载时取某锚点已登记槽的拷贝 */
        snapshot: function (anchor) {
            return (slotsByAnchor[anchor] || []).slice();
        },
        /**
         * 隐藏一个内置元素。内置 key：
         *   'router-button'     页面导航按钮
         *   'menu-delete'       右键菜单：删除会话
         *   'menu-pro'          右键菜单：Pro 模式切换
         *   'menu-unreviewed'   右键菜单：无审查模式切换
         *   'menu-knowledge'    右键菜单：查看知识库
         *   'menu-project'      右键菜单：归入项目 / 移出项目
         *   'menu-export'       右键菜单：导出对话
         */
        hideBuiltin: function (key) {
            if (key) hiddenBuiltins[key] = true;
        },
        /** 供组件挂载时取一份被隐藏 key 的拷贝 */
        hiddenSnapshot: function () {
            return Object.assign({}, hiddenBuiltins);
        }
    };
})();

// 核心默认设置按钮以槽组件形式挂进 footer（key 'settings'）。
// 页面（角色/世界）用同名 key 注册自己的按钮即可「覆盖」，无需 hideBuiltin。
if (typeof SettingsButton !== 'undefined') {
    ChatSidebarPlugins.registerSlot('sidebar-footer', SettingsButton, 0, 'settings');
}

// 核心默认刷新按钮（key 'refresh'）：与设置按钮并列，点击刷新会话列表。
// 页面用同名 key 注册自己的按钮即可「覆盖」。
if (typeof RefreshButton !== 'undefined') {
    ChatSidebarPlugins.registerSlot('sidebar-footer', RefreshButton, 1, 'refresh');
}

const ChatSidebar = {
    name: 'ChatSidebar',

    template: `
    <div class="app-sidebar"
         :class="{ 'mobile-open': sidebarOpen, 'collapsed': collapsed }"
         :style="{backgroundColor: mainColor}">
        <button class="sidebar-new-chat-button"
                :disabled="isNewSession || sessionSelectLoading"
                @click="createSession">
            <i data-lucide="square-plus"></i>
            <span>{{ isTempMode ? '新临时对话' : '新对话' }}</span>
        </button>
        <div v-if="showTempSwitch" class="sidebar-temp-bar">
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
        </div>
        <div class="sidebar-session-list"
             ref="sessionList"
             v-infinite-scroll="loadMore">
            <div v-if="sessions.length === 0" class="sidebar-empty">{{ isTempMode ? '暂无临时对话' : '暂无对话' }}</div>
            <!-- 分组已拍平成一维行数组，方便统一渲染 -->
            <div v-for="row in sessionRows"
                 :key="row.key"
                 :class="row.kind === 'divider'
                     ? 'sidebar-session-divider'
                     : ['sidebar-session-item', { pro: row.session.enablePro, unreviewed: row.session.unreviewed, active: currentSession.id === row.session.id, disabled: sessionSelectLoading }]"
                 @click="row.kind === 'item' && selectSession(row.session)"
                 :data-own-menu="row.kind === 'item' ? '' : null"
                 @contextmenu.prevent="row.kind === 'item' && showContextMenu($event, row.session)">
                <span v-if="row.kind === 'divider'" class="sidebar-session-divider-label">{{ row.label }}</span>
                <template v-else>
                    <span v-if="sessionProject(row.session)"
                          class="sidebar-session-project"
                          :style="{ backgroundColor: sessionProjectColor(row.session) }"
                          :title="'项目：' + sessionProject(row.session).name"></span>
                    <span class="sidebar-session-name">{{ row.session.name }}</span>
                    <span v-if="sessionTokenTotal(row.session) != null"
                          class="sidebar-session-tokens"
                          title="本会话累计 token 消耗">{{ formatTokens(sessionTokenTotal(row.session)) }}</span>
                </template>
            </div>
            <div v-if="sessionsLoadingMore" class="sidebar-loading-more">加载中…</div>
        </div>
        <!-- 右键上下文菜单 -->
        <div v-if="contextMenu.visible"
             class="session-context-menu"
             :style="{ left: contextMenu.x + 'px', top: contextMenu.y + 'px' }"
             @click.stop>
            <div v-if="contextMenu.session && contextMenu.session.type === 'temp'"
                 class="session-context-menu-item"
                 @click="promoteSession(contextMenu.session)">
                <i data-lucide="arrow-up-right" style="width: 16px; height: 16px;"></i>
                <span>转为正式会话</span>
            </div>
            <div v-if="!isHidden('menu-delete')" class="session-context-menu-item" @click="deleteSession(contextMenu.session)">
                <i data-lucide="trash-2" style="width: 16px; height: 16px;"></i>
                <span>删除会话</span>
            </div>
            <div v-if="!isHidden('menu-pro')" class="session-context-menu-item" @click="toggleProMode(contextMenu.session)">
                <i data-lucide="zap" style="width: 16px; height: 16px;"></i>
                <span>{{ contextMenu.session.enablePro ? '当前：高级' : '当前：普通' }}</span>
            </div>
            <div v-if="!isHidden('menu-unreviewed')" class="session-context-menu-item" @click="toggleUnreviewed(contextMenu.session)">
                <i data-lucide="shield-off" style="width: 16px; height: 16px;"></i>
                <span>{{ contextMenu.session.unreviewed ? '当前：无审查' : '当前：审查中' }}</span>
            </div>
            <div v-if="!isHidden('menu-knowledge')" class="session-context-menu-item" @click="openSessionKnowledge(contextMenu.session)">
                <i data-lucide="database" style="width: 16px; height: 16px;"></i>
                <span>查看知识库</span>
            </div>
            <!-- 归入项目：悬停向右展开项目子菜单（临时会话不归属项目） -->
            <div v-if="!isHidden('menu-project') && (!contextMenu.session || contextMenu.session.type !== 'temp')"
                 class="session-context-menu-item has-submenu"
                 @mouseenter="openProjectSub"
                 @mouseleave="scheduleCloseProjectSub">
                <i data-lucide="layers" style="width: 16px; height: 16px;"></i>
                <span>归入项目</span>
                <i data-lucide="chevron-right" class="session-context-menu-arrow"></i>
                <div v-if="projectSub.visible" class="session-context-submenu">
                    <div v-if="projectList.length === 0" class="session-context-submenu-empty">
                        还没有项目<br>去导航轨「项目」里新建
                    </div>
                    <div v-for="p in projectList"
                         :key="p.id"
                         class="session-context-submenu-item"
                         :class="{ 'is-current': sessionProjectId(contextMenu.session) === p.id }"
                         @click="attachToProject(contextMenu.session, p)">
                        <span class="session-context-submenu-bar" :style="{ backgroundColor: projectColorOf(p) }"></span>
                        <span class="session-context-submenu-name">{{ p.name }}</span>
                        <i v-if="sessionProjectId(contextMenu.session) === p.id"
                           data-lucide="check"
                           class="session-context-submenu-check"></i>
                    </div>
                </div>
            </div>
            <!-- 移出项目：只在会话已有归属时出现（临时会话不归属项目） -->
            <div v-if="!isHidden('menu-project') && (!contextMenu.session || contextMenu.session.type !== 'temp') && sessionProject(contextMenu.session)"
                 class="session-context-menu-item"
                 @click="detachFromProject(contextMenu.session)">
                <i data-lucide="layers" style="width: 16px; height: 16px;"></i>
                <span>移出项目</span>
            </div>
            <div v-if="!isHidden('menu-export')" class="session-context-menu-item" @click="exportSession(contextMenu.session)">
                <i data-lucide="download" style="width: 16px; height: 16px;"></i>
                <span>导出对话</span>
            </div>
        </div>
        <div class="sidebar-footer">
            <div class="sidebar-footer-left">
                <!-- footer 插件槽（锚点 'sidebar-footer'；核心默认设置按钮 key 'settings'，
                     页面可用同名 key 覆盖，插件可放自己的按钮） -->
                <component v-for="(slot, si) in footerSlots"
                           :key="'sidebar-footer-' + si"
                           :is="slot.component"></component>
                <button v-if="!isHidden('router-button')" class="sidebar-icon-btn" @click="goRouter" title="页面导航">
                    <i data-lucide="layout-grid"></i>
                </button>
            </div>
        </div>
    </div>
    <!-- 移动端侧边栏遮罩 -->
    <div class="sidebar-overlay" :class="{ visible: sidebarOpen }" @click="closeSidebar"></div>

    <!-- 通用确认弹窗 -->
    <confirm-dialog ref="confirmDialog"></confirm-dialog>

    <!-- 会话知识库查看对话框（样式参考 settings 的知识条目管理） -->
    <el-dialog v-model="sessionKnowledgeDialog" title="" width="800px"
               class="session-knowledge-dialog" :close-on-click-modal="false" destroy-on-close>
        <template #header>
            <div class="dialog-header-wrap">
                <i data-lucide="database" style="width:20px;height:20px"></i>
                <span>会话知识库</span>
                <span style="font-size:13px;font-weight:400;color:var(--text-secondary)">
                    {{ sessionKnowledgeSession ? ' · ' + sessionKnowledgeSession.name : '' }}
                </span>
            </div>
        </template>
        <div v-if="sessionKnowledgeLoading" style="text-align:center;padding:40px;color:#909399">加载中...</div>
        <div v-else-if="sessionKnowledgeList.length === 0" style="text-align:center;padding:40px;color:#909399">该会话暂无注入的知识库内容</div>
        <div v-else class="entry-list">
            <div v-for="item in sessionKnowledgeList" :key="item.id" class="entry-item">
                <div class="entry-item-body">
                    <div class="entry-item-title">{{ item.intro }}</div>
                    <div class="entry-item-content">{{ item.content }}</div>
                    <div class="entry-item-time">{{ (item.createTime || '').replace('T', ' ') }}</div>
                </div>
                <div class="entry-item-actions">
                    <button type="button" class="entry-action-btn delete" @click="removeSessionKnowledgeItem(item)" title="从会话移除">
                        <i data-lucide="trash-2" style="width:15px;height:15px"></i>
                    </button>
                </div>
            </div>
        </div>
        <template #footer>
            <div class="dialog-footer">
                <button type="button" class="dialog-btn dialog-btn-cancel" @click="sessionKnowledgeDialog = false">关闭</button>
            </div>
        </template>
    </el-dialog>`,

    props: {
        collapsed: { type: Boolean, default: false }
    },

    emits: ['toggle-collapsed'],

    inject: {
        appSettings: { default: null },
        // 可选注入：未提供时降级为 null
        sessionStore: { default: null },
        wsBus: { default: null }
    },

    data: function () {
        return {
            sidebarOpen: false,
            /** 被插件隐藏的内置元素 key 集合 */
            hiddenBuiltins: ChatSidebarPlugins.hiddenSnapshot(),
            /** footer 插件槽（锚点 'sidebar-footer'） */
            footerSlots: ChatSidebarPlugins.snapshot('sidebar-footer'),
            /** 提供者版本号：运行期注册/注销 provider 后由 forceRefresh 递增，驱动相关计算属性重算 */
            providerVersion: 0,
            contextMenu: {
                visible: false,
                x: 0,
                y: 0,
                session: null
            },
            /** 「归入项目」子菜单开合（悬停展开，离开后延迟收起） */
            projectSub: { visible: false },
            /** 会话知识库查看对话框 */
            sessionKnowledgeDialog: false,
            sessionKnowledgeList: [],
            sessionKnowledgeSession: null,
            sessionKnowledgeLoading: false
        };
    },

    mounted: function () {
        var self = this;
        var provider = ChatSidebarPlugins.getProvider();
        if (provider && typeof provider.refresh === 'function') {
            Promise.resolve(provider.refresh()).finally(function () { self.ensureScrollable(); });
        } else if (this.sessionStore) {
            this.sessionStore.refreshSessions().finally(function () { self.ensureScrollable(); });
        }
        // 兄弟组件（message-topbar）/ store 经 WsBus 本地事件驱动侧边栏开合
        if (this.wsBus) {
            this._unsubSidebarToggle = this.wsBus.on('sidebar:toggle', function () { self.toggle(); });
            this._unsubSidebarClose = this.wsBus.on('sidebar:close', function () { self.close(); });
        }
        // Ctrl+Alt+N：新建对话（已是新对话时忽略）
        this._onGlobalKeydown = function (e) {
            if ((e.ctrlKey || e.metaKey) && e.altKey && !e.shiftKey && (e.key === 'n' || e.key === 'N')) {
                e.preventDefault();
                if (self.isNewSession) return;
                self.createSession();
            }
        };
        window.addEventListener('keydown', this._onGlobalKeydown);
    },

    beforeUnmount: function () {
        if (this._onGlobalKeydown) {
            window.removeEventListener('keydown', this._onGlobalKeydown);
            this._onGlobalKeydown = null;
        }
        if (this._unsubSidebarToggle) { this._unsubSidebarToggle(); this._unsubSidebarToggle = null; }
        if (this._unsubSidebarClose) { this._unsubSidebarClose(); this._unsubSidebarClose = null; }
    },

    methods: {
        /** 某内置元素是否被插件隐藏（key 见文件顶部 ChatSidebarPlugins 说明） */
        isHidden: function (key) {
            return !!this.hiddenBuiltins[key];
        },

        /* ---- 公开方法 ---- */

        /**
         * 切换侧边栏：桌面端折叠/展开，移动端滑出抽屉
         */
        toggle: function () {
            if (window.innerWidth >= 769) {
                this.$emit('toggle-collapsed');
            } else {
                this.sidebarOpen = !this.sidebarOpen;
            }
        },

        /**
         * 关闭侧边栏（移动端抽屉 + 桌面端折叠通用）
         */
        close: function () {
            this.sidebarOpen = false;
        },

        /**
         * 强制刷新会话列表：供插件在「运行期」注册/注销 provider 后调用（启动期注册无需调用）。
         * 递增版本号驱动计算属性重算，并按当前 provider / store 重新拉取数据。
         */
        forceRefresh: function () {
            var self = this;
            this.providerVersion++;
            this.$nextTick(function () {
                var provider = ChatSidebarPlugins.getProvider();
                if (provider && typeof provider.refresh === 'function') {
                    Promise.resolve(provider.refresh()).finally(function () { self.ensureScrollable(); });
                } else if (self.sessionStore) {
                    self.sessionStore.refreshSessions().finally(function () { self.ensureScrollable(); });
                }
            });
        },

        /**
         * 跳转到页面导航（router）
         */
        goRouter: function () {
            window.location.href = API.BASE_PATH + 'router.html';
        },

        /** 点击会话：切换当前会话（插件优先，回退 store；加载中直接忽略） */
        selectSession: function (session) {
            if (this.sessionSelectLoading) return;
            if (this.sessionProvider && typeof this.sessionProvider.selectSession === 'function') {
                this.sessionProvider.selectSession(session);
            } else if (this.sessionStore) {
                this.sessionStore.selectSession(session);
            }
        },

        /** 点击"新对话"（插件优先，回退 store；加载中直接忽略） */
        createSession: function () {
            if (this.sessionSelectLoading) return;
            if (this.sessionProvider && typeof this.sessionProvider.createSession === 'function') {
                this.sessionProvider.createSession();
            } else if (this.sessionStore) {
                this.sessionStore.createSession();
            }
        },

        /** 切换「正式对话 ↔ 临时对话」侧边栏视图 */
        toggleTempView: function () {
            var self = this;
            if (this.sessionSelectLoading || !this.sessionStore) return;
            var nextMode = this.isTempMode ? 'chat' : 'temp';
            Promise.resolve(this.sessionStore.setSessionListMode(nextMode))
                .finally(function () { self.ensureScrollable(); });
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

        /** 将单条临时会话转为正式会话 */
        promoteSession: function (session) {
            this.closeContextMenu();
            if (!session || !session.id || !this.sessionStore) return;
            this.sessionStore.promoteSession(session);
        },

        /**
         * 触底加载更早一页（由 v-infinite-scroll 指令触发；插件优先，回退 store） */
        loadMore: function () {
            // 返回 Promise 以便指令在请求期间上锁，避免重复触发
            if (this.sessionProvider && typeof this.sessionProvider.loadMore === 'function') {
                return Promise.resolve(this.sessionProvider.loadMore());
            }
            if (!this.sessionStore) return Promise.resolve();
            return this.sessionStore.loadMoreSessions();
        },

        /**
         * 列表不足一屏（容器还没出现滚动条）时自动续拉，直到填满可滚动或没有更多。
         */
        ensureScrollable: function () {
            const self = this;
            if (!this.sessionsHasMore || this.sessionsLoadingMore) return;
            this.$nextTick(function () {
                const el = self.$refs.sessionList;
                // 容器不可见/无高度（折叠、抽屉收起）时不自动补页
                if (!el || !el.clientHeight || self.sessionsLoadingMore || !self.sessionsHasMore) return;
                if (el.scrollHeight - el.clientHeight < 24) {
                    self.loadMore();
                }
            });
        },

        /* ---- 内部方法 ---- */

        /**
         * 关闭移动端抽屉（由遮罩点击触发）
         */
        closeSidebar: function () {
            this.sidebarOpen = false;
        },

        /**
         * 显示会话右键上下文菜单
         */
        showContextMenu: function (event, session) {
            this.contextMenu.visible = true;
            this.contextMenu.x = event.clientX;
            this.contextMenu.y = event.clientY;
            this.contextMenu.session = session;
            // 每次重开菜单都收起子菜单，避免上一次的展开状态残留
            this.projectSub.visible = false;
            var self = this;
            this.$nextTick(function () {
                document.addEventListener('click', self.closeContextMenu);
            });
        },

        /**
         * 删除会话：弹出确认框 → 委托 store 调接口并从列表移除
         */
        deleteSession: function (session) {
            var self = this;
            self.closeContextMenu();
            this.$refs.confirmDialog.show({
                title: '删除确认',
                message: '确定要删除会话 "' + session.name + '" 吗？此操作不可恢复。',
                confirmText: '删除',
                cancelText: '取消',
                type: 'warning'
            }).then(function () {
                if (self.sessionProvider && typeof self.sessionProvider.deleteSession === 'function') {
                    self.sessionProvider.deleteSession(session);
                } else if (self.sessionStore) {
                    self.sessionStore.deleteSession(session);
                }
            }).catch(function () { /* 用户取消 */ });
        },

        /* ---- 导出对话（后端生成文件，前端触发下载） ---- */

        /**
         * 导出会话对话记录：调用后端 /message/export 拉取生成文件，前端触发浏览器下载
         * @param {object} session - 要导出的会话对象
         */
        exportSession: async function (session) {
            var self = this;
            self.closeContextMenu();
            if (!session || !session.id) {
                ElementPlus.ElMessage.warning('请先选择一个会话');
                return;
            }
            var url = API.BASE_PATH + 'message/export?sessionId=' + encodeURIComponent(session.id) + '&format=markdown';
            try {
                var response = await fetch(url);
                if (!response.ok) {
                    var err = null;
                    try { err = await response.json(); } catch (e) { /* 非 JSON 错误体 */ }
                    ElementPlus.ElMessage.error((err && err.message) || '导出失败');
                    return;
                }
                var blob = await response.blob();
                var downloadUrl = URL.createObjectURL(blob);
                var a = document.createElement('a');
                a.href = downloadUrl;
                a.download = self.sanitizeExportName(session.name || '对话') + '_' + self.formatExportStamp(new Date()) + '.md';
                document.body.appendChild(a);
                a.click();
                document.body.removeChild(a);
                URL.revokeObjectURL(downloadUrl);
                ElementPlus.ElMessage.success('已导出');
            } catch (error) {
                ElementPlus.ElMessage.error('网络请求失败，请检查网络连接');
                console.error('导出会话失败:', error);
            }
        },

        /**
         * 清洗导出文件名中的非法字符
         */
        sanitizeExportName: function (name) {
            return String(name).replace(/[\\/:*?"<>|\r\n]+/g, '_').trim();
        },

        /**
         * 生成导出文件名时间戳：yyyyMMdd_HHmmss
         */
        formatExportStamp: function (date) {
            var p = function (n) { return String(n).padStart(2, '0'); };
            return date.getFullYear() + p(date.getMonth() + 1) + p(date.getDate())
                + '_' + p(date.getHours()) + p(date.getMinutes()) + p(date.getSeconds());
        },

        /**
         * 把分组键 yyyy-MM-dd 转成展示文案：今天 / 昨天 / 前天 / M月D日 / YYYY年M月D日
         */
        formatDayLabel: function (key) {
            if (!key || key === 'unknown') return '更早';
            var parts = key.split('-');
            if (parts.length !== 3) return key;
            var year = Number(parts[0]);
            var month = Number(parts[1]);
            var day = Number(parts[2]);
            var target = new Date(year, month - 1, day);
            if (isNaN(target.getTime())) return key;
            var now = new Date();
            var today = new Date(now.getFullYear(), now.getMonth(), now.getDate());
            var diffDays = Math.round((today - target) / 86400000);
            if (diffDays === 0) return '今天';
            if (diffDays === 1) return '昨天';
            if (diffDays === 2) return '前天';
            if (year === now.getFullYear()) return month + '月' + day + '日';
            return year + '年' + month + '月' + day + '日';
        },

        /** 会话累计 token（来自 extension.chat_total_tokens，无则返回 null） */
        sessionTokenTotal: function (session) {
            var extension = session && session.extension;
            if (!extension || typeof extension !== 'object') return null;
            var total = extension.chat_total_tokens;
            return total == null ? null : total;
        },

        /** token 数字压缩：1234 -> 1.2k，1048576 -> 1.0M */
        formatTokens: function (n) {
            if (n == null || isNaN(n)) return '-';
            n = Number(n);
            if (n < 1000) return String(n);
            if (n < 1000000) return (n / 1000).toFixed(n < 10000 ? 1 : 0) + 'k';
            return (n / 1000000).toFixed(1) + 'M';
        },

        /**
         * 切换会话的 Pro 模式（普通 ↔ 高级），直接切换无需确认（委托 store）
         */
        toggleProMode: function (session) {
            this.closeContextMenu();
            if (this.sessionProvider && typeof this.sessionProvider.toggleProMode === 'function') {
                this.sessionProvider.toggleProMode(session);
            } else if (this.sessionStore) {
                this.sessionStore.toggleSessionPro(session);
            }
        },

        /**
         * 切换会话的无审查模式（审查中 ↔ 无审查）。
         * 开启（进入无审查）时先弹确认框，提示将关闭该会话所有工具确认与 AI 危险审查，防止误触；关闭直接切换。
         */
        toggleUnreviewed: function (session) {
            var self = this;
            self.closeContextMenu();
            var provider = self.sessionProvider;
            var useProvider = provider && typeof provider.toggleUnreviewed === 'function';
            if (!useProvider && !self.sessionStore) return;
            var apply = function () {
                if (useProvider) provider.toggleUnreviewed(session);
                else self.sessionStore.toggleSessionUnreviewed(session);
            };
            var enabling = !session.unreviewed;
            if (!enabling) {
                // 关闭无审查：直接切换
                apply();
                return;
            }
            // 开启无审查：先弹确认，防止误触
            this.$refs.confirmDialog.show({
                title: '无审查模式确认',
                message: '开启后该会话内所有工具操作（文件写入/删除、命令执行、文件下载、联网探索等）将不再弹确认，也不做 AI 危险审查。请谨慎操作，确定开启吗？',
                confirmText: '开启',
                cancelText: '取消',
                type: 'warning'
            }).then(function () {
                apply();
            }).catch(function () { /* 用户取消 */ });
        },

        /**
         * 查看会话已注入的知识库条目：弹出知识库对话框
         */
        openSessionKnowledge: function (session) {
            this.closeContextMenu();
            this.sessionKnowledgeSession = session;
            this.sessionKnowledgeList = [];
            this.sessionKnowledgeDialog = true;
            // 对话框内容挂载后手动刷新 lucide 图标（与 settings 打开弹窗的做法一致）
            this.$nextTick(function () { lucide.createIcons(); });
            this.loadSessionKnowledge();
        },

        /**
         * 加载当前查看会话的已注入知识条目
         */
        loadSessionKnowledge: async function () {
            if (!this.sessionKnowledgeSession) return;
            this.sessionKnowledgeLoading = true;
            try {
                var result = await API.knowledge.sessionList(this.sessionKnowledgeSession.id);
                this.sessionKnowledgeList = (result.status === 200 && result.data) ? result.data : [];
            } catch (error) {
                console.error('获取会话知识库失败:', error);
                this.sessionKnowledgeList = [];
            } finally {
                this.sessionKnowledgeLoading = false;
                // 列表 v-else 渲染完成后刷新 lucide 图标
                this.$nextTick(function () { lucide.createIcons(); });
            }
        },

        /**
         * 从会话中移除一条知识条目（不影响知识条目本身），复用项目通用确认弹窗
         */
        removeSessionKnowledgeItem: function (item) {
            var self = this;
            var session = this.sessionKnowledgeSession;
            if (!session) return;
            this.$refs.confirmDialog.show({
                title: '移除确认',
                message: '确定从该会话移除知识条目「' + item.intro + '」吗？',
                confirmText: '移除',
                cancelText: '取消',
                type: 'warning'
            }).then(async function () {
                try {
                    var result = await API.knowledge.sessionRemove(session.id, item.id);
                    if (result.status === 200) {
                        ElementPlus.ElMessage.success('已移除');
                        await self.loadSessionKnowledge();
                    } else {
                        ElementPlus.ElMessage.error(result.message || '移除失败');
                    }
                } catch (error) {
                    ElementPlus.ElMessage.error('网络请求失败，请检查网络连接');
                    console.error('移除会话知识失败:', error);
                }
            }).catch(function () { /* 用户取消 */ });
        },

        /* ---- 项目：会话归入 / 移出（归属写在会话 extension 的 chat_project_id 上） ---- */

        /** 会话所属项目对象（无 store / 未归属时返回 null） */
        sessionProject: function (session) {
            if (!this.sessionStore || typeof this.sessionStore.projectOf !== 'function') return null;
            return this.sessionStore.projectOf(session);
        },

        /** 会话所属项目 id（子菜单里打勾用） */
        sessionProjectId: function (session) {
            if (!this.sessionStore || typeof this.sessionStore.projectIdOf !== 'function') return null;
            return this.sessionStore.projectIdOf(session);
        },

        /** 会话行竖色条的颜色 */
        sessionProjectColor: function (session) {
            return ProjectColor.of(this.sessionProject(session));
        },

        /**
         * 子菜单里项目色条的取色。
         * 模板里不能直接写 ProjectColor.of(...)：编译后的渲染函数会把没在组件上注册的标识符
         * 当成 _ctx.ProjectColor 去取，取到 undefined 就直接抛错，Vue 会把整棵侧边栏卸载掉。
         * 统一走这个方法，全局变量在 JS 里访问是正常的。
         */
        projectColorOf: function (project) {
            return ProjectColor.of(project);
        },

        openProjectSub: function () {
            clearTimeout(this._projectSubTimer);
            this.projectSub.visible = true;
        },

        /** 鼠标离开时延迟收起：留出从菜单项移进子菜单的那段路径 */
        scheduleCloseProjectSub: function () {
            var self = this;
            clearTimeout(this._projectSubTimer);
            this._projectSubTimer = setTimeout(function () {
                self.projectSub.visible = false;
            }, 200);
        },

        /** 把会话归入项目 */
        attachToProject: async function (session, project) {
            this.closeContextMenu();
            if (!session || !session.id || !project) return;
            if (!this.sessionStore || typeof this.sessionStore.attachToProject !== 'function') {
                if (window.SbToast) window.SbToast.warning('当前页面不支持归入项目');
                return;
            }
            await this.sessionStore.attachToProject(session, project.id);
        },

        /** 把会话移出项目 */
        detachFromProject: async function (session) {
            this.closeContextMenu();
            if (!session || !session.id) return;
            if (!this.sessionStore || typeof this.sessionStore.detachFromProject !== 'function') {
                if (window.SbToast) window.SbToast.warning('当前页面不支持移出项目');
                return;
            }
            await this.sessionStore.detachFromProject(session);
        },

        /**
         * 关闭右键上下文菜单
         */
        closeContextMenu: function () {
            this.contextMenu.visible = false;
            this.contextMenu.session = null;
            this.projectSub.visible = false;
            clearTimeout(this._projectSubTimer);
            document.removeEventListener('click', this.closeContextMenu);
        }
    },

    computed: {
        mainColor: function () {
            if (this.appSettings && this.appSettings.mainColor) return this.appSettings.mainColor;
            return 'lightsalmon';
        },
        /** 当前生效的会话列表提供者：插件优先，未注册则回退 store 适配器 */
        sessionProvider: function () {
            void this.providerVersion; // 显式依赖版本号，便于运行期注册后经 forceRefresh 触发重算
            return ChatSidebarPlugins.getProvider();
        },
        // 以下优先取自插件 provider；无 provider 时回退 SessionStore
        // （store 未注入时降级为空/默认，保证插件页不报错）
        sessions: function () {
            if (this.sessionProvider) return this.sessionProvider.sessions() || [];
            return this.sessionStore ? this.sessionStore.sessions : [];
        },
        /** 项目列表（右键菜单「归入项目」子菜单用），按名字排序 */
        projectList: function () {
            var map = (this.sessionStore && this.sessionStore.state && this.sessionStore.state.projectMap) || {};
            return Object.keys(map)
                .map(function (k) { return map[k]; })
                .sort(function (a, b) { return (a.name || '').localeCompare(b.name || ''); });
        },
        // 按天分组（updateTime 为 "yyyy-MM-dd HH:mm:ss"，列表已按时间倒序）
        sessionGroups: function () {
            var list = this.sessions || [];
            var groups = [];
            var current = null;
            for (var i = 0; i < list.length; i++) {
                var session = list[i];
                var key = (session.updateTime || '').slice(0, 10) || 'unknown';
                if (!current || current.key !== key) {
                    current = { key: key, label: this.formatDayLabel(key), sessions: [] };
                    groups.push(current);
                }
                current.sessions.push(session);
            }
            return groups;
        },
        /**
         * 把「日期分隔行 + 会话条目」拍平成一维行数组，供模板统一渲染。
         */
        sessionRows: function () {
            var rows = [];
            var groups = this.sessionGroups || [];
            for (var g = 0; g < groups.length; g++) {
                var group = groups[g];
                rows.push({ key: 'd:' + group.key, kind: 'divider', label: group.label });
                for (var s = 0; s < group.sessions.length; s++) {
                    rows.push({ key: group.sessions[s].id, kind: 'item', session: group.sessions[s] });
                }
            }
            return rows;
        },
        sessionsHasMore: function () {
            if (this.sessionProvider && typeof this.sessionProvider.hasMore === 'function') {
                return this.sessionProvider.hasMore();
            }
            return this.sessionStore ? this.sessionStore.sessionsHasMore : false;
        },
        sessionsLoadingMore: function () {
            if (this.sessionProvider && typeof this.sessionProvider.loadingMore === 'function') {
                return this.sessionProvider.loadingMore();
            }
            return this.sessionStore ? this.sessionStore.sessionsLoadingMore : false;
        },
        // 当前会话：优先取注入的 sessionStore，插件页无法注入时回退空对象
        currentSession: function () {
            if (this.sessionProvider && typeof this.sessionProvider.currentSession === 'function') {
                return this.sessionProvider.currentSession();
            }
            return this.sessionStore ? this.sessionStore.state.currentSession : {};
        },
        isNewSession: function () {
            return this.currentSession && !this.currentSession.id;
        },
        /** 当前侧边栏是否处于「临时对话」视图（插件页恒为 false） */
        isTempMode: function () {
            if (this.sessionProvider) return false;
            return this.sessionStore ? this.sessionStore.isTempMode : false;
        },
        /** 是否显示顶部「临时对话」切换栏（仅核心聊天页显示，插件页按 list-mode-toggle / provider 自动隐藏） */
        showTempSwitch: function () {
            return !this.sessionProvider && !!this.sessionStore && !this.isHidden('list-mode-toggle');
        },
        // 当前会话历史是否加载中：加载期间禁止切换会话 / 新建对话
        sessionSelectLoading: function () {
            return this.sessionStore ? this.sessionStore.sessionSelectLoading : false;
        }
    },

    watch: {
        // 列表长度变化（刷新/翻页）后确保容器可滚动
        'sessions.length': function () {
            this.ensureScrollable();
        }
    },

    /* ---- 图标刷新 ---- */
    updated: function () {
        if (typeof lucide !== 'undefined') {
            var self = this;
            this.$nextTick(function () { lucide.createIcons(); });
        }
    }
};
