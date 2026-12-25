package com.fishsunny.assistant.mvc.dao;

/*
 * @Usage
 *
 * @Project Assistant
 * @Author FlyingFish-SunnyBear
 * @Date 2026/6/27 02:33
 */

import com.fishsunny.assistant.engine.protocol.project.entity.message.ChatMessage;
import com.fishsunny.assistant.remote.RemoteRepository;

import java.util.List;

@RemoteRepository(repoCls = ChatMessageRepository.class)
public interface ChatMessageRepository {

    public ChatMessage insert(ChatMessage chatMessage);

    public ChatMessage update(ChatMessage chatMessage);

    public ChatMessage replace(ChatMessage chatMessage);

    public ChatMessage deleteById(String id);

    public int deleteBySessionId(String sessionId);

    public ChatMessage selectById(String id);

    public List<ChatMessage> selectBySessionId(String sessionId);

    /**
     * 轻量查询某会话全部消息的树拓扑（仅 id / session_id / parent_id / kid_index，含未激活分支，
     * 按 create_time, rowid 排序），供分支切换、子树启停与级联删除在内存中一次性遍历，避免递归 N+1 远程 RPC。
     */
    public List<ChatMessage> selectTreeSkeletonBySessionId(String sessionId);

    /**
     * 原子替换某会话的全部消息（先删旧再按序批量写入），用于上下文压缩等全量重建场景，
     * 把 N 次逐条保存合并为单次事务 RPC。
     */
    public List<ChatMessage> replaceBySessionId(String sessionId, List<ChatMessage> messages);

    /**
     * 查询兄弟消息（同一 parentId 下的所有消息）。
     * 当 parentId 为 null 时，查询同 session 下所有根消息。
     */
    public List<ChatMessage> selectSiblingsByParentId(String parentId, String sessionId);

    public int updateActive(String id, boolean active);

    public int batchUpdateActive(List<String> ids, boolean active);

    public void deleteByIds(List<String> ids);

    /**
     * 更新某条消息的“分支记忆箭头”（kid_index），指向其当前选中的孩子 id；null = 该层全亮。
     */
    public void updateKidIndex(String id, String kidIndex);
}
