package com.fishsunny.assistant.engine.tool.instance.view.imagegen;

/*
 * @Usage 闭源图像生成/编辑统一路由工具（设计对标 AgentTool）。
 *        工具本身不感知具体服务商协议，仅面向 ImageGenerateComponent 统一接口：
 *        - 动态聚合并暴露已配置认证（api-key + model）的组件清单与各自扩展参数；
 *        - 统一加载参考图（会话文件 / 本地绝对路径 / HTTP URL）用于图生图与多图编辑；
 *        - 统一把生成图落盘至当前会话目录，支持 Markdown 链接与 raw 多模态原图两种返回方式。
 *
 * @Project sunnybear-assistant-core
 * @Author FlyingFish-SunnyBear
 */

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fishsunny.assistant.engine.ContentType;
import com.fishsunny.assistant.engine.protocol.project.entity.ChatSession;
import com.fishsunny.assistant.engine.tool.ToolExecutor;
import com.fishsunny.assistant.engine.tool.framework.MultimodalResultAble;
import com.fishsunny.assistant.engine.tool.framework.ToolHandler;
import com.fishsunny.assistant.engine.tool.framework.ToolRegister;
import com.fishsunny.assistant.engine.tool.framework.annotation.ToolIncludeContext;
import com.fishsunny.assistant.engine.tool.framework.annotation.ToolKitComponent;
import com.fishsunny.assistant.engine.tool.instance.ViewToolKit;
import com.fishsunny.assistant.utils.SessionFileManager;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.util.StringUtils;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;

@Slf4j
@ToolKitComponent(ViewToolKit.class)
@ConditionalOnExpression("${engine.tool.view.enable:true} && ${engine.tool.view.image-gen.enable:true}")
public class ImageGenerateTool implements ToolHandler, MultimodalResultAble {

    public static final String NAME = "image_generate_tool";

    private static final String PARAM_PROVIDER = "provider";
    private static final String PARAM_PROMPT = "prompt";
    private static final String PARAM_REFERENCE_IMAGES = "referenceImages";
    private static final String PARAM_ASPECT_RATIO = "aspectRatio";
    private static final String PARAM_SIZE = "size";
    private static final String PARAM_MODEL = "model";
    private static final String PARAM_RAW = "raw";
    private static final String PARAM_EXTENSION = "extension";

    /** 参考图网络下载超时（秒） */
    private static final int REFERENCE_DOWNLOAD_TIMEOUT_S = 30;
    /** 单张参考图大小上限（25MB），避免误把超大文件塞进请求体 */
    private static final long MAX_REFERENCE_IMAGE_BYTES = 25L * 1024 * 1024;

    /** 全部注册的生图组件（保持注入顺序） */
    private final Map<String, ImageGenerateComponent> allComponents;
    private final ImageGenerateProperties properties;
    private final ObjectMapper objectMapper;
    private final SessionFileManager sessionFileManager;
    private final HttpClient httpClient;

    public ImageGenerateTool(List<ImageGenerateComponent> components,
                             ImageGenerateProperties properties,
                             ObjectMapper objectMapper,
                             SessionFileManager sessionFileManager,
                             @Qualifier("aiHttpClient") HttpClient httpClient) {
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.sessionFileManager = sessionFileManager;
        this.httpClient = httpClient;

        this.allComponents = new LinkedHashMap<>();
        for (ImageGenerateComponent component : components) {
            this.allComponents.put(component.name(), component);
        }
    }

    /** 筛选当前配置就绪（api-key 与 model 均已填写）的可用组件 */
    private Map<String, ImageGenerateComponent> availableComponents() {
        Map<String, ImageGenerateComponent> available = new LinkedHashMap<>();
        for (Map.Entry<String, ImageGenerateComponent> entry : allComponents.entrySet()) {
            if (properties.resolveAvailable(entry.getKey()) != null) {
                available.put(entry.getKey(), entry.getValue());
            }
        }
        return available;
    }

    /**
     * 现调现拼工具注册信息：描述与扩展参数仅包含当前已配置就绪的服务商。
     */
    private ToolRegister buildRegister() {
        Map<String, ImageGenerateComponent> available = availableComponents();

        StringBuilder desc = new StringBuilder(
                "调用闭源图像生成/编辑 API 生成图片或基于参考图进行编辑（图生图 / 多图参考一致性编辑）。"
                        + "生成图会自动保存到当前会话目录，回复用户时请使用返回的 Markdown 链接展示图片。"
        );
        if (available.isEmpty()) {
            desc.append("\n\n当前没有可用的闭源图像生成服务商（需在 application.yml 的 "
                    + "engine.tool.view.image-gen.providers 中配置 api-key 和 model）。");
        } else {
            desc.append("\n\n可用服务商：\n");
            for (ImageGenerateComponent component : available.values()) {
                ImageGenerateProperties.ResolvedProviderConfig cfg = properties.resolveAvailable(component.name());
                desc.append("- **").append(component.name()).append("**");
                if (cfg != null) {
                    desc.append("（默认模型：").append(cfg.model()).append("）");
                }
                desc.append("：").append(component.description()).append("\n");

                List<ToolRegister.Parameters> extProps = component.extensionProperties();
                if (extProps != null && !extProps.isEmpty()) {
                    desc.append("  专属扩展参数（经 extension 透传）：\n");
                    for (ToolRegister.Parameters prop : extProps) {
                        desc.append("  - ").append(prop.getParameterName())
                                .append(" (").append(prop.getType()).append(")：")
                                .append(prop.getDescription() == null ? "" : prop.getDescription())
                                .append("\n");
                    }
                }
            }
        }

        String providerList = available.isEmpty() ? "（无）" : String.join(", ", available.keySet());
        List<ToolRegister.Parameters> parameters = new ArrayList<>();

        parameters.add(new ToolRegister.Parameters()
                .setParameterName(PARAM_PROMPT)
                .setType("string")
                .setDescription("生图或改图提示词。进行参考图编辑时，请明确说明要修改的部分与需要保持不变的元素。"));

        parameters.add(new ToolRegister.Parameters()
                .setParameterName(PARAM_PROVIDER)
                .setType("string")
                .setDescription("闭源图像服务商名称，可选：" + providerList + "。省略时默认使用第一个可用服务商。"));

        parameters.add(new ToolRegister.Parameters()
                .setParameterName(PARAM_REFERENCE_IMAGES)
                .setType("array")
                .setItems(ToolRegister.Parameters.item("string",
                        "单张参考图路径：支持会话文件引用（sessionId:文件名 或 真实会话ID:文件名）、本地文件绝对路径、或 http/https 图片链接。"))
                .setDescription("参考图列表（可选）。不传为纯文生图；传入 1 张或多张即为参考图编辑（图生图 / 局部修改 / 风格与角色一致性融合）。"));

        parameters.add(new ToolRegister.Parameters()
                .setParameterName(PARAM_ASPECT_RATIO)
                .setType("string")
                .setDescription("目标画幅比例（可选），例如 1:1、16:9、9:16、4:3、3:4、3:2、2:3。"));

        parameters.add(new ToolRegister.Parameters()
                .setParameterName(PARAM_SIZE)
                .setType("string")
                .setDescription("目标尺寸或清晰度档位（可选）。例如 OpenAI 的 1024x1024 / 1536x1024 / 1024x1536 / auto，或 Gemini 的 1K / 2K / 4K。"));

        parameters.add(new ToolRegister.Parameters()
                .setParameterName(PARAM_MODEL)
                .setType("string")
                .setDescription("覆盖该服务商配置中的默认模型名称（可选）；不填则使用配置里的默认模型。"));

        parameters.add(new ToolRegister.Parameters()
                .setParameterName(PARAM_RAW)
                .setType("boolean")
                .setDescription("是否将生成图以原始多模态图片形式直接返回给模型查看，默认 false。"
                        + "false：直接落盘并在正文返回 Markdown 图片链接；"
                        + "true：通过多模态返回原图供模型检查细节，正文仅列出文件名与会话引用。"));

        // 聚合各可用组件申报的专属扩展字段（好莱坞原则，去重保序）
        Map<String, ToolRegister.Parameters> mergedExt = new LinkedHashMap<>();
        for (ImageGenerateComponent component : available.values()) {
            List<ToolRegister.Parameters> declared = component.extensionProperties();
            if (declared != null) {
                for (ToolRegister.Parameters prop : declared) {
                    if (prop != null && StringUtils.hasText(prop.getParameterName())) {
                        mergedExt.putIfAbsent(prop.getParameterName(), prop);
                    }
                }
            }
        }
        if (!mergedExt.isEmpty()) {
            parameters.add(new ToolRegister.Parameters()
                    .setParameterName(PARAM_EXTENSION)
                    .setType("object")
                    .setDescription("透传给所选服务商的专属扩展参数（可选）。每个字段归属见上方服务商清单，其余服务商会自动忽略。")
                    .setProperties(new ArrayList<>(mergedExt.values())));
        }

        return new ToolRegister()
                .setName(NAME)
                .setDescription(desc.toString())
                .setRequired(List.of(PARAM_PROMPT))
                .setParameters(parameters);
    }

    @Override
    @ToolIncludeContext(key = "chatSession", type = ChatSession.class)
    public ToolExecutor.ToolExecuteResponse action(String argumentsJson, Map<String, Object> context)
            throws ToolExecutor.ToolExecuteException {
        Arguments args;
        try {
            args = objectMapper.readValue(argumentsJson, Arguments.class);
        } catch (Exception e) {
            throw new ToolExecutor.ToolExecuteException("参数解析失败: " + e.getMessage());
        }
        if (args == null || !StringUtils.hasText(args.getPrompt())) {
            throw new ToolExecutor.ToolExecuteException("参数 prompt 不能为空");
        }

        Map<String, ImageGenerateComponent> available = availableComponents();
        if (available.isEmpty()) {
            throw new ToolExecutor.ToolExecuteException(
                    "当前没有可用的闭源图像生成服务商，请先在 application.yml 的 engine.tool.view.image-gen.providers 下配置 api-key 和 model");
        }

        String providerName = StringUtils.hasText(args.getProvider())
                ? args.getProvider().trim()
                : available.keySet().iterator().next();

        ImageGenerateComponent component = available.get(providerName);
        if (component == null) {
            throw new ToolExecutor.ToolExecuteException(
                    "未知或未启用的图像生成服务商: " + providerName + "，当前可用：" + String.join(", ", available.keySet()));
        }

        ImageGenerateProperties.ResolvedProviderConfig config = properties.resolveAvailable(providerName);
        if (config == null) {
            throw new ToolExecutor.ToolExecuteException(
                    "图像生成服务商 [" + providerName + "] 未配置完整的 api-key 和 model");
        }

        ChatSession chatSession = (ChatSession) context.get("chatSession");
        String sessionId = chatSession == null ? null : chatSession.getId();
        if (!StringUtils.hasText(sessionId)) {
            throw new ToolExecutor.ToolExecuteException("无法确定当前会话，生成的图片无法保存");
        }

        // 1. 加载参考图（可选）
        List<ImageGenerateComponent.ReferenceImage> referenceImages =
                loadReferenceImages(args.getReferenceImages(), sessionId);

        // 2. 组装统一请求并路由给对应组件
        String targetModel = StringUtils.hasText(args.getModel()) ? args.getModel().trim() : config.model();
        ImageGenerateComponent.ImageGenerateRequest request = new ImageGenerateComponent.ImageGenerateRequest(
                args.getPrompt().trim(),
                targetModel,
                trimToNull(args.getAspectRatio()),
                trimToNull(args.getSize()),
                referenceImages,
                args.getExtension() == null ? Map.of() : args.getExtension()
        );

        ImageGenerateComponent.ImageGenerateResult result = component.generate(request, config);
        if (result == null || result.images() == null || result.images().isEmpty()) {
            String hint = (result != null && StringUtils.hasText(result.text()))
                    ? "，模型返回说明：" + result.text()
                    : "";
            throw new ToolExecutor.ToolExecuteException("服务商 [" + providerName + "] 未返回任何图像" + hint);
        }

        // 3. 统一落盘并组装响应
        boolean raw = Boolean.TRUE.equals(args.getRaw());
        return assembleResponse(providerName, targetModel, result, sessionId, raw);
    }

    private ToolExecutor.ToolExecuteResponse assembleResponse(String providerName,
                                                              String model,
                                                              ImageGenerateComponent.ImageGenerateResult result,
                                                              String sessionId,
                                                              boolean raw) throws ToolExecutor.ToolExecuteException {
        StringBuilder sb = new StringBuilder();
        sb.append("生成成功（服务商：").append(providerName)
                .append("，模型：").append(model)
                .append("，共 ").append(result.images().size()).append(" 张）。\n");

        if (StringUtils.hasText(result.text())) {
            sb.append("模型说明：").append(result.text().trim()).append("\n");
        }
        sb.append("\n");

        List<PendingModalImage> modalImages = new ArrayList<>();
        String batchPrefix = "img_" + providerName + "_" + UUID.randomUUID().toString().substring(0, 8);

        for (int i = 0; i < result.images().size(); i++) {
            ImageGenerateComponent.GeneratedImage image = result.images().get(i);
            if (image == null || image.data() == null || image.data().length == 0) {
                continue;
            }
            String ext = extensionFromMime(image.mimeType(), image.data());
            String fileName = result.images().size() == 1
                    ? batchPrefix + "." + ext
                    : batchPrefix + "_" + (i + 1) + "." + ext;

            if (raw) {
                // raw=true：落盘与引用回写交由 ToolExecutor -> MultimodalResultAble.writeFile 统一完成，避免重复写盘
                modalImages.add(new PendingModalImage(fileName, Base64.getEncoder().encodeToString(image.data())));
                String ref = sessionFileManager.buildRef(sessionId, fileName);
                String proxyUrl = "/file/proxy?path=" + URLEncoder.encode(ref, StandardCharsets.UTF_8);
                sb.append("生成图：").append(fileName)
                        .append("（会话文件引用：").append(SessionFileManager.buildSessionMarker(fileName))
                        .append("，展示地址：").append(proxyUrl).append("）\n");
            } else {
                try {
                    String ref = sessionFileManager.writeSessionFile(sessionId, fileName, image.data());
                    String proxyUrl = "/file/proxy?path=" + URLEncoder.encode(ref, StandardCharsets.UTF_8);
                    sb.append("![生成图 - ").append(fileName).append("](").append(proxyUrl).append(")\n");
                    sb.append("会话文件引用（可用于后续参考图编辑）：").append(SessionFileManager.buildSessionMarker(fileName)).append("\n");
                } catch (IOException e) {
                    throw new ToolExecutor.ToolExecuteException("保存生成图到会话目录失败: " + e.getMessage());
                }
            }
        }

        ToolExecutor.ToolExecuteResponse response = new ToolExecutor.ToolExecuteResponse(NAME, sb.toString().trim());
        if (raw) {
            for (PendingModalImage img : modalImages) {
                response.modalContent(img.fileName(), ContentType.IMAGE, img.base64());
            }
        }
        return response;
    }

    // ==================== 参考图加载 ====================

    private List<ImageGenerateComponent.ReferenceImage> loadReferenceImages(List<String> paths, String sessionId)
            throws ToolExecutor.ToolExecuteException {
        if (paths == null || paths.isEmpty()) {
            return List.of();
        }
        List<ImageGenerateComponent.ReferenceImage> images = new ArrayList<>(paths.size());
        for (int i = 0; i < paths.size(); i++) {
            String rawPath = paths.get(i);
            if (!StringUtils.hasText(rawPath)) {
                continue;
            }
            String trimmed = rawPath.trim();
            if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
                images.add(downloadReferenceImage(trimmed, i + 1));
            } else {
                images.add(readLocalReferenceImage(trimmed, sessionId, i + 1));
            }
        }
        return images;
    }

    private ImageGenerateComponent.ReferenceImage downloadReferenceImage(String url, int index)
            throws ToolExecutor.ToolExecuteException {
        try {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(REFERENCE_DOWNLOAD_TIMEOUT_S))
                    .GET()
                    .build();
            HttpResponse<byte[]> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofByteArray());
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                throw new ToolExecutor.ToolExecuteException(
                        "下载参考图失败 [" + url + "]，HTTP " + resp.statusCode());
            }
            byte[] bytes = resp.body();
            validateReferenceBytes(bytes, url);

            String headerMime = resp.headers().firstValue("Content-Type")
                    .map(v -> v.split(";")[0].trim().toLowerCase(Locale.ROOT))
                    .filter(v -> v.startsWith("image/"))
                    .orElse(null);
            String mimeType = resolveMimeType(headerMime, url, bytes);
            String fileName = "ref_" + index + "." + extensionFromMime(mimeType, bytes);
            return new ImageGenerateComponent.ReferenceImage(fileName, mimeType, bytes);
        } catch (ToolExecutor.ToolExecuteException e) {
            throw e;
        } catch (Exception e) {
            throw new ToolExecutor.ToolExecuteException("下载参考图异常 [" + url + "]: " + e.getMessage());
        }
    }

    private ImageGenerateComponent.ReferenceImage readLocalReferenceImage(String pathStr, String sessionId, int index)
            throws ToolExecutor.ToolExecuteException {
        try {
            SessionFileManager.ResolvedPath resolved = sessionFileManager.resolveToolPath(pathStr, sessionId);
            Path filePath = resolved.path();
            if (!Files.exists(filePath) || !Files.isRegularFile(filePath)) {
                throw new ToolExecutor.ToolExecuteException("参考图不存在: " + pathStr);
            }
            long fileSize = Files.size(filePath);
            if (fileSize > MAX_REFERENCE_IMAGE_BYTES) {
                throw new ToolExecutor.ToolExecuteException(
                        "参考图过大（" + (fileSize / 1024 / 1024) + "MB），超过 25MB 上限: " + pathStr);
            }
            byte[] bytes = Files.readAllBytes(filePath);
            validateReferenceBytes(bytes, pathStr);

            String fileName = filePath.getFileName() != null
                    ? filePath.getFileName().toString()
                    : "ref_" + index + ".png";
            String mimeType = resolveMimeType(null, fileName, bytes);
            return new ImageGenerateComponent.ReferenceImage(fileName, mimeType, bytes);
        } catch (ToolExecutor.ToolExecuteException e) {
            throw e;
        } catch (Exception e) {
            throw new ToolExecutor.ToolExecuteException("读取参考图失败 [" + pathStr + "]: " + e.getMessage());
        }
    }

    private void validateReferenceBytes(byte[] bytes, String source) throws ToolExecutor.ToolExecuteException {
        if (bytes == null || bytes.length == 0) {
            throw new ToolExecutor.ToolExecuteException("参考图内容为空: " + source);
        }
        if (bytes.length > MAX_REFERENCE_IMAGE_BYTES) {
            throw new ToolExecutor.ToolExecuteException(
                    "参考图过大（" + (bytes.length / 1024 / 1024) + "MB），超过 25MB 上限: " + source);
        }
    }

    /** 优先魔数，再看给定 MIME，最后看扩展名，兜底 image/png */
    static String resolveMimeType(String hintMime, String fileNameOrUrl, byte[] bytes) {
        String sniffed = sniffImageMime(bytes);
        if (sniffed != null) {
            return sniffed;
        }
        if (StringUtils.hasText(hintMime) && hintMime.startsWith("image/")) {
            return hintMime;
        }
        if (StringUtils.hasText(fileNameOrUrl)) {
            String lower = fileNameOrUrl.toLowerCase(Locale.ROOT);
            int q = lower.indexOf('?');
            if (q >= 0) {
                lower = lower.substring(0, q);
            }
            if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) {
                return "image/jpeg";
            }
            if (lower.endsWith(".webp")) {
                return "image/webp";
            }
            if (lower.endsWith(".gif")) {
                return "image/gif";
            }
        }
        return "image/png";
    }

    static String sniffImageMime(byte[] bytes) {
        if (bytes == null || bytes.length < 4) {
            return null;
        }
        // PNG: 89 50 4E 47
        if ((bytes[0] & 0xFF) == 0x89 && bytes[1] == 0x50 && bytes[2] == 0x4E && bytes[3] == 0x47) {
            return "image/png";
        }
        // JPEG: FF D8 FF
        if ((bytes[0] & 0xFF) == 0xFF && (bytes[1] & 0xFF) == 0xD8 && (bytes[2] & 0xFF) == 0xFF) {
            return "image/jpeg";
        }
        // GIF: GIF8
        if (bytes[0] == 'G' && bytes[1] == 'I' && bytes[2] == 'F' && bytes[3] == '8') {
            return "image/gif";
        }
        // WEBP: RIFF....WEBP
        if (bytes.length >= 12
                && bytes[0] == 'R' && bytes[1] == 'I' && bytes[2] == 'F' && bytes[3] == 'F'
                && bytes[8] == 'W' && bytes[9] == 'E' && bytes[10] == 'B' && bytes[11] == 'P') {
            return "image/webp";
        }
        return null;
    }

    static String extensionFromMime(String mimeType, byte[] bytes) {
        String effective = resolveMimeType(mimeType, null, bytes);
        return switch (effective) {
            case "image/jpeg" -> "jpg";
            case "image/webp" -> "webp";
            case "image/gif" -> "gif";
            default -> "png";
        };
    }

    private static String trimToNull(String s) {
        return StringUtils.hasText(s) ? s.trim() : null;
    }

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public ToolRegister getRegister() {
        return buildRegister();
    }

    private record PendingModalImage(String fileName, String base64) {
    }

    @Data
    private static class Arguments {
        private String provider;
        private String prompt;
        private List<String> referenceImages;
        private String aspectRatio;
        private String size;
        private String model;
        private Boolean raw;
        private Map<String, Object> extension;
    }
}
