package com.fishsunny.assistant.engine.tts;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * TTSSpeaker（Markdown 流式清洗、围栏状态机、两段式断句、MP3/WAV 字节合并）与 TTSSession（异步串行队列）测试。
 */
class TTSSpeakerAndSessionTest {

    private static class StubTTSClient extends TTSClient {
        final List<String> spoken = Collections.synchronizedList(new ArrayList<>());
        private final long delayMillis;
        private final String format;

        StubTTSClient() {
            this(0, "mp3");
        }

        StubTTSClient(long delayMillis, String format) {
            super(settingsOf(format), null, null);
            this.delayMillis = delayMillis;
            this.format = format;
        }

        private static TTSSettings settingsOf(String format) {
            TTSSettings s = new TTSSettings();
            s.setFormat(format);
            return s;
        }

        @Override
        public byte[] synthesize(String text) throws Exception {
            if (delayMillis > 0) {
                Thread.sleep(delayMillis);
            }
            spoken.add(text);
            return ("<" + text + ">").getBytes(StandardCharsets.UTF_8);
        }
    }

    @Test
    void orderedListConvertedToChineseOrdinalsAndAvoidsDecimalFalsePositive() {
        String md = """
                1. 先检查配置文件。
                2. 再重启核心服务。
                12) 看看日志有没有报错。
                3.14 是圆周率，2026.05 是日期。
                """;
        String cleaned = TTSSpeaker.filterSpeakableText(md);
        assertNotNull(cleaned);
        assertTrue(cleaned.contains("第一，先检查配置文件。"), "got: " + cleaned);
        assertTrue(cleaned.contains("第二，再重启核心服务。"), "got: " + cleaned);
        assertTrue(cleaned.contains("第十二，看看日志有没有报错。"), "got: " + cleaned);
        assertTrue(cleaned.contains("3.14 是圆周率"), "decimal must stay intact: " + cleaned);
        assertTrue(cleaned.contains("2026.05 是日期"), "year must stay intact: " + cleaned);
    }

    @Test
    void orderedListNumberAloneOnLineGluesToNextLine() {
        TTSSpeaker speaker = new TTSSpeaker(null);
        List<String> out = new ArrayList<>();
        out.addAll(speaker.feed("1.\n先喝口水。\n2.\n再写代码。"));
        out.addAll(speaker.flushSentences());

        String joined = String.join(" ", out);
        assertTrue(joined.contains("第一，先喝口水。"), "got: " + joined);
        assertTrue(joined.contains("第二，再写代码。"), "got: " + joined);
    }

    @Test
    void codeFenceSplitAcrossChunksAndIndentedInsideOrderedList() {
        TTSSpeaker speaker = new TTSSpeaker(null);
        List<String> sentences = new ArrayList<>();

        // 故意把 ``` 拆成单个字符喂进去，且包在 1. 2. 列表缩进中
        String[] chunks = {
                "1. 先看配置：\n",
                "   `", "`", "`yaml\n",
                "   engine:\n     tts: true\n",
                "   `", "``\n",
                "2. 启动即可。"
        };
        for (String c : chunks) {
            sentences.addAll(speaker.feed(c));
        }
        sentences.addAll(speaker.flushSentences());

        String all = String.join(" | ", sentences);
        assertTrue(all.contains("第一，先看配置："), "got: " + all);
        assertTrue(all.contains("这里略过一段代码。"), "must emit skip hint: " + all);
        assertTrue(all.contains("第二，启动即可。"), "got: " + all);
        assertFalse(all.contains("engine"), "code content must be skipped: " + all);
        assertFalse(all.contains("yaml"), "fence language must be skipped: " + all);
    }

    @Test
    void nestedFourBacktickFenceAndTildeFenceAndQuotedFence() {
        String md = """
                外层演示：
                ````markdown
                这是示例：
                ```java
                System.out.println("hidden");
                ```
                仍在围栏内。
                ````
                > ~~~bash
                > rm -rf /tmp/demo
                > ~~~
                全部结束。
                """;
        String cleaned = TTSSpeaker.filterSpeakableText(md);
        assertNotNull(cleaned);
        assertTrue(cleaned.contains("外层演示："), "got: " + cleaned);
        assertTrue(cleaned.contains("这里略过一段代码。"), "got: " + cleaned);
        assertTrue(cleaned.contains("全部结束。"), "got: " + cleaned);
        assertFalse(cleaned.contains("hidden"), "nested inner fence must not close outer fence: " + cleaned);
        assertFalse(cleaned.contains("仍在围栏内"), "must stay inside 4-backtick fence: " + cleaned);
        assertFalse(cleaned.contains("rm -rf"), "quoted tilde fence must be skipped: " + cleaned);
    }

    @Test
    void stripsTablesDividersMathBlocksLinksUrlsAndInlineFormatting() {
        String md = """
                ### 核心总结
                ---
                - [x] **重点**：看 [官方文档](https://example.com/a?x=1&y=2) 和 `TTSSpeaker`
                - 参考裸链 https://example.com/very/long/path?foo=bar 还有 ![截图](img.png)
                - 长命令跳过 `java -jar /opt/app/core.jar --spring.profiles.active=prod`
                | 列A | 列B |
                | --- | --- |
                | 100 | 200 |
                $$
                E = mc^2
                $$
                > *斜体强调* 与 ~~删除线~~ 完成。
                """;
        String cleaned = TTSSpeaker.filterSpeakableText(md);
        assertNotNull(cleaned);
        assertTrue(cleaned.contains("核心总结"), "got: " + cleaned);
        assertTrue(cleaned.contains("重点：看 官方文档 和 TTSSpeaker"), "got: " + cleaned);
        assertTrue(cleaned.contains("斜体强调 与 删除线 完成。"), "got: " + cleaned);
        assertFalse(cleaned.contains("###"), "got: " + cleaned);
        assertFalse(cleaned.contains("---"), "got: " + cleaned);
        assertFalse(cleaned.contains("https://"), "got: " + cleaned);
        assertFalse(cleaned.contains("截图"), "got: " + cleaned);
        assertFalse(cleaned.contains("列A"), "table must be skipped: " + cleaned);
        assertFalse(cleaned.contains("mc^2"), "math block must be skipped: " + cleaned);
        assertFalse(cleaned.contains("spring.profiles"), "long inline command must be skipped: " + cleaned);
        assertFalse(cleaned.contains("**"), "got: " + cleaned);
        assertFalse(cleaned.contains("~~"), "got: " + cleaned);
    }

    @Test
    void twoStageChunkingFirstFastSubsequentBatchedAndUrgentBeforeCode() {
        TTSSpeaker speaker = new TTSSpeaker(null);

        // 首句短句遇强标点立刻出声
        List<String> first = speaker.feed("好的！");
        assertEquals(List.of("好的！"), first);

        // 后续短句不足 20 字先攒着，不碎切
        List<String> secondWait = speaker.feed("先说一下。");
        assertTrue(secondWait.isEmpty(), "subsequent short sentence should batch: " + secondWait);

        // 紧接着出现代码块：urgentFlush 立刻放出，避免写几十行代码期间一直静默
        List<String> beforeCode = speaker.feed("\n```java\nint a = 1;\n");
        assertFalse(beforeCode.isEmpty(), "must flush urgently when entering code fence");
        assertTrue(String.join("", beforeCode).contains("这里略过一段代码。"));
    }

    @Test
    void mp3ContinuationStripsId3v2Header() {
        // 构造带 15 字节 ID3v2 头（10 字节头 + 5 字节 payload）的假 MP3 帧
        byte[] seg1 = new byte[]{'I', 'D', '3', 3, 0, 0, 0, 0, 0, 5, 1, 2, 3, 4, 5, (byte) 0xFF, (byte) 0xFB, 0x11};
        byte[] seg2 = new byte[]{'I', 'D', '3', 3, 0, 0, 0, 0, 0, 5, 9, 9, 9, 9, 9, (byte) 0xFF, (byte) 0xFB, 0x22};

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        TTSSpeaker.appendAudioBytes(out, seg1, "mp3", false);
        TTSSpeaker.appendAudioBytes(out, seg2, "mp3", true);

        byte[] merged = out.toByteArray();
        // 第一段保留完整 18 字节，第二段剥掉 15 字节 ID3v2 只追加最后 3 字节音频帧
        assertEquals(18 + 3, merged.length);
        assertEquals((byte) 0xFF, merged[18]);
        assertEquals((byte) 0xFB, merged[19]);
        assertEquals(0x22, merged[20]);
    }

    @Test
    void ttsSessionRunsAsynchronouslyPreservesOrderAndSupportsCancel() throws Exception {
        StubTTSClient slowTts = new StubTTSClient(40, "mp3");
        List<String> delivered = Collections.synchronizedList(new ArrayList<>());
        TTSSession session = new TTSSession(slowTts, delivered::add, "test-async-order");

        long start = System.currentTimeMillis();
        session.feed("第一句先出来！");
        session.feed("这是第二句，写得稍微长一点，确保超过二十个字直接触发切分然后异步合成。");
        session.feed("最后收个尾");
        long feedElapsed = System.currentTimeMillis() - start;

        // feed 是纯内存操作，绝不应被 40ms * N 的合成耗时阻塞
        assertTrue(feedElapsed < 80, "feed should not block on TTS HTTP, took " + feedElapsed + "ms");

        String fullBase64 = session.finishAndGetFullAudio();
        assertNotNull(fullBase64);
        assertEquals(3, slowTts.spoken.size());
        assertEquals(3, delivered.size());

        // 严格保序且整轮音频等于各句字节拼接（零二次合成）
        String fullDecoded = new String(Base64.getDecoder().decode(fullBase64), StandardCharsets.UTF_8);
        assertEquals("<第一句先出来！><这是第二句，写得稍微长一点，确保超过二十个字直接触发切分然后异步合成。><最后收个尾>", fullDecoded);
    }

    @Test
    void ttsSessionCancelInterruptsPendingWork() throws Exception {
        CountDownLatch enteredFirst = new CountDownLatch(1);
        AtomicInteger callCount = new AtomicInteger(0);
        TTSClient blockingClient = new TTSClient(null, null, null) {
            @Override
            public byte[] synthesize(String text) throws Exception {
                callCount.incrementAndGet();
                enteredFirst.countDown();
                Thread.sleep(5_000);
                return text.getBytes(StandardCharsets.UTF_8);
            }
        };
        List<String> delivered = Collections.synchronizedList(new ArrayList<>());
        TTSSession session = new TTSSession(blockingClient, delivered::add, "test-async-cancel");

        session.feed("第一句！");
        session.feed("第二句要写得足够长，好让它立刻进队列等待合成，但是取消后绝对不能被执行到。");
        assertTrue(enteredFirst.await(2, TimeUnit.SECONDS));

        session.cancel();
        assertNull(session.finishAndGetFullAudio());
        assertEquals(1, callCount.get(), "queued sentences must be dropped on cancel");
        assertTrue(delivered.isEmpty(), "cancelled round must not deliver audio");
    }
}
