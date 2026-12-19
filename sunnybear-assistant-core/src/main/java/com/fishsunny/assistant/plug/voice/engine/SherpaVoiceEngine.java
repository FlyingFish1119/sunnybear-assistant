package com.fishsunny.assistant.plug.voice.engine;

/*
 * @Usage Sherpa-ONNX 本地离线语音引擎封装：
 *        统一托管 KWS（多触发词检测）、Silero VAD（人声端点检测）与 SenseVoiceSmall（本地离线 ASR）。
 *        所有 native 实例按需初始化并在销毁时安全 release()，不泄漏堆外内存。
 *
 * @Project sunnybear-assistant-core
 * @Author FlyingFish-SunnyBear
 * @Date 2026/12/19
 */

import com.fishsunny.assistant.plug.voice.config.VoiceOption;
import com.k2fsa.sherpa.onnx.*;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.util.CollectionUtils;
import org.springframework.util.StringUtils;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import java.util.stream.Stream;

@Slf4j
@Component
public class SherpaVoiceEngine {

    /** SenseVoice 输出可能带 <|zh|><|NEUTRAL|><|Speech|><|woitn|> 等元标签，识别后统一剥离 */
    private static final Pattern SENSE_VOICE_TAG = Pattern.compile("<\\|[^|]+\\|>");

    private final VoiceOption option;
    private final String plugFilePath;

    private KeywordSpotter keywordSpotter;
    private OnlineStream kwsStream;
    private Vad vad;
    private OfflineRecognizer recognizer;

    /** 触发词标签 → 触发规则映射 */
    private final Map<String, VoiceOption.TriggerRule> triggerMap = new ConcurrentHashMap<>();
    /** 触发冷却：同一标签在 cooldownMs 内不重复触发 */
    private final Map<String, Long> lastTriggerAt = new ConcurrentHashMap<>();

    private final Object kwsLock = new Object();
    private final Object vadLock = new Object();
    private final Object asrLock = new Object();

    private volatile boolean initialized = false;

    public SherpaVoiceEngine(VoiceOption option,
                             @Value("${plug.file-path:data/plugins/}") String plugFilePath) {
        this.option = option;
        this.plugFilePath = plugFilePath;
    }

    public boolean isInitialized() {
        return initialized;
    }

    /**
     * 初始化三套本地 ONNX 模型（KWS / Silero VAD / SenseVoiceSmall）。幂等。
     */
    public synchronized void initialize() throws IOException {
        if (initialized) {
            return;
        }
        Path root = Paths.get(option.getModelDir());
        if (!Files.isDirectory(root)) {
            throw new IOException("语音模型根目录不存在: " + root.toAbsolutePath());
        }

        long t0 = System.currentTimeMillis();
        Path keywordsFile = buildKeywordsFile();
        initKws(root.resolve("kws"), keywordsFile);
        initVad(root.resolve("vad"));
        initAsr(root.resolve("asr"));

        initialized = true;
        log.info("Sherpa-ONNX 本地语音引擎初始化完成（耗时 {}ms），已加载 {} 个触发词: {}",
                System.currentTimeMillis() - t0, triggerMap.size(), triggerMap.keySet());
    }

    /**
     * 向 KWS 喂入一帧 16kHz 音频；若命中任意触发词（且未处于冷却期）则返回对应规则，否则返回 null。
     */
    public VoiceOption.TriggerRule detectTrigger(float[] frame) {
        if (!initialized || frame == null || frame.length == 0) {
            return null;
        }
        synchronized (kwsLock) {
            if (keywordSpotter == null || kwsStream == null) {
                return null;
            }
            kwsStream.acceptWaveform(frame, option.getSampleRate());
            while (keywordSpotter.isReady(kwsStream)) {
                keywordSpotter.decode(kwsStream);
                KeywordSpotterResult result = keywordSpotter.getResult(kwsStream);
                String raw = result != null ? result.getKeyword() : null;
                if (StringUtils.hasText(raw)) {
                    keywordSpotter.reset(kwsStream);
                    String label = normalizeKeywordLabel(raw);
                    VoiceOption.TriggerRule rule = triggerMap.get(label);
                    if (rule == null) {
                        log.debug("KWS 命中未登记标签 [{}]，已忽略", raw);
                        return null;
                    }
                    long now = System.currentTimeMillis();
                    Long prev = lastTriggerAt.get(label);
                    if (prev != null && now - prev < option.getTriggerCooldownMs()) {
                        log.debug("触发词 [{}] 处于冷却期，跳过重复触发", label);
                        return null;
                    }
                    lastTriggerAt.put(label, now);
                    return rule;
                }
            }
            return null;
        }
    }

    /** 清空 KWS 内部解码缓存（例如刚录完一段长话准备回到休眠前调用，防止尾部残留误触发） */
    public void resetKws() {
        synchronized (kwsLock) {
            if (keywordSpotter != null && kwsStream != null) {
                keywordSpotter.reset(kwsStream);
            }
        }
    }

    /** 重置 VAD 状态与缓冲队列，准备新一轮收音 */
    public void resetVad() {
        synchronized (vadLock) {
            if (vad != null) {
                vad.reset();
                vad.clear();
            }
        }
    }

    /** 向 VAD 喂入一帧（须为 512 采样点 @ 16kHz），返回当前是否检测到人声 */
    public boolean feedVad(float[] frame) {
        synchronized (vadLock) {
            if (vad == null || frame == null || frame.length == 0) {
                return false;
            }
            vad.acceptWaveform(frame);
            return vad.isSpeechDetected();
        }
    }

    /** 冲刷 VAD 尾部尚未切出的语音段 */
    public void flushVad() {
        synchronized (vadLock) {
            if (vad != null) {
                vad.flush();
            }
        }
    }

    /** 取出 VAD 已切好的一段完整人声采样；队列为空时返回 null */
    public float[] pollSpeechSegment() {
        synchronized (vadLock) {
            if (vad == null || vad.empty()) {
                return null;
            }
            SpeechSegment seg = vad.front();
            vad.pop();
            return seg != null ? seg.getSamples() : null;
        }
    }

    /**
     * 使用本地 SenseVoiceSmall 将整段 16kHz 音频识别为文本（已剥离 SenseVoice 元标签）。
     */
    public String recognize(float[] samples) {
        if (!initialized || samples == null || samples.length == 0) {
            return "";
        }
        synchronized (asrLock) {
            if (recognizer == null) {
                return "";
            }
            OfflineStream stream = recognizer.createStream();
            try {
                stream.acceptWaveform(samples, option.getSampleRate());
                recognizer.decode(stream);
                OfflineRecognizerResult res = recognizer.getResult(stream);
                String raw = res != null ? res.getText() : "";
                if (!StringUtils.hasText(raw)) {
                    return "";
                }
                return SENSE_VOICE_TAG.matcher(raw).replaceAll("").trim();
            } finally {
                stream.release();
            }
        }
    }

    @PreDestroy
    public synchronized void release() {
        initialized = false;
        synchronized (kwsLock) {
            if (kwsStream != null) {
                try { kwsStream.release(); } catch (Exception ignored) {}
                kwsStream = null;
            }
            if (keywordSpotter != null) {
                try { keywordSpotter.release(); } catch (Exception ignored) {}
                keywordSpotter = null;
            }
        }
        synchronized (vadLock) {
            if (vad != null) {
                try { vad.release(); } catch (Exception ignored) {}
                vad = null;
            }
        }
        synchronized (asrLock) {
            if (recognizer != null) {
                try { recognizer.release(); } catch (Exception ignored) {}
                recognizer = null;
            }
        }
    }

    // ==================== 内部初始化 ====================

    private void initKws(Path kwsBaseDir, Path keywordsFile) throws IOException {
        Path modelDir = resolveModelSubDir(kwsBaseDir, "tokens.txt");
        Path encoder = findFirstMatch(modelDir, "encoder-", "chunk-16", ".int8.onnx");
        if (encoder == null) {
            encoder = findFirstMatch(modelDir, "encoder-", "", ".onnx");
        }
        Path decoder = findFirstMatch(modelDir, "decoder-", "chunk-16", ".onnx");
        if (decoder == null) {
            decoder = findFirstMatch(modelDir, "decoder-", "", ".onnx");
        }
        Path joiner = findFirstMatch(modelDir, "joiner-", "chunk-16", ".int8.onnx");
        if (joiner == null) {
            joiner = findFirstMatch(modelDir, "joiner-", "", ".onnx");
        }
        Path tokens = modelDir.resolve("tokens.txt");

        if (encoder == null || decoder == null || joiner == null || !Files.isRegularFile(tokens)) {
            throw new IOException("KWS 模型文件不完整，目录: " + modelDir.toAbsolutePath());
        }

        OnlineTransducerModelConfig transducer = OnlineTransducerModelConfig.builder()
                .setEncoder(encoder.toAbsolutePath().toString())
                .setDecoder(decoder.toAbsolutePath().toString())
                .setJoiner(joiner.toAbsolutePath().toString())
                .build();

        OnlineModelConfig onlineModel = OnlineModelConfig.builder()
                .setTransducer(transducer)
                .setTokens(tokens.toAbsolutePath().toString())
                .setNumThreads(option.getNumThreads())
                .setProvider("cpu")
                .setDebug(false)
                .build();

        FeatureConfig featureConfig = FeatureConfig.builder()
                .setSampleRate(option.getSampleRate())
                .setFeatureDim(80)
                .build();

        KeywordSpotterConfig config = KeywordSpotterConfig.builder()
                .setFeatureConfig(featureConfig)
                .setOnlineModelConfig(onlineModel)
                .setMaxActivePaths(4)
                .setKeywordsFile(keywordsFile.toAbsolutePath().toString())
                .setKeywordsScore(option.getKeywordsScore())
                .setKeywordsThreshold(option.getKeywordsThreshold())
                .setNumTrailingBlanks(1)
                .build();

        this.keywordSpotter = new KeywordSpotter(config);
        this.kwsStream = this.keywordSpotter.createStream();
        log.info("KWS 模型加载完成: encoder={}, keywordsFile={}", encoder.getFileName(), keywordsFile.toAbsolutePath());
    }

    private void initVad(Path vadBaseDir) throws IOException {
        Path vadModel = vadBaseDir.resolve("silero_vad.onnx");
        if (!Files.isRegularFile(vadModel)) {
            throw new IOException("Silero VAD 模型不存在: " + vadModel.toAbsolutePath());
        }
        SileroVadModelConfig silero = SileroVadModelConfig.builder()
                .setModel(vadModel.toAbsolutePath().toString())
                .setThreshold(option.getVadThreshold())
                .setMinSilenceDuration(option.getVadMinSilenceDuration())
                .setMinSpeechDuration(option.getVadMinSpeechDuration())
                .setMaxSpeechDuration(option.getVadMaxSpeechDuration())
                .setWindowSize(512)
                .build();

        VadModelConfig vadConfig = VadModelConfig.builder()
                .setSileroVadModelConfig(silero)
                .setSampleRate(option.getSampleRate())
                .setNumThreads(1)
                .setProvider("cpu")
                .setDebug(false)
                .build();

        this.vad = new Vad(vadConfig);
        log.info("Silero VAD 模型加载完成: {}", vadModel.getFileName());
    }

    private void initAsr(Path asrBaseDir) throws IOException {
        Path modelDir = resolveModelSubDir(asrBaseDir, "tokens.txt");
        Path modelFile = modelDir.resolve("model.int8.onnx");
        if (!Files.isRegularFile(modelFile)) {
            modelFile = modelDir.resolve("model.onnx");
        }
        Path tokens = modelDir.resolve("tokens.txt");
        if (!Files.isRegularFile(modelFile) || !Files.isRegularFile(tokens)) {
            throw new IOException("SenseVoice ASR 模型文件不完整，目录: " + modelDir.toAbsolutePath());
        }

        OfflineSenseVoiceModelConfig senseVoice = OfflineSenseVoiceModelConfig.builder()
                .setModel(modelFile.toAbsolutePath().toString())
                .setLanguage("auto")
                .setInverseTextNormalization(true)
                .build();

        OfflineModelConfig offlineModel = OfflineModelConfig.builder()
                .setSenseVoice(senseVoice)
                .setTokens(tokens.toAbsolutePath().toString())
                .setNumThreads(option.getNumThreads())
                .setProvider("cpu")
                .setDebug(false)
                .build();

        FeatureConfig featureConfig = FeatureConfig.builder()
                .setSampleRate(option.getSampleRate())
                .setFeatureDim(80)
                .build();

        OfflineRecognizerConfig config = OfflineRecognizerConfig.builder()
                .setFeatureConfig(featureConfig)
                .setOfflineModelConfig(offlineModel)
                .setDecodingMethod("greedy_search")
                .build();

        this.recognizer = new OfflineRecognizer(config);
        log.info("SenseVoiceSmall ASR 模型加载完成: {}", modelFile.getFileName());
    }

    /**
     * 将 VoiceOption.triggers 写成 Sherpa-ONNX KWS 可读的 UTF-8 无 BOM keywords.txt。
     * 配置为空时提供一套开箱即用的默认中文触发词。
     */
    private Path buildKeywordsFile() throws IOException {
        List<VoiceOption.TriggerRule> rules = CollectionUtils.isEmpty(option.getTriggers())
                ? defaultTriggers()
                : option.getTriggers();

        triggerMap.clear();
        StringBuilder sb = new StringBuilder();
        for (VoiceOption.TriggerRule rule : rules) {
            if (rule == null || !StringUtils.hasText(rule.getLabel()) || !StringUtils.hasText(rule.getTokens())) {
                continue;
            }
            String label = rule.getLabel().trim().replaceAll("\\s+", "_");
            String tokens = rule.getTokens().trim();
            sb.append(tokens);
            if (rule.getBoostingScore() != null) {
                sb.append(" :").append(rule.getBoostingScore());
            }
            if (rule.getThreshold() != null) {
                sb.append(" #").append(rule.getThreshold());
            }
            sb.append(" @").append(label).append('\n');
            triggerMap.put(label, rule);
        }

        if (triggerMap.isEmpty()) {
            throw new IOException("plug.voice.triggers 未配置任何有效触发词");
        }

        Path voiceDir = Paths.get(plugFilePath, "voice");
        Files.createDirectories(voiceDir);
        Path keywordsFile = voiceDir.resolve("keywords.txt");
        Files.writeString(keywordsFile, sb.toString(), StandardCharsets.UTF_8);
        return keywordsFile;
    }

    private static List<VoiceOption.TriggerRule> defaultTriggers() {
        List<VoiceOption.TriggerRule> list = new ArrayList<>();
        list.add(makeRule("张向阳", "zh āng x iàng y áng", VoiceOption.TriggerAction.APPEND));
        list.add(makeRule("嘿阳阳", "h ēi y áng y áng", VoiceOption.TriggerAction.APPEND));
        list.add(makeRule("开新对话", "k āi x īn d uì h uà", VoiceOption.TriggerAction.NEW_SESSION));
        list.add(makeRule("换个话题", "h uàn g è h uà t í", VoiceOption.TriggerAction.NEW_SESSION));
        list.add(makeRule("停下吧", "t íng x ià b a", VoiceOption.TriggerAction.STOP));
        list.add(makeRule("别说了", "b ié sh uō l e", VoiceOption.TriggerAction.STOP));
        return list;
    }

    private static VoiceOption.TriggerRule makeRule(String label, String tokens, VoiceOption.TriggerAction action) {
        VoiceOption.TriggerRule rule = new VoiceOption.TriggerRule();
        rule.setLabel(label);
        rule.setTokens(tokens);
        rule.setAction(action);
        return rule;
    }

    private static String normalizeKeywordLabel(String raw) {
        String s = raw.trim();
        if (s.startsWith("@")) {
            s = s.substring(1).trim();
        }
        return s;
    }

    /** 兼容文件直接放目录里或解压后多了一层子目录的情况 */
    private static Path resolveModelSubDir(Path baseDir, String markerFile) throws IOException {
        if (Files.isRegularFile(baseDir.resolve(markerFile))) {
            return baseDir;
        }
        if (Files.isDirectory(baseDir)) {
            try (Stream<Path> stream = Files.list(baseDir)) {
                Optional<Path> found = stream
                        .filter(Files::isDirectory)
                        .filter(p -> Files.isRegularFile(p.resolve(markerFile)))
                        .findFirst();
                if (found.isPresent()) {
                    return found.get();
                }
            }
        }
        throw new IOException("在目录 " + baseDir.toAbsolutePath() + " 下未找到包含 " + markerFile + " 的模型目录");
    }

    private static Path findFirstMatch(Path dir, String prefix, String contains, String suffix) throws IOException {
        try (Stream<Path> stream = Files.list(dir)) {
            return stream
                    .filter(Files::isRegularFile)
                    .filter(p -> {
                        String name = p.getFileName().toString();
                        return name.startsWith(prefix)
                                && (contains.isEmpty() || name.contains(contains))
                                && name.endsWith(suffix);
                    })
                    .sorted()
                    .findFirst()
                    .orElse(null);
        }
    }
}
