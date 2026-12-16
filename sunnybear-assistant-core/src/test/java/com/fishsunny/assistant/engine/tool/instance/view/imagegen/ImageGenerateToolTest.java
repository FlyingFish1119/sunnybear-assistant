package com.fishsunny.assistant.engine.tool.instance.view.imagegen;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fishsunny.assistant.config.AssistantPathConfig;
import com.fishsunny.assistant.engine.protocol.project.entity.ChatSession;
import com.fishsunny.assistant.engine.tool.ToolExecutor;
import com.fishsunny.assistant.engine.tool.framework.ToolRegister;
import com.fishsunny.assistant.utils.SessionFileManager;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class ImageGenerateToolTest {

    // 1x1 合法 PNG 字节
    private static final byte[] TINY_PNG = Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=");

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final HttpClient httpClient = HttpClient.newHttpClient();

    @Test
    void onlyConfiguredProvidersAreExposedInToolRegister(@TempDir Path tempDir) {
        ImageGenerateProperties props = new ImageGenerateProperties();
        ImageGenerateProperties.ProviderConfig geminiCfg = new ImageGenerateProperties.ProviderConfig();
        geminiCfg.setApiKey("gk-test");
        geminiCfg.setModel("gemini-2.5-flash-image");
        props.getProviders().put("gemini", geminiCfg);

        // openai 缺少 api-key，不应暴露
        ImageGenerateProperties.ProviderConfig openaiCfg = new ImageGenerateProperties.ProviderConfig();
        openaiCfg.setApiKey("");
        openaiCfg.setModel("gpt-image-1");
        props.getProviders().put("openai", openaiCfg);

        ImageGenerateTool tool = new ImageGenerateTool(
                List.of(
                        new GeminiImageComponent(httpClient, objectMapper, props),
                        new OpenAIImageComponent(httpClient, objectMapper, props)
                ),
                props, objectMapper, newSessionFileManager(tempDir), httpClient
        );

        ToolRegister reg = tool.getRegister();
        assertTrue(reg.getDescription().contains("**gemini**（默认模型：gemini-2.5-flash-image）"));
        assertFalse(reg.getDescription().contains("**openai**"));
    }

    @Test
    void geminiEditWithReferenceImageSavesToSession(@TempDir Path tempDir) throws Exception {
        AtomicReference<String> capturedPath = new AtomicReference<>();
        AtomicReference<String> capturedApiKey = new AtomicReference<>();
        AtomicReference<String> capturedBody = new AtomicReference<>();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            capturedPath.set(exchange.getRequestURI().getPath());
            capturedApiKey.set(exchange.getRequestHeaders().getFirst("x-goog-api-key"));
            capturedBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            String resp = """
                    {
                      "candidates": [{
                        "content": {
                          "parts": [
                            {"text": "已按要求修改背景"},
                            {"inlineData": {"mimeType": "image/png", "data": "%s"}}
                          ]
                        }
                      }]
                    }
                    """.formatted(Base64.getEncoder().encodeToString(TINY_PNG));
            byte[] respBytes = resp.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, respBytes.length);
            exchange.getResponseBody().write(respBytes);
            exchange.close();
        });
        server.start();
        try {
            SessionFileManager sfm = newSessionFileManager(tempDir);
            String sessionId = "sess-gemini";
            sfm.writeSessionFile(sessionId, "input.png", TINY_PNG);

            ImageGenerateProperties props = new ImageGenerateProperties();
            ImageGenerateProperties.ProviderConfig cfg = new ImageGenerateProperties.ProviderConfig();
            cfg.setApiKey("gk-123");
            cfg.setModel("gemini-2.5-flash-image");
            cfg.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/v1beta/models");
            props.getProviders().put("gemini", cfg);

            ImageGenerateTool tool = new ImageGenerateTool(
                    List.of(new GeminiImageComponent(httpClient, objectMapper, props)),
                    props, objectMapper, sfm, httpClient
            );

            ChatSession session = new ChatSession();
            session.setId(sessionId);
            String args = objectMapper.writeValueAsString(Map.of(
                    "provider", "gemini",
                    "prompt", "把背景换成暖色夕阳",
                    "referenceImages", List.of("sessionId:input.png"),
                    "aspectRatio", "16:9",
                    "extension", Map.of("imageSize", "2K")
            ));

            ToolExecutor.ToolExecuteResponse res = tool.action(args, Map.of("chatSession", session));
            assertEquals("/v1beta/models/gemini-2.5-flash-image:generateContent", capturedPath.get());
            assertEquals("gk-123", capturedApiKey.get());
            assertTrue(capturedBody.get().contains("\"inlineData\""));
            assertTrue(capturedBody.get().contains("\"aspectRatio\":\"16:9\""));
            assertTrue(capturedBody.get().contains("\"imageSize\":\"2K\""));
            assertTrue(res.getResult().contains("/file/proxy?path="));
            assertTrue(res.getResult().contains("已按要求修改背景"));
            assertTrue(res.getMultimodalContents().isEmpty());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void openAIMultiReferenceEditUsesMultipartAndRawMode(@TempDir Path tempDir) throws Exception {
        AtomicReference<String> capturedPath = new AtomicReference<>();
        AtomicReference<String> capturedContentType = new AtomicReference<>();
        AtomicReference<String> capturedBody = new AtomicReference<>();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            capturedPath.set(exchange.getRequestURI().getPath());
            capturedContentType.set(exchange.getRequestHeaders().getFirst("Content-Type"));
            capturedBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.ISO_8859_1));
            String resp = """
                    {
                      "output_format": "png",
                      "data": [
                        {"b64_json": "%s"}
                      ]
                    }
                    """.formatted(Base64.getEncoder().encodeToString(TINY_PNG));
            byte[] respBytes = resp.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, respBytes.length);
            exchange.getResponseBody().write(respBytes);
            exchange.close();
        });
        server.start();
        try {
            SessionFileManager sfm = newSessionFileManager(tempDir);
            String sessionId = "sess-openai";
            sfm.writeSessionFile(sessionId, "ref1.png", TINY_PNG);
            sfm.writeSessionFile(sessionId, "ref2.png", TINY_PNG);

            ImageGenerateProperties props = new ImageGenerateProperties();
            ImageGenerateProperties.ProviderConfig cfg = new ImageGenerateProperties.ProviderConfig();
            cfg.setApiKey("sk-test");
            cfg.setModel("gpt-image-1");
            cfg.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/v1");
            props.getProviders().put("openai", cfg);

            ImageGenerateTool tool = new ImageGenerateTool(
                    List.of(new OpenAIImageComponent(httpClient, objectMapper, props)),
                    props, objectMapper, sfm, httpClient
            );

            ChatSession session = new ChatSession();
            session.setId(sessionId);
            String args = objectMapper.writeValueAsString(Map.of(
                    "provider", "openai",
                    "prompt", "把两张参考图的角色合成到同一咖啡馆场景",
                    "referenceImages", List.of("sessionId:ref1.png", "sessionId:ref2.png"),
                    "aspectRatio", "16:9",
                    "raw", true,
                    "extension", Map.of("quality", "high", "inputFidelity", "high")
            ));

            ToolExecutor.ToolExecuteResponse res = tool.action(args, Map.of("chatSession", session));
            assertEquals("/v1/images/edits", capturedPath.get());
            assertTrue(capturedContentType.get().startsWith("multipart/form-data; boundary="));
            assertTrue(capturedBody.get().contains("name=\"image[]\""));
            assertTrue(capturedBody.get().contains("name=\"input_fidelity\""));
            assertTrue(capturedBody.get().contains("1536x1024"));
            assertEquals(1, res.getMultimodalContents().size());
            assertFalse(res.getResult().contains("![生成图"));

            // 模拟 ToolExecutor 落盘
            tool.writeFile(res.getMultimodalContents(), sfm, sessionId);
            String ref = res.getMultimodalContents().get(0).getPathOrText();
            assertTrue(ref.startsWith(sessionId + ":"));
            assertTrue(Files.exists(sfm.resolveRef(ref)));
        } finally {
            server.stop(0);
        }
    }

    private SessionFileManager newSessionFileManager(Path tempDir) {
        AssistantPathConfig pathConfig = new AssistantPathConfig() {
            @Override
            public String getFileBasePath() {
                return tempDir.toString();
            }
        };
        return new SessionFileManager(pathConfig, null);
    }
}
