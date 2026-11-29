package com.fishsunny.assistant.utils;

/*
 * @Usage SessionFileManager 引用解析回归测试。
 *        重点是「可移植引用」与「历史文件系统路径」的判别：两者都以冒号开头形态出现
 *        （引用 "sessionId:fileName" vs 盘符 "E:\data\..."），判错会让存量附件全部解析失败。
 *
 * @Project sunnybear-assistant-core
 * @Author FlyingFish-SunnyBear
 * @Date 2026/9/11
 */

import com.fishsunny.assistant.config.AssistantPathConfig;
import com.fishsunny.assistant.engine.protocol.project.entity.message.ChatMessage;
import com.fishsunny.assistant.engine.protocol.project.entity.message.content.MessageContent;
import com.fishsunny.assistant.engine.protocol.project.entity.message.content.audio.AudioContent;
import com.fishsunny.assistant.engine.protocol.project.entity.message.content.image.ImageContent;
import com.fishsunny.assistant.engine.protocol.project.entity.message.content.text.TextContent;
import com.fishsunny.assistant.engine.protocol.project.entity.message.content.video.VideoContent;
import com.fishsunny.assistant.settings.UserSettings;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SessionFileManagerTest {

    /** 传 null 配置 → basePath 回落到 user.dir，不影响引用解析逻辑的验证 */
    private final SessionFileManager manager = new SessionFileManager(null, null);

    private static final String SESSION_ID = "1ec3a342-06ae-4c0e-b5a4-ccf42ff7d535";

    @Test
    void resolvesPortableRefIntoSessionDir() {
        Path resolved = manager.resolveRef(SESSION_ID + ":image_20260909.png");

        assertTrue(resolved.endsWith(Path.of("session", SESSION_ID, "file", "image_20260909.png")),
                "引用应解析到会话文件目录，实际: " + resolved);
    }

    // 以下两条取自 data/assistant.db 里真实存量消息的 url 字段，不是构造出来的样例
    private static final String LEGACY_ABS =
            "E:\\project\\sunnybear-assistant\\sunnybear-assistant-core\\data\\session\\"
                    + "1ec3a342-6c65-4ae1-8b85-666de87cebb7\\file\\image_20260909_194103724.png";
    private static final String LEGACY_REL =
            "data\\session\\a8d1def1-19cf-4c5a-9bfd-83799e0585d1\\file\\0_image.png";

    @Test
    void windowsDrivePathIsNotMistakenForRef() {
        // "E:" 与引用前缀同形，必须靠「: 之后含路径分隔符」挡掉，否则会解析成 session "E"
        Path resolved = manager.resolveRef(LEGACY_ABS);

        assertEquals(Path.of(LEGACY_ABS), resolved, "历史盘符路径必须原样处理，实际: " + resolved);
    }

    @Test
    void relativeLegacyPathIsPassedThrough() {
        assertEquals(Path.of(LEGACY_REL), manager.resolveRef(LEGACY_REL));
    }

    @Test
    void forwardSlashDrivePathIsNotMistakenForRef() {
        // 部分历史数据写入的是正斜杠形态
        String legacy = "E:/project/sunnybear-assistant/data/session/abc/file/x.png";

        assertEquals(Path.of(legacy), manager.resolveRef(legacy));
    }

    @Test
    void readSessionFileReturnsNullForMissingFileInsteadOfMisresolving() {
        // 路径带盘符前缀（tmpdir 在 Windows 上形如 C:\Users\...）且文件确定不存在：
        // 必须老实返回 null，不能因前缀误判去 session/C/... 找一个不存在的目录
        String missing = Path.of(System.getProperty("java.io.tmpdir"),
                "sunnybear-no-such-session", "file", "nope.png").toString();

        assertNull(assertDoesNotThrow(() -> manager.readSessionFile(missing)));
    }

    @Test
    void buildRefRoundTripsThroughResolve() {
        String ref = manager.buildRef(SESSION_ID, "command_20260911.log");

        assertEquals(SESSION_ID + ":command_20260911.log", ref);
        assertTrue(manager.resolveRef(ref).endsWith(Path.of("session", SESSION_ID, "file", "command_20260911.log")));
    }

    @Test
    void sessionDirLayoutIsStable() {
        Path dir = manager.buildSessionDirPath(SESSION_ID);

        assertTrue(dir.endsWith(Path.of("session", SESSION_ID, "file")), "实际: " + dir);
        // deleteSessionDir 删的是 file 的父目录，即整个会话目录
        assertEquals(dir.getParent(), manager.buildSessionRootPath(SESSION_ID));
    }

    @Test
    void resolveToolPathExpandsSessionMarkerIntoCurrentSession() {
        SessionFileManager.ResolvedPath resolved = manager.resolveToolPath("sessionId:sub/a.png", SESSION_ID);

        assertTrue(resolved.sessionFile(), "sessionId: 前缀应识别为会话沙箱路径");
        assertTrue(resolved.path().endsWith(Path.of("session", SESSION_ID, "file", "sub", "a.png")),
                "实际: " + resolved.path());
    }

    @Test
    void resolveToolPathKeepsDrivePathsAsFilesystemPaths() {
        SessionFileManager.ResolvedPath resolved = manager.resolveToolPath(LEGACY_ABS, SESSION_ID);

        assertFalse(resolved.sessionFile(), "盘符路径不能被误判为会话引用");
        assertEquals(Path.of(LEGACY_ABS).toAbsolutePath().normalize(), resolved.path());
    }

    @Test
    void resolveToolPathRejectsSessionMarkerWithoutCurrentSession() {
        assertThrows(IllegalArgumentException.class,
                () -> manager.resolveToolPath("sessionId:a.txt", null));
    }

    @Test
    void resolveToolPathRejectsBlankPath() {
        assertThrows(IllegalArgumentException.class, () -> manager.resolveToolPath(" ", SESSION_ID));
    }

    @Test
    void buildSessionMarkerOnlyExposesFixedPrefix() {
        assertEquals("sessionId:a/b.log", SessionFileManager.buildSessionMarker("a/b.log"));
    }

    @Test
    void resolveUnderRejectsEscape() {
        Path base = manager.buildSessionDirPath(SESSION_ID);

        assertThrows(IllegalArgumentException.class,
                () -> SessionFileManager.resolveUnder(base, "../escape.txt"));
    }

    /* ======================== 媒体引用名注入 ======================== */

    private static final byte[] IMAGE_BYTES = "fake-png-bytes".getBytes(StandardCharsets.UTF_8);
    private static final byte[] VIDEO_BYTES = "fake-mp4-bytes".getBytes(StandardCharsets.UTF_8);
    private static final byte[] AUDIO_BYTES = "fake-mp3-bytes".getBytes(StandardCharsets.UTF_8);

    /** 指向临时目录的实例：会话文件必须真落在 @TempDir 下，不能污染 user.dir */
    private SessionFileManager managerAt(Path baseDir) {
        AssistantPathConfig pathConfig = new AssistantPathConfig();
        ReflectionTestUtils.setField(pathConfig, "fileBasePath", baseDir.toString());
        // 关闭图片压缩，data URI 才能与写入的字节一一对应
        return new SessionFileManager(pathConfig, new UserSettings().setMaxImageEdgePixel(0));
    }

    /** 把字节写到 {baseDir}/session/{sessionId}/file 下，模拟上传落盘后的真实会话文件 */
    private String writeSessionMedia(Path baseDir, String fileName, byte[] data) throws Exception {
        Path fileDir = baseDir.resolve("session").resolve(SESSION_ID).resolve("file");
        Files.createDirectories(fileDir);
        Files.write(fileDir.resolve(fileName), data);
        return SESSION_ID + ":" + fileName;
    }

    private List<String> textContents(List<MessageContent> contents) {
        return contents.stream()
                .filter(TextContent.class::isInstance)
                .map(TextContent.class::cast)
                .map(TextContent::getContent)
                .toList();
    }

    private long countTag(List<MessageContent> contents, String tag) {
        return contents.stream()
                .filter(TextContent.class::isInstance)
                .map(TextContent.class::cast)
                .filter(text -> text.getContent() != null && text.getContent().contains(tag))
                .count();
    }

    @Test
    void injectsMediaRefBeforeEachMediaBlockForUserMessage(@TempDir Path dir) throws Exception {
        SessionFileManager tempManager = managerAt(dir);
        String imageRef = writeSessionMedia(dir, "img.png", IMAGE_BYTES);
        String videoRef = writeSessionMedia(dir, "clip.mp4", VIDEO_BYTES);
        String audioRef = writeSessionMedia(dir, "voice.mp3", AUDIO_BYTES);

        ChatMessage message = new ChatMessage().user("看看这些");
        message.getContents().add(new ImageContent(imageRef));
        message.getContents().add(new VideoContent(videoRef));
        message.getContents().add(new AudioContent(audioRef));

        List<MessageContent> contents = tempManager.loadSessionFile(List.of(message)).getFirst().getContents();

        assertEquals(7, contents.size(), "正文 + 3 组（标签 + 媒体块），实际: " + contents);
        assertEquals("看看这些", ((TextContent) contents.get(0)).getContent());

        assertEquals("[图片: " + imageRef + "]", ((TextContent) contents.get(1)).getContent());
        ImageContent image = assertInstanceOf(ImageContent.class, contents.get(2));
        assertEquals("data:image/png;base64," + Base64.getEncoder().encodeToString(IMAGE_BYTES), image.getUrl());

        assertEquals("[视频: " + videoRef + "]", ((TextContent) contents.get(3)).getContent());
        VideoContent video = assertInstanceOf(VideoContent.class, contents.get(4));
        assertEquals("data:video/mp4;base64," + Base64.getEncoder().encodeToString(VIDEO_BYTES), video.getUrl());

        assertEquals("[音频: " + audioRef + "]", ((TextContent) contents.get(5)).getContent());
        AudioContent audio = assertInstanceOf(AudioContent.class, contents.get(6));
        assertEquals("data:audio/mpeg;base64," + Base64.getEncoder().encodeToString(AUDIO_BYTES), audio.getUrl());
    }

    @Test
    void mediaRefIsInjectedOnlyOnceAcrossRepeatedLoadSessionFile(@TempDir Path dir) throws Exception {
        SessionFileManager tempManager = managerAt(dir);
        String imageRef = writeSessionMedia(dir, "img.png", IMAGE_BYTES);

        ChatMessage message = new ChatMessage().user("看图");
        message.getContents().add(new ImageContent(imageRef));

        tempManager.loadSessionFile(List.of(message));
        List<MessageContent> contents = tempManager.loadSessionFile(List.of(message)).getFirst().getContents();

        // 第二轮时图片已是 data URI，直接透传，标签不会被再插一遍
        assertEquals(1, countTag(contents, "[图片: "), "标签只应出现一次，实际: " + textContents(contents));
        assertEquals(3, contents.size(), "正文 + 标签 + 媒体块，实际: " + contents);
        assertEquals("[图片: " + imageRef + "]", textContents(contents).get(1));
        assertTrue(assertInstanceOf(ImageContent.class, contents.get(2)).getUrl().startsWith("data:image/png;base64,"));
    }

    @Test
    void toolMessageKeepsToolTextWithoutMediaRef(@TempDir Path dir) throws Exception {
        SessionFileManager tempManager = managerAt(dir);
        String imageRef = writeSessionMedia(dir, "shot.png", IMAGE_BYTES);
        String toolResult = "{\"ok\":true,\"path\":\"shot.png\"}";

        ChatMessage message = new ChatMessage()
                .tool("call_1", toolResult, List.of(new ImageContent(imageRef)));

        List<MessageContent> contents = tempManager.loadSessionFile(List.of(message)).getFirst().getContents();

        assertEquals(2, contents.size(), "工具文本 + 媒体块，不应有标签，实际: " + contents);
        assertEquals(toolResult, ((TextContent) contents.get(0)).getContent());
        assertEquals(0, countTag(contents, "[图片: "), "tool 消息不注入引用标签，实际: " + textContents(contents));
        assertTrue(assertInstanceOf(ImageContent.class, contents.get(1)).getUrl().startsWith("data:image/png;base64,"));
    }

    @Test
    void missingMediaKeepsFailureNoticeWithoutMediaRef(@TempDir Path dir) throws Exception {
        SessionFileManager tempManager = managerAt(dir);
        String missingRef = SESSION_ID + ":gone.png";

        ChatMessage message = new ChatMessage().user("这张图呢");
        message.getContents().add(new ImageContent(missingRef));

        List<MessageContent> contents = tempManager.loadSessionFile(List.of(message)).getFirst().getContents();

        assertEquals(2, contents.size(), "正文 + 读取失败提示，实际: " + contents);
        assertEquals(0, countTag(contents, "[图片: "), "读取失败时不注入引用标签，实际: " + textContents(contents));
        assertTrue(textContents(contents).get(1).contains("读取失败"), "实际: " + textContents(contents));
        assertTrue(textContents(contents).get(1).contains("gone.png"), "实际: " + textContents(contents));
    }
}
