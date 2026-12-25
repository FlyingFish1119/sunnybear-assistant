package com.fishsunny.assistant.mvc.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.fishsunny.assistant.engine.protocol.project.entity.ChatSession;
import com.fishsunny.assistant.engine.protocol.project.entity.message.ChatMessage;
import com.fishsunny.assistant.mvc.dao.ChatMessageRepository;
import com.fishsunny.assistant.mvc.dao.implement.ChatMessageRepositoryImplement;
import com.fishsunny.assistant.mvc.dao.implement.ChatSessionRepositoryImplement;
import com.fishsunny.assistant.mvc.service.implement.ChatMessageServiceImplement;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ChatMessageBatchQueryTest {

    private SingleConnectionDataSource dataSource;
    private JdbcTemplate jdbcTemplate;
    private ObjectMapper objectMapper;
    private ChatMessageRepositoryImplement messageRepo;
    private ChatSessionRepositoryImplement sessionRepo;

    @BeforeEach
    void setUp() throws Exception {
        dataSource = new SingleConnectionDataSource("jdbc:sqlite::memory:", true);
        jdbcTemplate = new JdbcTemplate(dataSource);
        objectMapper = new ObjectMapper().registerModule(new JavaTimeModule());

        String schema = Files.readString(Path.of("src/main/resources/sql/chat_schema.sql"));
        for (String stmt : schema.split(";")) {
            String trimmed = stmt.trim();
            if (!trimmed.isEmpty()) {
                jdbcTemplate.execute(trimmed);
            }
        }
        messageRepo = new ChatMessageRepositoryImplement(jdbcTemplate, objectMapper);
        sessionRepo = new ChatSessionRepositoryImplement(jdbcTemplate, objectMapper);
    }

    @AfterEach
    void tearDown() {
        if (dataSource != null) {
            dataSource.destroy();
        }
    }

    @Test
    void getConversationHistoryShouldFillSiblingsInSingleQueryAndSurviveRpcJson() throws Exception {
        String sid = "s1";
        AtomicInteger siblingCalls = new AtomicInteger();
        ChatMessageRepository countingRepo = wrapCounting(messageRepo, siblingCalls);
        ChatMessageServiceImplement service = new ChatMessageServiceImplement(countingRepo);

        // 两个根用户消息：r1（失活）与 r2（激活）
        ChatMessage r1 = service.save(new ChatMessage().user("old root").makeInsertable(sid, null, "u"));
        service.deactivateBranch(r1.getId());
        ChatMessage r2 = service.save(new ChatMessage().user("active root").makeInsertable(sid, null, "u"));

        // r2 下有两个助手回复分支：a1（失活）与 a2（激活）
        ChatMessage a1 = service.save(new ChatMessage().assistant("ans1", "", List.of()).makeInsertable(sid, r2.getId(), "ai"));
        service.deactivateBranch(a1.getId());
        ChatMessage a2 = service.save(new ChatMessage().assistant("ans2", "", List.of()).makeInsertable(sid, r2.getId(), "ai"));

        siblingCalls.set(0);
        List<ChatMessage> history = service.getConversationHistory(sid);

        // 零次 selectSiblingsByParentId 回查（消除 N+1）
        assertEquals(0, siblingCalls.get());
        assertEquals(2, history.size());
        assertEquals(r2.getId(), history.get(0).getId());
        assertEquals(2, history.get(0).getSiblingCount());
        assertEquals(1, history.get(0).getSiblingIndex());
        assertEquals(a2.getId(), history.get(1).getId());
        assertEquals(2, history.get(1).getSiblingCount());
        assertEquals(1, history.get(1).getSiblingIndex());

        // 验证 transient 字段在 Jackson 往返（/ws/repo RPC）中不丢失
        String json = objectMapper.writeValueAsString(history);
        List<ChatMessage> roundTripped = objectMapper.readValue(json, new TypeReference<>() {});
        assertEquals(2, roundTripped.get(0).getSiblingCount());
        assertEquals(1, roundTripped.get(0).getSiblingIndex());
        assertEquals(2, roundTripped.get(1).getSiblingCount());
        assertEquals(1, roundTripped.get(1).getSiblingIndex());
    }

    @Test
    void branchSwitchDeleteAndReplaceShouldAvoidRecursiveSiblingQueries() throws Exception {
        String sid = "s2";
        AtomicInteger siblingCalls = new AtomicInteger();
        ChatMessageRepository countingRepo = wrapCounting(messageRepo, siblingCalls);
        ChatMessageServiceImplement service = new ChatMessageServiceImplement(countingRepo);

        ChatMessage u1 = service.save(new ChatMessage().user("hi").makeInsertable(sid, null, "u"));
        ChatMessage a1 = service.save(new ChatMessage().assistant("branch1", "", List.of()).makeInsertable(sid, u1.getId(), "ai"));
        ChatMessage u2 = service.save(new ChatMessage().user("follow1").makeInsertable(sid, a1.getId(), "u"));
        service.deactivateBranch(a1.getId());
        ChatMessage a2 = service.save(new ChatMessage().assistant("branch2", "", List.of()).makeInsertable(sid, u1.getId(), "ai"));

        siblingCalls.set(0);
        int affected = service.switchBranch(a2.getId(), "left");
        assertTrue(affected >= 3);
        assertEquals(0, siblingCalls.get());

        List<ChatMessage> afterSwitch = service.getConversationHistory(sid);
        assertEquals(List.of(u1.getId(), a1.getId(), u2.getId()),
                afterSwitch.stream().map(ChatMessage::getId).toList());

        // 级联删除同样不走 selectSiblingsByParentId
        service.deleteUserMessageWithChildren(a1.getId());
        assertEquals(0, siblingCalls.get());
        assertEquals(1, service.getConversationHistory(sid).size());

        // replaceSessionMessages 单次原子替换
        List<ChatMessage> replaced = service.replaceSessionMessages(sid, List.of(
                new ChatMessage().user("summary").makeInsertable(sid, null, "u"),
                new ChatMessage().assistant("ack", "", List.of()).makeInsertable(sid, null, "ai")
        ));
        assertEquals(0, siblingCalls.get());
        assertEquals(2, replaced.size());
        assertEquals(replaced.get(0).getId(), replaced.get(1).getParentId());
        assertEquals(replaced.get(1).getId(), replaced.get(0).getKidIndex());
        assertEquals(1, replaced.get(0).getSiblingCount());
        assertEquals(0, replaced.get(0).getSiblingIndex());
    }

    @Test
    void countByTypeGroupByExtensionValueShouldAggregateProjectCounts() {
        LocalDateTime now = LocalDateTime.of(2026, 12, 25, 21, 0, 0);
        insertSession("c1", "chat", Map.of("projectId", "p1"), now);
        insertSession("c2", "chat", Map.of("projectId", "p1"), now);
        insertSession("c3", "chat", Map.of("projectId", "p2"), now);
        insertSession("c4", "chat", null, now);
        insertSession("t1", "temp", Map.of("projectId", "p1"), now);

        Map<String, Integer> counts = sessionRepo.countByTypeGroupByExtensionValue("chat", "projectId");
        assertNotNull(counts);
        assertEquals(2, counts.get("p1"));
        assertEquals(1, counts.get("p2"));
        assertFalse(counts.containsKey("p3"));
    }

    private void insertSession(String id, String type, Map<String, Object> ext, LocalDateTime now) {
        ChatSession s = new ChatSession();
        s.setId(id).setName(id).setType(type).setCreateTime(now).setUpdateTime(now).setExtension(ext);
        sessionRepo.insert(s);
    }

    private static ChatMessageRepository wrapCounting(ChatMessageRepository delegate, AtomicInteger siblingCalls) {
        return new ChatMessageRepository() {
            @Override public ChatMessage insert(ChatMessage chatMessage) { return delegate.insert(chatMessage); }
            @Override public ChatMessage update(ChatMessage chatMessage) { return delegate.update(chatMessage); }
            @Override public ChatMessage replace(ChatMessage chatMessage) { return delegate.replace(chatMessage); }
            @Override public ChatMessage deleteById(String id) { return delegate.deleteById(id); }
            @Override public int deleteBySessionId(String sessionId) { return delegate.deleteBySessionId(sessionId); }
            @Override public ChatMessage selectById(String id) { return delegate.selectById(id); }
            @Override public List<ChatMessage> selectBySessionId(String sessionId) { return delegate.selectBySessionId(sessionId); }
            @Override public List<ChatMessage> selectTreeSkeletonBySessionId(String sessionId) { return delegate.selectTreeSkeletonBySessionId(sessionId); }
            @Override public List<ChatMessage> replaceBySessionId(String sessionId, List<ChatMessage> messages) { return delegate.replaceBySessionId(sessionId, messages); }
            @Override public List<ChatMessage> selectSiblingsByParentId(String parentId, String sessionId) {
                siblingCalls.incrementAndGet();
                return delegate.selectSiblingsByParentId(parentId, sessionId);
            }
            @Override public int updateActive(String id, boolean active) { return delegate.updateActive(id, active); }
            @Override public int batchUpdateActive(List<String> ids, boolean active) { return delegate.batchUpdateActive(ids, active); }
            @Override public void deleteByIds(List<String> ids) { delegate.deleteByIds(ids); }
            @Override public void updateKidIndex(String id, String kidIndex) { delegate.updateKidIndex(id, kidIndex); }
        };
    }
}
