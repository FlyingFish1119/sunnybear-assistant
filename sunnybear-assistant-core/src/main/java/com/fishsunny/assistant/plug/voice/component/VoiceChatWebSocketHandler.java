package com.fishsunny.assistant.plug.voice.component;

/*
 * @Usage 语音渠道对话处理器（参照 QQChatWebSocketHandler）：
 *        1. 复用完整主对话管道、记忆与知识库，在系统提示词后追加语音口语化规则；
 *        2. 从工具表摘除 question_tool（无屏幕场景不弹结构化表单，让 AI 直接用嘴反问）；
 *        3. 通过 ChatMessageRequestProvider 传递 plug.voice.unreviewed / enable-pro-model 配置；
 *        4. 按 plug.voice.disable-thinking 决定是否拷贝 AISettings 副本并强制关闭思考模式。
 *
 * @Project sunnybear-assistant-core
 * @Author FlyingFish-SunnyBear
 * @Date 2026/12/19
 */

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fishsunny.assistant.engine.protocol.project.entity.ChatSession;
import com.fishsunny.assistant.engine.tool.instance.flow.QuestionTool;
import com.fishsunny.assistant.plug.voice.config.VoiceOption;
import com.fishsunny.assistant.settings.AISettings;
import com.fishsunny.assistant.websocket.processor.ChatProcessor;
import com.fishsunny.assistant.websocket.processor.ServiceProcessor;
import com.fishsunny.assistant.websocket.processor.TempChatProcessor;
import com.fishsunny.assistant.websocket.provider.ChatProvider;
import com.fishsunny.assistant.websocket.provider.DefaultChatProviderFactory;
import com.fishsunny.assistant.websocket.request.ChatMessageRequestHandlerFactory;
import com.fishsunny.assistant.websocket.request.ChatMessageRequestProvider;
import com.fishsunny.assistant.websocket.ws.ChatWebSocketHandler;
import com.fishsunny.assistant.websocket.ws.SessionMessageBus;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.task.TaskExecutor;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;

@Slf4j
@Component("voiceChatWebSocketHandler")
public class VoiceChatWebSocketHandler extends ChatWebSocketHandler {

    /** 语音无屏幕渠道摘除的工具：结构化表单提问 */
    private static final Set<String> CHANNEL_EXCLUDED_TOOLS = Set.of(QuestionTool.NAME);

    private final VoiceOption voiceOption;

    public VoiceChatWebSocketHandler(ServiceProcessor serviceProcessor,
                                     TempChatProcessor tempChatProcessor,
                                     ChatProcessor chatProcessor,
                                     DefaultChatProviderFactory defaultChatProviderFactory,
                                     TaskExecutor chatAsyncExecutor,
                                     ObjectMapper objectMapper,
                                     SessionMessageBus sessionMessageBus,
                                     ChatMessageRequestHandlerFactory chatMessageRequestHandlerFactory,
                                     VoiceOption voiceOption) {
        super(serviceProcessor, tempChatProcessor, chatProcessor, defaultChatProviderFactory,
                chatAsyncExecutor, objectMapper, sessionMessageBus, chatMessageRequestHandlerFactory);
        this.voiceOption = voiceOption;
    }

    @Override
    public ChatMessageRequestProvider chatMessageRequestProvider() {
        return new ChatMessageRequestProvider()
                .setEnableProModel(voiceOption::isEnableProModel)
                .setSessionType(() -> ChatSession.TYPE_CHAT)
                .setUnreviewed(voiceOption::isUnreviewed);
    }

    @Override
    public ChatProvider chatToAiProvider(ChatSession chatSession) {
        ChatProvider provider = defaultChatProviderFactory.newProvider()
                .setToolProvider(context -> context.toolRegisters().stream()
                        .filter(register -> !CHANNEL_EXCLUDED_TOOLS.contains(register.getFunction().getName()))
                        .toList());

        if (voiceOption.isDisableThinking()) {
            Supplier<ChatProvider.Settings> defaultSettingsSupplier = provider.getSettingsSupplier();
            provider.setSettingsSupplier(() -> {
                ChatProvider.Settings origin = defaultSettingsSupplier.get();
                return new ChatProvider.Settings(
                        withoutThinking(origin.chat()),
                        withoutThinking(origin.chatPro()),
                        origin.assistant());
            });
        }

        String voicePrompt = voiceOption.getPrompt();
        if (!StringUtils.hasText(voicePrompt)) {
            return provider;
        }
        Function<ChatProvider.SystemProviderContext, String> defaultSystemProvider = provider.getSystemProvider();
        return provider.setSystemProvider(context -> defaultSystemProvider.apply(context) + "\n\n" + voicePrompt);
    }

    private static AISettings withoutThinking(AISettings origin) {
        if (origin == null) {
            return null;
        }
        return new AISettings().copy(origin).setThinking(false);
    }
}
