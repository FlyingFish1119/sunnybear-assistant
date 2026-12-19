package com.fishsunny.assistant.plug.voice.controller;

/*
 * @Usage 本地语音助手插件控制接口（/plug/voice/*）：
 *        状态查看、声卡设备列表、启停监听、手动触发收音、立即打断与切换新对话。
 *
 * @Project sunnybear-assistant-core
 * @Author FlyingFish-SunnyBear
 * @Date 2026/12/19
 */

import com.fishsunny.assistant.dto.RestResponse;
import com.fishsunny.assistant.plug.voice.audio.AudioInputService;
import com.fishsunny.assistant.plug.voice.service.VoiceAssistantService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.*;

@Slf4j
@RestController
@RequestMapping("/plug/voice")
@RequiredArgsConstructor
public class VoiceController {

    private final VoiceAssistantService voiceAssistantService;
    private final AudioInputService audioInputService;

    @GetMapping("/status")
    public RestResponse status() {
        return new RestResponse().success(voiceAssistantService.getStatus());
    }

    @GetMapping("/devices")
    public RestResponse devices() {
        return new RestResponse().success(audioInputService.listDevices());
    }

    @PostMapping("/start")
    public RestResponse start() {
        try {
            voiceAssistantService.start();
            return new RestResponse().success(voiceAssistantService.getStatus());
        } catch (Exception e) {
            log.error("启动语音监听失败: {}", e.getMessage(), e);
            return new RestResponse().error("启动语音监听失败: " + e.getMessage());
        }
    }

    @PostMapping("/pause")
    public RestResponse pause() {
        voiceAssistantService.pause();
        return new RestResponse().success(voiceAssistantService.getStatus());
    }

    /** 手动触发一次收音；newSession=true 时先清空活跃会话并开新 temp 会话 */
    @PostMapping("/trigger")
    public RestResponse trigger(@RequestParam(value = "newSession", defaultValue = "false") boolean newSession) {
        try {
            voiceAssistantService.manualTrigger(newSession);
            return new RestResponse().success(voiceAssistantService.getStatus());
        } catch (Exception e) {
            log.error("手动触发语音收音失败: {}", e.getMessage(), e);
            return new RestResponse().error("手动触发失败: " + e.getMessage());
        }
    }

    /** 立即打断当前生成、TTS 合成与本机扬声器播音 */
    @PostMapping("/stop")
    public RestResponse stop() {
        voiceAssistantService.stopActiveTurn(true);
        return new RestResponse().success(voiceAssistantService.getStatus());
    }

    /** 切换新对话（清空活跃 temp 会话指针） */
    @PostMapping("/new-session")
    public RestResponse newSession() {
        voiceAssistantService.newSession();
        return new RestResponse().success(voiceAssistantService.getStatus());
    }
}
