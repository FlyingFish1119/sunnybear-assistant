package com.fishsunny.assistant.websocket.request;

/*
 * @Usage
 *
 * @Project sunnybear-assistant-core
 * @Author FlyingFish-SunnyBear
 * @Date 2026/9/28 19:47
 */

import lombok.Data;
import lombok.experimental.Accessors;

import java.util.function.Supplier;

@Data
@Accessors(chain = true)
public class ChatMessageRequestProvider {

    public static final ChatMessageRequestProvider DEFAULT = new ChatMessageRequestProvider()
            .setEnableProModel(() -> true)
            .setSessionType(() -> "chat")
            .setUnreviewed(() -> false);

    private Supplier<Boolean> enableProModel;
    private Supplier<String> sessionType;
    /** 仅服务端渠道覆写（如语音插件按配置决定），不从前端请求读取，防止提权 */
    private Supplier<Boolean> unreviewed = () -> false;
}
