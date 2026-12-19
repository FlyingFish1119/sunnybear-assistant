package com.fishsunny.assistant.websocket.ws;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fishsunny.assistant.constants.ControlSign;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketExtension;
import org.springframework.web.socket.WebSocketMessage;
import org.springframework.web.socket.WebSocketSession;

import java.net.InetSocketAddress;
import java.net.URI;
import java.security.Principal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 断线/切会话重放（replayMessage）与 SessionMessageBus.active 状态联动测试。
 */
class ChatWebSocketReplayTest {

    /** 最小可记录发送帧的假 WebSocketSession */
    private static class RecordingWebSocketSession implements WebSocketSession {
        private final String id;
        final List<String> sent = new ArrayList<>();

        RecordingWebSocketSession(String id) {
            this.id = id;
        }

        @Override
        public String getId() {
            return id;
        }

        @Override
        public void sendMessage(WebSocketMessage<?> message) {
            if (message instanceof TextMessage text) {
                sent.add(text.getPayload());
            }
        }

        @Override public URI getUri() { return null; }
        @Override public HttpHeaders getHandshakeHeaders() { return HttpHeaders.EMPTY; }
        @Override public Map<String, Object> getAttributes() { return Map.of(); }
        @Override public Principal getPrincipal() { return null; }
        @Override public InetSocketAddress getLocalAddress() { return null; }
        @Override public InetSocketAddress getRemoteAddress() { return null; }
        @Override public String getAcceptedProtocol() { return null; }
        @Override public void setTextMessageSizeLimit(int messageSizeLimit) {}
        @Override public int getTextMessageSizeLimit() { return 0; }
        @Override public void setBinaryMessageSizeLimit(int messageSizeLimit) {}
        @Override public int getBinaryMessageSizeLimit() { return 0; }
        @Override public List<WebSocketExtension> getExtensions() { return List.of(); }
        @Override public boolean isOpen() { return true; }
        @Override public void close() {}
        @Override public void close(CloseStatus status) {}
    }

    private static ChatWebSocketHandler newHandler(SessionMessageBus bus) {
        return new ChatWebSocketHandler(null, null, null, null, null, new ObjectMapper(), bus, null);
    }

    @Test
    void returnsEndWhenSessionFinishedWhileUserWasAway() throws Exception {
        SessionMessageBus bus = new SessionMessageBus();
        ChatWebSocketHandler handler = newHandler(bus);
        RecordingWebSocketSession raw = new RecordingWebSocketSession("ws-1");
        SynchronizedWebSocketSession safe = new SynchronizedWebSocketSession(raw);

        // 会话 A 开始对话
        bus.subscribeExclusive("sess-A", raw);
        bus.publish("sess-A", ControlSign.SIGN_START + "sess-A");

        // 用户切到会话 B（退订 A）
        handler.replayMessage(ControlSign.SIGN_REQUIRE_REPLAY_MESSAGE + "sess-B", safe);
        raw.sent.clear();

        // 在用户看 B 期间，A 在后台完成了（广播 END，但连接未订阅 A）
        bus.publish("sess-A", ControlSign.SIGN_END + "sess-A");
        assertTrue(raw.sent.isEmpty());

        // 用户切回 A 请求重放 → 后端应显式回一帧 END，帮前端解掉残留的流式/停止态
        assertTrue(handler.replayMessage(ControlSign.SIGN_REQUIRE_REPLAY_MESSAGE + "sess-A", safe));
        assertEquals(List.of(ControlSign.SIGN_END + "sess-A"), raw.sent);
    }

    @Test
    void returnsReplayMessageWithoutEndWhenActiveButBufferClearedAfterSave() throws Exception {
        SessionMessageBus bus = new SessionMessageBus();
        ChatWebSocketHandler handler = newHandler(bus);
        RecordingWebSocketSession raw = new RecordingWebSocketSession("ws-2");
        SynchronizedWebSocketSession safe = new SynchronizedWebSocketSession(raw);

        // 会话 A 正在进行，但助手消息刚落库清空了 buffer（工具链间隙）
        bus.publish("sess-A", ControlSign.SIGN_START + "sess-A");
        bus.clearBuffer("sess-A");

        // 切回 A：虽然缓冲为空，但 active=true，必须发 REPLAY_MESSAGE 保持运行态，不能误发 END
        assertTrue(handler.replayMessage(ControlSign.SIGN_REQUIRE_REPLAY_MESSAGE + "sess-A", safe));
        assertEquals(List.of(ControlSign.SIGN_REPLAY_MESSAGE + "sess-A"), raw.sent);

        // 之后发布的实时事件和真正 END 仍能正常推到此连接
        bus.publish("sess-A", "{\"status\":\"tool_execution\"}");
        bus.publish("sess-A", ControlSign.SIGN_END + "sess-A");
        assertEquals(List.of(
                ControlSign.SIGN_REPLAY_MESSAGE + "sess-A",
                "{\"status\":\"tool_execution\"}",
                ControlSign.SIGN_END + "sess-A"
        ), raw.sent);
    }

    @Test
    void replaysActiveBufferedEventsWithFiltering() throws Exception {
        SessionMessageBus bus = new SessionMessageBus();
        ChatWebSocketHandler handler = newHandler(bus);
        RecordingWebSocketSession raw = new RecordingWebSocketSession("ws-3");
        SynchronizedWebSocketSession safe = new SynchronizedWebSocketSession(raw);

        bus.publish("sess-A", ControlSign.SIGN_START + "sess-A");
        bus.publish("sess-A", "{\"status\":\"chunk\",\"text\":\"你好\"}");
        bus.publish("sess-A", ControlSign.SIGN_TTS_AUDIO + "{\"sessionId\":\"sess-A\",\"audio\":\"AA==\"}");

        assertTrue(handler.replayMessage(ControlSign.SIGN_REQUIRE_REPLAY_MESSAGE + "sess-A", safe));
        assertEquals(List.of(
                ControlSign.SIGN_REPLAY_MESSAGE + "sess-A",
                ControlSign.SIGN_START + "sess-A",
                "{\"status\":\"chunk\",\"text\":\"你好\"}"
        ), raw.sent);
    }

    @Test
    void returnsEndForIdleSession() throws Exception {
        SessionMessageBus bus = new SessionMessageBus();
        ChatWebSocketHandler handler = newHandler(bus);
        RecordingWebSocketSession raw = new RecordingWebSocketSession("ws-4");
        SynchronizedWebSocketSession safe = new SynchronizedWebSocketSession(raw);

        assertTrue(handler.replayMessage(ControlSign.SIGN_REQUIRE_REPLAY_MESSAGE + "sess-idle", safe));
        assertEquals(List.of(ControlSign.SIGN_END + "sess-idle"), raw.sent);
    }
}
