package com.fishsunny.assistant.engine.tts;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 豆包 Seed-TTS 3.0 单向流式 HTTP 的 URL 构造、请求体装配与 JSONL 响应解析单元测试。
 */
class TTSClientDoubaoTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void buildDoubaoUrlHandlesDefaultTrailingSlashTemplateAndEncoding() {
        assertEquals(
                "https://voice.cn-beijing.volces.com/api/v3/text-to-speech/multi_male_m191_v3_uranus_bigtts/streaming",
                TTSClient.buildDoubaoUrl(null, "multi_male_m191_v3_uranus_bigtts")
        );
        assertEquals(
                "https://voice.cn-beijing.volces.com/api/v3/text-to-speech/v1/streaming",
                TTSClient.buildDoubaoUrl("https://voice.cn-beijing.volces.com///", "v1")
        );
        assertEquals(
                "https://example.com/custom/voice%20id/stream",
                TTSClient.buildDoubaoUrl("https://example.com/custom/{voice_id}/stream", "voice id")
        );
        assertThrows(IllegalStateException.class, () -> TTSClient.buildDoubaoUrl(null, "   "));
    }

    @Test
    @SuppressWarnings("unchecked")
    void buildDoubaoRequestBodyAppliesDefaultsAndConstraints() {
        TTSSettings s = new TTSSettings();
        s.setFormat("mp3");
        Map<String, Object> body = TTSClient.buildDoubaoRequestBody(s, "你好");

        assertEquals("你好", body.get("text"));
        assertEquals("doubao-seed-tts-3.0", body.get("model_id"));
        assertEquals("auto", body.get("language_code"));
        assertNull(body.get("voice_settings"));
        assertNull(body.get("enable_inline_tag"));

        Map<String, Object> fmt = (Map<String, Object>) body.get("output_format");
        assertEquals("mp3", fmt.get("format"));
        assertEquals(24000, fmt.get("sample_rate"));
        assertEquals(64000, fmt.get("bit_rate"));

        // ogg_opus 固定 48000 Hz
        s.setFormat("ogg_opus");
        s.setSampleRate(16000);
        s.setBitRate(160000);
        Map<String, Object> opusFmt = (Map<String, Object>) TTSClient.buildDoubaoRequestBody(s, "hi").get("output_format");
        assertEquals(48000, opusFmt.get("sample_rate"));
        assertEquals(160000, opusFmt.get("bit_rate"));

        // pcm 不带 bit_rate
        s.setFormat("pcm");
        Map<String, Object> pcmFmt = (Map<String, Object>) TTSClient.buildDoubaoRequestBody(s, "hi").get("output_format");
        assertEquals(16000, pcmFmt.get("sample_rate"));
        assertFalse(pcmFmt.containsKey("bit_rate"));

        // mp3 + 8000Hz 码率只能 64000
        s.setFormat("mp3");
        s.setSampleRate(8000);
        s.setBitRate(160000);
        s.setLanguageCode("zh-CN-x-sichuan");
        s.setSpeed(1.1);
        s.setPitch(-1);
        s.setInstructions(List.of("温柔自然"));
        s.setFidelityBoost(false);
        s.setDialectBoost(true);
        s.setEnableInlineTag(true);

        Map<String, Object> full = TTSClient.buildDoubaoRequestBody(s, "[happy] 巴适");
        assertEquals("zh-CN-x-sichuan", full.get("language_code"));
        assertEquals(true, full.get("enable_inline_tag"));
        assertEquals(64000, ((Map<String, Object>) full.get("output_format")).get("bit_rate"));
        Map<String, Object> vs = (Map<String, Object>) full.get("voice_settings");
        assertEquals(1.1, vs.get("speed"));
        assertEquals(-1, vs.get("pitch"));
        assertEquals(List.of("温柔自然"), vs.get("instructions"));
        assertEquals(false, vs.get("fidelity_boost"));
        assertEquals(true, vs.get("dialect_boost"));
    }

    @Test
    void parseDoubaoJsonlAudioMergesChunksAndStripsContinuationId3() throws Exception {
        byte[] id3 = {'I', 'D', '3', 3, 0, 0, 0, 0, 0, 2, 'x', 'y'};
        byte[] seg1 = "AAA".getBytes(StandardCharsets.UTF_8);
        byte[] seg2WithId3 = new byte[id3.length + 3];
        System.arraycopy(id3, 0, seg2WithId3, 0, id3.length);
        System.arraycopy("BBB".getBytes(StandardCharsets.UTF_8), 0, seg2WithId3, id3.length, 3);

        String jsonl = """
                {"event":"ready","session_id":"s1"}

                {"event":"audio","audio":"%s"}
                {"event":"alignment","text":"hi","words":[]}
                {"event":"audio","audio":"%s"}
                {"event":"final","is_final":true,"reason":"TTS_STREAM_FINAL_REASON_CLOSED"}
                """.formatted(
                Base64.getEncoder().encodeToString(seg1),
                Base64.getEncoder().encodeToString(seg2WithId3)
        );

        byte[] merged = TTSClient.parseDoubaoJsonlAudio(
                new ByteArrayInputStream(jsonl.getBytes(StandardCharsets.UTF_8)),
                "mp3",
                mapper
        );
        assertEquals("AAABBB", new String(merged, StandardCharsets.UTF_8));
    }

    @Test
    void parseDoubaoJsonlAudioThrowsOnErrorEventOrEmptyAudio() {
        String errJsonl = """
                {"event":"error","error":{"type":"validation_error","code":"bad_voice","message":"voice not found","request_id":"req-1"}}
                """;
        RuntimeException ex = assertThrows(RuntimeException.class, () -> TTSClient.parseDoubaoJsonlAudio(
                new ByteArrayInputStream(errJsonl.getBytes(StandardCharsets.UTF_8)),
                "mp3",
                mapper
        ));
        assertTrue(ex.getMessage().contains("bad_voice"));
        assertTrue(ex.getMessage().contains("req-1"));

        String emptyJsonl = """
                {"event":"ready","session_id":"s1"}
                {"event":"final","is_final":true,"reason":"TTS_STREAM_FINAL_REASON_CLOSED"}
                """;
        assertThrows(RuntimeException.class, () -> TTSClient.parseDoubaoJsonlAudio(
                new ByteArrayInputStream(emptyJsonl.getBytes(StandardCharsets.UTF_8)),
                "mp3",
                mapper
        ));
    }
}
