package com.fishsunny.assistant.engine.tool.instance.view.imagegen;

/*
 * @Usage 闭源图像生成组件统一接口（对标 SubAgentComponent 的组件路由设计）。
 *        实现它的类是专为 image_generate_tool 服务的普通 Spring 组件，不实现 ToolHandler、
 *        不进入任何工具表；外层 ImageGenerateTool 按 name() 路由，统一负责参考图读取、
 *        生成图落盘会话目录与多模态/Markdown 返回。
 *        各组件只需专注“把请求发给对应服务商，把图片字节拿回来”。
 *
 * @Project sunnybear-assistant-core
 * @Author FlyingFish-SunnyBear
 */

import com.fishsunny.assistant.engine.tool.ToolExecutor;
import com.fishsunny.assistant.engine.tool.framework.ToolRegister;

import java.util.List;
import java.util.Map;

public interface ImageGenerateComponent {

    /** 组件名称：image_generate_tool 的 provider 参数值，同时对应配置 providers map 的 key */
    String name();

    /** 本组件能力简介，拼进 image_generate_tool 的可用服务商清单 */
    String description();

    /**
     * 本组件专属的扩展参数（可选），由外层 ImageGenerateTool 平铺聚合进 extension 参数。
     * 默认无扩展参数。
     */
    default List<ToolRegister.Parameters> extensionProperties() {
        return List.of();
    }

    /**
     * 执行文生图或参考图编辑。
     *
     * @param request 统一生图请求（已由外层解析好参考图字节与最终模型名）
     * @param config  该服务商已解析的认证与地址配置
     * @return 生成的图片列表与可选文本说明
     */
    ImageGenerateResult generate(ImageGenerateRequest request,
                                 ImageGenerateProperties.ResolvedProviderConfig config)
            throws ToolExecutor.ToolExecuteException;

    /** 已读取完成的参考图 */
    record ReferenceImage(String fileName, String mimeType, byte[] data) {
    }

    /** 统一生图 / 改图入参 */
    record ImageGenerateRequest(
            String prompt,
            String model,
            String aspectRatio,
            String size,
            List<ReferenceImage> referenceImages,
            Map<String, Object> extension
    ) {
        public boolean hasReferenceImages() {
            return referenceImages != null && !referenceImages.isEmpty();
        }
    }

    /** 单张生成图原始字节与 MIME 类型 */
    record GeneratedImage(byte[] data, String mimeType) {
    }

    /** 组件返回结果：图片列表 + 可选模型附言/修订提示词 */
    record ImageGenerateResult(List<GeneratedImage> images, String text) {
    }
}
