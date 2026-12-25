package com.fishsunny.satellite.protocol;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * 服务端下发的命令或事件帧（WebSocket → 卫星端）
 * <pre>
 * 命令：{"id":"uuid","method":"exec|download|upload|cancel_task","params":{...}}
 * 事件：{"type":"file_chunk|file_done|file_error","taskId":"...","chunk":"...","size":0,"error":"..."}
 * </pre>
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public class CommandRequest {
    /** 命令 ID，返回结果时原样带回（RPC 命令用） */
    public String id;
    /** 方法名：exec / download / upload / cancel_task */
    public String method;
    /** 方法参数 */
    public Params params;

    /** 事件类型：file_chunk / file_done / file_error（服务端上传文件时下发的数据与控制帧） */
    public String type;
    /** 任务 ID（事件帧用） */
    public String taskId;
    /** base64 分块数据（file_chunk 用） */
    public String chunk;
    /** 文件总字节数（file_done 用） */
    public Long size;
    /** 错误信息（file_error 用） */
    public String error;

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class Params {
        /** 任务 ID（服务端生成；exec / download / upload / cancel_task 共用） */
        public String taskId;

        // ---- exec ----
        /** 执行模式：command（本机 shell 跑命令串）| script（落盘后按 scriptType 起进程） */
        public String mode;
        /** 仅 mode=script 必填：cmd / powershell / python / bash */
        public String scriptType;
        /** 命令串（mode=command）或渲染后的脚本正文（mode=script） */
        public String content;
        /** 等待窗口秒数：窗口内进程结束则同步回执，否则立即回执转后台；0 = 立即转后台 */
        public Integer waitTimeoutSec;
        /** 可选，子进程工作目录路径 */
        public String cwd;
        /** 可选（仅 mode=script），自定义解释器路径（如 venv 的 python.exe） */
        public String interpreter;

        // ---- download / upload ----
        /** 远端（卫星机）文件绝对路径 */
        public String remotePath;
        /** 分块字节数（download 可选，默认 256KB，上限 4MB） */
        public Integer chunkSize;
        /** 上传文件的总字节数（upload 用） */
        public Long totalSize;
    }
}
