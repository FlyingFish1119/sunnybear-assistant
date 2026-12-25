package com.fishsunny.assistant.engine.tool.instance.os;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fishsunny.assistant.engine.protocol.project.entity.ChatSession;
import com.fishsunny.assistant.engine.tool.ToolExecutor;
import com.fishsunny.assistant.engine.tool.instance.os.executor.LocalScriptExecutor;
import com.fishsunny.assistant.engine.tool.instance.os.executor.SatelliteScriptExecutor;
import com.fishsunny.assistant.engine.tool.service.background.BackgroundToolResponseBus;
import com.fishsunny.assistant.engine.tool.service.background.CommandTaskRegistry;
import com.fishsunny.assistant.engine.tool.service.extension.ExtensionScriptService;
import com.fishsunny.assistant.engine.tool.service.satellite.dto.ExecResult;
import com.fishsunny.assistant.engine.tool.service.satellite.service.SatelliteBridgeService;
import com.fishsunny.assistant.engine.tool.service.security.ReviewResult;
import com.fishsunny.assistant.engine.tool.service.security.SecurityService;
import com.fishsunny.assistant.settings.ExtensionScriptSettings;
import com.fishsunny.assistant.utils.SessionFileManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * PythonCommandTool 与 Local/SatelliteScriptExecutor 共享内核测试。
 */
class PythonCommandToolTest {

    @TempDir
    Path tempRoot;

    private ObjectMapper objectMapper;
    private CommandTool.Settings settings;
    private SecurityService securityService;
    private SatelliteBridgeService satelliteBridgeService;
    private ExtensionScriptService extensionScriptService;
    private SessionFileManager sessionFileManager;
    private LocalScriptExecutor localScriptExecutor;
    private SatelliteScriptExecutor satelliteScriptExecutor;
    private PythonCommandTool tool;
    private Path extensionDir;

    @BeforeEach
    void setUp() throws Exception {
        objectMapper = new ObjectMapper();
        settings = new CommandTool.Settings(CommandTool.NEVER_ASKED)
                .setTimeout(30L)
                .setMaxOutputSize(32768L);
        securityService = mock(SecurityService.class);
        satelliteBridgeService = mock(SatelliteBridgeService.class);
        when(satelliteBridgeService.onlineDevices()).thenReturn("无");

        extensionDir = tempRoot.resolve("ext");
        Files.createDirectories(extensionDir);
        extensionScriptService = new ExtensionScriptService(new ExtensionScriptSettings());
        ReflectionTestUtils.setField(extensionScriptService, "extensionDir", extensionDir.toString());

        sessionFileManager = mock(SessionFileManager.class);
        when(sessionFileManager.prepareSessionFile(anyString(), anyString())).thenAnswer(inv -> {
            Path p = tempRoot.resolve("session").resolve(inv.getArgument(1, String.class));
            Files.createDirectories(p.getParent());
            return p;
        });

        BackgroundToolResponseBus bus = new BackgroundToolResponseBus();
        CommandTaskRegistry registry = new CommandTaskRegistry(null);
        localScriptExecutor = new LocalScriptExecutor(extensionScriptService, sessionFileManager, bus, registry);
        satelliteScriptExecutor = new SatelliteScriptExecutor(satelliteBridgeService, sessionFileManager);

        tool = new PythonCommandTool(
                objectMapper,
                settings,
                securityService,
                satelliteBridgeService,
                localScriptExecutor,
                satelliteScriptExecutor
        );
    }

    private Map<String, Object> context() {
        ChatSession session = new ChatSession();
        session.setId("sess-py-test");
        Map<String, Object> ctx = new HashMap<>();
        ctx.put("chatSession", session);
        return ctx;
    }

    @Test
    void runsMultilinePythonWithUtf8AndCleansTempScript() throws Exception {
        String code = """
                items = ['晴熊', '向阳']
                print('你好:' + ','.join(items))
                print(2 + 40)
                """;
        String args = objectMapper.writeValueAsString(Map.of("code", code));

        ToolExecutor.ToolExecuteResponse resp = tool.action(args, context());
        assertEquals(PythonCommandTool.NAME, resp.getName());
        assertTrue(resp.getResult().contains("你好:晴熊,向阳"), "实际输出: " + resp.getResult());
        assertTrue(resp.getResult().contains("42"));

        // 临时 .py 脚本跑完必须自动清理
        Path tempDir = extensionDir.resolve("temp");
        if (Files.exists(tempDir)) {
            try (Stream<Path> s = Files.list(tempDir)) {
                assertEquals(0, s.count(), "临时脚本未清理");
            }
        }
    }

    @Test
    void supportsWorkingDirectoryCwd() throws Exception {
        Path workDir = tempRoot.resolve("workdir");
        Files.createDirectories(workDir);
        String args = objectMapper.writeValueAsString(Map.of(
                "code", "import os; print(os.getcwd())",
                "cwd", workDir.toString()
        ));

        ToolExecutor.ToolExecuteResponse resp = tool.action(args, context());
        assertEquals(workDir.toRealPath(), Path.of(resp.getResult().trim()).toRealPath());
    }

    @Test
    void rejectsNonExistentCwd() throws Exception {
        String missing = tempRoot.resolve("does-not-exist").toString();
        String args = objectMapper.writeValueAsString(Map.of(
                "code", "print(1)",
                "cwd", missing
        ));

        ToolExecutor.ToolExecuteException ex = assertThrows(
                ToolExecutor.ToolExecuteException.class,
                () -> tool.action(args, context())
        );
        assertTrue(ex.getMessage().contains("工作目录不存在"), ex.getMessage());
    }

    @Test
    void autoModeReviewsAndAsksWhenDangerous() throws Exception {
        settings.setMode(CommandTool.AUTO);
        when(securityService.review(anyMap(), anyString())).thenReturn(ReviewResult.danger("删除系统目录"));

        String args = objectMapper.writeValueAsString(Map.of("code", "print('ok')"));
        ToolExecutor.ToolExecuteResponse resp = tool.action(args, context());

        assertEquals("ok", resp.getResult().trim());
        verify(securityService).review(anyMap(), anyString());
        verify(securityService).ask(eq(PythonCommandTool.NAME), anyString(), isNull(), anyMap());
    }

    @Test
    void autoModeSkipsAskWhenSafe() throws Exception {
        settings.setMode(CommandTool.AUTO);
        when(securityService.review(anyMap(), anyString())).thenReturn(ReviewResult.safe());

        String args = objectMapper.writeValueAsString(Map.of("code", "print('safe')"));
        ToolExecutor.ToolExecuteResponse resp = tool.action(args, context());

        assertEquals("safe", resp.getResult().trim());
        verify(securityService).review(anyMap(), anyString());
        verify(securityService, never()).ask(anyString(), anyString(), any(), anyMap());
    }

    @Test
    void alwaysRejectDangerBlocksExecution() throws Exception {
        settings.setMode(CommandTool.ALWAYS_REJECT_DANGER);
        when(securityService.review(anyMap(), anyString())).thenReturn(ReviewResult.danger("高危代码"));

        String args = objectMapper.writeValueAsString(Map.of("code", "print('boom')"));
        ToolExecutor.ToolExecuteException ex = assertThrows(
                ToolExecutor.ToolExecuteException.class,
                () -> tool.action(args, context())
        );
        assertTrue(ex.getMessage().contains("高危代码"), ex.getMessage());
    }

    @Test
    @SuppressWarnings("unchecked")
    void routesToSatelliteWithCwdAndInterpreter() throws Exception {
        ExecResult execResult = new ExecResult();
        execResult.setFinished(true);
        execResult.setExitCode(0);
        execResult.setOutput("from-satellite\n");

        ArgumentCaptor<Map<String, Object>> paramsCaptor = ArgumentCaptor.forClass(Map.class);
        when(satelliteBridgeService.sendExecCommand(
                eq("dev-1"), anyString(), eq("sess-py-test"),
                eq(CommandTaskRegistry.TaskType.BRIDGE_SCRIPT), anyString(), anyString(), anyBoolean(),
                paramsCaptor.capture()
        )).thenReturn(execResult);

        String args = objectMapper.writeValueAsString(Map.of(
                "code", "print('hi')",
                "device", "dev-1",
                "cwd", "/opt/work",
                "interpreter", "/opt/venv/bin/python"
        ));
        ToolExecutor.ToolExecuteResponse resp = tool.action(args, context());

        assertEquals("from-satellite\n", resp.getResult());
        Map<String, Object> sent = paramsCaptor.getValue();
        assertEquals("script", sent.get("mode"));
        assertEquals("python", sent.get("scriptType"));
        assertEquals("print('hi')", sent.get("content"));
        assertEquals("/opt/work", sent.get("cwd"));
        assertEquals("/opt/venv/bin/python", sent.get("interpreter"));
    }

    @Test
    void extensionScriptToolStillRendersAndExecutesThroughSharedExecutor() throws Exception {
        String yaml = """
                name: hello-py
                description: 测试脚本
                type: python
                parameters:
                  - name: who
                    type: string
                    required: true
                    description: 名字
                script: |
                  print("hello " + "{{who}}")
                """;
        Files.writeString(extensionDir.resolve("hello-py.yaml"), yaml);

        ExtensionScriptTool extTool = new ExtensionScriptTool(
                objectMapper,
                extensionScriptService,
                new ExtensionScriptTool.Settings(30L, 65536L),
                satelliteBridgeService,
                localScriptExecutor,
                satelliteScriptExecutor
        );

        String args = objectMapper.writeValueAsString(Map.of(
                "scriptName", "hello-py",
                "arguments", Map.of("who", "老爸")
        ));
        ToolExecutor.ToolExecuteResponse resp = extTool.action(args, context());
        assertEquals(ExtensionScriptTool.NAME, resp.getName());
        assertEquals("hello 老爸", resp.getResult().trim());
    }

    @Test
    void registerExposesExpectedSchema() {
        var register = tool.getRegister();
        assertEquals(PythonCommandTool.NAME, register.getName());
        assertEquals(java.util.List.of("code"), register.getRequired());
        var paramNames = register.getParameters().stream().map(p -> p.getParameterName()).toList();
        assertEquals(java.util.List.of("code", "cwd", "interpreter", "background", "device"), paramNames);
    }
}
