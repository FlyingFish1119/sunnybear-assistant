package com.fishsunny.assistant.plug.qq;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fishsunny.assistant.engine.tool.ToolExecutor;
import com.fishsunny.assistant.plug.qq.config.QQBotOption;
import com.fishsunny.assistant.plug.qq.config.QQMailOption;
import com.fishsunny.assistant.plug.qq.service.QQMailService;
import com.fishsunny.assistant.plug.qq.service.QQMailServiceImplement;
import com.fishsunny.assistant.plug.qq.tool.QQSendEmailTool;
import com.fishsunny.assistant.plug.qq.tool.QQToolKit;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class QQMailTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void whitelistNormalizesAndFallsBackToReplayIds() {
        QQMailOption mailOption = new QQMailOption();
        QQBotOption botOption = new QQBotOption();
        botOption.setReplayIds(List.of(978993313L));

        QQMailService service = new QQMailServiceImplement(mailOption, botOption);
        assertEquals(List.of("978993313@qq.com"), service.resolveWhitelist());

        mailOption.setWhitelist(List.of("978993313", "TEST@QQ.COM", "978993313@qq.com"));
        assertEquals(List.of("978993313@qq.com", "test@qq.com"), service.resolveWhitelist());
    }

    @Test
    void sendEmailToolDefaultsToFirstWhitelistAndBlocksUnauthorized() throws Exception {
        AtomicReference<String> sentTo = new AtomicReference<>();
        AtomicReference<String> sentSubject = new AtomicReference<>();
        AtomicReference<Boolean> sentHtml = new AtomicReference<>();

        QQMailService stub = new QQMailService() {
            @Override
            public void sendEmail(String toEmail, String subject, String content, boolean html) {
                sentTo.set(toEmail);
                sentSubject.set(subject);
                sentHtml.set(html);
            }

            @Override
            public List<String> resolveWhitelist() {
                return List.of("978993313@qq.com");
            }

            @Override
            public String normalizeAddress(String raw) {
                if (raw == null) return "";
                String s = raw.strip().toLowerCase();
                return s.matches("\\d+") ? s + "@qq.com" : s;
            }
        };

        QQSendEmailTool tool = new QQSendEmailTool(objectMapper, stub);
        QQToolKit kit = new QQToolKit(List.of(tool));
        assertSame(tool, kit.getTool(QQSendEmailTool.NAME));

        // 1. 不填 to 时默认发给白名单第一个邮箱
        ToolExecutor.ToolExecuteResponse resp = tool.action(
                "{\"subject\":\"定时巡检\",\"content\":\"一切正常\"}", Map.of());
        assertEquals("978993313@qq.com", sentTo.get());
        assertEquals("定时巡检", sentSubject.get());
        assertEquals(Boolean.FALSE, sentHtml.get());
        assertTrue(resp.getResult().contains("978993313@qq.com"));

        // 2. 填纯数字 QQ 号且命中白名单，支持 HTML
        tool.action("{\"to\":\"978993313\",\"subject\":\"HTML报告\",\"content\":\"<b>OK</b>\",\"html\":true}", Map.of());
        assertEquals("978993313@qq.com", sentTo.get());
        assertEquals(Boolean.TRUE, sentHtml.get());

        // 3. 拦截不在白名单内的邮箱
        ToolExecutor.ToolExecuteException ex = assertThrows(
                ToolExecutor.ToolExecuteException.class,
                () -> tool.action("{\"to\":\"stranger@qq.com\",\"subject\":\"hi\",\"content\":\"body\"}", Map.of()));
        assertTrue(ex.getMessage().contains("不在白名单内"));
    }
}
