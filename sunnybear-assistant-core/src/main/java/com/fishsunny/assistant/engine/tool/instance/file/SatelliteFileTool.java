package com.fishsunny.assistant.engine.tool.instance.file;

/*
 * @Usage 卫星机文件双向传输工具 - 经卫星桥接通道在卫星机与本机之间收发单个文件
 *
 * @Project Assistant
 * @Author FlyingFish-SunnyBear
 * @Date 2026/11/23
 */

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fishsunny.assistant.engine.protocol.project.entity.ChatSession;
import com.fishsunny.assistant.engine.tool.ToolExecutor;
import com.fishsunny.assistant.engine.tool.framework.*;
import com.fishsunny.assistant.engine.tool.framework.annotation.ToolIncludeContext;
import com.fishsunny.assistant.engine.tool.framework.annotation.ToolKitComponent;
import com.fishsunny.assistant.engine.tool.instance.FileToolKit;
import com.fishsunny.assistant.engine.tool.service.satellite.service.SatelliteBridgeService;
import com.fishsunny.assistant.utils.SessionFileManager;
import lombok.Data;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.util.StringUtils;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 卫星机文件双向传输工具：通过 direction 参数控制 download（卫星机→本机）或 upload（本机→卫星机）。
 * <p>
 * 与 {@link FileDownloadTool} 的分工：那个从 URL 下载，这个在卫星机与本机的本地磁盘之间直传文件。
 * 传输不设超时，卫星机拒绝、传输出错或连接断开才会失败；两端自动创建父目录、直接覆盖同名文件、
 * 传输失败自动清理半成品，不做弹窗确认。
 * </p>
 */
@ToolKitComponent(FileToolKit.class)
@ConditionalOnExpression("${engine.tool.file.enable:true} && ${engine.tool.file.satellite-file.enable:true}")
public class SatelliteFileTool implements ToolHandler {

    public static final String NAME = "satellite_file_tool";

    private final ObjectMapper objectMapper;
    private final SatelliteBridgeService satelliteBridgeService;
    private final SessionFileManager sessionFileManager;

    public SatelliteFileTool(ObjectMapper objectMapper,
                             SatelliteBridgeService satelliteBridgeService,
                             SessionFileManager sessionFileManager) {
        this.objectMapper = objectMapper;
        this.satelliteBridgeService = satelliteBridgeService;
        this.sessionFileManager = sessionFileManager;
    }

    @Override
    @ToolIncludeContext(key = "chatSession", type = ChatSession.class)
    public ToolExecutor.ToolExecuteResponse action(String argumentsJson, Map<String, Object> context)
            throws ToolExecutor.ToolExecuteException {
        Arguments arguments;
        try {
            arguments = objectMapper.readValue(argumentsJson, Arguments.class);
        } catch (Exception e) {
            throw new ToolExecutor.ToolExecuteException("参数解析失败: " + e.getMessage());
        }
        if (!StringUtils.hasText(arguments.getDirection())) {
            throw new ToolExecutor.ToolExecuteException("参数 direction 不能为空（填 download 或 upload）");
        }
        String direction = arguments.getDirection().trim().toLowerCase(Locale.ROOT);
        if (!"download".equals(direction) && !"upload".equals(direction)) {
            throw new ToolExecutor.ToolExecuteException(
                    "参数 direction 非法（" + arguments.getDirection() + "），仅支持 download 或 upload");
        }
        if (!StringUtils.hasText(arguments.getDevice())) {
            throw new ToolExecutor.ToolExecuteException("参数 device 不能为空");
        }
        if (!StringUtils.hasText(arguments.getRemotePath())) {
            throw new ToolExecutor.ToolExecuteException("参数 remotePath 不能为空");
        }
        if (!StringUtils.hasText(arguments.getPath())) {
            throw new ToolExecutor.ToolExecuteException("参数 path 不能为空");
        }

        ChatSession chatSession = (ChatSession) context.get("chatSession");
        String sessionId = chatSession == null ? null : chatSession.getId();

        // 支持 sessionId:相对路径 指代当前会话沙箱，其余按文件系统路径处理
        Path localPath = sessionFileManager.resolveToolPath(arguments.getPath().trim(), sessionId).path();
        String device = arguments.getDevice().trim();
        String remotePath = arguments.getRemotePath().trim();

        if ("download".equals(direction)) {
            Path parent = localPath.getParent();
            if (parent != null && !Files.exists(parent)) {
                try {
                    Files.createDirectories(parent);
                } catch (IOException e) {
                    throw new ToolExecutor.ToolExecuteException("无法创建父目录: " + parent + "，" + e.getMessage());
                }
            }

            SatelliteBridgeService.DownloadResult result = satelliteBridgeService.download(
                    device, remotePath, localPath);

            StringBuilder sb = new StringBuilder();
            sb.append("文件已从卫星机下载完成\n\n");
            sb.append("卫星机: ").append(result.deviceId()).append("\n");
            sb.append("远端文件: ").append(result.remotePath()).append("\n");
            sb.append("保存路径: ").append(result.savePath()).append("\n");
            sb.append("文件大小: ").append(ToolKit.formatSize(result.size()))
                    .append("（").append(result.size()).append(" 字节）\n");
            sb.append(String.format("耗时: %.1f 秒", result.costMs() / 1000.0)).append("\n");
            return new ToolExecutor.ToolExecuteResponse(name(), sb.toString());
        } else {
            SatelliteBridgeService.UploadResult result = satelliteBridgeService.upload(
                    device, localPath, remotePath);

            StringBuilder sb = new StringBuilder();
            sb.append("文件已上传到卫星机\n\n");
            sb.append("卫星机: ").append(result.deviceId()).append("\n");
            sb.append("本机文件: ").append(result.sourcePath()).append("\n");
            sb.append("远端路径: ").append(result.remotePath()).append("\n");
            sb.append("文件大小: ").append(ToolKit.formatSize(result.size()))
                    .append("（").append(result.size()).append(" 字节）\n");
            sb.append(String.format("耗时: %.1f 秒", result.costMs() / 1000.0)).append("\n");
            return new ToolExecutor.ToolExecuteResponse(name(), sb.toString());
        }
    }

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public ToolRegister getRegister() {
        return new ToolRegister()
                .setName(NAME)
                .setDescription("在卫星机（远程设备）与本机之间双向传输单个文件。"
                        + "direction 填 download（卫星机→本机）或 upload（本机→卫星机），"
                        + "device 填卫星机 deviceId（如 FlyingFish），"
                        + "remotePath 为卫星机上的文件绝对路径（含文件名），"
                        + "path 为本机文件路径（必填，含文件名，支持绝对路径或 sessionId:相对路径）。"
                        + "传输完成前会一直等待，不设超时。")
                .setRequired(List.of("direction", "device", "remotePath", "path"))
                .setParameters(List.of(
                        new ToolRegister.Parameters("direction", "string", "传输方向（必填）：download（从卫星机拉回本机）或 upload（从本机推到卫星机）"),
                        new ToolRegister.Parameters("device", "string", "目标卫星机 deviceId，例如 FlyingFish"),
                        new ToolRegister.Parameters("remotePath", "string", "卫星机上的文件绝对路径（含文件名），例如 D:\\models\\test.safetensors"),
                        new ToolRegister.Parameters("path", "string", "本机文件路径（必填，含文件名），绝对路径或 sessionId:相对路径，例如 E:\\downloads\\test.safetensors")
                ));
    }

    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    private static class Arguments {
        private String direction;
        private String device;
        private String remotePath;
        private String path;
    }
}
