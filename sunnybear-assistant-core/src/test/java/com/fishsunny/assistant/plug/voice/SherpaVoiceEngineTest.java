package com.fishsunny.assistant.plug.voice;

import com.fishsunny.assistant.plug.voice.config.VoiceOption;
import com.fishsunny.assistant.plug.voice.engine.SherpaVoiceEngine;
import com.fishsunny.assistant.plug.voice.service.VoiceAssistantService;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.sound.sampled.AudioInputStream;
import javax.sound.sampled.AudioSystem;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class SherpaVoiceEngineTest {

    private static final Path MODEL_ROOT = Paths.get("E:/models/sherpa-onnx");

    @Test
    void testLocalModelsLoadAndRecognize(@TempDir Path tempDir) throws Exception {
        Assumptions.assumeTrue(Files.isDirectory(MODEL_ROOT), "跳过本地模型自检：未找到 " + MODEL_ROOT);

        VoiceOption option = new VoiceOption();
        option.setModelDir(MODEL_ROOT.toString());
        option.setNumThreads(2);

        // 装入官方 test_wavs 里的中文/英文关键词，与默认触发词一起验证多触发词并发检测
        VoiceOption.TriggerRule kwsZh1 = makeRule("文森特卡索", "w én s ēn t è k ǎ s uǒ", VoiceOption.TriggerAction.APPEND);
        VoiceOption.TriggerRule kwsZh2 = makeRule("周望军", "zh ōu w àng j ūn", VoiceOption.TriggerAction.APPEND);
        VoiceOption.TriggerRule kwsZh3 = makeRule("见面会", "j iàn m iàn h uì", VoiceOption.TriggerAction.APPEND);
        VoiceOption.TriggerRule kwsZh4 = makeRule("落实", "l uò sh í", VoiceOption.TriggerAction.APPEND);
        VoiceOption.TriggerRule kwsEn1 = makeRule("LIGHT_UP", "L AY1 T AH1 P", VoiceOption.TriggerAction.APPEND);
        VoiceOption.TriggerRule wakeRule = makeRule("张向阳", "zh āng x iàng y áng", VoiceOption.TriggerAction.APPEND);
        VoiceOption.TriggerRule newSessionRule = makeRule("开新对话", "k āi x īn d uì h uà", VoiceOption.TriggerAction.NEW_SESSION);
        VoiceOption.TriggerRule stopRule = makeRule("停下吧", "t íng x ià b a", VoiceOption.TriggerAction.STOP);

        option.setTriggers(List.of(kwsZh1, kwsZh2, kwsZh3, kwsZh4, kwsEn1, wakeRule, newSessionRule, stopRule));

        SherpaVoiceEngine engine = new SherpaVoiceEngine(option, tempDir.toString());
        try {
            engine.initialize();
            assertTrue(engine.isInitialized(), "引擎应成功初始化");

            // 1. 验证 SenseVoiceSmall 识别自带中文测试音频 + Silero VAD 切分
            Path zhWav = MODEL_ROOT.resolve("asr/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-int8-2024-07-17/test_wavs/zh.wav");
            if (Files.isRegularFile(zhWav)) {
                float[] samples = readWav16kMono(zhWav);
                String text = engine.recognize(samples);
                System.out.println("[ASR zh.wav] => " + text);
                assertFalse(text.isBlank(), "SenseVoice 应识别出非空中文文本");

                // 跑一遍 VAD 切分验证
                engine.resetVad();
                for (int off = 0; off + 512 <= samples.length; off += 512) {
                    float[] frame = new float[512];
                    System.arraycopy(samples, off, frame, 0, 512);
                    engine.feedVad(frame);
                }
                engine.flushVad();
                float[] seg = engine.pollSpeechSegment();
                assertNotNull(seg, "Silero VAD 应切出有效人声段");
                System.out.println("[VAD zh.wav] segment samples => " + seg.length);
            }

            // 2. 验证 KWS 真实中文 & 英文关键词命中（扫描 test_wavs 里的音频）
            Path kwsTestDir = MODEL_ROOT.resolve("kws/sherpa-onnx-kws-zipformer-zh-en-3M-2025-12-20/test_wavs");
            int hits = 0;
            for (String wavName : List.of("zh_0.wav", "zh_1.wav", "zh_2.wav", "zh_3.wav", "en_0.wav")) {
                Path wav = kwsTestDir.resolve(wavName);
                if (!Files.isRegularFile(wav)) {
                    continue;
                }
                engine.resetKws();
                float[] samples = readWav16kMono(wav);
                VoiceOption.TriggerRule hit = null;
                for (int off = 0; off + 512 <= samples.length; off += 512) {
                    float[] frame = new float[512];
                    System.arraycopy(samples, off, frame, 0, 512);
                    hit = engine.detectTrigger(frame);
                    if (hit != null) {
                        break;
                    }
                }
                if (hit == null) {
                    float[] silence = new float[512];
                    for (int i = 0; i < 25 && hit == null; i++) {
                        hit = engine.detectTrigger(silence);
                    }
                }
                System.out.println("[KWS " + wavName + "] asr=" + engine.recognize(samples)
                        + " | hit=" + (hit != null ? hit.getLabel() : "none"));
                if (hit != null) {
                    hits++;
                }
            }
            assertTrue(hits >= 2, "KWS 应在官方测试音频中稳定命中多条中英文关键词，实际命中=" + hits);
        } finally {
            engine.release();
        }
    }

    private static VoiceOption.TriggerRule makeRule(String label, String tokens, VoiceOption.TriggerAction action) {
        VoiceOption.TriggerRule rule = new VoiceOption.TriggerRule();
        rule.setLabel(label);
        rule.setTokens(tokens);
        rule.setAction(action);
        return rule;
    }

    @Test
    void testOralConfirmDecisionParsing() {
        VoiceOption option = new VoiceOption();
        VoiceAssistantService service = new VoiceAssistantService(option, null, null, null, null, null);
        // 肯定
        assertEquals(Boolean.TRUE, invokeParse(service, "确认"));
        assertEquals(Boolean.TRUE, invokeParse(service, "好的，执行吧。"));
        assertEquals(Boolean.TRUE, invokeParse(service, "嗯，可以"));
        // 否定优先于肯定（防「不要确认」「不同意」误判）
        assertEquals(Boolean.FALSE, invokeParse(service, "取消"));
        assertEquals(Boolean.FALSE, invokeParse(service, "不要确认"));
        assertEquals(Boolean.FALSE, invokeParse(service, "不同意，算了"));
        // 无关句返回 null 触发重问
        assertNull(invokeParse(service, "今天天气不错"));
    }

    private static Boolean invokeParse(VoiceAssistantService service, String text) {
        try {
            var m = VoiceAssistantService.class.getDeclaredMethod("parseConfirmDecision", String.class);
            m.setAccessible(true);
            return (Boolean) m.invoke(service, text);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static float[] readWav16kMono(Path wavPath) throws Exception {
        try (AudioInputStream ais = AudioSystem.getAudioInputStream(wavPath.toFile())) {
            byte[] bytes = ais.readAllBytes();
            int count = bytes.length / 2;
            float[] samples = new float[count];
            for (int i = 0; i < count; i++) {
                int lo = bytes[i * 2] & 0xFF;
                int hi = bytes[i * 2 + 1];
                samples[i] = ((short) ((hi << 8) | lo)) / 32768.0f;
            }
            return samples;
        }
    }
}
