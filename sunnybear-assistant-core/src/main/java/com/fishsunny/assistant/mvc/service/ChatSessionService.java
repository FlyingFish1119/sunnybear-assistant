package com.fishsunny.assistant.mvc.service;

/*
 * @Usage
 *
 * @Project Assistant
 * @Author FlyingFish-SunnyBear
 * @Date 2026/6/28 02:13
 */

import com.fishsunny.assistant.engine.protocol.project.entity.ChatSession;

import java.util.List;
import java.util.Map;

public interface ChatSessionService {

    public ChatSession findById(String id);

    public List<ChatSession> findAll();

    /** 按 type 筛选会话列表 */
    public List<ChatSession> findByType(String type);

    /** keyset 分页查询会话（按 update_time DESC, id DESC），详见 repository */
    public List<ChatSession> findByTypePage(String type, int limit, String beforeTime, String beforeId);

    /** 按 cronId keyset 分页查询定时任务的执行会话，游标语义同 findByTypePage */
    public List<ChatSession> findByCronIdPage(Integer cronId, int limit, String beforeTime, String beforeId);

    public ChatSession save(ChatSession chatSession);

    public ChatSession update(ChatSession chatSession);

    /**
     * 只刷新会话的最近活跃时间：WS 消息处理成功即视为会话被使用，用于会话列表的最近排序。
     * <p>不碰 name / extension / 开关，与 update() 区分开。
     */
    public void touchUpdateTime(String id);

    /**
     * append-only 合并会话 extension：只覆盖传入的键，保留其它消费方的字段；
     * 不动 name / update_time。这是修改 extension 的唯一入口，不提供整段覆盖。
     *
     * @return 合并后的 extension JSON 字符串
     */
    public Map<String, Object> mergeExtension(String id, Map<String, Object> fields);

    /** 按 type + extension 内 JSON 字段值查询会话，jsonKey/value 语义由插件约定 */
    public List<ChatSession> findByTypeAndExtensionValue(String type, String jsonKey, String value);

    /** 按 type + extension 内 JSON 字段值分组统计会话数，避免调用方按项循环查 */
    public Map<String, Integer> countByTypeGroupByExtensionValue(String type, String jsonKey);

    public ChatSession deleteById(String id);

    /** 将临时会话（type='temp'）转为正式会话（type='chat'）；已是正式会话则幂等返回 */
    public ChatSession promoteToChat(String id);

    /** 一键清空全部临时会话（type='temp'），连同各自消息与会话文件目录一并删除，返回清理条数 */
    public int clearTempSessions();
}
