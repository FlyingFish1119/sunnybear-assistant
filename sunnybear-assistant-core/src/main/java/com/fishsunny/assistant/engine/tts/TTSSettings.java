package com.fishsunny.assistant.engine.tts;

/*
 * @Usage TTS 配置绑定（application.yml，不进 UI）
 *
 * @Project sunnybear-assistant-core
 * @Author FlyingFish-SunnyBear
 * @Date 2026/9/9 23:45
 */

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.List;

@Data
@Component
@ConfigurationProperties(prefix = "engine.tts")
public class TTSSettings {

    /** TTS 总开关；关闭时工厂不向 adapter 注入 TTSClient（HandleTTSAble 全程 no-op），聊天行为与旧版一致 */
    private Boolean enable = false;

    /** 服务商：siliconflow（默认，兼容旧配置）| doubao（豆包 Seed-TTS 3.0 单向流式 HTTP） */
    private String provider = "siliconflow";

    /**
     * TTS 端点地址：
     * - siliconflow：完整 URL（https://api.siliconflow.cn/v1/audio/speech）
     * - doubao：域名（默认 https://voice.cn-beijing.volces.com），也支持带 {voice_id} 的完整路径模板
     */
    private String baseUrl;

    private String apiKey;

    /** TTS 模型（SiliconFlow: FunAudioLLM/CosyVoice2-0.5B；Doubao 默认 doubao-seed-tts-3.0） */
    private String model;

    /** 音色（SiliconFlow 形如 "FunAudioLLM/CosyVoice2-0.5B:alex"；Doubao 为 3.0 voice_type） */
    private String voice;

    /** 音频封装格式，默认 mp3 */
    private String format = "mp3";

    // 以下为 Doubao Seed-TTS 3.0 可选参数（为空时按服务端默认值处理）

    /** 输出语种/方言代码（默认 auto；如 zh、zh-CN-x-sichuan、en） */
    private String languageCode;

    /** 采样率 Hz（mp3/pcm 默认 24000；ogg_opus 固定 48000） */
    private Integer sampleRate;

    /** 码率 bps（mp3/ogg_opus 支持 64000 或 160000；mp3 8000Hz 仅 64000；pcm 忽略） */
    private Integer bitRate;

    /** 语速倍率（0.5–2.0） */
    private Double speed;

    /** 音量倍率（0.5–2.0） */
    private Double volume;

    /** 音高偏移（-12–12） */
    private Integer pitch;

    /** 表达指令数组，如 ["温柔自然"] */
    private List<String> instructions;

    /** true=音质优先（36 个情感标签）；false=缩短首包延迟（全部 82 个情感标签） */
    private Boolean fidelityBoost;

    /** 依据 instructions[0] 增强方言表现 */
    private Boolean dialectBoost;

    /** 声音相似度增强（仅复刻音色支持） */
    private Boolean similarityBoost;

    /** 是否解析 [happy]/[laughs] 等行内情感标签（服务端默认 true） */
    private Boolean enableInlineTag;
}
