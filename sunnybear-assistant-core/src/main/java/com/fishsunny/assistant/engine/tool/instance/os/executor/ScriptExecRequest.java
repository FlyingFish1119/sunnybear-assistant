package com.fishsunny.assistant.engine.tool.instance.os.executor;

/*
 * @Usage 通用脚本执行请求：ExtensionScriptTool 与 PythonCommandTool 共用同一套本机/卫星机执行内核。
 *
 * @Project Assistant
 * @Author FlyingFish-SunnyBear
 * @Date 2026/12/25
 */

/**
 * 脚本执行请求。
 * <p>
 * 调用方自行完成各自的前置逻辑（扩展脚本的参数渲染、Python 工具的安全审查），把就绪的脚本正文、
 * 展示信息与超时/输出限制打包交给 {@link ScriptExecutor} 执行。
 *
 * @param scriptType     脚本类型（cmd / powershell / python / bash）
 * @param scriptBody     已就绪的脚本正文（直接落盘或下发执行，不再做占位符渲染）
 * @param title          展示标题（进后台任务面板、日志头与完成回投文案）
 * @param sourceLabel    可选来源说明（如扩展脚本文件路径；为空时后台日志头省略该行）
 * @param toolName       产出该任务的工具名（后台完成回投到总线时用；为空时兜底 extension_script_tool）
 * @param background     是否显式后台执行
 * @param device         目标卫星机 deviceId；本机路径忽略
 * @param sessionId      会话 id，用于日志落盘与后台任务登记
 * @param timeoutSeconds 超时秒数；为 null 时走默认超时，小于 0 表示本机不限时
 * @param maxOutputSize  输出字节上限（UTF-8）；为 null 或 <= 0 表示不限制
 * @param cwd            可选工作目录（非空时切换子进程工作目录）
 * @param interpreter    可选解释器路径（非空时直接以此作为可执行文件启动脚本，如 venv 的 python.exe）
 */
public record ScriptExecRequest(
        String scriptType,
        String scriptBody,
        String title,
        String sourceLabel,
        String toolName,
        boolean background,
        String device,
        String sessionId,
        Long timeoutSeconds,
        Long maxOutputSize,
        String cwd,
        String interpreter
) {
}
