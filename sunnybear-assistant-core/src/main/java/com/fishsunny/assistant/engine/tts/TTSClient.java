package com.fishsunny.assistant.engine.tts;

/*
 * @Usage TTS HTTP 客户端：支持 SiliconFlow（OpenAI 兼容 /v1/audio/speech）与
 *       豆包 Seed-TTS 3.0 单向流式（POST /api/v3/text-to-speech/{voice_id}/streaming，JSONL 响应）。
 *       按 engine.tts.provider 分发，暂不做接口/工厂抽象，保持单一实现简洁直接。
 *
 * @Project sunnybear-assistant-core
 * @Author FlyingFish-SunnyBear
 * @Date 2026/9/10 00:05
 */

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fishsunny.assistant.utils.EnvResolver;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Slf4j
@Component
public class TTSClient {

    static final String PROVIDER_DOUBAO = "doubao";
    static final String DOUBAO_DEFAULT_BASE_URL = "https://voice.cn-beijing.volces.com";
    static final String DOUBAO_DEFAULT_MODEL = "doubao-seed-tts-3.0";

    /**
     * -- GETTER --
     * 暴露配置（断句参数等由 TTSSpeaker 按需读取），本类自身只做请求发送/接收
     */
    @Getter
    private final TTSSettings settings;
    private final HttpClient httpClient;

    /**
     * ObjectMapper 必须走构造器注入而非 ObjectMapperFactory 静态工厂：本类是 Spring bean，
     * 启动期构造可能早于 ObjectMapperFactory 完成静态赋值（该静态值只适合反射创建的 adapter 用）
     */
    private final ObjectMapper objectMapper;

    public TTSClient(TTSSettings settings, @Qualifier("aiHttpClient") HttpClient httpClient,
                     ObjectMapper objectMapper) {
        this.settings = settings;
        this.httpClient = httpClient;
        this.objectMapper = objectMapper;
    }

    /**
     * 同步合成一段文本，阻塞直到音频返回。只做"请求发送/接收"：
     * 断句/节流等职责在调用方（TTSSpeaker / adapter）。
     *
     * @return 音频原始字节（封装格式见 settings.format，默认 mp3）
     */
    public byte[] synthesize(String text) throws Exception {
        if (isDoubaoProvider()) {
            return synthesizeDoubao(text);
        }
        return synthesizeSiliconFlow(text);
    }

    private boolean isDoubaoProvider() {
        return settings != null
                && StringUtils.hasText(settings.getProvider())
                && PROVIDER_DOUBAO.equalsIgnoreCase(settings.getProvider().trim());
    }

    /**
     * SiliconFlow：请求体 {model, input, voice, response_format, stream:false}，响应体为音频二进制。
     */
    private byte[] synthesizeSiliconFlow(String text) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", settings.getModel());
        body.put("input", text);
        body.put("voice", settings.getVoice());
        body.put("response_format", settings.getFormat());
        body.put("stream", false);

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(settings.getBaseUrl()))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + EnvResolver.resolve(settings.getApiKey()))
                .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)))
                .build();

        HttpResponse<byte[]> response = httpClient.send(request, HttpResponse.BodyHandlers.ofByteArray());
        if (response.statusCode() != 200) {
            String error = truncate(new String(response.body(), StandardCharsets.UTF_8));
            log.warn("TTS synth failed, status: {}, body: {}", response.statusCode(), error);
            throw new RuntimeException("TTS synth failed: HTTP " + response.statusCode());
        }
        return response.body();
    }

    /**
     * 豆包 Seed-TTS 3.0 单向流式 HTTP：
     * POST https://voice.cn-beijing.volces.com/api/v3/text-to-speech/{voice_id}/streaming
     * 鉴权：X-Api-Key；响应为 JSONL 事件流（ready / audio / alignment / final / error）。
     */
    private byte[] synthesizeDoubao(String text) throws Exception {
        String apiKey = EnvResolver.resolve(settings.getApiKey());
        if (!StringUtils.hasText(apiKey)) {
            throw new IllegalStateException("Doubao TTS api-key is blank");
        }
        String url = buildDoubaoUrl(settings.getBaseUrl(), settings.getVoice());
        Map<String, Object> body = buildDoubaoRequestBody(settings, text);

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .header("Content-Type", "application/json")
                .header("X-Api-Key", apiKey)
                .header("X-Request-Id", UUID.randomUUID().toString())
                .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body), StandardCharsets.UTF_8))
                .build();

        HttpResponse<InputStream> response = httpClient.send(request, HttpResponse.BodyHandlers.ofInputStream());
        try (InputStream in = response.body()) {
            if (response.statusCode() != 200) {
                String raw = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                String detail = formatDoubaoError(raw);
                log.warn("Doubao TTS synth failed, status: {}, body: {}", response.statusCode(), detail);
                throw new RuntimeException("Doubao TTS synth failed: HTTP " + response.statusCode() + " - " + detail);
            }
            return parseDoubaoJsonlAudio(in, normalizedFormat(settings.getFormat()), objectMapper);
        }
    }

    static String buildDoubaoUrl(String baseUrl, String voiceId) {
        if (!StringUtils.hasText(voiceId)) {
            throw new IllegalStateException("Doubao TTS voice is blank");
        }
        String encodedVoice = URLEncoder.encode(voiceId.trim(), StandardCharsets.UTF_8).replace("+", "%20");
        String base = StringUtils.hasText(baseUrl) ? baseUrl.trim() : DOUBAO_DEFAULT_BASE_URL;
        if (base.contains("{voice_id}")) {
            return base.replace("{voice_id}", encodedVoice);
        }
        while (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        return base + "/api/v3/text-to-speech/" + encodedVoice + "/streaming";
    }

    static Map<String, Object> buildDoubaoRequestBody(TTSSettings settings, String text) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("text", text);
        body.put("model_id", StringUtils.hasText(settings.getModel()) ? settings.getModel().trim() : DOUBAO_DEFAULT_MODEL);
        body.put("language_code", StringUtils.hasText(settings.getLanguageCode())
                ? settings.getLanguageCode().trim() : "auto");

        String format = normalizedFormat(settings.getFormat());
        int sampleRate = "ogg_opus".equals(format)
                ? 48000
                : (settings.getSampleRate() != null ? settings.getSampleRate() : 24000);
        Map<String, Object> outputFormat = new LinkedHashMap<>();
        outputFormat.put("format", format);
        outputFormat.put("sample_rate", sampleRate);
        if (!"pcm".equals(format)) {
            int bitRate = ("mp3".equals(format) && sampleRate == 8000)
                    ? 64000
                    : (settings.getBitRate() != null ? settings.getBitRate() : 64000);
            outputFormat.put("bit_rate", bitRate);
        }
        body.put("output_format", outputFormat);

        Map<String, Object> voiceSettings = new LinkedHashMap<>();
        if (settings.getSpeed() != null) {
            voiceSettings.put("speed", settings.getSpeed());
        }
        if (settings.getVolume() != null) {
            voiceSettings.put("volume", settings.getVolume());
        }
        if (settings.getPitch() != null) {
            voiceSettings.put("pitch", settings.getPitch());
        }
        List<String> instructions = settings.getInstructions();
        if (instructions != null && !instructions.isEmpty()) {
            voiceSettings.put("instructions", instructions);
        }
        if (settings.getFidelityBoost() != null) {
            voiceSettings.put("fidelity_boost", settings.getFidelityBoost());
        }
        if (settings.getDialectBoost() != null) {
            voiceSettings.put("dialect_boost", settings.getDialectBoost());
        }
        if (settings.getSimilarityBoost() != null) {
            voiceSettings.put("similarity_boost", settings.getSimilarityBoost());
        }
        if (!voiceSettings.isEmpty()) {
            body.put("voice_settings", voiceSettings);
        }

        if (settings.getEnableInlineTag() != null) {
            body.put("enable_inline_tag", settings.getEnableInlineTag());
        }
        return body;
    }

    static byte[] parseDoubaoJsonlAudio(InputStream in, String format, ObjectMapper mapper) throws Exception {
        ByteArrayOutputStream audioOut = new ByteArrayOutputStream();
        int segmentCount = 0;

        try (BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (Thread.currentThread().isInterrupted()) {
                    throw new InterruptedException("Doubao TTS stream interrupted");
                }
                String trimmed = line.trim();
                if (trimmed.isEmpty()) {
                    continue;
                }
                JsonNode node = mapper.readTree(trimmed);
                String event = node.path("event").asText("");
                switch (event) {
                    case "audio" -> {
                        String audioB64 = node.path("audio").asText(null);
                        if (StringUtils.hasText(audioB64)) {
                            byte[] chunk = Base64.getDecoder().decode(audioB64);
                            TTSSpeaker.appendAudioBytes(audioOut, chunk, format, segmentCount > 0);
                            segmentCount++;
                        }
                    }
                    case "final" -> {
                        if ("TTS_STREAM_FINAL_REASON_CLOSED".equals(node.path("reason").asText(""))) {
                            return requireNonEmptyAudio(audioOut);
                        }
                    }
                    case "error" -> throw new RuntimeException("Doubao TTS error: " + extractErrorDetail(node));
                    default -> {
                        // ready / alignment 等事件暂不处理
                    }
                }
            }
        }
        return requireNonEmptyAudio(audioOut);
    }

    private static byte[] requireNonEmptyAudio(ByteArrayOutputStream audioOut) {
        if (audioOut.size() == 0) {
            throw new RuntimeException("Doubao TTS returned empty audio");
        }
        return audioOut.toByteArray();
    }

    private String formatDoubaoError(String rawBody) {
        try {
            JsonNode node = objectMapper.readTree(rawBody);
            if ("error".equals(node.path("event").asText(""))) {
                return extractErrorDetail(node);
            }
        } catch (Exception ignored) {
            // 非 JSON 错误体直接回退截断文本
        }
        return truncate(rawBody);
    }

    private static String extractErrorDetail(JsonNode node) {
        JsonNode err = node.path("error");
        String code = err.path("code").asText("");
        String message = err.path("message").asText("");
        String requestId = err.path("request_id").asText("");
        return truncate("code=" + code + ", message=" + message + ", request_id=" + requestId);
    }

    private static String normalizedFormat(String format) {
        return StringUtils.hasText(format) ? format.trim().toLowerCase() : "mp3";
    }

    private static String truncate(String s) {
        if (s == null) {
            return "";
        }
        return s.length() > 500 ? s.substring(0, 500) + "...(truncated)" : s;
    }
}
