package com.fishsunny.assistant.engine.tool.instance.os;

/*
 * @Usage Python 代码执行工具：接受任意 Python 代码，经安全审查后复用脚本执行内核在本机或卫星机运行。
 *
 * @Project Assistant
 * @Author FlyingFish-SunnyBear
 * @Date 2026/12/25
 */

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fishsunny.assistant.engine.protocol.project.entity.ChatSession;
import com.fishsunny.assistant.engine.tool.ToolExecutor;
import com.fishsunny.assistant.engine.tool.framework.ToolHandler;
import com.fishsunny.assistant.engine.tool.framework.ToolKit;
import com.fishsunny.assistant.engine.tool.framework.ToolRegister;
import com.fishsunny.assistant.engine.tool.framework.annotation.ToolIncludeContext;
import com.fishsunny.assistant.engine.tool.framework.annotation.ToolKitComponent;
import com.fishsunny.assistant.engine.tool.instance.OSToolKit;
import com.fishsunny.assistant.engine.tool.instance.os.executor.LocalScriptExecutor;
import com.fishsunny.assistant.engine.tool.instance.os.executor.SatelliteScriptExecutor;
import com.fishsunny.assistant.engine.tool.instance.os.executor.ScriptExecRequest;
import com.fishsunny.assistant.engine.tool.instance.os.executor.ScriptExecutor;
import com.fishsunny.assistant.engine.tool.service.satellite.service.SatelliteBridgeService;
import com.fishsunny.assistant.engine.tool.service.security.ReviewResult;
import com.fishsunny.assistant.engine.tool.service.security.SecurityService;
import lombok.Data;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.util.StringUtils;
import org.springframework.web.socket.WebSocketSession;

import java.util.List;
import java.util.Map;

/**
 * Python 代码执行工具。
 * <p>
 * 复用 {@link CommandTool.Settings} 的安全模式、超时与输出上限配置，
 * 走与 {@link CommandTool} 同一套 AI 安全审查与用户确认闸门（不含命令行黑白名单）；
 * 放行后直接复用 {@link LocalScriptExecutor} / {@link SatelliteScriptExecutor} 执行内核，
 * 跳过固定扩展脚本查找与占位符解析，支持可选工作目录（cwd）与解释器（interpreter）。
 * </p>
 */
@ToolKitComponent(OSToolKit.class)
@ConditionalOnExpression("${engine.tool.os.enable:true} && ${engine.tool.os.python.enable:true}")
public class PythonCommandTool implements ToolHandler {

    public static final String NAME = "python_command_tool";
    private static final String SCRIPT_TYPE = "python";
    private static final int TITLE_MAX_LENGTH = 60;

    private final ObjectMapper objectMapper;
    private final CommandTool.Settings settings;
    private final SecurityService securityService;
    private final SatelliteBridgeService satelliteBridgeService;
    private final LocalScriptExecutor localScriptExecutor;
    private final SatelliteScriptExecutor satelliteScriptExecutor;

    public PythonCommandTool(ObjectMapper objectMapper,
                             @Qualifier(CommandTool.SETTINGS) CommandTool.Settings settings,
                             SecurityService securityService,
                             SatelliteBridgeService satelliteBridgeService,
                             LocalScriptExecutor localScriptExecutor,
                             SatelliteScriptExecutor satelliteScriptExecutor) {
        this.objectMapper = objectMapper;
        this.settings = settings;
        this.securityService = securityService;
        this.satelliteBridgeService = satelliteBridgeService;
        this.localScriptExecutor = localScriptExecutor;
        this.satelliteScriptExecutor = satelliteScriptExecutor;
    }

    @Override
    @ToolIncludeContext(key = {"session", "chatSession"}, type = {WebSocketSession.class, ChatSession.class})
    public ToolExecutor.ToolExecuteResponse action(String argumentsJson, Map<String, Object> context) throws ToolExecutor.ToolExecuteException {
        try {
            Arguments arguments = objectMapper.readValue(argumentsJson, Arguments.class);
            if (!StringUtils.hasText(arguments.getCode())) {
                throw new ToolExecutor.ToolExecuteException("参数 code 不能为空");
            }

            String mode = settings.getMode();
            if (!StringUtils.hasText(mode)) {
                mode = CommandTool.AUTO;
            }
            switch (mode) {
                case CommandTool.AUTO: {
                    ReviewResult review = isDanger(arguments, context);
                    if (review.isDanger()) {
                        ask(context, arguments, review.reason());
                    }
                    break;
                }
                case CommandTool.ALWAYS_ASKED:
                    ask(context, arguments, null);
                    break;
                case CommandTool.NEVER_ASKED:
                    break;
                case CommandTool.ALWAYS_REJECT_DANGER: {
                    ReviewResult review = isDanger(arguments, context);
                    if (review.isDanger()) {
                        throw new ToolExecutor.ToolExecuteException(
                                ReviewResult.rejectMessage("执行此 Python 代码存在危险", review.reason()));
                    }
                    break;
                }
                default:
                    throw new ToolExecutor.ToolExecuteException(
                            "Command 工具的模式设置错误[" + mode + "]，导致该工具无法执行");
            }

            // ======================== 执行分流 ========================
            ChatSession chatSession = (ChatSession) context.get("chatSession");
            String sessionId = chatSession.getId();
            boolean background = Boolean.TRUE.equals(arguments.getBackground());
            ScriptExecutor executor = StringUtils.hasText(arguments.getDevice())
                    ? satelliteScriptExecutor
                    : localScriptExecutor;
            ScriptExecRequest request = new ScriptExecRequest(
                    SCRIPT_TYPE,
                    arguments.getCode(),
                    buildTitle(arguments.getCode()),
                    null,
                    NAME,
                    background,
                    arguments.getDevice(),
                    sessionId,
                    settings.getTimeout(),
                    settings.getMaxOutputSize(),
                    arguments.getCwd(),
                    arguments.getInterpreter()
            );
            String result = executor.execute(request);
            return new ToolExecutor.ToolExecuteResponse(name(), result);

        } catch (ToolExecutor.ToolExecuteException e) {
            throw e;
        } catch (Exception e) {
            throw new ToolExecutor.ToolExecuteException(e.getMessage());
        }
    }

    private ReviewResult isDanger(Arguments arguments, Map<String, Object> context) throws Exception {
        StringBuilder description = new StringBuilder("执行 Python 代码\n");
        if (StringUtils.hasText(arguments.getDevice())) {
            description.append("目标卫星机：").append(arguments.getDevice().trim()).append("\n");
        }
        if (StringUtils.hasText(arguments.getCwd())) {
            description.append("工作目录：").append(arguments.getCwd().trim()).append("\n");
        }
        if (StringUtils.hasText(arguments.getInterpreter())) {
            description.append("解释器：").append(arguments.getInterpreter().trim()).append("\n");
        }
        description.append("代码内容：\n").append(arguments.getCode());
        return securityService.review(context, description.toString());
    }

    /**
     * @param riskReason AI 审查判定的风险原因（可空；为空时不展示）
     */
    private void ask(Map<String, Object> context, Arguments arguments, String riskReason) throws Exception {
        StringBuilder message = new StringBuilder("### Python 代码执行请求\n\n");
        message.append(ReviewResult.riskReasonBlock(riskReason));
        message.append("AI 请求在系统中执行以下 Python 代码");
        if (StringUtils.hasText(arguments.getDevice())) {
            message.append("（卫星机：`").append(arguments.getDevice().trim()).append("`）");
        }
        message.append("：\n\n");
        boolean hasMeta = false;
        if (StringUtils.hasText(arguments.getCwd())) {
            message.append("- 工作目录：`").append(arguments.getCwd().trim()).append("`\n");
            hasMeta = true;
        }
        if (StringUtils.hasText(arguments.getInterpreter())) {
            message.append("- 解释器：`").append(arguments.getInterpreter().trim()).append("`\n");
            hasMeta = true;
        }
        if (hasMeta) {
            message.append("\n");
        }
        message.append("```python\n")
                .append(arguments.getCode()).append("\n")
                .append("```\n\n")
                .append("> 请确认此代码安全后再允许执行。");
        securityService.ask(NAME, message.toString(), null, context);
    }

    /** 从代码首条非空行提取简短标题，供后台任务面板与完成回投使用 */
    static String buildTitle(String code) {
        if (!StringUtils.hasText(code)) {
            return SCRIPT_TYPE;
        }
        for (String line : code.split("\\R")) {
            String trimmed = line.trim();
            if (!trimmed.isEmpty()) {
                if (trimmed.length() > TITLE_MAX_LENGTH) {
                    trimmed = trimmed.substring(0, TITLE_MAX_LENGTH) + "...";
                }
                return SCRIPT_TYPE + ": " + trimmed;
            }
        }
        return SCRIPT_TYPE;
    }

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public ToolRegister getRegister() {
        String mode = settings.getMode() == null ? CommandTool.AUTO : settings.getMode();
        String modeDesc = switch (mode) {
            case CommandTool.NEVER_ASKED -> "";
            case CommandTool.ALWAYS_ASKED -> "（每次需确认）";
            case CommandTool.AUTO -> "（危险操作需确认）";
            case CommandTool.ALWAYS_REJECT_DANGER -> "（危险操作直接拒绝）";
            default -> "";
        };
        return new ToolRegister()
                .setName(NAME)
                .setDescription("直接执行一段 Python 代码（自动写入临时 .py 文件运行并在结束后清理，免去 shell 引号转义与手动创建临时脚本）。"
                        + modeDesc
                        + "超过超时时间会自动转入后台继续执行，转入后台时会返回一个后台任务 ID，可用 wait_flow_tool 的 eventId 等它结束。"
                        + buildLimitDescription()
                        + " 默认使用系统 python/python3，可通过 interpreter 指定虚拟环境解释器，通过 cwd 指定工作目录；指定 device 时在对应卫星机上执行。")
                .setRequired(List.of("code"))
                .setParameters(List.of(
                        new ToolRegister.Parameters("code", "string", "要执行的完整 Python 代码（支持多行）"),
                        new ToolRegister.Parameters("cwd", "string", "可选，子进程工作目录路径；缺省继承当前进程工作目录"),
                        new ToolRegister.Parameters("interpreter", "string", "可选，Python 解释器路径或命令名（如虚拟环境的 python.exe / python3.11）；缺省使用系统默认 python/python3"),
                        new ToolRegister.Parameters("background", "boolean", "设为 true 后台执行（无超时限制），适合长时间任务。输出写入日志文件；返回后台任务 ID 可供 wait_flow_tool 的 eventId 等待。"),
                        new ToolRegister.Parameters("device", "string",
                                "在指定卫星机上执行，填卫星机 deviceId；缺省在本机执行。当前在线："
                                        + satelliteBridgeService.onlineDevices())
                ));
    }

    private String buildLimitDescription() {
        Long maxSize = settings.getMaxOutputSize();
        if (maxSize != null && maxSize > 0) {
            return "输出上限为 " + ToolKit.formatSize(maxSize) + "，超出部分落盘到会话文件。";
        }
        return "";
    }

    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    private static class Arguments {
        private String code;
        private String cwd;
        private String interpreter;
        private Boolean background;
        private String device;
    }
}
