package com.fishsunny.assistant.engine.adapter.gemini;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fishsunny.assistant.engine.adapter.AIAdapterOption;
import com.fishsunny.assistant.engine.protocol.gemini.GeminiAIRequest;
import com.fishsunny.assistant.engine.protocol.gemini.GeminiAIResponse;
import com.fishsunny.assistant.engine.protocol.gemini.message.GeminiCandidate;
import com.fishsunny.assistant.engine.protocol.gemini.message.GeminiContent;
import com.fishsunny.assistant.engine.protocol.gemini.message.content.GeminiFunctionCall;
import com.fishsunny.assistant.engine.protocol.gemini.message.content.GeminiPart;
import com.fishsunny.assistant.engine.protocol.gemini.stream.GeminiStreamResponse;
import com.fishsunny.assistant.engine.protocol.project.ChatRequest;
import com.fishsunny.assistant.engine.protocol.project.ChatResponse;
import com.fishsunny.assistant.engine.tts.TTSClient;
import com.fishsunny.assistant.engine.tts.TTSSession;
import com.fishsunny.assistant.engine.tts.TTSSpeaker;
import com.fishsunny.assistant.utils.ObjectMapperFactory;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Gemini 流式/非流式适配器的 HandleTTSAble + TTSSession 集成测试。
 */
class GeminiAdapterTtsTest {

    @BeforeAll
    static void initObjectMapper() {
        new ObjectMapperFactory(new ObjectMapper());
    }

    /** 假 TTS 客户端：记录所有请求合成的文本，并把原文包装成字节作为“音频”返回，便于断言解码与顺序 */
    private static class StubTTSClient extends TTSClient {
        final List<String> spoken = Collections.synchronizedList(new ArrayList<>());

        StubTTSClient() {
            super(null, null, null);
        }

        @Override
        public byte[] synthesize(String text) {
            spoken.add(text);
            return ("<" + text + ">").getBytes(StandardCharsets.UTF_8);
        }
    }

    private static GeminiStreamAIAdapter newStreamAdapter(TTSClient ttsClient) throws Exception {
        AIAdapterOption option = new AIAdapterOption()
                .setBaseUrl("https://generativelanguage.googleapis.com/v1beta/models")
                .setApiKey("test-key")
                .setMasterReqCls(ChatRequest.class)
                .setTargetReqCls(GeminiAIRequest.class)
                .setMasterRespCls(ChatResponse.class)
                .setTargetRespCls(GeminiStreamResponse.class)
                .setTtsClient(ttsClient);
        return new GeminiStreamAIAdapter(option);
    }

    private static GeminiAIAdapter newNonStreamAdapter(TTSClient ttsClient) throws Exception {
        AIAdapterOption option = new AIAdapterOption()
                .setBaseUrl("https://generativelanguage.googleapis.com/v1beta/models")
                .setApiKey("test-key")
                .setMasterReqCls(ChatRequest.class)
                .setTargetReqCls(GeminiAIRequest.class)
                .setMasterRespCls(ChatResponse.class)
                .setTargetRespCls(GeminiAIResponse.class)
                .setTtsClient(ttsClient);
        return new GeminiAIAdapter(option);
    }

    private static GeminiStreamResponse streamChunk(String finishReason, GeminiPart... parts) {
        GeminiStreamResponse resp = new GeminiStreamResponse();
        GeminiCandidate candidate = new GeminiCandidate()
                .setContent(GeminiContent.model(List.of(parts)))
                .setFinishReason(finishReason);
        resp.setCandidates(List.of(candidate));
        return resp;
    }

    private static GeminiAIResponse fullResponse(GeminiPart... parts) {
        GeminiAIResponse resp = new GeminiAIResponse();
        GeminiCandidate candidate = new GeminiCandidate()
                .setContent(GeminiContent.model(List.of(parts)))
                .setFinishReason(GeminiCandidate.FINISH_STOP);
        resp.setCandidates(List.of(candidate));
        return resp;
    }

    private static String decode(String base64) {
        return new String(Base64.getDecoder().decode(base64), StandardCharsets.UTF_8);
    }

    @Test
    void streamAdapterSpeaksOnlyProseSkipsThoughtAndToolCallAndReusesAccumulatedFullAudio() throws Exception {
        StubTTSClient tts = new StubTTSClient();
        GeminiStreamAIAdapter adapter = newStreamAdapter(tts);
        List<String> receivedChunks = Collections.synchronizedList(new ArrayList<>());
        TTSSession session = new TTSSession(tts, receivedChunks::add, "test-tts-stream");

        // 1. 思考摘要 + 工具调用：都不该抽取为可朗读正文
        GeminiStreamResponse c1 = streamChunk(null,
                GeminiPart.thought("先思考一下怎么做。", null),
                GeminiPart.functionCall(new GeminiFunctionCall().setName("file_read").setArgs(Map.of("path", "a.txt"))));
        adapter.collectChunk(c1);
        assertEquals("", adapter.extractTTSText(c1));
        session.feed(adapter.extractTTSText(c1));

        // 2. 半句正文
        GeminiStreamResponse c2 = streamChunk(null, GeminiPart.text("老爸好"));
        adapter.collectChunk(c2);
        session.feed(adapter.extractTTSText(c2));

        // 3. 补齐句号 + 下一句开头
        GeminiStreamResponse c3 = streamChunk(null, GeminiPart.text("！晚饭吃了吗"));
        adapter.collectChunk(c3);
        session.feed(adapter.extractTTSText(c3));

        // 4. 尾帧只带 finishReason、无新正文：finish 冲刷尾部并直接拿流式累积整轮音频（零二次合成）
        GeminiStreamResponse c4 = streamChunk(GeminiCandidate.FINISH_STOP);
        adapter.collectChunk(c4);
        session.feed(adapter.extractTTSText(c4));

        String fullAudio = session.finishAndGetFullAudio();
        assertNotNull(fullAudio);

        // 只合成了 2 次（零二次全量合成）
        assertEquals(List.of("老爸好！", "晚饭吃了吗"), tts.spoken);
        assertEquals(2, receivedChunks.size());
        assertEquals("<老爸好！>", decode(receivedChunks.get(0)));
        assertEquals("<晚饭吃了吗>", decode(receivedChunks.get(1)));
        assertEquals("<老爸好！><晚饭吃了吗>", decode(fullAudio));
    }

    @Test
    void nonStreamAdapterSkipsCodeFenceWithHintAndMergesAudioSafely() throws Exception {
        StubTTSClient tts = new StubTTSClient();
        GeminiAIAdapter adapter = newNonStreamAdapter(tts);
        TTSSpeaker speaker = new TTSSpeaker(tts);

        // 含思考、代码围栏与正文：不读思考和代码内容，代码块输出「这里略过一段代码。」提示
        GeminiAIResponse resp = fullResponse(
                GeminiPart.thought("内部推理不要读出来。", null),
                GeminiPart.text("第一句。第二句\n```java\nint x = 1;\n```\n收尾"));
        adapter.collectChunk(resp);
        String text = adapter.extractTTSText(resp);
        assertFalse(text.contains("内部推理"));

        String chunkAudio = speaker.feedText(text);
        String tailAudio = speaker.flush();
        assertNotNull(chunkAudio);
        assertNotNull(tailAudio);

        String fullAudio = speaker.getFullAudioBase64();
        assertNotNull(fullAudio);
        String decodedFull = decode(fullAudio);
        assertTrue(decodedFull.contains("第一句。"));
        assertTrue(decodedFull.contains("这里略过一段代码。"));
        assertTrue(decodedFull.contains("收尾"));
        assertFalse(decodedFull.contains("int x = 1"));
    }

    @Test
    void cancelDiscardsBufferedTextAndIsIdempotent() throws Exception {
        StubTTSClient tts = new StubTTSClient();
        GeminiStreamAIAdapter adapter = newStreamAdapter(tts);
        TTSSession session = new TTSSession(tts, a -> {}, "test-tts-cancel");

        GeminiStreamResponse c1 = streamChunk(null, GeminiPart.text("还没说完的半句话"));
        session.feed(adapter.extractTTSText(c1));

        session.cancel();
        session.cancel(); // 幂等

        assertNull(session.finishAndGetFullAudio());
        assertTrue(tts.spoken.isEmpty());
    }

    @Test
    void emptyCandidatesChunkDoesNotThrow() throws Exception {
        GeminiStreamAIAdapter adapter = newStreamAdapter(null);
        GeminiStreamResponse empty = new GeminiStreamResponse();
        assertEquals("", adapter.extractTTSText(empty));
    }
}
