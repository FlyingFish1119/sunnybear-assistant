package com.fishsunny.assistant.plug.voice.service;

/*
 * @Usage 语音 → 对话引擎代理（参照 plug/qq/service/ChatWebSocketProxy）：
 *        1. 维护当前唯一一条语音 temp 会话 ID：有则 MODE_APPEND，无则 MODE_CREATE(sessionType="temp")；
 *        2. 强制开启 tts=true，通过伪造的 CapturingSession 截获 ###TTS_AUDIO### 帧直送本机扬声器队列；
 *        3. 截获 ###TOOL_ASK### 危险工具确认信号，交给上层做口头确认；
 *        4. 监听 ChatCancelRegistry：无论是语音喊停、HTTP 停止，还是网页端停止该 temp 会话，均同步打断本机播音。
 *
 * @Project sunnybear-assistant-core
 * @Author FlyingFish-SunnyBear
 * @Date 2026/12/19
 */

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fishsunny.assistant.constants.ControlSign;
import com.fishsunny.assistant.dto.ChatMessageRequest;
import com.fishsunny.assistant.dto.ToolAsk;
import com.fishsunny.assistant.engine.cancel.ChatCancelRegistry;
import com.fishsunny.assistant.engine.protocol.project.ChatResponse;
import com.fishsunny.assistant.engine.protocol.project.entity.ChatSession;
import com.fishsunny.assistant.engine.tts.TTSClient;
import com.fishsunny.assistant.engine.tts.TTSSettings;
import com.fishsunny.assistant.plug.voice.audio.AudioPlayerService;
import com.fishsunny.assistant.plug.voice.component.VoiceChatWebSocketHandler;
import com.fishsunny.assistant.websocket.ws.SessionMessageBus;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketExtension;
import org.springframework.web.socket.WebSocketMessage;
import org.springframework.web.socket.WebSocketSession;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.security.Principal;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

@Slf4j
@Component
public class VoiceChatProxy {

    private final VoiceChatWebSocketHandler handler;
    private final ObjectMapper objectMapper;
    private final ChatCancelRegistry cancelRegistry;
    private final SessionMessageBus sessionMessageBus;
    private final AudioPlayerService audioPlayer;
    private final TTSClient ttsClient;
    private final TTSSettings ttsSettings;

    /** 当前语音活跃的 temp 会话 ID；为 null 表示下一轮需新建 temp 会话 */
    private final AtomicReference<String> activeSessionId = new AtomicReference<>();
    /** 当前在途的伪装连接，便于外部打断 */
    private final AtomicReference<VoiceCapturingSession> currentTurn = new AtomicReference<>();

    public VoiceChatProxy(VoiceChatWebSocketHandler handler,
                          ObjectMapper objectMapper,
                          ChatCancelRegistry cancelRegistry,
                          SessionMessageBus sessionMessageBus,
                          AudioPlayerService audioPlayer,
                          TTSClient ttsClient,
                          TTSSettings ttsSettings) {
        this.handler = handler;
        this.objectMapper = objectMapper;
        this.cancelRegistry = cancelRegistry;
        this.sessionMessageBus = sessionMessageBus;
        this.audioPlayer = audioPlayer;
        this.ttsClient = ttsClient;
        this.ttsSettings = ttsSettings;

        // 双向联动：网页端或接口对当前语音 temp 会话点「停止」时，同步秒停本机扬声器
        this.cancelRegistry.addCancelListener(cancelledSessionId -> {
            String active = activeSessionId.get();
            if (active != null && active.equals(cancelledSessionId)) {
                log.info("检测到会话 [{}] 被中止，同步打断本机播音", cancelledSessionId);
                VoiceCapturingSession turn = currentTurn.get();
                if (turn != null) {
                    turn.markCancelled();
                }
                audioPlayer.interrupt();
            }
        });
    }

    public String getActiveSessionId() {
        return activeSessionId.get();
    }

    /** 清空活跃会话指针（下次发消息时新建一条 temp 会话） */
    public void resetSession() {
        activeSessionId.set(null);
    }

    /**
     * 立即中止当前语音轮次：停生成 + 停 TTS + 清空本机播音队列。
     */
    public void stopCurrentTurn() {
        VoiceCapturingSession turn = currentTurn.get();
        if (turn != null) {
            turn.markCancelled();
        }
        String sid = activeSessionId.get();
        if (StringUtils.hasText(sid)) {
            cancelRegistry.cancel(sid);
        }
        audioPlayer.interrupt();
        if (turn != null) {
            turn.releaseLatch();
        }
    }

    /**
     * 向本机扬声器直接朗读一句短提示语（用于口头确认询问、确认反馈、出错提示等）。
     * 走现有 TTSClient；TTS 未启用或合成失败时静默降级不抛异常。
     */
    public void speakShortPrompt(String text, boolean waitFinish) {
        if (!StringUtils.hasText(text) || ttsSettings == null || !Boolean.TRUE.equals(ttsSettings.getEnable())) {
            return;
        }
        try {
            byte[] bytes = ttsClient.synthesize(text);
            if (bytes != null && bytes.length > 0) {
                audioPlayer.enqueueBytes(bytes, ttsSettings.getFormat());
                if (waitFinish) {
                    audioPlayer.awaitIdle(30_000L);
                }
            }
        } catch (Exception e) {
            log.warn("合成语音短提示 [{}] 失败: {}", text, e.getMessage());
        }
    }

    /**
     * 发起一轮完整的 Agent + TTS 对话：
     * - 有活跃会话则 APPEND，否则 CREATE 新 temp 会话；
     * - 逐句音频自动送入 AudioPlayerService 播放；
     * - 阻塞直到本轮生成结束且本机播音播完（或被打断）。
     */
    public void chat(String userText, Consumer<ToolAsk> onToolAsk) throws Exception {
        if (!StringUtils.hasText(userText)) {
            return;
        }
        String existingSessionId = activeSessionId.get();
        ChatMessageRequest request = new ChatMessageRequest()
                .setContent(userText)
                .setTts(true);

        if (StringUtils.hasText(existingSessionId)) {
            request.setMode(ChatMessageRequest.MODE_APPEND)
                    .setSessionId(existingSessionId);
        } else {
            request.setMode(ChatMessageRequest.MODE_CREATE)
                    .setSessionType(ChatSession.TYPE_TEMP);
        }

        VoiceCapturingSession session = new VoiceCapturingSession(
                "voice-" + UUID.randomUUID(),
                objectMapper,
                audioPlayer,
                ttsSettings,
                onToolAsk,
                activeSessionId
        );
        currentTurn.set(session);

        try {
            String payload = objectMapper.writeValueAsString(request);
            handler.processMessage(session, new TextMessage(payload));

            boolean finished = session.awaitCompletion(600, TimeUnit.SECONDS);
            if (!finished && !session.isCancelled()) {
                log.warn("语音对话超时: sessionId={}", activeSessionId.get());
                stopCurrentTurn();
                speakShortPrompt("处理超时了，请稍后再试。", true);
            } else if (!session.isCancelled()) {
                // 等待队列里最后一句语音自然播完（若期间被打断，interrupt 会立即唤醒 awaitIdle）
                audioPlayer.awaitIdle(120_000L);
            }
        } finally {
            currentTurn.compareAndSet(session, null);
            String sid = session.getCapturedSessionId();
            if (StringUtils.hasText(sid)) {
                sessionMessageBus.unsubscribe(sid, session);
            }
        }
    }

    // ==================== Capturing WebSocket Session ====================

    private static class VoiceCapturingSession implements WebSocketSession {

        private final String id;
        private final ObjectMapper objectMapper;
        private final AudioPlayerService audioPlayer;
        private final TTSSettings ttsSettings;
        private final Consumer<ToolAsk> onToolAsk;
        private final AtomicReference<String> activeSessionIdRef;

        private final CountDownLatch latch = new CountDownLatch(1);
        private final AtomicBoolean cancelled = new AtomicBoolean(false);
        private final Map<String, Object> attrs = new HashMap<>();

        private volatile String capturedSessionId;

        VoiceCapturingSession(String id,
                              ObjectMapper objectMapper,
                              AudioPlayerService audioPlayer,
                              TTSSettings ttsSettings,
                              Consumer<ToolAsk> onToolAsk,
                              AtomicReference<String> activeSessionIdRef) {
            this.id = id;
            this.objectMapper = objectMapper;
            this.audioPlayer = audioPlayer;
            this.ttsSettings = ttsSettings;
            this.onToolAsk = onToolAsk;
            this.activeSessionIdRef = activeSessionIdRef;
        }

        String getCapturedSessionId() {
            return capturedSessionId;
        }

        boolean isCancelled() {
            return cancelled.get();
        }

        void markCancelled() {
            cancelled.set(true);
        }

        void releaseLatch() {
            latch.countDown();
        }

        boolean awaitCompletion(long timeout, TimeUnit unit) throws InterruptedException {
            return latch.await(timeout, unit);
        }

        @Override
        public void sendMessage(WebSocketMessage<?> message) throws IOException {
            if (!(message.getPayload() instanceof String payload) || payload.isEmpty()) {
                return;
            }

            if (payload.startsWith(ControlSign.SIGN_START)) {
                String sid = payload.substring(ControlSign.SIGN_START.length());
                capturedSessionId = sid;
                activeSessionIdRef.set(sid);
                return;
            }

            if (payload.startsWith(ControlSign.SIGN_END)) {
                latch.countDown();
                return;
            }

            if (payload.startsWith(ControlSign.SIGN_TTS_AUDIO)) {
                if (cancelled.get()) {
                    return;
                }
                try {
                    JsonNode node = objectMapper.readTree(payload.substring(ControlSign.SIGN_TTS_AUDIO.length()));
                    String audioB64 = node.path("audio").asText(null);
                    String format = node.path("format").asText(
                            ttsSettings != null ? ttsSettings.getFormat() : "mp3");
                    if (StringUtils.hasText(audioB64)) {
                        audioPlayer.enqueueBase64(audioB64, format);
                    }
                } catch (Exception e) {
                    log.warn("解析语音通道 TTS 音频帧失败: {}", e.getMessage());
                }
                return;
            }

            if (payload.startsWith(ControlSign.SIGN_TOOL_ASK)) {
                if (cancelled.get() || onToolAsk == null) {
                    return;
                }
                try {
                    ToolAsk ask = objectMapper.readValue(
                            payload.substring(ControlSign.SIGN_TOOL_ASK.length()), ToolAsk.class);
                    onToolAsk.accept(ask);
                } catch (Exception e) {
                    log.warn("解析语音通道 TOOL_ASK 信号失败: {}", e.getMessage());
                }
                return;
            }

            // 其它控制信号直接跳过，仅额外检查 ChatResponse.STATUS_ERROR 以避免异常时死等 latch
            if (payload.startsWith("###")) {
                return;
            }
            try {
                ChatResponse resp = objectMapper.readValue(payload, ChatResponse.class);
                if (ChatResponse.STATUS_ERROR.equals(resp.getStatus())) {
                    log.warn("语音对话收到错误响应: {}", payload);
                    // 若之前保存的活跃会话已失效（如被手动删库），下次自动重开新 temp 会话
                    if (capturedSessionId == null) {
                        activeSessionIdRef.set(null);
                    }
                    latch.countDown();
                }
            } catch (Exception ignored) {
            }
        }

        @Override public String getId() { return id; }
        @Override public boolean isOpen() { return true; }
        @Override public URI getUri() { return null; }
        @Override public HttpHeaders getHandshakeHeaders() { return new HttpHeaders(); }
        @Override public Map<String, Object> getAttributes() { return attrs; }
        @Override public Principal getPrincipal() { return null; }
        @Override public InetSocketAddress getLocalAddress() { return null; }
        @Override public InetSocketAddress getRemoteAddress() { return null; }
        @Override public String getAcceptedProtocol() { return null; }
        @Override public void setTextMessageSizeLimit(int limit) {}
        @Override public int getTextMessageSizeLimit() { return 0; }
        @Override public void setBinaryMessageSizeLimit(int limit) {}
        @Override public int getBinaryMessageSizeLimit() { return 0; }
        @Override public List<WebSocketExtension> getExtensions() { return Collections.emptyList(); }
        @Override public void close() {}
        @Override public void close(CloseStatus status) {}
    }
}
