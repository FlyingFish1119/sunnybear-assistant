package com.fishsunny.assistant.engine.tts;

/*
 * @Usage 回合级异步串行 TTS 执行器：把 TTS 网络合成从 SSE 收流主循环彻底解耦。
 *       收流线程只调用 feed(text) 做纯内存断句并把洗净句子入队（微秒级，0 阻塞吐字）；
 *       单条守护工作线程按 FIFO 顺序调用 TTSSpeaker.speakSentence 并回调 onAudioChunk，
 *       天然保证语音播报顺序，且流式过程中顺手攒齐整轮字节，结束时零额外请求直接产出整轮音频。
 *
 * @Project sunnybear-assistant-core
 * @Author FlyingFish-SunnyBear
 * @Date 2026/12/19
 */

import lombok.extern.slf4j.Slf4j;

import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.function.Consumer;

@Slf4j
public class TTSSession {

    /** 队列结束哨兵（按引用身份判等，避免与正文冲突） */
    private static final String END_SENTINEL = new String("__TTS_END__");

    /** 流结束后等待最后一句合成收尾的最大时长（毫秒），防远端 TTS 异常挂死拖垮落库 */
    private static final long FINISH_WAIT_MILLIS = 30_000L;

    private final TTSSpeaker speaker;
    private final Consumer<String> onAudioChunk;
    private final String threadName;

    private final BlockingQueue<String> queue = new LinkedBlockingQueue<>();
    private volatile boolean cancelled = false;
    private volatile boolean finished = false;
    private Thread worker;

    public TTSSession(TTSClient ttsClient, Consumer<String> onAudioChunk, String threadName) {
        this.speaker = new TTSSpeaker(ttsClient);
        this.onAudioChunk = onAudioChunk;
        this.threadName = threadName != null ? threadName : "tts-worker";
    }

    /**
     * 在收流线程喂入本帧正文：纯内存断句、立即入队，不阻塞 SSE 文本推送。
     */
    public void feed(String text) {
        if (cancelled || finished) {
            return;
        }
        List<String> sentences = speaker.feed(text);
        enqueueAll(sentences);
    }

    /**
     * 正常收流结束后调用：冲刷尾部句子、等待工作线程把最后一句合成完，
     * 直接返回流式累积拼好的整轮完整音频（Base64），零二次合成请求。
     */
    public String finishAndGetFullAudio() {
        if (cancelled) {
            return null;
        }
        finished = true;
        enqueueAll(speaker.flushSentences());

        Thread w;
        synchronized (this) {
            w = this.worker;
            if (w != null) {
                queue.offer(END_SENTINEL);
            }
        }
        if (w != null) {
            try {
                w.join(FINISH_WAIT_MILLIS);
                if (w.isAlive()) {
                    log.warn("TTS worker 未在 {}ms 内收尾，强制中断: {}", FINISH_WAIT_MILLIS, threadName);
                    w.interrupt();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                w.interrupt();
            }
        }
        return cancelled ? null : speaker.getFullAudioBase64();
    }

    /**
     * 用户中断 / 异常 / finally 兜底：立刻丢弃未合成句子、打断在途 HTTP 请求。幂等。
     */
    public void cancel() {
        if (cancelled) {
            return;
        }
        cancelled = true;
        speaker.cancel();
        queue.clear();
        Thread w;
        synchronized (this) {
            w = this.worker;
            if (w != null) {
                queue.offer(END_SENTINEL);
            }
        }
        if (w != null && w.isAlive()) {
            w.interrupt();
        }
    }

    private void enqueueAll(List<String> sentences) {
        if (cancelled || sentences == null || sentences.isEmpty()) {
            return;
        }
        ensureWorkerStarted();
        for (String sentence : sentences) {
            if (cancelled) {
                return;
            }
            queue.offer(sentence);
        }
    }

    /** 懒启动工作线程：整轮无可读正文（例如纯工具调用）时不创建线程 */
    private synchronized void ensureWorkerStarted() {
        if (worker != null || cancelled) {
            return;
        }
        Thread t = new Thread(this::runLoop, threadName);
        t.setDaemon(true);
        this.worker = t;
        t.start();
    }

    private void runLoop() {
        try {
            while (!cancelled) {
                String sentence = queue.take();
                if (sentence == END_SENTINEL || cancelled) {
                    break;
                }
                String audioBase64 = speaker.speakSentence(sentence);
                if (!cancelled && audioBase64 != null && onAudioChunk != null) {
                    try {
                        onAudioChunk.accept(audioBase64);
                    } catch (Exception e) {
                        log.warn("TTS audio callback failed: {}", e.getMessage());
                    }
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            log.warn("TTS worker loop aborted: {}", e.getMessage());
        }
    }
}
