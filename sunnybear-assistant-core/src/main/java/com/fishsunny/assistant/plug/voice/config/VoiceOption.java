package com.fishsunny.assistant.plug.voice.config;

/*
 * @Usage 本地语音助手插件配置（对应 application.yml 中 plug.voice.*）
 *
 * @Project sunnybear-assistant-core
 * @Author FlyingFish-SunnyBear
 * @Date 2026/12/19
 */

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

@Data
@Component
@ConfigurationProperties(prefix = "plug.voice")
public class VoiceOption {

    /** 插件总开关；默认 false，避免云端无声卡/无模型节点启动报错 */
    private boolean enable = false;

    /** 启动后是否自动开启麦克风监听（enable=true 时生效） */
    private boolean autoStart = true;

    /** 语音新建 temp 会话是否跳过危险工具审查；默认 false（走口头确认 + 网页端同步） */
    private boolean unreviewed = false;

    /** 是否主动关闭语音对话的模型思考模式；默认 false（跟随全局 ai_settings），设为 true 时强制将副本 thinking 置为 false */
    private boolean disableThinking = false;

    /** 语音新建会话是否允许自动切换 Pro 模型；默认 false（始终走普通 chat 模型，省去复杂度判定并降低延迟） */
    private boolean enableProModel = false;

    /**
     * 播报期间是否暂停收音：
     * - false（默认）：信任设备硬件 AEC / 耳机，播报中随时可喊 STOP / APPEND / NEW_SESSION 打断；
     * - true：外放无硬件回声消除时兜底使用，播报期间不向 KWS 喂入麦克风音频。
     */
    private boolean muteWhileSpeaking = false;

    /** 输入麦克风设备名（包含匹配，留空使用系统默认输入设备） */
    private String inputDevice = "";

    /** 输出扬声器设备名（包含匹配，留空使用系统默认输出设备） */
    private String outputDevice = "";

    /** 本地模型根目录（默认 E:/models/sherpa-onnx） */
    private String modelDir = "E:/models/sherpa-onnx";

    /** ONNX 推理线程数（本地 CPU 2~4 线程足够丝滑） */
    private int numThreads = 2;

    /** 采样率，Sherpa-ONNX KWS / Silero VAD / SenseVoice 统一 16000Hz */
    private int sampleRate = 16000;

    /** KWS 全局关键词提升权重与触发阈值 */
    private float keywordsScore = 1.5f;
    private float keywordsThreshold = 0.25f;

    /** 同一个触发词命中后的冷却时间（毫秒），防止连续帧重复触发 */
    private long triggerCooldownMs = 1200L;

    /** VAD 参数 */
    private float vadThreshold = 0.5f;
    /** 判定说话结束的静音时长（秒） */
    private float vadMinSilenceDuration = 1.2f;
    /** 有效人声最短时长（秒） */
    private float vadMinSpeechDuration = 0.25f;
    /** 单次说话最长时长（秒） */
    private float vadMaxSpeechDuration = 30.0f;

    /** 唤醒后多久未开口自动放弃本轮回休眠（毫秒） */
    private long listenStartTimeoutMs = 7000L;
    /** 单轮等待完整语音上限（毫秒） */
    private long listenMaxTotalMs = 35000L;

    /** 口头确认等待单次监听超时（毫秒） */
    private long confirmListenTimeoutMs = 15000L;
    /** 口头确认最大追问次数（未听清时重问） */
    private int confirmMaxRetries = 2;

    /**
     * 平级多触发词列表：每条触发词直接对应一种动作（APPEND / NEW_SESSION / STOP），互不依赖。
     */
    private List<TriggerRule> triggers = new ArrayList<>();

    /** 危险工具口头确认时的肯定词表 */
    private List<String> confirmAcceptWords = new ArrayList<>(List.of(
            "确认", "同意", "可以", "好的", "好", "执行", "通过", "允许", "继续", "行", "没问题", "是的", "对", "嗯"
    ));

    /** 危险工具口头确认时的否定词表 */
    private List<String> confirmRejectWords = new ArrayList<>(List.of(
            "取消", "拒绝", "不行", "不要", "算了", "停", "停止", "不同意", "不执行", "否", "不"
    ));

    /** 语音渠道附加系统提示词（追加在全局主提示词之后） */
    private String prompt = "";

    public enum TriggerAction {
        /** 唤醒并收音，APPEND 到当前活跃 temp 会话（无活跃会话时自动 CREATE） */
        APPEND,
        /** 独立触发：清空当前活跃会话，收音并 CREATE 一条全新 temp 会话 */
        NEW_SESSION,
        /** 立即打断当前 AI 生成、TTS 合成与本机播音 */
        STOP
    }

    @Data
    public static class TriggerRule {
        /** 展示名 / 标签（如「张向阳」「开新对话」「停下吧」，不能含空格） */
        private String label;
        /** 对应 KWS tokens.txt 的空格分隔拼音/音素序列，例如 "zh āng x iàng y áng" */
        private String tokens;
        /** 触发动作：APPEND / NEW_SESSION / STOP */
        private TriggerAction action = TriggerAction.APPEND;
        /** 可选单条提升权重（null 时用全局 keywordsScore） */
        private Float boostingScore;
        /** 可选单条触发阈值（null 时用全局 keywordsThreshold） */
        private Float threshold;
    }
}
