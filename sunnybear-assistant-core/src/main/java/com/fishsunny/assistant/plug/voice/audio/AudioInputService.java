package com.fishsunny.assistant.plug.voice.audio;

/*
 * @Usage 本机麦克风采集服务：封装 javax.sound.sampled.TargetDataLine，
 *        以 16kHz / 16-bit LE / 单声道输出归一化 float[] 音频帧，并提供声卡设备列举能力。
 *
 * @Project sunnybear-assistant-core
 * @Author FlyingFish-SunnyBear
 * @Date 2026/12/19
 */

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import javax.sound.sampled.*;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Slf4j
@Component
public class AudioInputService {

    /** 默认按 Silero VAD 的 512 采样点（32ms @ 16kHz）作为基础帧大小 */
    public static final int DEFAULT_FRAME_SAMPLES = 512;

    /**
     * 打开指定麦克风输入流。deviceName 为空时采用系统默认输入设备。
     */
    public TargetDataLine openMicrophone(int sampleRate, String deviceName) throws LineUnavailableException {
        AudioFormat format = new AudioFormat(
                AudioFormat.Encoding.PCM_SIGNED,
                sampleRate,
                16,
                1,
                2,
                sampleRate,
                false
        );
        DataLine.Info info = new DataLine.Info(TargetDataLine.class, format);

        TargetDataLine line = null;
        if (StringUtils.hasText(deviceName)) {
            String target = deviceName.trim().toLowerCase();
            for (Mixer.Info mixerInfo : AudioSystem.getMixerInfo()) {
                if (mixerInfo.getName() != null && mixerInfo.getName().toLowerCase().contains(target)) {
                    Mixer mixer = AudioSystem.getMixer(mixerInfo);
                    if (mixer.isLineSupported(info)) {
                        line = (TargetDataLine) mixer.getLine(info);
                        log.info("语音插件已匹配麦克风设备: {}", mixerInfo.getName());
                        break;
                    }
                }
            }
            if (line == null) {
                log.warn("未匹配到指定麦克风设备 [{}]，回退到系统默认输入设备", deviceName);
            }
        }

        if (line == null) {
            if (!AudioSystem.isLineSupported(info)) {
                throw new LineUnavailableException("当前环境没有可用的 16kHz 单声道麦克风输入设备");
            }
            line = (TargetDataLine) AudioSystem.getLine(info);
        }

        // 约 200ms 缓冲，兼顾低延迟与抗调度抖动
        int bufferBytes = sampleRate * 2 / 5;
        line.open(format, bufferBytes);
        line.start();
        return line;
    }

    /**
     * 从麦克风读取一帧（frameSamples 个 16-bit 采样点）并转为 [-1.0, 1.0] 的 float[]。
     * 返回 null 表示流已关闭或被停止。
     */
    public float[] readFrame(TargetDataLine line, byte[] pcmBuffer) {
        int needed = pcmBuffer.length;
        int offset = 0;
        while (offset < needed) {
            if (!line.isOpen()) {
                return null;
            }
            int read = line.read(pcmBuffer, offset, needed - offset);
            if (read <= 0) {
                return null;
            }
            offset += read;
        }
        int samples = needed / 2;
        float[] floats = new float[samples];
        for (int i = 0; i < samples; i++) {
            int low = pcmBuffer[i * 2] & 0xFF;
            int high = pcmBuffer[i * 2 + 1];
            short sample = (short) ((high << 8) | low);
            floats[i] = sample / 32768.0f;
        }
        return floats;
    }

    /**
     * 列出本机所有支持语音采集（输入）与播放（输出）的声卡设备名称，供排查或配置使用。
     */
    public Map<String, List<String>> listDevices() {
        List<String> inputs = new ArrayList<>();
        List<String> outputs = new ArrayList<>();

        AudioFormat inFormat = new AudioFormat(16000, 16, 1, true, false);
        DataLine.Info inInfo = new DataLine.Info(TargetDataLine.class, inFormat);
        AudioFormat outFormat = new AudioFormat(24000, 16, 1, true, false);
        DataLine.Info outInfo = new DataLine.Info(SourceDataLine.class, outFormat);

        for (Mixer.Info mixerInfo : AudioSystem.getMixerInfo()) {
            Mixer mixer = AudioSystem.getMixer(mixerInfo);
            String name = mixerInfo.getName();
            if (mixer.isLineSupported(inInfo)) {
                inputs.add(name);
            }
            if (mixer.isLineSupported(outInfo)) {
                outputs.add(name);
            }
        }

        Map<String, List<String>> result = new LinkedHashMap<>();
        result.put("inputs", inputs);
        result.put("outputs", outputs);
        return result;
    }
}
