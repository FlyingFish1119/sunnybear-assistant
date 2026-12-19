package com.fishsunny.assistant.engine.adapter;

/*
 * @Usage TTS 能力接口（好莱坞原则）：ChatHttpHandler 在收流循环里回调本接口，
 *        从协议原生帧中抽取「本帧新增的可朗读正文」。
 *        Markdown 清洗、断句、异步串行合成、MP3 整轮字节拼接与取消均由引擎（TTSSession / TTSSpeaker）
 *        统一托管，各协议适配器保持无状态、零样板代码。
 *
 * @Project sunnybear-assistant-core
 * @Author FlyingFish-SunnyBear
 * @Date 2026/9/10
 */

import com.fishsunny.assistant.engine.protocol.AIResponse;

public interface HandleTTSAble {

    /**
     * 从单个原生响应帧中提取本帧新增的可朗读正文文本（跳过思考摘要、工具调用参数与控制事件）。
     *
     * @param targetChunk 引擎每行解析出的原生协议响应对象
     * @return 本帧新增的可朗读正文；无可朗读内容返回 null 或空串
     */
    String extractTTSText(AIResponse targetChunk);
}
