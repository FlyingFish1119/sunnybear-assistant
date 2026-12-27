package com.fishsunny.assistant.remote;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fishsunny.assistant.engine.protocol.project.entity.message.ChatMessage;
import com.fishsunny.assistant.mvc.dao.ChatMessageRepository;
import com.fishsunny.assistant.mvc.dao.implement.ChatMessageRepositoryImplement;
import com.fishsunny.assistant.remote.config.RemoteRepositoryProperties;
import org.junit.jupiter.api.Test;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class RepoRpcFrameHandlerTest {

    /** 记录 update 调参、query 直接返回预设数据的内存 JdbcTemplate，避免 mock 可变参数重载歧义 */
    static class RecordingJdbcTemplate extends JdbcTemplate {
        final List<Object[]> updateArgs = new ArrayList<>();
        List<ChatMessage> queryResult = List.of();

        @Override
        public int update(String sql, Object... args) {
            updateArgs.add(args);
            return 1;
        }

        @Override
        @SuppressWarnings("unchecked")
        public <T> List<T> query(String sql, RowMapper<T> rowMapper, Object... args) {
            return (List<T>) queryResult;
        }
    }

    private ObjectMapper newObjectMapper() {
        return Jackson2ObjectMapperBuilder.json().build();
    }

    private List<ChatMessage> sampleMessages() {
        ChatMessage m1 = new ChatMessage().user("第一段正文");
        m1.setId("m1");
        m1.setSessionId("s-1");
        m1.setActive(true);
        m1.setCreateTime(java.time.LocalDateTime.of(2026, 12, 27, 13, 55, 6));
        m1.setExtension(Map.of("chat_usage", Map.of("totalTokens", 123)));

        ChatMessage m2 = new ChatMessage().userWithImage("带图正文", "https://example.com/a.png");
        m2.setId("m2");
        m2.setSessionId("s-1");
        m2.setParentId("m1");
        m2.setActive(true);
        m2.setCreateTime(java.time.LocalDateTime.of(2026, 12, 27, 13, 55, 7));

        return List.of(m1, m2);
    }

    private void runReplaceBySessionIdRpc(boolean proxyTargetClass) throws Exception {
        ObjectMapper objectMapper = newObjectMapper();
        RecordingJdbcTemplate jdbc = new RecordingJdbcTemplate();
        List<ChatMessage> input = sampleMessages();
        jdbc.queryResult = input;

        ChatMessageRepositoryImplement target = new ChatMessageRepositoryImplement(jdbc, objectMapper);
        ProxyFactory proxyFactory = new ProxyFactory(target);
        proxyFactory.setProxyTargetClass(proxyTargetClass);
        proxyFactory.addInterface(ChatMessageRepository.class);
        AtomicInteger adviceCalls = new AtomicInteger();
        AtomicInteger transactionalSeen = new AtomicInteger();
        org.springframework.transaction.annotation.AnnotationTransactionAttributeSource tas =
                new org.springframework.transaction.annotation.AnnotationTransactionAttributeSource();
        proxyFactory.addAdvice((org.aopalliance.intercept.MethodInterceptor) invocation -> {
            adviceCalls.incrementAndGet();
            // 与 Spring TransactionInterceptor 完全一致的注解解析方式：同时传入代理调用的 method 与目标类
            Class<?> targetCls = org.springframework.aop.support.AopUtils.getTargetClass(invocation.getThis());
            if (tas.getTransactionAttribute(invocation.getMethod(), targetCls) != null) {
                transactionalSeen.incrementAndGet();
            }
            return invocation.proceed();
        });
        ChatMessageRepository proxyBean = (ChatMessageRepository) proxyFactory.getProxy();

        RemoteRepositoryRegistry registry = new RemoteRepositoryRegistry();
        registry.register(ChatMessageRepository.class, proxyBean);

        RemoteRepositoryProperties properties = new RemoteRepositoryProperties();
        properties.setRole(RemoteRepositoryProperties.ROLE_LOCAL);
        RepoRpcFrameHandler handler = new RepoRpcFrameHandler(objectMapper, registry, properties);

        // 走真实 JSON 序列化/反序列化，保证进入 dispatch 前 args[1] 的元素确实是 LinkedHashMap
        String requestJson = objectMapper.writeValueAsString(
                new RepoRpcRequest("req-1", "ChatMessageRepository", "replaceBySessionId", List.of("s-1", input)));
        RepoRpcRequest parsed = objectMapper.readValue(requestJson, RepoRpcRequest.class);
        assertInstanceOf(Map.class, ((List<?>) parsed.args().get(1)).get(0),
                "测试前置条件：网络 JSON 反序列化后列表元素应为 LinkedHashMap");

        String responseJson = handler.onFrame(null, requestJson);
        assertNotNull(responseJson);
        RepoRpcResponse response = objectMapper.readValue(responseJson, RepoRpcResponse.class);

        assertTrue(response.ok(), () -> "RPC 执行应成功，实际 error = " + response.error());
        assertTrue(adviceCalls.get() > 0, "代理上的拦截器（对应线上的事务切面）必须被调用");
        assertTrue(transactionalSeen.get() > 0, "拦截链中必须能读到方法上的 @Transactional 注解，事务切面才能生效");

        // 1 次 DELETE + 2 次 INSERT
        assertEquals(3, jdbc.updateArgs.size(), "应执行 1 次 DELETE 和 2 次 INSERT");
        Object[] firstInsert = jdbc.updateArgs.get(1);
        assertEquals(13, firstInsert.length);
        assertEquals("s-1", firstInsert[0]);
        assertEquals("m1", firstInsert[1]);
        assertEquals("user", firstInsert[5]);
        assertTrue(String.valueOf(firstInsert[7]).contains("第一段正文"), "contents 应序列化为包含正文的 JSON");
        assertEquals("2026-12-27 13:55:06", firstInsert[12], "create_time 应按 yyyy-MM-dd HH:mm:ss 落库");

        Object[] secondInsert = jdbc.updateArgs.get(2);
        assertEquals("m2", secondInsert[1]);
        assertEquals("m1", secondInsert[2]);
        assertTrue(String.valueOf(secondInsert[7]).contains("https://example.com/a.png"));

        // 模拟客户端 RemoteRepositoryFactory 按接口泛型返回类型还原 result
        List<ChatMessage> returned = objectMapper.convertValue(response.result(), new TypeReference<List<ChatMessage>>() {});
        assertEquals(2, returned.size());
        assertEquals("m1", returned.get(0).getId());
        assertEquals("m2", returned.get(1).getId());
    }

    @Test
    void replaceBySessionIdThroughCglibProxyRestoresGenericList() throws Exception {
        runReplaceBySessionIdRpc(true);
    }

    @Test
    void replaceBySessionIdThroughJdkProxyRestoresGenericList() throws Exception {
        runReplaceBySessionIdRpc(false);
    }

    @Test
    void scalarListAndPrimitiveArgsStillWorkThroughProxy() throws Exception {
        ObjectMapper objectMapper = newObjectMapper();
        RecordingJdbcTemplate jdbc = new RecordingJdbcTemplate();
        ChatMessageRepositoryImplement target = new ChatMessageRepositoryImplement(jdbc, objectMapper);

        ProxyFactory proxyFactory = new ProxyFactory(target);
        proxyFactory.setProxyTargetClass(true);
        proxyFactory.addInterface(ChatMessageRepository.class);
        ChatMessageRepository proxyBean = (ChatMessageRepository) proxyFactory.getProxy();

        RemoteRepositoryRegistry registry = new RemoteRepositoryRegistry();
        registry.register(ChatMessageRepository.class, proxyBean);
        RemoteRepositoryProperties properties = new RemoteRepositoryProperties();
        properties.setRole(RemoteRepositoryProperties.ROLE_LOCAL);
        RepoRpcFrameHandler handler = new RepoRpcFrameHandler(objectMapper, registry, properties);

        String requestJson = objectMapper.writeValueAsString(
                new RepoRpcRequest("req-2", "ChatMessageRepository", "batchUpdateActive",
                        List.of(List.of("id1", "id2"), false)));
        RepoRpcResponse response = objectMapper.readValue(handler.onFrame(null, requestJson), RepoRpcResponse.class);

        assertTrue(response.ok(), () -> "RPC 执行应成功，实际 error = " + response.error());
        assertEquals(1, jdbc.updateArgs.size(), "batchUpdateActive 应只执行一次批量 UPDATE");
        Object[] params = jdbc.updateArgs.get(0);
        assertEquals(3, params.length);
        assertEquals(Boolean.FALSE, params[0], "boolean 参数应正确转回 Boolean.FALSE");
        assertEquals("id1", params[1]);
        assertEquals("id2", params[2]);
        assertEquals(1, ((Number) response.result()).intValue());
    }
}
