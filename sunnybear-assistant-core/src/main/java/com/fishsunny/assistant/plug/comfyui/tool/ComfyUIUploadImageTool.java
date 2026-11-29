package com.fishsunny.assistant.plug.comfyui.tool;

/*
 * @Usage ComfyUI 参考图上传工具 - 把本机图片推到卫星机的 input 目录，供 LoadImage 等节点引用
 *
 * @Project Assistant
 * @Author FlyingFish-SunnyBear
 * @Date 2026/11/29
 */

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fishsunny.assistant.engine.protocol.project.entity.ChatSession;
import com.fishsunny.assistant.engine.tool.ToolExecutor;
import com.fishsunny.assistant.engine.tool.framework.ToolHandler;
import com.fishsunny.assistant.engine.tool.framework.ToolRegister;
import com.fishsunny.assistant.engine.tool.framework.annotation.ToolIncludeContext;
import com.fishsunny.assistant.engine.tool.framework.annotation.ToolKitComponent;
import com.fishsunny.assistant.plug.comfyui.service.ComfyUIService;
import lombok.Data;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.util.StringUtils;

import java.util.List;
import java.util.Map;

/**
 * 把本机图片上传到 ComfyUI 的 input 目录，供图生图、ControlNet、局部重绘等需要参考图的 workflow 使用。
 * <p>
 * 与生成侧对称：generate 把 output 目录的图拉回会话，本工具把会话里的图推到 input 目录。
 * 文件经卫星桥接通道直传，不走 ComfyUI 的 {@code POST /upload/image}。
 * </p>
 * <p>
 * 同名文件直接覆盖（不自动加序号）：LoadImage 里填的就是文件名，覆盖语义让重跑同一次生成时
 * 不会在 input 目录攒出一堆 {@code _1}、{@code _2} 的垃圾。
 * </p>
 */
@ToolKitComponent(ComfyUIToolKit.class)
@ConditionalOnExpression("${plug.comfyui.tool.enable:true} && ${plug.comfyui.tool.upload.enable:true}")
public class ComfyUIUploadImageTool implements ToolHandler {

    public static final String NAME = "comfyui_upload_image";

    private final ObjectMapper objectMapper;
    private final ToolRegister register;
    private final ComfyUIService comfyUIService;

    public ComfyUIUploadImageTool(ObjectMapper objectMapper, ComfyUIService comfyUIService) {
        this.objectMapper = objectMapper;
        this.comfyUIService = comfyUIService;

        register = new ToolRegister()
                .setName(NAME)
                .setDescription("""
                        把本机图片上传到 ComfyUI 的 input 目录，供图生图 / ControlNet / 局部重绘等工作流引用。\
                        images 支持一次传多张，元素为本机绝对路径或 sessionId:相对路径。\
                        subdir 可选，指定 input 目录下的相对子目录（如 controlnet），省略则落在 input 根目录。\
                        同名文件直接覆盖。返回 JSON 含 uploaded（已上传文件，每个条目带 imageRef）、\
                        failed（失败原因）与 inputDir。要点：把 LoadImage 节点的 image 字段填成 imageRef 即可，\
                        不要填 remotePath（那是卫星机绝对路径，ComfyUI 不认）。""")
                .setRequired(List.of("images"));

        register.setParameters(List.of(
                new ToolRegister.Parameters()
                        .setParameterName("images")
                        .setType("array")
                        .setDescription("要上传的图片路径列表，支持本机绝对路径或 sessionId:相对路径")
                        .setItems(ToolRegister.Parameters.item("string", "图片路径")),
                new ToolRegister.Parameters()
                        .setParameterName("subdir")
                        .setType("string")
                        .setDescription("（可选）input 目录下的相对子目录，例如 controlnet、mask；省略则落在 input 根目录")
        ));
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
        if (args == null || args.getImages() == null || args.getImages().isEmpty()) {
            throw new ToolExecutor.ToolExecuteException("参数 images 不能为空");
        }
        if (!StringUtils.hasText(args.getImages().get(0))) {
            throw new ToolExecutor.ToolExecuteException("参数 images 第一个元素为空");
        }

        ChatSession chatSession = (ChatSession) context.get("chatSession");
        String sessionId = chatSession == null ? null : chatSession.getId();

        String result = comfyUIService.uploadImages(args.getImages(), args.getSubdir(), sessionId);
        return new ToolExecutor.ToolExecuteResponse(NAME, result);
    }

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public ToolRegister getRegister() {
        return register;
    }

    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    private static class Arguments {
        private List<String> images;
        private String subdir;
    }
}
