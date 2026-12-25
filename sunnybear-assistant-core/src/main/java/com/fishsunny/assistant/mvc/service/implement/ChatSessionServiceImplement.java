package com.fishsunny.assistant.mvc.service.implement;

/*
 * @Usage
 *
 * @Project Assistant
 * @Author FlyingFish-SunnyBear
 * @Date 2026/6/28 02:14
 */

import com.fishsunny.assistant.engine.protocol.project.entity.ChatSession;
import com.fishsunny.assistant.mvc.dao.ChatSessionRepository;
import com.fishsunny.assistant.mvc.service.ChatSessionService;
import com.fishsunny.assistant.utils.SessionFileManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
public class ChatSessionServiceImplement implements ChatSessionService {

    private static final Logger log = LoggerFactory.getLogger(ChatSessionServiceImplement.class);

    private final ChatSessionRepository chatSessionRepository;
    private final SessionFileManager sessionFileManager;

    @Autowired
    public ChatSessionServiceImplement(ChatSessionRepository chatSessionRepository,
                                       SessionFileManager sessionFileManager) {
        this.chatSessionRepository = chatSessionRepository;
        this.sessionFileManager = sessionFileManager;
    }

    @Override
    public ChatSession findById(String id) {
        return chatSessionRepository.selectById(id);
    }

    @Override
    public List<ChatSession> findAll() {
        return chatSessionRepository.selectAll();
    }

    @Override
    public List<ChatSession> findByType(String type) {
        return chatSessionRepository.selectByType(type);
    }

    @Override
    public List<ChatSession> findByTypePage(String type, int limit, String beforeTime, String beforeId) {
        return chatSessionRepository.selectByTypePage(type, limit, beforeTime, beforeId);
    }

    @Override
    public List<ChatSession> findByCronIdPage(Integer cronId, int limit, String beforeTime, String beforeId) {
        return chatSessionRepository.selectByCronIdPage(cronId, limit, beforeTime, beforeId);
    }

    @Override
    public ChatSession save(ChatSession chatSession) {
        chatSession.setId(UUID.randomUUID().toString())
                .setCreateTime(LocalDateTime.now())
                .setUpdateTime(LocalDateTime.now());
        return chatSessionRepository.insert(chatSession);
    }

    @Override
    public ChatSession update(ChatSession chatSession) {
        chatSession.setUpdateTime(LocalDateTime.now());
        return chatSessionRepository.update(chatSession);
    }

    @Override
    public void touchUpdateTime(String id) {
        chatSessionRepository.touchUpdateTime(id, LocalDateTime.now());
    }

    @Override
    public Map<String, Object> mergeExtension(String id, Map<String, Object> fields) {
        return chatSessionRepository.mergeExtension(id, fields);
    }

    @Override
    public List<ChatSession> findByTypeAndExtensionValue(String type, String jsonKey, String value) {
        return chatSessionRepository.selectByTypeAndExtensionValue(type, jsonKey, value);
    }

    @Override
    public Map<String, Integer> countByTypeGroupByExtensionValue(String type, String jsonKey) {
        return chatSessionRepository.countByTypeGroupByExtensionValue(type, jsonKey);
    }

    @Override
    public ChatSession deleteById(String id) {
        ChatSession deleted = chatSessionRepository.deleteById(id);
        // 删除会话对应的文件目录
        deleteSessionFileDir(id);
        return deleted;
    }

    @Override
    public ChatSession promoteToChat(String id) {
        ChatSession existing = chatSessionRepository.selectById(id);
        if (existing == null) {
            throw new IllegalArgumentException("会话不存在");
        }
        if (ChatSession.TYPE_CHAT.equals(existing.getType())) {
            return existing;
        }
        if (!ChatSession.TYPE_TEMP.equals(existing.getType())) {
            throw new IllegalArgumentException("仅临时会话支持转为正式会话");
        }
        return chatSessionRepository.updateType(id, ChatSession.TYPE_CHAT, LocalDateTime.now());
    }

    @Override
    public int clearTempSessions() {
        List<ChatSession> tempSessions = chatSessionRepository.selectByType(ChatSession.TYPE_TEMP);
        if (tempSessions == null || tempSessions.isEmpty()) {
            return 0;
        }
        int cleared = 0;
        for (ChatSession session : tempSessions) {
            if (session == null || session.getId() == null) {
                continue;
            }
            try {
                deleteById(session.getId());
                cleared++;
            } catch (Exception e) {
                log.warn("清理临时会话失败 [{}]: {}", session.getId(), e.getMessage());
            }
        }
        return cleared;
    }

    /**
     * 删除会话对应的文件目录（{basePath}/session/{sessionId}）
     */
    private void deleteSessionFileDir(String sessionId) {
        try {
            sessionFileManager.deleteSessionDir(sessionId);
        } catch (Exception e) {
            log.warn("删除会话文件目录失败 [{}]: {}", sessionId, e.getMessage());
        }
    }
}
