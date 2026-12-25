package com.fishsunny.assistant.engine.tool.instance.os.executor;

/*
 * @Usage 脚本执行器抽象：ExtensionScriptTool 与 PythonCommandTool 只管业务前置与路由，执行细节归各实现。
 *
 * @Project Assistant
 * @Author FlyingFish-SunnyBear
 * @Date 2026/11/23
 */

/**
 * 脚本执行器：本机与卫星机两条执行路径的统一入口。
 * <p>
 * 约定：{@code request.device()} 非空时由卫星机实现处理，本机实现忽略该参数；
 * 脚本正文由调用方先行就绪（扩展脚本完成参数渲染、Python 工具直接透传代码），实现方只负责落盘/下发与进程管理；
 * 返回给模型的最终文本（输出全文、超限落盘提示或后台运行提示）由实现方直接给出。
 */
public interface ScriptExecutor {

    /**
     * 执行一段已就绪的脚本正文。
     *
     * @param request 通用脚本执行请求
     * @return 给模型的最终文本
     */
    String execute(ScriptExecRequest request) throws Exception;
}
