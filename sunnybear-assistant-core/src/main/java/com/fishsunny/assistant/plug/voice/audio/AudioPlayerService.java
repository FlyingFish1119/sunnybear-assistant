package com.fishsunny.assistant.plug.voice.audio;

/*
 * @Usage 本机扬声器顺序播放服务：
 *        1. 维护单线程 FIFO 音频播放队列，逐句无缝播放 TTS 输出的 MP3 / WAV / PCM 音频；
 *        2. MP3 采用 JLayer 逐帧解码直写 SourceDataLine，不落临时文件；
 *        3. 内置纯代码合成的柔和提示音（带淡入淡出包络，无爆音）；
 *        4. interrupt() 递增代际号 + 清空队列 + line.stop()/flush()，做到毫秒级打断静音。
 *
 * @Project sunnybear-assistant-core
 * @Author FlyingFish-SunnyBear
 * @Date 2026/12/19
 */

import com.fishsunny.assistant.engine.tts.TTSSettings;
import com.fishsunny.assistant.plug.voice.config.VoiceOption;
import jakarta.annotation.PreDestroy;
import javazoom.jl.decoder.Bitstream;
import javazoom.jl.decoder.Decoder;
import javazoom.jl.decoder.Header;
import javazoom.jl.decoder.SampleBuffer;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import javax.sound.sampled.*;
import java.io.ByteArrayInputStream;
import java.util.Base64;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

@Slf4j
@Component
public class AudioPlayerService {

    public enum Tone {
        /** 常规唤醒：清脆上扬双音 */
        WAKE,
        /** 新对话唤醒：三音轻扬 */
        NEW_SESSION,
        /** 说完收音结束：轻柔单音 */
        LISTEN_END,
        /** 打断停止：柔和下行双音 */
        STOP,
        /** 危险工具确认提示：清脆双短音 */
        CONFIRM_PROMPT,
        /** 未听清或出错：低沉双音 */
        ERROR
    }

    private record PlayItem(byte[] data, String format, long generation) {}

    private static final int TONE_SAMPLE_RATE = 24000;

    private final VoiceOption voiceOption;
    private final TTSSettings ttsSettings;

    private final BlockingQueue<PlayItem> queue = new LinkedBlockingQueue<>();
    private final AtomicLong generation = new AtomicLong(0);
    private final AtomicBoolean playing = new AtomicBoolean(false);
    private final AtomicReference<SourceDataLine> activeLine = new AtomicReference<>();
    private final Object idleMonitor = new Object();

    private volatile boolean shutdown = false;
    private Thread worker;

    public AudioPlayerService(VoiceOption voiceOption, TTSSettings ttsSettings) {
        this.voiceOption = voiceOption;
        this.ttsSettings = ttsSettings;
    }

    /** 入队一段 Base64 编码的 TTS 音频（mp3 / wav / pcm），按顺序异步播放 */
    public void enqueueBase64(String base64Audio, String format) {
        if (!StringUtils.hasText(base64Audio)) {
            return;
        }
        try {
            byte[] bytes = Base64.getDecoder().decode(base64Audio);
            enqueueBytes(bytes, format);
        } catch (Exception e) {
            log.warn("解码 TTS Base64 音频失败: {}", e.getMessage());
        }
    }

    /** 入队原始音频字节 */
    public void enqueueBytes(byte[] bytes, String format) {
        if (shutdown || bytes == null || bytes.length == 0) {
            return;
        }
        ensureWorkerStarted();
        String fmt = StringUtils.hasText(format) ? format.trim().toLowerCase() : "mp3";
        queue.offer(new PlayItem(bytes, fmt, generation.get()));
    }

    /**
     * 立即播放一段短提示音（不走主 TTS 队列，避免与刚被打断的旧语音互相阻塞）。
     * 在独立守护短线程或调用线程同步播完（一般仅 70~200ms）。
     */
    public void playTone(Tone tone) {
        if (shutdown || tone == null) {
            return;
        }
        try {
            byte[] pcm = synthesizeTonePcm(tone);
            AudioFormat format = new AudioFormat(TONE_SAMPLE_RATE, 16, 1, true, false);
            try (SourceDataLine line = openOutputLine(format)) {
                line.start();
                line.write(pcm, 0, pcm.length);
                line.drain();
            }
        } catch (Exception e) {
            log.debug("播放提示音 {} 失败: {}", tone, e.getMessage());
        }
    }

    /**
     * 立即打断当前播音并清空全部待播队列（毫秒级静音）。
     */
    public void interrupt() {
        generation.incrementAndGet();
        queue.clear();
        SourceDataLine line = activeLine.get();
        if (line != null) {
            try {
                line.stop();
                line.flush();
            } catch (Exception ignored) {
            }
        }
        notifyIdleCheck();
    }

    /** 当前是否正在播放或队列中仍有待播语音 */
    public boolean isSpeaking() {
        return playing.get() || !queue.isEmpty();
    }

    /**
     * 阻塞等待当前队列全部播放完成（或被 interrupt() 打断）。
     */
    public void awaitIdle(long timeoutMs) {
        long deadline = timeoutMs > 0 ? System.currentTimeMillis() + timeoutMs : 0L;
        synchronized (idleMonitor) {
            while (isSpeaking() && !shutdown) {
                try {
                    if (deadline > 0) {
                        long remain = deadline - System.currentTimeMillis();
                        if (remain <= 0) {
                            return;
                        }
                        idleMonitor.wait(Math.min(remain, 100L));
                    } else {
                        idleMonitor.wait(100L);
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    @PreDestroy
    public void shutdown() {
        shutdown = true;
        interrupt();
        Thread w = this.worker;
        if (w != null) {
            w.interrupt();
        }
    }

    private synchronized void ensureWorkerStarted() {
        if (worker != null || shutdown) {
            return;
        }
        Thread t = new Thread(this::playLoop, "voice-audio-player");
        t.setDaemon(true);
        this.worker = t;
        t.start();
    }

    private void playLoop() {
        while (!shutdown) {
            try {
                PlayItem item = queue.take();
                if (item.generation() != generation.get()) {
                    notifyIdleCheck();
                    continue;
                }
                playing.set(true);
                try {
                    playItem(item);
                } finally {
                    playing.set(false);
                    notifyIdleCheck();
                }
            } catch (InterruptedException e) {
                if (shutdown) {
                    break;
                }
            } catch (Exception e) {
                playing.set(false);
                notifyIdleCheck();
                log.warn("语音播放循环异常: {}", e.getMessage());
            }
        }
    }

    private void playItem(PlayItem item) {
        try {
            switch (item.format()) {
                case "wav" -> playWav(item.data(), item.generation());
                case "pcm" -> playRawPcm(item.data(), item.generation());
                default -> playMp3(item.data(), item.generation());
            }
        } catch (Exception e) {
            if (item.generation() == generation.get()) {
                log.warn("播放音频帧({})失败: {}", item.format(), e.getMessage());
            }
        }
    }

    private void playMp3(byte[] mp3Bytes, long itemGen) throws Exception {
        Bitstream bitstream = new Bitstream(new ByteArrayInputStream(mp3Bytes));
        Decoder decoder = new Decoder();
        SourceDataLine line = null;
        byte[] pcmBuf = null;
        try {
            Header header;
            while (itemGen == generation.get() && (header = bitstream.readFrame()) != null) {
                SampleBuffer output = (SampleBuffer) decoder.decodeFrame(header, bitstream);
                short[] samples = output.getBuffer();
                int sampleLen = output.getBufferLength();

                if (line == null) {
                    AudioFormat format = new AudioFormat(
                            output.getSampleFrequency(),
                            16,
                            output.getChannelCount(),
                            true,
                            false
                    );
                    line = openOutputLine(format);
                    activeLine.set(line);
                    line.start();
                }

                if (itemGen != generation.get()) {
                    break;
                }

                int byteLen = sampleLen * 2;
                if (pcmBuf == null || pcmBuf.length < byteLen) {
                    pcmBuf = new byte[byteLen];
                }
                for (int i = 0; i < sampleLen; i++) {
                    short s = samples[i];
                    pcmBuf[i * 2] = (byte) (s & 0xFF);
                    pcmBuf[i * 2 + 1] = (byte) ((s >>> 8) & 0xFF);
                }
                line.write(pcmBuf, 0, byteLen);
                bitstream.closeFrame();
            }

            if (line != null && itemGen == generation.get()) {
                line.drain();
            }
        } finally {
            try {
                bitstream.close();
            } catch (Exception ignored) {
            }
            closeLine(line);
        }
    }

    private void playWav(byte[] wavBytes, long itemGen) throws Exception {
        try (AudioInputStream ais = AudioSystem.getAudioInputStream(new ByteArrayInputStream(wavBytes))) {
            AudioFormat format = ais.getFormat();
            SourceDataLine line = openOutputLine(format);
            activeLine.set(line);
            try {
                line.start();
                byte[] buf = new byte[4096];
                int n;
                while (itemGen == generation.get() && (n = ais.read(buf)) > 0) {
                    line.write(buf, 0, n);
                }
                if (itemGen == generation.get()) {
                    line.drain();
                }
            } finally {
                closeLine(line);
            }
        }
    }

    private void playRawPcm(byte[] pcmBytes, long itemGen) throws Exception {
        int sampleRate = (ttsSettings != null && ttsSettings.getSampleRate() != null)
                ? ttsSettings.getSampleRate() : 24000;
        AudioFormat format = new AudioFormat(sampleRate, 16, 1, true, false);
        SourceDataLine line = openOutputLine(format);
        activeLine.set(line);
        try {
            line.start();
            int chunkSize = 4096;
            for (int off = 0; off < pcmBytes.length && itemGen == generation.get(); off += chunkSize) {
                int len = Math.min(chunkSize, pcmBytes.length - off);
                line.write(pcmBytes, off, len);
            }
            if (itemGen == generation.get()) {
                line.drain();
            }
        } finally {
            closeLine(line);
        }
    }

    private SourceDataLine openOutputLine(AudioFormat format) throws LineUnavailableException {
        DataLine.Info info = new DataLine.Info(SourceDataLine.class, format);
        String deviceName = voiceOption != null ? voiceOption.getOutputDevice() : null;
        SourceDataLine line = null;
        if (StringUtils.hasText(deviceName)) {
            String target = deviceName.trim().toLowerCase();
            for (Mixer.Info mixerInfo : AudioSystem.getMixerInfo()) {
                if (mixerInfo.getName() != null && mixerInfo.getName().toLowerCase().contains(target)) {
                    Mixer mixer = AudioSystem.getMixer(mixerInfo);
                    if (mixer.isLineSupported(info)) {
                        line = (SourceDataLine) mixer.getLine(info);
                        break;
                    }
                }
            }
        }
        if (line == null) {
            line = (SourceDataLine) AudioSystem.getLine(info);
        }
        line.open(format);
        return line;
    }

    private void closeLine(SourceDataLine line) {
        if (line != null) {
            activeLine.compareAndSet(line, null);
            try {
                line.stop();
                line.close();
            } catch (Exception ignored) {
            }
        }
    }

    private void notifyIdleCheck() {
        synchronized (idleMonitor) {
            idleMonitor.notifyAll();
        }
    }

    // ==================== 柔和提示音波形合成 ====================

    private static byte[] synthesizeTonePcm(Tone tone) {
        return switch (tone) {
            case WAKE -> concatNotes(new double[]{660, 880}, new int[]{75, 90}, 20, 0.25);
            case NEW_SESSION -> concatNotes(new double[]{523.25, 659.25, 783.99}, new int[]{65, 65, 95}, 15, 0.25);
            case LISTEN_END -> concatNotes(new double[]{740}, new int[]{65}, 0, 0.20);
            case STOP -> concatNotes(new double[]{660, 440}, new int[]{70, 90}, 20, 0.22);
            case CONFIRM_PROMPT -> concatNotes(new double[]{880, 880}, new int[]{70, 70}, 60, 0.25);
            case ERROR -> concatNotes(new double[]{330, 261.63}, new int[]{85, 110}, 25, 0.22);
        };
    }

    private static byte[] concatNotes(double[] freqs, int[] durationsMs, int gapMs, double volume) {
        int gapSamples = TONE_SAMPLE_RATE * gapMs / 1000;
        int totalSamples = 0;
        for (int i = 0; i < durationsMs.length; i++) {
            totalSamples += TONE_SAMPLE_RATE * durationsMs[i] / 1000;
            if (i < durationsMs.length - 1) {
                totalSamples += gapSamples;
            }
        }
        byte[] out = new byte[totalSamples * 2];
        int cursor = 0;
        for (int n = 0; n < freqs.length; n++) {
            int samples = TONE_SAMPLE_RATE * durationsMs[n] / 1000;
            int fade = Math.max(1, samples / 6);
            double freq = freqs[n];
            for (int i = 0; i < samples; i++) {
                double env = 1.0;
                if (i < fade) {
                    env = (double) i / fade;
                } else if (i > samples - fade) {
                    env = (double) (samples - i) / fade;
                }
                double val = Math.sin(2.0 * Math.PI * freq * i / TONE_SAMPLE_RATE) * volume * env;
                short s = (short) Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, Math.round(val * 32767.0)));
                out[cursor * 2] = (byte) (s & 0xFF);
                out[cursor * 2 + 1] = (byte) ((s >>> 8) & 0xFF);
                cursor++;
            }
            if (n < freqs.length - 1) {
                cursor += gapSamples;
            }
        }
        return out;
    }
}
