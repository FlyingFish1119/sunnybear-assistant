package com.fishsunny.assistant.engine.tool.instance.view.imagegen;

/*
 * @Usage OpenAI 图像生成与编辑组件（兼容 gpt-image-1 / gpt-image-1.5 / dall-e-3 及 OpenAI 兼容服务）。
 *        - 无参考图：POST {baseUrl}/images/generations（application/json）
 *        - 有参考图：POST {baseUrl}/images/edits（multipart/form-data，支持单图与多图编辑）
 *        响应解析同时兼容 b64_json 与 url，不硬传 response_format 以兼容 gpt-image 系列。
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

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;

@Slf4j
@Component
public class OpenAIImageComponent implements ImageGenerateComponent {

    public static final String NAME = "openai";

    private static final String DEFAULT_BASE_URL = "https://api.openai.com/v1";
    private static final int IMAGE_DOWNLOAD_TIMEOUT_S = 60;

    private final HttpClient httpClient;
    private final ObjectMapper objectMapper;
    private final ImageGenerateProperties properties;

    public OpenAIImageComponent(@Qualifier("aiHttpClient") HttpClient httpClient,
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
        return "OpenAI 图像生成与编辑（gpt-image 系列及 OpenAI 兼容接口），支持透明背景、画质档位与多参考图编辑。";
    }

    @Override
    public List<ToolRegister.Parameters> extensionProperties() {
        return List.of(
                new ToolRegister.Parameters()
                        .setParameterName("quality")
                        .setType("string")
                        .setDescription("画质档位，如 low / medium / high / auto（或 dall-e-3 的 standard / hd）。"),
                new ToolRegister.Parameters()
                        .setParameterName("background")
                        .setType("string")
                        .setDescription("背景模式，可选 transparent（透明背景）/ opaque / auto。"),
                new ToolRegister.Parameters()
                        .setParameterName("outputFormat")
                        .setType("string")
                        .setDescription("输出图片格式，可选 png / jpeg / webp。"),
                new ToolRegister.Parameters()
                        .setParameterName("inputFidelity")
                        .setType("string")
                        .setDescription("参考图编辑时的原图保真度，可选 low / high（仅编辑模式生效）。"),
                new ToolRegister.Parameters()
                        .setParameterName("n")
                        .setType("integer")
                        .setDescription("一次生成的图片张数，默认 1。")
        );
    }

    @Override
    public ImageGenerateResult generate(ImageGenerateRequest request,
                                        ImageGenerateProperties.ResolvedProviderConfig config)
            throws ToolExecutor.ToolExecuteException {
        try {
            int timeoutSeconds = properties.getTimeoutSeconds() != null && properties.getTimeoutSeconds() > 0
                    ? properties.getTimeoutSeconds()
                    : 180;

            HttpRequest httpRequest = request.hasReferenceImages()
                    ? buildEditRequest(request, config, timeoutSeconds)
                    : buildGenerateRequest(request, config, timeoutSeconds);

            HttpResponse<String> response = httpClient.send(httpRequest, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new ToolExecutor.ToolExecuteException(
                        "OpenAI 生图请求失败（HTTP " + response.statusCode() + "）：" + truncate(response.body(), 600));
            }
            return parseResponse(response.body());
        } catch (ToolExecutor.ToolExecuteException e) {
            throw e;
        } catch (Exception e) {
            log.error("OpenAI 生图调用异常: {}", e.getMessage(), e);
            throw new ToolExecutor.ToolExecuteException("OpenAI 生图调用异常: " + e.getMessage());
        }
    }

    // ==================== 文生图：POST /images/generations ====================

    private HttpRequest buildGenerateRequest(ImageGenerateRequest request,
                                             ImageGenerateProperties.ResolvedProviderConfig config,
                                             int timeoutSeconds) throws Exception {
        String endpoint = normalizeBaseUrl(config.baseUrl()) + "/images/generations";

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", request.model());
        body.put("prompt", request.prompt());

        String size = resolveSize(request);
        if (StringUtils.hasText(size)) {
            body.put("size", size);
        }
        putStringExt(body, "quality", request.extension(), "quality");
        putStringExt(body, "background", request.extension(), "background");
        putStringExt(body, "output_format", request.extension(), "outputFormat");
        Integer n = getIntExt(request.extension(), "n");
        if (n != null && n > 0) {
            body.put("n", n);
        }

        String json = objectMapper.writeValueAsString(body);
        return HttpRequest.newBuilder()
                .uri(URI.create(endpoint))
                .timeout(Duration.ofSeconds(timeoutSeconds))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + config.apiKey())
                .POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8))
                .build();
    }

    // ==================== 参考图编辑：POST /images/edits (multipart/form-data) ====================

    private HttpRequest buildEditRequest(ImageGenerateRequest request,
                                         ImageGenerateProperties.ResolvedProviderConfig config,
                                         int timeoutSeconds) throws IOException {
        String endpoint = normalizeBaseUrl(config.baseUrl()) + "/images/edits";
        String boundary = "----SunnyBearImageEdit" + UUID.randomUUID().toString().replace("-", "");

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        writeFormField(out, boundary, "model", request.model());
        writeFormField(out, boundary, "prompt", request.prompt());

        String size = resolveSize(request);
        if (StringUtils.hasText(size)) {
            writeFormField(out, boundary, "size", size);
        }
        writeOptionalExtField(out, boundary, "quality", request.extension(), "quality");
        writeOptionalExtField(out, boundary, "background", request.extension(), "background");
        writeOptionalExtField(out, boundary, "output_format", request.extension(), "outputFormat");
        writeOptionalExtField(out, boundary, "input_fidelity", request.extension(), "inputFidelity");
        Integer n = getIntExt(request.extension(), "n");
        if (n != null && n > 0) {
            writeFormField(out, boundary, "n", String.valueOf(n));
        }

        // 单张图用 image 兼容最广；多张图用 image[]（gpt-image 多图编辑标准）
        List<ReferenceImage> refs = request.referenceImages();
        String fieldName = refs.size() == 1 ? "image" : "image[]";
        for (ReferenceImage ref : refs) {
            writeFileField(out, boundary, fieldName, ref.fileName(), ref.mimeType(), ref.data());
        }

        out.write(("--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));

        return HttpRequest.newBuilder()
                .uri(URI.create(endpoint))
                .timeout(Duration.ofSeconds(timeoutSeconds))
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .header("Authorization", "Bearer " + config.apiKey())
                .POST(HttpRequest.BodyPublishers.ofByteArray(out.toByteArray()))
                .build();
    }

    private static void writeFormField(ByteArrayOutputStream out, String boundary, String name, String value)
            throws IOException {
        String header = "--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"" + name + "\"\r\n\r\n"
                + value + "\r\n";
        out.write(header.getBytes(StandardCharsets.UTF_8));
    }

    private static void writeFileField(ByteArrayOutputStream out, String boundary, String fieldName,
                                       String fileName, String contentType, byte[] data) throws IOException {
        String safeFileName = (fileName == null ? "image.png" : fileName)
                .replace("\"", "_")
                .replace("\r", "")
                .replace("\n", "");
        String header = "--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"" + fieldName + "\"; filename=\"" + safeFileName + "\"\r\n"
                + "Content-Type: " + (StringUtils.hasText(contentType) ? contentType : "image/png") + "\r\n\r\n";
        out.write(header.getBytes(StandardCharsets.UTF_8));
        out.write(data);
        out.write("\r\n".getBytes(StandardCharsets.UTF_8));
    }

    private static void writeOptionalExtField(ByteArrayOutputStream out, String boundary,
                                              String formKey, Map<String, Object> ext, String extKey) throws IOException {
        String val = getStringExt(ext, extKey);
        if (StringUtils.hasText(val)) {
            writeFormField(out, boundary, formKey, val);
        }
    }

    // ==================== 响应解析（兼容 b64_json 与 url） ====================

    private ImageGenerateResult parseResponse(String responseBody) throws ToolExecutor.ToolExecuteException {
        try {
            JsonNode root = objectMapper.readTree(responseBody);
            String outputFormat = root.path("output_format").asText(null);
            String defaultMime = mimeFromOutputFormat(outputFormat);

            JsonNode dataArray = root.path("data");
            if (!dataArray.isArray() || dataArray.isEmpty()) {
                throw new ToolExecutor.ToolExecuteException("OpenAI 响应中缺少 data 图像列表：" + truncate(responseBody, 400));
            }

            List<GeneratedImage> images = new ArrayList<>();
            StringBuilder revisedPrompts = new StringBuilder();

            for (JsonNode item : dataArray) {
                String revised = item.path("revised_prompt").asText(null);
                if (StringUtils.hasText(revised)) {
                    if (!revisedPrompts.isEmpty()) {
                        revisedPrompts.append("\n");
                    }
                    revisedPrompts.append(revised.trim());
                }

                String b64 = item.path("b64_json").asText(null);
                if (StringUtils.hasText(b64)) {
                    byte[] bytes = decodeBase64(b64);
                    String mime = ImageGenerateTool.resolveMimeType(defaultMime, null, bytes);
                    images.add(new GeneratedImage(bytes, mime));
                    continue;
                }

                String url = item.path("url").asText(null);
                if (StringUtils.hasText(url)) {
                    images.add(downloadGeneratedImage(url, defaultMime));
                }
            }

            if (images.isEmpty()) {
                throw new ToolExecutor.ToolExecuteException("OpenAI 响应中未解析出可用图像数据");
            }
            return new ImageGenerateResult(images, revisedPrompts.isEmpty() ? null : revisedPrompts.toString());
        } catch (ToolExecutor.ToolExecuteException e) {
            throw e;
        } catch (Exception e) {
            throw new ToolExecutor.ToolExecuteException("解析 OpenAI 生图响应失败: " + e.getMessage());
        }
    }

    private GeneratedImage downloadGeneratedImage(String url, String fallbackMime)
            throws ToolExecutor.ToolExecuteException {
        try {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(IMAGE_DOWNLOAD_TIMEOUT_S))
                    .GET()
                    .build();
            HttpResponse<byte[]> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofByteArray());
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                throw new ToolExecutor.ToolExecuteException("下载 OpenAI 生成图失败（HTTP " + resp.statusCode() + "）");
            }
            byte[] bytes = resp.body();
            if (bytes == null || bytes.length == 0) {
                throw new ToolExecutor.ToolExecuteException("下载 OpenAI 生成图返回空内容");
            }
            String headerMime = resp.headers().firstValue("Content-Type")
                    .map(v -> v.split(";")[0].trim().toLowerCase(Locale.ROOT))
                    .filter(v -> v.startsWith("image/"))
                    .orElse(fallbackMime);
            String mime = ImageGenerateTool.resolveMimeType(headerMime, url, bytes);
            return new GeneratedImage(bytes, mime);
        } catch (ToolExecutor.ToolExecuteException e) {
            throw e;
        } catch (Exception e) {
            throw new ToolExecutor.ToolExecuteException("下载 OpenAI 生成图异常: " + e.getMessage());
        }
    }

    // ==================== 辅助方法 ====================

    /** 归一化基地址，兼容用户填写到 /v1 或误填 /images/generations 的情况 */
    private static String normalizeBaseUrl(String configuredBaseUrl) {
        String base = StringUtils.hasText(configuredBaseUrl) ? configuredBaseUrl.trim() : DEFAULT_BASE_URL;
        while (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        if (base.endsWith("/images/generations")) {
            base = base.substring(0, base.length() - "/images/generations".length());
        } else if (base.endsWith("/images/edits")) {
            base = base.substring(0, base.length() - "/images/edits".length());
        }
        return base;
    }

    /**
     * 解析 OpenAI 的 size 字段：优先使用显式传入的 size；
     * 若未传 size 但传了 aspectRatio，则映射到对应模型支持的常见横竖方画幅。
     */
    private static String resolveSize(ImageGenerateRequest request) {
        if (StringUtils.hasText(request.size())) {
            return request.size().trim();
        }
        if (!StringUtils.hasText(request.aspectRatio())) {
            return null;
        }
        String ratio = request.aspectRatio().trim();
        String[] parts = ratio.split(":");
        if (parts.length != 2) {
            return null;
        }
        try {
            double w = Double.parseDouble(parts[0].trim());
            double h = Double.parseDouble(parts[1].trim());
            if (w <= 0 || h <= 0) {
                return null;
            }
            boolean isDalle3 = request.model() != null && request.model().toLowerCase(Locale.ROOT).contains("dall-e-3");
            if (Math.abs(w - h) < 1e-6) {
                return "1024x1024";
            }
            if (w > h) {
                return isDalle3 ? "1792x1024" : "1536x1024";
            }
            return isDalle3 ? "1024x1792" : "1024x1536";
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static String mimeFromOutputFormat(String outputFormat) {
        if (!StringUtils.hasText(outputFormat)) {
            return null;
        }
        return switch (outputFormat.trim().toLowerCase(Locale.ROOT)) {
            case "jpeg", "jpg" -> "image/jpeg";
            case "webp" -> "image/webp";
            case "png" -> "image/png";
            default -> null;
        };
    }

    private static void putStringExt(Map<String, Object> target, String targetKey,
                                     Map<String, Object> ext, String extKey) {
        String val = getStringExt(ext, extKey);
        if (StringUtils.hasText(val)) {
            target.put(targetKey, val);
        }
    }

    private static String getStringExt(Map<String, Object> ext, String key) {
        if (ext == null || !ext.containsKey(key) || ext.get(key) == null) {
            return null;
        }
        String val = ext.get(key).toString().trim();
        return StringUtils.hasText(val) ? val : null;
    }

    private static Integer getIntExt(Map<String, Object> ext, String key) {
        if (ext == null || !ext.containsKey(key) || ext.get(key) == null) {
            return null;
        }
        Object raw = ext.get(key);
        if (raw instanceof Number num) {
            return num.intValue();
        }
        try {
            return Integer.parseInt(raw.toString().trim());
        } catch (NumberFormatException ignored) {
            return null;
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
