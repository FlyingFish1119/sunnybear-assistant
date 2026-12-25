package com.fishsunny.assistant.mvc.dao.implement;

/*
 * @Usage
 *
 * @Project Assistant
 * @Author FlyingFish-SunnyBear
 * @Date 2026/6/27 02:33
 */


import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fishsunny.assistant.engine.protocol.project.entity.message.ChatMessage;
import com.fishsunny.assistant.mvc.dao.ChatMessageRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;

@Repository
@ConditionalOnProperty(name = "assistant.remote-storage.role", havingValue = "local", matchIfMissing = true)
public class ChatMessageRepositoryImplement implements ChatMessageRepository {

    private static final Logger log = LoggerFactory.getLogger(ChatMessageRepositoryImplement.class);

    private static final DateTimeFormatter FORMATTER = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;


    public ChatMessageRepositoryImplement(JdbcTemplate jdbcTemplate, ObjectMapper objectMapper) {
        this.jdbcTemplate = jdbcTemplate;
        this.objectMapper = objectMapper;
    }

    /**
     * RowMapper：将数据库结果集映射为 ChatMessage 对象
     */
    private final RowMapper<ChatMessage> rowMapper = new RowMapper<>() {
        @Override
        public ChatMessage mapRow(ResultSet set, int rowNum) throws SQLException {
            ChatMessage msg = new ChatMessage();
            msg.setSessionId(set.getString("session_id"));
            msg.setId(set.getString("id"));
            msg.setParentId(set.getString("parent_id"));
            msg.setToolCallId(set.getString("tool_call_id"));
            msg.setName(set.getString("name"));
            msg.setRole(set.getString("role"));
            msg.setReasoningContent(set.getString("reasoning_content"));
            msg.setActive(set.getBoolean("active"));
            msg.setKidIndex(set.getString("kid_index"));

            try {
                String createTime = set.getString("create_time");
                msg.setCreateTime(LocalDateTime.parse(createTime, FORMATTER));

                msg.setContents(objectMapper.readValue(set.getString("contents"), new TypeReference<>() {
                }));

                String toolCalls = set.getString("tool_calls");
                if (StringUtils.hasText(toolCalls)) {
                    msg.setToolCalls(objectMapper.readValue(toolCalls, new TypeReference<>() {
                    }));
                }

                String extension = set.getString("extension");
                if (StringUtils.hasText(extension)) {
                    msg.setExtension(objectMapper.readValue(extension, new TypeReference<>() {
                    }));
                }
            } catch (Exception e) {
                log.error("解析数据库结果集失败: {}", e.getMessage(), e);
                throw new RuntimeException("解析数据库结果集失败: " + e.getMessage());
            }

            return msg;
        }
    };


    @Override
    public ChatMessage insert(ChatMessage chatMessage) {
        String sql =
                """
                INSERT INTO chat_message
                (session_id, id, parent_id, tool_call_id, name, role, reasoning_content, contents, tool_calls, extension, create_time)
                VALUES
                (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """;

        String contentsJson;
        String toolCallsJson;
        String extensionJson;
        try {
            contentsJson = objectMapper.writeValueAsString(chatMessage.getContents());
            toolCallsJson = objectMapper.writeValueAsString(chatMessage.getToolCalls());
            extensionJson = objectMapper.writeValueAsString(chatMessage.getExtension());
        } catch (Exception e) {
            log.error("转换消息内容失败: {}", e.getMessage(), e);
            throw new RuntimeException("转换消息内容失败: " + e.getMessage());
        }

        jdbcTemplate.update(sql,
                chatMessage.getSessionId(),
                chatMessage.getId(),
                chatMessage.getParentId(),
                chatMessage.getToolCallId(),
                chatMessage.getName(),
                chatMessage.getRole(),
                chatMessage.getReasoningContent(),
                contentsJson,
                toolCallsJson,
                extensionJson,
                chatMessage.getCreateTime().format(FORMATTER)
        );

        return selectById(chatMessage.getId());
    }

    @Override
    public ChatMessage update(ChatMessage chatMessage) {
        String sql =
                """
                UPDATE chat_message
                SET parent_id = ?,
                    contents = ?,
                    active = ?
                WHERE id = ?
                """;

        String contentsJson;
        try {
            contentsJson = objectMapper.writeValueAsString(chatMessage.getContents());
        } catch (Exception e) {
            log.error("转换消息内容失败: {}", e.getMessage(), e);
            throw new RuntimeException("转换消息内容失败: " + e.getMessage());
        }

        jdbcTemplate.update(sql,
                chatMessage.getParentId(),
                contentsJson,
                chatMessage.getActive(),
                chatMessage.getId()
        );

        ChatMessage message = selectById(chatMessage.getId());
        if (message == null) {
            throw new RuntimeException("消息不存在");
        }
        return message;
    }

    @Override
    public ChatMessage replace(ChatMessage chatMessage) {
        String sql = """
                UPDATE chat_message
                SET parent_id = ?,
                    tool_call_id = ?,
                    name = ?,
                    role = ?,
                    reasoning_content = ?,
                    contents = ?,
                    active = ?,
                    tool_calls = ?,
                    extension = ?
                WHERE id = ?
                """;
        String contentsJson;
        String toolCallsJson;
        String extensionJson;
        try {
            contentsJson = objectMapper.writeValueAsString(chatMessage.getContents());
            toolCallsJson = objectMapper.writeValueAsString(chatMessage.getToolCalls());
            extensionJson = objectMapper.writeValueAsString(chatMessage.getExtension());
        } catch (Exception e) {
            log.error("转换消息内容失败: {}", e.getMessage(), e);
            throw new RuntimeException("转换消息内容失败: " + e.getMessage());
        }
        jdbcTemplate.update(sql,
                chatMessage.getParentId(),
                chatMessage.getToolCallId(),
                chatMessage.getName(),
                chatMessage.getRole(),
                chatMessage.getReasoningContent(),
                contentsJson,
                chatMessage.getActive(),
                toolCallsJson,
                extensionJson,
                chatMessage.getId()
        );
        return selectById(chatMessage.getId());
    }

    @Override
    public ChatMessage deleteById(String id) {
        ChatMessage chatMessage = selectById(id);
        if (chatMessage == null) {
            throw new RuntimeException("消息不存在");
        }

        String sql = "DELETE FROM chat_message WHERE id = ?";
        jdbcTemplate.update(sql, id);

        clearKidIndexPointers(List.of(chatMessage));
        return chatMessage;
    }

    @Override
    public int deleteBySessionId(String sessionId) {
        String sql = "DELETE FROM chat_message WHERE session_id = ?";
        return jdbcTemplate.update(sql, sessionId);
    }

    @Override
    public ChatMessage selectById(String id) {
        String sql = "SELECT * FROM chat_message WHERE id = ?";
        List<ChatMessage> results = jdbcTemplate.query(sql, rowMapper, id);
        return results.isEmpty() ? null : results.getFirst();
    }

    /** 带窗口函数兄弟统计的 RowMapper：用于 selectBySessionId 一次查询填齐 siblingCount / siblingIndex */
    private final RowMapper<ChatMessage> rowMapperWithSibling = (set, rowNum) -> {
        ChatMessage msg = rowMapper.mapRow(set, rowNum);
        if (msg != null) {
            msg.setSiblingCount(set.getInt("sibling_count"));
            msg.setSiblingIndex(set.getInt("sibling_index"));
        }
        return msg;
    };

    /** 仅提取树拓扑骨架的轻量 RowMapper：不读 contents / reasoning_content / tool_calls 等大字段 */
    private final RowMapper<ChatMessage> treeSkeletonRowMapper = (set, rowNum) -> {
        ChatMessage msg = new ChatMessage();
        msg.setId(set.getString("id"));
        msg.setSessionId(set.getString("session_id"));
        msg.setParentId(set.getString("parent_id"));
        msg.setKidIndex(set.getString("kid_index"));
        return msg;
    };

    @Override
    public List<ChatMessage> selectBySessionId(String sessionId) {
        // 用窗口函数在单次查询里顺带算出同父节点下的兄弟总数与排序位次（含未激活分支），
        // 避免上层按消息逐条回查 selectSiblingsByParentId 引发 N+1 远程 RPC。
        // create_time 只有秒级精度，同秒内多条（如工具轮 assistant+tool）用 rowid 兜底保序。
        String sql = """
                SELECT * FROM (
                    SELECT m.*,
                           m.rowid AS _rowid,
                           COUNT(*) OVER (PARTITION BY CASE WHEN m.parent_id IS NULL THEN '' ELSE 'P:' || m.parent_id END) AS sibling_count,
                           ROW_NUMBER() OVER (PARTITION BY CASE WHEN m.parent_id IS NULL THEN '' ELSE 'P:' || m.parent_id END ORDER BY m.create_time, m.rowid) - 1 AS sibling_index
                    FROM chat_message m
                    WHERE m.session_id = ?
                ) sub
                WHERE sub.active = true
                ORDER BY sub.create_time, sub._rowid
                """;
        return jdbcTemplate.query(sql, rowMapperWithSibling, sessionId);
    }

    @Override
    public List<ChatMessage> selectTreeSkeletonBySessionId(String sessionId) {
        String sql = "SELECT id, session_id, parent_id, kid_index FROM chat_message WHERE session_id = ? ORDER BY create_time, rowid";
        return jdbcTemplate.query(sql, treeSkeletonRowMapper, sessionId);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public List<ChatMessage> replaceBySessionId(String sessionId, List<ChatMessage> messages) {
        jdbcTemplate.update("DELETE FROM chat_message WHERE session_id = ?", sessionId);
        if (messages == null || messages.isEmpty()) {
            return List.of();
        }
        String sql = """
                INSERT INTO chat_message
                (session_id, id, parent_id, tool_call_id, name, role, reasoning_content, contents, tool_calls, extension, active, kid_index, create_time)
                VALUES
                (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """;
        for (ChatMessage chatMessage : messages) {
            String contentsJson;
            String toolCallsJson;
            String extensionJson;
            try {
                contentsJson = objectMapper.writeValueAsString(chatMessage.getContents());
                toolCallsJson = objectMapper.writeValueAsString(chatMessage.getToolCalls());
                extensionJson = objectMapper.writeValueAsString(chatMessage.getExtension());
            } catch (Exception e) {
                log.error("转换消息内容失败: {}", e.getMessage(), e);
                throw new RuntimeException("转换消息内容失败: " + e.getMessage());
            }
            jdbcTemplate.update(sql,
                    chatMessage.getSessionId(),
                    chatMessage.getId(),
                    chatMessage.getParentId(),
                    chatMessage.getToolCallId(),
                    chatMessage.getName(),
                    chatMessage.getRole(),
                    chatMessage.getReasoningContent(),
                    contentsJson,
                    toolCallsJson,
                    extensionJson,
                    chatMessage.getActive() == null || chatMessage.getActive(),
                    chatMessage.getKidIndex(),
                    chatMessage.getCreateTime().format(FORMATTER)
            );
        }
        return selectBySessionId(sessionId);
    }

    @Override
    public List<ChatMessage> selectSiblingsByParentId(String parentId, String sessionId) {
        if (parentId == null) {
            String sql = "SELECT * FROM chat_message WHERE parent_id IS NULL AND session_id = ? ORDER BY create_time, rowid";
            return jdbcTemplate.query(sql, rowMapper, sessionId);
        } else {
            String sql = "SELECT * FROM chat_message WHERE parent_id = ? ORDER BY create_time, rowid";
            return jdbcTemplate.query(sql, rowMapper, parentId);
        }
    }

    @Override
    public int updateActive(String id, boolean active) {
        String sql = "UPDATE chat_message SET active = ? WHERE id = ?";
        return jdbcTemplate.update(sql, active, id);
    }

    @Override
    public int batchUpdateActive(List<String> ids, boolean active) {
        if (ids == null || ids.isEmpty()) {
            return 0;
        }
        // 构建 IN 子句的占位符
        String placeholders = String.join(",", ids.stream().map(id -> "?").toArray(String[]::new));
        String sql = "UPDATE chat_message SET active = ? WHERE id IN (" + placeholders + ")";
        Object[] params = new Object[ids.size() + 1];
        params[0] = active;
        for (int i = 0; i < ids.size(); i++) {
            params[i + 1] = ids.get(i);
        }
        return jdbcTemplate.update(sql, params);
    }

    @Override
    public void deleteByIds(List<String> ids) {
        if (ids == null || ids.isEmpty()) {
            return;
        }
        String placeholders = String.join(",", ids.stream().map(id -> "?").toArray(String[]::new));
        List<ChatMessage> toDelete = jdbcTemplate.query(
                "SELECT * FROM chat_message WHERE id IN (" + placeholders + ")",
                rowMapper, ids.toArray());
        String sql = "DELETE FROM chat_message WHERE id IN (" + placeholders + ")";
        Object[] params = ids.toArray();
        jdbcTemplate.update(sql, params);

        clearKidIndexPointers(toDelete);
    }

    @Override
    public void updateKidIndex(String id, String kidIndex) {
        String sql = "UPDATE chat_message SET kid_index = ? WHERE id = ?";
        jdbcTemplate.update(sql, kidIndex, id);
    }

    /**
     * 删除消息后，若其父的“分支记忆箭头”正指向被删消息，则清空（父重新成为有效尾部）。
     */
    private void clearKidIndexPointers(List<ChatMessage> deleted) {
        if (deleted == null || deleted.isEmpty()) {
            return;
        }
        for (ChatMessage m : deleted) {
            if (m.getParentId() != null) {
                jdbcTemplate.update(
                        "UPDATE chat_message SET kid_index = NULL WHERE id = ? AND kid_index = ?",
                        m.getParentId(), m.getId());
            }
        }
    }
}
