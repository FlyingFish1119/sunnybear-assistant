package com.fishsunny.assistant.plug.voice.service;

/*
 * @Usage 本地语音助手主控服务与状态机：
 *        - 平级多触发词调度（APPEND / NEW_SESSION / STOP），互不依赖；
 *        - 麦克风默认持续在线监听（信任设备硬件 AEC / 耳机），播报期间随时可打断或切新轮；
 *        - 危险工具触发 TOOL_ASK 时自动切入 AWAITING_CONFIRM 做口头确认，并与网页端双向同步；
 *        - 支持手动触发、暂停/恢复、强制打断与切新对话。
 *
 * @Project sunnybear-assistant-core
 * @Author FlyingFish-SunnyBear
 * @Date 2026/12/19
 */

import com.fishsunny.assistant.dto.ToolAsk;
import com.fishsunny.assistant.dto.ToolConfirm;
import com.fishsunny.assistant.mvc.controller.ChatController;
import com.fishsunny.assistant.plug.voice.audio.AudioInputService;
import com.fishsunny.assistant.plug.voice.audio.AudioPlayerService;
import com.fishsunny.assistant.plug.voice.config.VoiceOption;
import com.fishsunny.assistant.plug.voice.engine.SherpaVoiceEngine;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import javax.sound.sampled.TargetDataLine;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

@Slf4j
@Service
public class VoiceAssistantService {

    public enum State {
        /** 未启动 */
        STOPPED,
        /** 休眠监听触发词中 */
        IDLE,
        /** 已唤醒，正在 VAD 收音等待说完 */
        LISTENING,
        /** 识别 / Agent 思考执行 / 语音播报中 */
        BUSY,
        /** 危险工具等待口头确认中 */
        AWAITING_CONFIRM
    }

    private final VoiceOption option;
    private final AudioInputService audioInput;
    private final AudioPlayerService audioPlayer;
    private final SherpaVoiceEngine engine;
    private final VoiceChatProxy chatProxy;
    private final ChatController chatController;

    private final AtomicReference<State> state = new AtomicReference<>(State.STOPPED);
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicLong turnSeq = new AtomicLong(0);

    /** 待口头确认的危险工具队列（同一轮并发多个确认时按序逐个处理） */
    private final BlockingQueue<ToolAsk> pendingAsks = new LinkedBlockingQueue<>();

    /** 独立执行 ASR 识别与 Agent 对话，不阻塞麦克风实时采音循环 */
    private final ExecutorService chatExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "voice-chat-worker");
        t.setDaemon(true);
        return t;
    });

    /** 独立异步播提示音，避免唤醒瞬间阻塞采音吃掉首字 */
    private final ExecutorService toneExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "voice-tone-worker");
        t.setDaemon(true);
        return t;
    });

    private volatile Thread micThread;
    private volatile TargetDataLine micLine;
    private volatile String lastError;
    private volatile String lastRecognizedText;
    private volatile String lastTriggerLabel;

    // LISTENING 阶段追踪变量（仅在 micThread 内读写）
    private long listenEnteredAt = 0L;
    private boolean speechSeenInListen = false;

    // AWAITING_CONFIRM 阶段追踪变量（仅在 micThread 内读写）
    private volatile ToolAsk activeConfirmAsk = null;
    private volatile boolean confirmPromptReady = false;
    private long confirmListenStartAt = 0L;
    private int confirmRetryCount = 0;

    public VoiceAssistantService(VoiceOption option,
                                 AudioInputService audioInput,
                                 AudioPlayerService audioPlayer,
                                 SherpaVoiceEngine engine,
                                 VoiceChatProxy chatProxy,
                                 ChatController chatController) {
        this.option = option;
        this.audioInput = audioInput;
        this.audioPlayer = audioPlayer;
        this.engine = engine;
        this.chatProxy = chatProxy;
        this.chatController = chatController;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void onApplicationReady() {
        if (!option.isEnable() || !option.isAutoStart()) {
            log.info("本地语音助手插件未开启自动监听（enable={}, autoStart={}）", option.isEnable(), option.isAutoStart());
            return;
        }
        // 异步启动：模型加载约 1~2 秒，且万一当前设备无麦克风也不影响主服务启动
        Thread boot = new Thread(() -> {
            try {
                start();
            } catch (Exception e) {
                lastError = e.getMessage();
                log.warn("本地语音助手自动启动失败（可通过 /plug/voice/start 重试）: {}", e.getMessage());
            }
        }, "voice-plugin-boot");
        boot.setDaemon(true);
        boot.start();
    }

    /**
     * 初始化模型并开启后台麦克风常驻监听。
     */
    public synchronized void start() throws Exception {
        if (running.get()) {
            return;
        }
        lastError = null;
        engine.initialize();
        TargetDataLine line = audioInput.openMicrophone(option.getSampleRate(), option.getInputDevice());
        this.micLine = line;
        running.set(true);
        state.set(State.IDLE);

        Thread t = new Thread(this::micLoop, "voice-mic-loop");
        t.setDaemon(true);
        this.micThread = t;
        t.start();
        log.info("本地语音助手已启动，进入常驻监听（muteWhileSpeaking={}, unreviewed={}, disableThinking={}, enableProModel={}）",
                option.isMuteWhileSpeaking(), option.isUnreviewed(), option.isDisableThinking(), option.isEnableProModel());
    }

    /**
     * 暂停并释放麦克风（保留模型在内存中以便下次秒启）。
     */
    public synchronized void pause() {
        if (!running.compareAndSet(true, false)) {
            return;
        }
        stopActiveTurn(false);
        TargetDataLine line = this.micLine;
        this.micLine = null;
        if (line != null) {
            try {
                line.stop();
                line.close();
            } catch (Exception ignored) {
            }
        }
        Thread t = this.micThread;
        this.micThread = null;
        if (t != null) {
            t.interrupt();
        }
        state.set(State.STOPPED);
        log.info("本地语音助手已暂停监听");
    }

    /**
     * 手动触发一次收音（等价于喊了 APPEND 或 NEW_SESSION 触发词，便于测试或快捷键绑定）。
     */
    public void manualTrigger(boolean newSession) throws Exception {
        if (!running.get()) {
            start();
        }
        if (newSession) {
            handleTriggerAction("手动新对话", VoiceOption.TriggerAction.NEW_SESSION);
        } else {
            handleTriggerAction("手动唤醒", VoiceOption.TriggerAction.APPEND);
        }
    }

    /**
     * 立即打断当前对话、取消任何挂起的口头确认并静音。
     */
    public void stopActiveTurn(boolean playStopTone) {
        turnSeq.incrementAndGet();
        rejectAllPendingAsks();
        chatProxy.stopCurrentTurn();
        engine.resetKws();
        engine.resetVad();
        if (running.get()) {
            state.set(State.IDLE);
        }
        if (playStopTone) {
            playToneAsync(AudioPlayerService.Tone.STOP);
        }
    }

    /**
     * 仅切换新对话（清空活跃 temp 会话指针），不主动进入收音。
     */
    public void newSession() {
        stopActiveTurn(false);
        chatProxy.resetSession();
        playToneAsync(AudioPlayerService.Tone.NEW_SESSION);
        log.info("已切换为新语音会话，下一轮将新建 temp 会话");
    }

    public Map<String, Object> getStatus() {
        Map<String, Object> info = new LinkedHashMap<>();
        info.put("enable", option.isEnable());
        info.put("running", running.get());
        info.put("engineInitialized", engine.isInitialized());
        info.put("state", state.get().name());
        info.put("activeSessionId", chatProxy.getActiveSessionId());
        info.put("unreviewed", option.isUnreviewed());
        info.put("disableThinking", option.isDisableThinking());
        info.put("enableProModel", option.isEnableProModel());
        info.put("muteWhileSpeaking", option.isMuteWhileSpeaking());
        info.put("lastTrigger", lastTriggerLabel);
        info.put("lastRecognizedText", lastRecognizedText);
        info.put("lastError", lastError);
        return info;
    }

    @PreDestroy
    public void destroy() {
        pause();
        chatExecutor.shutdownNow();
        toneExecutor.shutdownNow();
    }

    // ==================== 麦克风主循环 ====================

    private void micLoop() {
        byte[] pcmBuf = new byte[AudioInputService.DEFAULT_FRAME_SAMPLES * 2];
        while (running.get()) {
            TargetDataLine line = this.micLine;
            if (line == null || !line.isOpen()) {
                break;
            }
            float[] frame = audioInput.readFrame(line, pcmBuf);
            if (frame == null) {
                break;
            }
            try {
                processFrame(frame);
            } catch (Exception e) {
                log.warn("处理音频帧异常: {}", e.getMessage());
            }
        }
        if (running.get()) {
            // 麦克风意外断开时收尾状态
            running.set(false);
            state.set(State.STOPPED);
            lastError = "麦克风输入流意外关闭";
            log.warn(lastError);
        }
    }

    private void processFrame(float[] frame) {
        State current = state.get();
        switch (current) {
            case IDLE -> handleIdleFrame(frame);
            case LISTENING -> handleListeningFrame(frame);
            case BUSY -> handleBusyFrame(frame);
            case AWAITING_CONFIRM -> handleConfirmFrame(frame);
            default -> {
            }
        }
    }

    private void handleIdleFrame(float[] frame) {
        VoiceOption.TriggerRule rule = engine.detectTrigger(frame);
        if (rule != null) {
            handleTriggerAction(rule.getLabel(), rule.getAction());
        }
    }

    private void handleBusyFrame(float[] frame) {
        // 优先检查是否有危险工具挂起等待口头确认
        ToolAsk nextAsk = pendingAsks.poll();
        if (nextAsk != null) {
            if (ChatController.isConfirmPending(nextAsk.getId())) {
                beginOralConfirm(nextAsk);
                return;
            }
        }

        // 播报期间是否暂停收音（默认 false：信任硬件 AEC / 耳机，随时可语音打断）
        if (option.isMuteWhileSpeaking() && audioPlayer.isSpeaking()) {
            return;
        }
        VoiceOption.TriggerRule rule = engine.detectTrigger(frame);
        if (rule != null) {
            handleTriggerAction(rule.getLabel(), rule.getAction());
        }
    }

    private void handleTriggerAction(String label, VoiceOption.TriggerAction action) {
        lastTriggerLabel = label;
        log.info("命中语音触发词 [{}] -> 动作 {}", label, action);
        switch (action) {
            case STOP -> stopActiveTurn(true);
            case NEW_SESSION -> {
                stopActiveTurn(false);
                chatProxy.resetSession();
                enterListening(AudioPlayerService.Tone.NEW_SESSION);
            }
            case APPEND -> {
                // 若正在播报或思考中喊唤醒词，打断旧轮次但保留 activeSessionId，继续 APPEND
                if (state.get() != State.IDLE) {
                    stopActiveTurn(false);
                }
                enterListening(AudioPlayerService.Tone.WAKE);
            }
        }
    }

    private void enterListening(AudioPlayerService.Tone wakeTone) {
        engine.resetKws();
        engine.resetVad();
        listenEnteredAt = System.currentTimeMillis();
        speechSeenInListen = false;
        state.set(State.LISTENING);
        playToneAsync(wakeTone);
    }

    private void handleListeningFrame(float[] frame) {
        boolean speaking = engine.feedVad(frame);
        if (speaking) {
            speechSeenInListen = true;
        }

        float[] segment = engine.pollSpeechSegment();
        long elapsed = System.currentTimeMillis() - listenEnteredAt;

        if (segment == null) {
            if (!speechSeenInListen && elapsed >= option.getListenStartTimeoutMs()) {
                log.info("唤醒后 {}ms 未检测到开口，自动回到休眠", elapsed);
                engine.resetVad();
                engine.resetKws();
                state.set(State.IDLE);
                return;
            }
            if (speechSeenInListen && elapsed >= option.getListenMaxTotalMs()) {
                log.info("单次说话达到最长上限 {}ms，强制收尾识别", elapsed);
                engine.flushVad();
                segment = engine.pollSpeechSegment();
            }
        }

        if (segment != null) {
            // 立即切到 BUSY 并投递给异步线程识别与对话，采音线程零阻塞
            engine.resetVad();
            engine.resetKws();
            playToneAsync(AudioPlayerService.Tone.LISTEN_END);

            long myTurn = turnSeq.incrementAndGet();
            state.set(State.BUSY);
            final float[] audioToRecognize = segment;
            chatExecutor.execute(() -> runChatTurn(myTurn, audioToRecognize));
        }
    }

    private void runChatTurn(long myTurn, float[] samples) {
        try {
            long t0 = System.currentTimeMillis();
            String text = engine.recognize(samples);
            log.info("本地 SenseVoice 识别完成（{}ms）: {}", System.currentTimeMillis() - t0, text);

            if (turnSeq.get() != myTurn) {
                return;
            }
            if (!StringUtils.hasText(text)) {
                log.info("识别结果为空，回到休眠");
                return;
            }
            lastRecognizedText = text;
            chatProxy.chat(text, this::enqueueToolAsk);
        } catch (Exception e) {
            if (turnSeq.get() == myTurn) {
                lastError = e.getMessage();
                log.error("语音对话轮次执行异常: {}", e.getMessage(), e);
                playToneAsync(AudioPlayerService.Tone.ERROR);
            }
        } finally {
            // 仅当本轮未被新触发词顶替时才安全回落到 IDLE
            if (turnSeq.get() == myTurn && running.get()) {
                pendingAsks.clear();
                activeConfirmAsk = null;
                engine.resetKws();
                state.set(State.IDLE);
            }
        }
    }

    // ==================== 危险工具口头确认（双端同步） ====================

    private void enqueueToolAsk(ToolAsk ask) {
        if (ask == null || !StringUtils.hasText(ask.getId())) {
            return;
        }
        log.info("语音通道收到危险工具确认请求: id={}, tool={}", ask.getId(), ask.getToolName());
        pendingAsks.offer(ask);
    }

    private void beginOralConfirm(ToolAsk ask) {
        activeConfirmAsk = ask;
        confirmPromptReady = false;
        confirmRetryCount = 0;
        engine.resetVad();
        engine.resetKws();
        state.set(State.AWAITING_CONFIRM);

        String askPrompt = buildConfirmPromptSpeech(ask);
        long myTurn = turnSeq.get();
        // 在独立短线程播报确认询问，播完再打开 VAD 收音窗口，防止自己把自己录进去
        toneExecutor.execute(() -> {
            if (turnSeq.get() != myTurn || activeConfirmAsk != ask) {
                return;
            }
            if (!ChatController.isConfirmPending(ask.getId())) {
                return;
            }
            audioPlayer.awaitIdle(15_000L);
            audioPlayer.playTone(AudioPlayerService.Tone.CONFIRM_PROMPT);
            chatProxy.speakShortPrompt(askPrompt, true);
            if (turnSeq.get() == myTurn && activeConfirmAsk == ask) {
                engine.resetVad();
                confirmListenStartAt = System.currentTimeMillis();
                confirmPromptReady = true;
            }
        });
    }

    private void handleConfirmFrame(float[] frame) {
        ToolAsk ask = activeConfirmAsk;
        if (ask == null || !ChatController.isConfirmPending(ask.getId())) {
            // 网页端已确认/取消或超时，立即退出确认状态回到 BUSY
            log.info("工具确认 [{}] 已在外部完成或失效，语音端退出等待", ask != null ? ask.getId() : "null");
            finishOralConfirm();
            return;
        }

        // 确认询问尚未播报完毕前暂不采集回答，但若用户喊了 STOP 词依然可随时打断
        if (!confirmPromptReady) {
            if (!option.isMuteWhileSpeaking()) {
                VoiceOption.TriggerRule rule = engine.detectTrigger(frame);
                if (rule != null && rule.getAction() == VoiceOption.TriggerAction.STOP) {
                    stopActiveTurn(true);
                }
            }
            return;
        }

        engine.feedVad(frame);
        float[] segment = engine.pollSpeechSegment();
        long elapsed = System.currentTimeMillis() - confirmListenStartAt;

        if (segment == null) {
            if (elapsed >= option.getConfirmListenTimeoutMs()) {
                log.info("口头确认 [{}] 等待超时，安全取消执行", ask.getId());
                submitToolConfirm(ask.getId(), false, "没有收到答复，已取消操作。");
                finishOralConfirm();
            }
            return;
        }

        engine.resetVad();
        String reply = engine.recognize(segment);
        log.info("口头确认识别结果 [{}]: {}", ask.getId(), reply);

        // 识别期间老爸可能在网页端先点了，再核查一次
        if (!ChatController.isConfirmPending(ask.getId())) {
            finishOralConfirm();
            return;
        }

        Boolean decision = parseConfirmDecision(reply);
        if (decision != null) {
            submitToolConfirm(ask.getId(), decision, decision ? "好的，继续执行。" : "已取消。");
            finishOralConfirm();
            return;
        }

        // 没听清：重试追问或安全取消
        confirmRetryCount++;
        if (confirmRetryCount > option.getConfirmMaxRetries()) {
            submitToolConfirm(ask.getId(), false, "还是没听清楚，先帮你取消了。");
            finishOralConfirm();
            return;
        }

        confirmPromptReady = false;
        long myTurn = turnSeq.get();
        toneExecutor.execute(() -> {
            if (turnSeq.get() != myTurn || activeConfirmAsk != ask || !ChatController.isConfirmPending(ask.getId())) {
                return;
            }
            audioPlayer.playTone(AudioPlayerService.Tone.ERROR);
            chatProxy.speakShortPrompt("没听清，同意请说确认，拒绝请说取消。", true);
            if (turnSeq.get() == myTurn && activeConfirmAsk == ask) {
                engine.resetVad();
                confirmListenStartAt = System.currentTimeMillis();
                confirmPromptReady = true;
            }
        });
    }

    private void submitToolConfirm(String askId, boolean confirm, String feedbackSpeech) {
        if (ChatController.isConfirmPending(askId)) {
            chatController.confirmTool(new ToolConfirm().setId(askId).setConfirm(confirm));
        }
        toneExecutor.execute(() -> chatProxy.speakShortPrompt(feedbackSpeech, false));
    }

    private void finishOralConfirm() {
        activeConfirmAsk = null;
        confirmPromptReady = false;
        engine.resetVad();
        engine.resetKws();
        if (state.get() == State.AWAITING_CONFIRM) {
            state.set(State.BUSY);
        }
    }

    private void rejectAllPendingAsks() {
        ToolAsk active = activeConfirmAsk;
        activeConfirmAsk = null;
        confirmPromptReady = false;
        if (active != null && ChatController.isConfirmPending(active.getId())) {
            chatController.confirmTool(new ToolConfirm().setId(active.getId()).setConfirm(false));
        }
        ToolAsk queued;
        while ((queued = pendingAsks.poll()) != null) {
            if (ChatController.isConfirmPending(queued.getId())) {
                chatController.confirmTool(new ToolConfirm().setId(queued.getId()).setConfirm(false));
            }
        }
    }

    /**
     * 解析口头确认意图：先判否定词、再判肯定词，避免「不要确认」「不同意」误判为同意。
     * 单字词（如「不」「好」「嗯」）仅做整句匹配或叠词匹配，避免「今天天气不错」被「不」误判为拒绝；
     * 两字及以上词组做包含匹配。
     * 返回 true=同意，false=拒绝，null=未命中需追问。
     */
    Boolean parseConfirmDecision(String text) {
        if (!StringUtils.hasText(text)) {
            return null;
        }
        String normalized = text.replaceAll("[\\s\\p{P}]", "").toLowerCase();
        if (normalized.isEmpty()) {
            return null;
        }
        if (matchesWordList(normalized, option.getConfirmRejectWords())) {
            return false;
        }
        if (matchesWordList(normalized, option.getConfirmAcceptWords())) {
            return true;
        }
        return null;
    }

    private static boolean matchesWordList(String normalized, List<String> words) {
        if (words == null) {
            return false;
        }
        for (String raw : words) {
            if (!StringUtils.hasText(raw)) {
                continue;
            }
            String word = raw.trim().toLowerCase();
            if (word.length() == 1) {
                // 单字仅在整句为该字或其叠词（如「嗯嗯」「好好」）时命中
                if (normalized.equals(word) || normalized.equals(word + word)) {
                    return true;
                }
            } else if (normalized.contains(word)) {
                return true;
            }
        }
        return false;
    }

    private static String buildConfirmPromptSpeech(ToolAsk ask) {
        String raw = StringUtils.hasText(ask.getMessage()) ? ask.getMessage() : ask.getToolName();
        String clean = raw == null ? "敏感操作"
                : raw.replaceAll("[\\r\\n`*_#>|]+", " ").replaceAll("\\s{2,}", " ").trim();
        if (clean.length() > 60) {
            clean = clean.substring(0, 60);
        }
        return "需要确认操作，" + clean + "。同意请说确认，拒绝请说取消。";
    }

    private void playToneAsync(AudioPlayerService.Tone tone) {
        toneExecutor.execute(() -> audioPlayer.playTone(tone));
    }
}
