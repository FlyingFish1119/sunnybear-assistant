package com.fishsunny.assistant.engine.tool.instance.view.imagegen;

/*
 * @Usage Google Gemini 原生图像生成 / 编辑组件（:generateContent）。
 *        走与 GeminiBaseAIAdapter 一致的原生协议与 x-goog-api-key 鉴权；
 *        文生图、单图编辑、多图参考融合全部在同一套 contents.parts 结构里完成。
 *
 * @Project sunnybear-assistant-core
 * @Author FlyingFish-SunnyBear
 */

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fishsunny.assistant.engine.tool.ToolExecutor;
import com.fishsunny.assistant.engine.tool.framework.ToolRegister;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;

@Slf4j
@Component
public class GeminiImageComponent implements ImageGenerateComponent {

    public static final String NAME = "gemini";

    private static final String DEFAULT_BASE_URL = "https://generativelanguage.googleapis.com/v1beta/models";

    /** 与 GeminiBaseAIAdapter 保持一致的四个经典安全分类，放行概率过滤避免误拦截 */
    private static final List<String> SAFETY_CATEGORIES = List.of(
            "HARM_CATEGORY_HARASSMENT",
            "HARM_CATEGORY_HATE_SPEECH",
            "HARM_CATEGORY_SEXUALLY_EXPLICIT",
            "HARM_CATEGORY_DANGEROUS_CONTENT"
    );

    private final HttpClient httpClient;
    private final ObjectMapper objectMapper;
    private final ImageGenerateProperties properties;

    public GeminiImageComponent(@Qualifier("aiHttpClient") HttpClient httpClient,
                                ObjectMapper objectMapper,
                                ImageGenerateProperties properties) {
        this.httpClient = httpClient;
        this.objectMapper = objectMapper;
        this.properties = properties;
    }

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public String description() {
        return "Google Gemini 原生多模态生图与改图，擅长指令遵循、文字渲染与多张参考图的一致性编辑。";
    }

    @Override
    public List<ToolRegister.Parameters> extensionProperties() {
        return List.of(new ToolRegister.Parameters()
                .setParameterName("imageSize")
                .setType("string")
                .setDescription("输出分辨率档位，可选 1K / 2K / 4K（仅部分 Gemini 图像模型支持，如 Pro 图像模型）。"));
    }

    @Override
    public ImageGenerateResult generate(ImageGenerateRequest request,
                                        ImageGenerateProperties.ResolvedProviderConfig config)
            throws ToolExecutor.ToolExecuteException {
        String endpoint = buildEndpoint(config.baseUrl(), request.model());
        Map<String, Object> body = buildRequestBody(request);

        try {
            String jsonBody = objectMapper.writeValueAsString(body);
            int timeoutSeconds = properties.getTimeoutSeconds() != null && properties.getTimeoutSeconds() > 0
                    ? properties.getTimeoutSeconds()
                    : 180;

            HttpRequest httpRequest = HttpRequest.newBuilder()
                    .uri(URI.create(endpoint))
                    .timeout(Duration.ofSeconds(timeoutSeconds))
                    .header("Content-Type", "application/json")
                    .header("x-goog-api-key", config.apiKey())
                    .POST(HttpRequest.BodyPublishers.ofString(jsonBody, StandardCharsets.UTF_8))
                    .build();

            HttpResponse<String> response = httpClient.send(httpRequest, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new ToolExecutor.ToolExecuteException(
                        "Gemini 生图请求失败（HTTP " + response.statusCode() + "）：" + truncate(response.body(), 600));
            }
            return parseResponse(response.body());
        } catch (ToolExecutor.ToolExecuteException e) {
            throw e;
        } catch (Exception e) {
            log.error("Gemini 生图调用异常: {}", e.getMessage(), e);
            throw new ToolExecutor.ToolExecuteException("Gemini 生图调用异常: " + e.getMessage());
        }
    }

    private String buildEndpoint(String configuredBaseUrl, String model) {
        String base = StringUtils.hasText(configuredBaseUrl) ? configuredBaseUrl.trim() : DEFAULT_BASE_URL;
        while (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        if (base.endsWith(":generateContent")) {
            return base;
        }
        return base + "/" + model + ":generateContent";
    }

    private Map<String, Object> buildRequestBody(ImageGenerateRequest request) {
        List<Map<String, Object>> parts = new ArrayList<>();

        // 先放参考图，再放指令文本（多图编辑与单图编辑通用）
        if (request.hasReferenceImages()) {
            for (ReferenceImage ref : request.referenceImages()) {
                Map<String, Object> inlineData = new LinkedHashMap<>();
                inlineData.put("mimeType", ref.mimeType());
                inlineData.put("data", Base64.getEncoder().encodeToString(ref.data()));
                parts.add(Map.of("inlineData", inlineData));
            }
        }
        parts.add(Map.of("text", request.prompt()));

        Map<String, Object> userContent = new LinkedHashMap<>();
        userContent.put("role", "user");
        userContent.put("parts", parts);

        Map<String, Object> generationConfig = new LinkedHashMap<>();
        generationConfig.put("responseModalities", List.of("TEXT", "IMAGE"));

        Map<String, Object> imageConfig = new LinkedHashMap<>();
        if (StringUtils.hasText(request.aspectRatio())) {
            imageConfig.put("aspectRatio", request.aspectRatio().trim());
        }
        String imageSize = resolveImageSize(request);
        if (StringUtils.hasText(imageSize)) {
            imageConfig.put("imageSize", imageSize);
        }
        if (!imageConfig.isEmpty()) {
            generationConfig.put("imageConfig", imageConfig);
        }

        List<Map<String, String>> safetySettings = new ArrayList<>(SAFETY_CATEGORIES.size());
        for (String category : SAFETY_CATEGORIES) {
            safetySettings.add(Map.of("category", category, "threshold", "BLOCK_NONE"));
        }

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("contents", List.of(userContent));
        body.put("generationConfig", generationConfig);
        body.put("safetySettings", safetySettings);
        return body;
    }

    /** 优先取 extension.imageSize，其次兼容通用 size 传入的 1K / 2K / 4K / 512px */
    private String resolveImageSize(ImageGenerateRequest request) {
        Map<String, Object> ext = request.extension();
        if (ext != null && ext.get("imageSize") != null) {
            String raw = ext.get("imageSize").toString().trim();
            if (StringUtils.hasText(raw)) {
                return normalizeImageSize(raw);
            }
        }
        if (StringUtils.hasText(request.size())) {
            String candidate = request.size().trim();
            if (candidate.equalsIgnoreCase("1k")
                    || candidate.equalsIgnoreCase("2k")
                    || candidate.equalsIgnoreCase("4k")
                    || candidate.equalsIgnoreCase("512px")) {
                return normalizeImageSize(candidate);
            }
        }
        return null;
    }

    private String normalizeImageSize(String raw) {
        if ("512px".equalsIgnoreCase(raw)) {
            return "512px";
        }
        return raw.toUpperCase(Locale.ROOT);
    }

    private ImageGenerateResult parseResponse(String responseBody) throws ToolExecutor.ToolExecuteException {
        try {
            JsonNode root = objectMapper.readTree(responseBody);
            List<GeneratedImage> images = new ArrayList<>();
            StringBuilder texts = new StringBuilder();
            String finishReason = null;

            JsonNode candidates = root.path("candidates");
            if (candidates.isArray() && !candidates.isEmpty()) {
                JsonNode first = candidates.get(0);
                if (first.hasNonNull("finishReason")) {
                    finishReason = first.get("finishReason").asText();
                }
                JsonNode parts = first.path("content").path("parts");
                if (parts.isArray()) {
                    for (JsonNode part : parts) {
                        // 跳过思考块
                        if (part.path("thought").asBoolean(false)) {
                            continue;
                        }
                        JsonNode inlineData = part.has("inlineData") ? part.get("inlineData") : part.get("inline_data");
                        if (inlineData != null && inlineData.isObject()) {
                            String b64 = inlineData.path("data").asText(null);
                            if (StringUtils.hasText(b64)) {
                                String mime = inlineData.has("mimeType")
                                        ? inlineData.path("mimeType").asText("image/png")
                                        : inlineData.path("mime_type").asText("image/png");
                                images.add(new GeneratedImage(decodeBase64(b64), mime));
                            }
                            continue;
                        }
                        String text = part.path("text").asText(null);
                        if (StringUtils.hasText(text)) {
                            if (!texts.isEmpty()) {
                                texts.append("\n");
                            }
                            texts.append(text.trim());
                        }
                    }
                }
            }

            if (images.isEmpty()) {
                String blockReason = root.path("promptFeedback").path("blockReason").asText(null);
                StringBuilder reason = new StringBuilder("Gemini 未返回图像");
                if (StringUtils.hasText(blockReason)) {
                    reason.append("（blockReason: ").append(blockReason).append("）");
                }
                if (StringUtils.hasText(finishReason)) {
                    reason.append("（finishReason: ").append(finishReason).append("）");
                }
                if (!texts.isEmpty()) {
                    reason.append("，模型回复：").append(texts);
                }
                throw new ToolExecutor.ToolExecuteException(reason.toString());
            }

            return new ImageGenerateResult(images, texts.isEmpty() ? null : texts.toString());
        } catch (ToolExecutor.ToolExecuteException e) {
            throw e;
        } catch (Exception e) {
            throw new ToolExecutor.ToolExecuteException("解析 Gemini 响应失败: " + e.getMessage());
        }
    }

    private static byte[] decodeBase64(String data) {
        String clean = data.trim();
        if (clean.startsWith("data:")) {
            int comma = clean.indexOf(',');
            if (comma > 0) {
                clean = clean.substring(comma + 1);
            }
        }
        if (clean.indexOf('-') >= 0 || clean.indexOf('_') >= 0) {
            return Base64.getUrlDecoder().decode(clean);
        }
        return Base64.getMimeDecoder().decode(clean);
    }

    private static String truncate(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(0, max) + "...(truncated)";
    }
}
