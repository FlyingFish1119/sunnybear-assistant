package com.fishsunny.assistant.engine;

/*
 * @Usage
 *
 * @Project Assistant
 * @Author FlyingFish-SunnyBear
 * @Date 2026/6/28 19:04
 */

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fishsunny.assistant.engine.adapter.AIAdapter;
import com.fishsunny.assistant.engine.adapter.HandleTTSAble;
import com.fishsunny.assistant.engine.adapter.factory.AIAdapterFactory;
import com.fishsunny.assistant.engine.cancel.ChatCancelContext;
import com.fishsunny.assistant.engine.cancel.ChatCancelRegistry;
import com.fishsunny.assistant.engine.cancel.ChatCancelToken;
import com.fishsunny.assistant.engine.protocol.AIRequest;
import com.fishsunny.assistant.engine.protocol.AIResponse;
import com.fishsunny.assistant.engine.protocol.TokenUsage;
import com.fishsunny.assistant.engine.protocol.UsageSource;
import com.fishsunny.assistant.engine.tts.TTSSession;
import lombok.Data;
import lombok.experimental.Accessors;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.util.CollectionUtils;
import org.springframework.util.StringUtils;

import java.util.Iterator;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

@Slf4j
@Component
public class ChatHttpHandler {

    private final ObjectMapper objectMapper;
    private final AIAdapterFactory adapterFactory;
    private final ChatCancelRegistry cancelRegistry;

    /**
     * 空闲超时毫秒数：对端超过该时长没有发送有效消息（完全静默或只发 keep-alive 等保活事件）
     * 时放弃本次流式连接并抛异常。<= 0 表示关闭该保护（保持旧的无限等待行为）。
     */
    private final long idleTimeoutMillis;

    /** 泵线程与主线程之间缓冲的行数，兼作背压 */
    private static final int QUEUE_CAPACITY = 1024;

    /**
     * 流式收流结束后，为捕获 OpenAI include_usage 的独立用量尾帧，最多额外等待的毫秒数。
     * 尾帧紧跟在 finish 帧之后且很快到达；拿不到就放弃（不影响正文与结束）。
     */
    private static final long USAGE_DRAIN_GRACE_MILLIS = 800;

    @Autowired
    public ChatHttpHandler(ObjectMapper objectMapper, AIAdapterFactory adapterFactory,
                           ChatCancelRegistry cancelRegistry,
                           @Value("${engine.chat.idle-timeout-s:30}") long idleTimeoutSeconds) {
        this.objectMapper = objectMapper;
        this.adapterFactory = adapterFactory;
        this.cancelRegistry = cancelRegistry;
        this.idleTimeoutMillis = idleTimeoutSeconds > 0 ? idleTimeoutSeconds * 1000L : 0;
    }


    public record TranslateData(
            String passId,
            String adapterName,
            AIRequest request
    ) {
    }

    @Data
    @Accessors(chain = true, fluent = true)
    public static class TranslateHandler{
        InTranslateCallback inTranslate;
        CompleteCallback complete;

        public TranslateHandler(InTranslateCallback inTranslate, CompleteCallback complete) {
            this.inTranslate = inTranslate;
            this.complete = complete;
        }

        public TranslateHandler() {
        }
    }

    /**
     * 翻译的可选参数。stream 原先是 TranslateData 的字段，为保持 data 语义纯净（只描述
     * "译什么/给谁译"）而拆到这里：option 描述"怎么译"。
     */
    @Data
    @Accessors(chain = true)
    public static class TranslateOption {
        private Boolean stream = false;
        /**
         * 朗读开关：开启且 adapter 实现 HandleTTSAble（TTSClient 由工厂在 enable 时注入）才朗读。
         * 句音频经 InTranslateCallback.onTTSAudio 逐句交还调用方；整轮完整音频在
         * complete 回调的 TranslateResult.audioBase64 里。
         */
        private Boolean enableTTS = false;
    }

    // 如果为 true，则表示有工具调用，需要进行 ReAct
    public boolean translate(TranslateData data, TranslateHandler handler, TranslateOption option) throws Exception {
        String passId = data.passId();
        String adapterName = data.adapterName();
        Boolean stream = option.getStream();
        AIRequest request = data.request();
        InTranslateCallback inTranslate = handler.inTranslate();
        CompleteCallback onComplete = handler.complete();

        // 取消令牌：顶层调用从注册表开启一轮；子调用（工具内部再发起的请求）继承父令牌，
        // 让一次「停止」覆盖整条链路。只有顶层负责注册与注销，子调用不碰 ThreadLocal 的归属
        ChatCancelToken parentToken = ChatCancelContext.current();
        boolean cancelOwner = parentToken == null;
        ChatCancelToken token = cancelOwner ? cancelRegistry.begin(passId) : parentToken;
        if (cancelOwner) {
            ChatCancelContext.bind(token);
        }

        boolean safeStream = stream != null && stream;
        AIAdapter adapter = adapterFactory.getAdapter(adapterName, safeStream);

        HandleTTSAble ttsAble = Boolean.TRUE.equals(option.getEnableTTS()) && adapter instanceof HandleTTSAble handle ? handle : null;
        TTSSession ttsSession = (ttsAble != null && adapter.getTtsClient() != null)
                ? new TTSSession(adapter.getTtsClient(),
                inTranslate != null ? inTranslate::onTTSAudio : null,
                "tts-worker" + (StringUtils.hasText(passId) ? "-" + passId : ""))
                : null;

        // 空闲/无效信息超时只作用于流式 SSE：流式对端靠有效 data 消息/keep-alive 保活，
        // 静默才判定超时。非流式是普通 HTTP 整包响应，本身没有保活机制，服务端思考较久时
        // 迟迟不发体属正常现象，不应被误判为"无效信息静默"，故非流式不启用该保护（无限等待）。
        long idleMillis = safeStream ? idleTimeoutMillis : 0;

        // 泵线程把底层流的行按顺序推入有界队列：对端完全静默时主线程仍能按空闲超时醒来
        // 并放弃连接，而不是无限阻塞在流的迭代器上（Stream.iterator().hasNext() 不支持超时）。
        // connect 也放进泵线程，响应头迟迟不返回时主线程同样会被超时释放。
        AtomicBoolean pumpStop = new AtomicBoolean();
        AtomicReference<Stream<String>> streamRef = new AtomicReference<>();
        BlockingQueue<StreamEvent> queue = new LinkedBlockingQueue<>(QUEUE_CAPACITY);

        // 取消时立即唤醒收流循环并中止后台 TTS 合成：清空队列保证 offer 必成功，再投一个取消事件让主线程退出阻塞等待。
        // 幂等（重复执行只是再清一次空队列），故不惧 onCancel 的并发补跑
        Runnable wakeup = () -> {
            if (ttsSession != null) {
                ttsSession.cancel();
            }
            queue.clear();
            if (queue.offer(StreamEvent.ofCancel())) {
                log.warn("Stream event queue is full, cancel event may be dropped.");
            }
        };
        token.onCancel(wakeup);

        // 状态 hook：建连（connect）在泵线程内执行，这里先通知调用方「即将建连」，前端展示「连接中」。
        // 在主线程触发，先于本轮任何内容帧，与帧的先后顺序天然确定
        if (inTranslate != null) {
            notifyHook(inTranslate::onRequestConnecting);
        }
        Thread pump = new Thread(
                () -> pumpLines(adapter, request, inTranslate, pumpStop, streamRef, queue),
                "stream-pump" + (StringUtils.hasText(passId) ? "-" + passId : ""));
        pump.setDaemon(true);
        pump.start();

        long deadline = idleMillis > 0 ? System.currentTimeMillis() + idleMillis : 0;
        AIResponse lastRes = null;

        // token 用量：由携带 usage 的响应帧不断刷新，取整轮最后一次有效值
        TokenUsage usage = null;

        // 流正常走完（最后一个 chunk finished=true）才合成整轮完整音频；
        // 中断/流早断/出错时不做（避免把半截回复的语音塞进消息）
        boolean streamCompleted = false;
        try {
            while (true){
                if (token.isCancelled()) {
                    break; // 用户中断：TTS 收尾统一走 finally 的 cancelTTS
                }

                StreamEvent event = waitEvent(queue, idleMillis, deadline, adapterName);
                if (event.cancelled()) {
                    break; // 取消唤醒事件：作用同上，用于打破 waitEvent 的阻塞等待
                }
                if (event.error() != null) {
                    // 泵线程建连/读取失败，抛给调用方（与旧的同步抛错语义一致）
                    throw new RuntimeException(event.error());
                }
                if (event.line() == null) {
                    break; // 流正常结束
                }
                String line = normalizeSseLine(event.line());
                if (line == null) {
                    continue; // 空行/注释行/事件类型行/空 keepalive/流末哨兵，均非有效数据
                }
                AIResponse response = objectMapper.readValue(line, adapter.getTargetRespCls());
                lastRes = response;

                // 重置空闲计时
                if (idleMillis > 0) {
                    deadline = System.currentTimeMillis() + idleMillis;
                }

                // 处理可能的工具调用
                adapter.collectChunk(response);

                // 收集 token 用量（各协议响应实现 UsageSource；无 usage 的帧返回 null，不动已有值）
                if (response instanceof UsageSource usageSource) {
                    TokenUsage frameUsage = usageSource.toTokenUsage();
                    if (frameUsage != null) {
                        // 按字段合并而非整体覆盖：用量常分帧给出——Anthropic 的 message_start 给输入，
                        // message_delta 只给输出，直接覆盖会把输入丢成 null
                        usage = usage == null ? frameUsage : usage.merge(frameUsage);
                    }
                }

                // 文本先行推给调用方，之后非阻塞喂给 TTS 异步队列（纯内存断句，不阻塞吐字）
                AIResponse converted = adapter.convertToMaster(response);
                if (inTranslate != null) {
                    inTranslate.onTranslate(converted);
                }

                if (ttsSession != null) {
                    String speakableChunk = ttsAble.extractTTSText(response);
                    if (StringUtils.hasText(speakableChunk)) {
                        ttsSession.feed(speakableChunk);
                    }
                }

                boolean finished = adapter.finished(response);
                if (finished) {
                    streamCompleted = true;
                    // OpenAI 兼容流式把 usage 放在 finish 帧之后的独立尾帧里：短暂排空队列尽力取到。
                    // 已经在 finish 帧拿到用量的协议（如 Gemini）无需排空。
                    if (safeStream && usage == null) {
                        TokenUsage drained = drainUsage(queue, adapter);
                        if (drained != null) {
                            usage = drained;
                        }
                    }
                    break;
                }
            }
            // 整轮完整音频：冲刷尾部并直接取流式已累积拼接好的整轮字节（零二次合成请求）
            String fullAudio = ttsSession != null && streamCompleted ? ttsSession.finishAndGetFullAudio() : null;

            // 流意外结束或中断，回传已收集的内容
            if (onComplete != null) {
                AIResponse lastConverted = lastRes != null ? adapter.convertToMaster(lastRes) : null;

                TranslateResult result = new TranslateResult(
                        adapter.getReasoning(),
                        adapter.getContent(),
                        adapter.getToolCalls(),
                        adapter.getReasoningSignature(),
                        fullAudio,
                        usage
                );
                onComplete.onComplete(result, lastConverted);
            }
            // 返回是否有工具调用
            return !CollectionUtils.isEmpty(adapter.getToolCalls());
        } finally {
            // 结束/中断/超时都通知泵线程停止并尽力关闭底层流，Stream.close() 会取消订阅
            // 释放连接与 JDK HttpClient 的 Direct ByteBuffer
            stopPump(pumpStop, streamRef, pump);
            // TTS 兜底收尾：正常路径已在 finishAndGetFullAudio 排空；
            // 中断/异常/流早断路径靠它立刻清空队列并打断在途合成。幂等，无副作用
            if (ttsSession != null) {
                ttsSession.cancel();
            }
            token.offCancel(wakeup);
            // 只有顶层注销注册表与线程上下文；子调用继承的是父令牌，动它会误伤父链路
            if (cancelOwner) {
                cancelRegistry.end(passId, token);
                ChatCancelContext.unbind();
            }
        }
    }

    /**
     * 把一行原始 SSE 数据规整为可直接交给 Jackson 的 JSON 文本，返回 null 表示这行应跳过。
     * 收流主循环与用量尾帧排空共用本方法，SSE 协议规则只此一份。
     * <p>
     * 跳过：空行、以 {@code :} 开头的注释行、Anthropic 的 {@code event:} 事件类型行、
     * 剥掉 {@code data:} 前缀后为空的空 keepalive、以及 Chat Completions 的流末哨兵 {@code [DONE]}
     * （它不是 JSON，不跳过会在解析时抛异常，异常逃出调用方后已收集的内容会连同整轮一起丢掉）。
     * <p>
     * {@code data:} 冒号后的空格按 SSE 规范可省略，两种写法都认 —— 只认带空格的写法时，
     * 无空格网关的 {@code data:{...}} 会带着前缀交给 Jackson 并解析失败。
     */
    private static String normalizeSseLine(String line) {
        if (!StringUtils.hasText(line) || line.equals("\n")) {
            return null;
        }
        if (line.startsWith(":") || line.startsWith("event:")) {
            return null;
        }
        if (line.startsWith("data:")) {
            line = line.substring("data:".length()).stripLeading();
        }
        if (!StringUtils.hasText(line)) {
            return null;
        }
        if ("[DONE]".equals(line)) {
            return null;
        }
        return line;
    }

    /**
     * 从队列取下一个事件。启用空闲超时时等待不会超过剩余时限，超时抛出
     * {@link StreamIdleTimeoutException}；关闭保护（idleMillis <= 0）时无限等待，与旧行为一致。
     */
    private static StreamEvent waitEvent(BlockingQueue<StreamEvent> queue, long idleMillis, long deadline, String adapterName)
            throws InterruptedException, StreamIdleTimeoutException {
        if (idleMillis <= 0) {
            return queue.take();
        }
        long remain = deadline - System.currentTimeMillis();
        if (remain <= 0) {
            throw new StreamIdleTimeoutException((int) (idleMillis / 1000), adapterName);
        }
        StreamEvent event = queue.poll(remain, TimeUnit.MILLISECONDS);
        if (event == null) {
            throw new StreamIdleTimeoutException((int) (idleMillis / 1000), adapterName);
        }
        return event;
    }

    /**
     * finish 帧之后短暂排空队列，捕获 OpenAI include_usage 的独立用量尾帧。
     * 只解析、只取用量，不推送、不影响正文；超时/流结束/解析失败都返回 null。
     */
    private TokenUsage drainUsage(BlockingQueue<StreamEvent> queue, AIAdapter adapter) {
        long deadline = System.currentTimeMillis() + USAGE_DRAIN_GRACE_MILLIS;
        while (true) {
            long remain = deadline - System.currentTimeMillis();
            if (remain <= 0) {
                return null;
            }
            StreamEvent event;
            try {
                event = queue.poll(remain, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            }
            // 超时 / 泵线程错误 / 流已结束：都停止排空
            if (event == null || event.error() != null || event.line() == null) {
                return null;
            }
            String line = normalizeSseLine(event.line());
            if (line == null) {
                continue;
            }
            try {
                AIResponse response = objectMapper.readValue(line, adapter.getTargetRespCls());
                if (response instanceof UsageSource usageSource) {
                    TokenUsage usage = usageSource.toTokenUsage();
                    if (usage != null) {
                        return usage;
                    }
                }
            } catch (Exception ignored) {
                // 尾帧解析失败不影响正文
            }
        }
    }

    /**
     * 触发请求状态 hook。hook 由调用方实现（如推送 WS 状态信号），其异常不应影响本轮收流，只记录。
     */
    private static void notifyHook(Runnable hook) {
        if (hook == null) {
            return;
        }
        try {
            hook.run();
        } catch (Exception e) {
            log.warn("请求状态 hook 执行失败: {}", e.getMessage());
        }
    }

    /**
     * 泵线程主循环：负责建连与读取底层流，把原始行推给主线程解析。流耗尽时投递结束事件；
     * 异常时投递错误事件（除非连接已被主线程放弃）。
     */
    private static void pumpLines(AIAdapter adapter, AIRequest request, InTranslateCallback inTranslate,
                                  AtomicBoolean pumpStop, AtomicReference<Stream<String>> streamRef,
                                  BlockingQueue<StreamEvent> queue) {
        try {
            Stream<String> lines = adapter.connect(request);
            streamRef.set(lines);
            // 连接已建立（响应头已到）、第一条消息推给主线程之前：通知调用方「思考中」。
            // 必须早于第一次 queue.put，否则主线程会先拿到首帧，状态反而晚于内容到达
            notifyHook(inTranslate != null ? inTranslate::onRequestThinking : null);
            try (lines) {
                Iterator<String> it = lines.iterator();
                while (!pumpStop.get() && it.hasNext()) {
                    queue.put(StreamEvent.ofLine(it.next()));
                }
            }
            // 正常耗尽：通知主线程结束（泵已停止则主线程已离开，无需投递）
            if (!pumpStop.get()) {
                queue.put(StreamEvent.ofEnd());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Throwable t) {
            // 建连失败或读取中断（如连接被服务端掐断），尽力投递错误事件
            if (!pumpStop.get() && !queue.offer(StreamEvent.ofError(t))) {
                log.error("Failed to offer error event to queue", t);
            }
        }
    }

    /**
     * 通知泵线程停止并尽力关闭底层流。泵线程是守护线程：即使对端静默到连中断都无法唤醒它
     * （极端情况，如 connect 阶段就挂死），最多泄漏一个线程，不会拖住聊天线程池。
     */
    private static void stopPump(AtomicBoolean pumpStop, AtomicReference<Stream<String>> streamRef, Thread pump) {
        pumpStop.set(true);
        Stream<String> lines = streamRef.get();
        if (lines != null) {
            lines.close();
        }
        pump.interrupt();
    }

    /**
     * 泵线程与主线程之间的传输单元：line 为一行原始数据；error 为建连/读取异常；
     * 两者皆空表示流正常结束；cancelled 为取消唤醒标记（由令牌的唤醒动作投递）。
     */
    private record StreamEvent(String line, Throwable error, boolean cancelled) {

        static StreamEvent ofLine(String line) {
            return new StreamEvent(line, null, false);
        }

        static StreamEvent ofError(Throwable error) {
            return new StreamEvent(null, error, false);
        }

        static StreamEvent ofEnd() {
            return new StreamEvent(null, null, false);
        }

        /** 取消唤醒事件：用于立即打破收流循环在队列上的阻塞等待 */
        static StreamEvent ofCancel() {
            return new StreamEvent(null, null, true);
        }
    }


    /**
     * 翻译数据，根据 stream 参数选择流式或非流式适配器。
     * 顺序为 inTranslate -> complete -> functionCall
     * @param stopId 中断标识（用于流式中断控制）
     * @param adapterName 适配器名称
     * @param request 请求体
     * @param stream 是否使用流式处理
     * @param inTranslate 翻译过程，参数为翻译后的数据
     * @param onComplete 传输完成，参数是工具调用列表
     */
    @Deprecated
    public void translate(String stopId, String adapterName, AIRequest request,
                          Boolean stream,
                          InTranslateCallback inTranslate,
                          CompleteCallback onComplete) throws Exception {
        translate(new TranslateData(stopId, adapterName, request),
                new TranslateHandler(inTranslate, onComplete),
                new TranslateOption().setStream(stream));
    }

    @Deprecated
    public void translate(String adapterName, AIRequest request, Boolean stream,
                          InTranslateCallback inTranslate,
                          CompleteCallback onComplete) throws Exception {
        translate(new TranslateData("", adapterName, request),
                new TranslateHandler(inTranslate, onComplete),
                new TranslateOption().setStream(stream));
    }

    public interface CompleteCallback {
        void onComplete(TranslateResult result, AIResponse lastRes);
    }

    /**
     * 翻译完成后承载所有结果的记录，避免接口膨胀。
     * 新增字段时只需加在这里，调用方零改动。
     *
     * @param audioBase64 整轮完整音频（mp3 base64，enableTTS 且合成成功时非空；
     *                    供调用方入库，如塞进 assistant 消息的 extension）
     * @param usage       整轮 token 用量（协议提供时非空；供调用方入库）
     */
    public record TranslateResult(
        String reasoning,
        String content,
        List<AIAdapter.ToolCall> toolCalls,
        String reasoningSignature,
        String audioBase64,
        TokenUsage usage
    ) {}

    public interface InTranslateCallback {
        void onTranslate(AIResponse response);

        /**
         * 请求状态 hook：本轮即将向模型建连（connect 之前）触发，供调用方展示「连接中」。
         * 在 translate 的调用线程上触发，先于本轮任何内容帧，与帧的先后顺序天然确定。
         * 默认 no-op；由持有输出通道（如 WebSocket 会话）的调用方覆写决定怎么推。
         */
        default void onRequestConnecting() {
        }

        /**
         * 请求状态 hook：连接已建立（connect 返回、响应头已到）、第一条消息交还调用方之前触发，
         * 供调用方把「连接中」切换为「思考中」。
         * 注意：建连发生在收流泵线程内，故本回调也在泵线程上执行，但一定早于首个内容帧。
         * 默认 no-op；由持有输出通道（如 WebSocket 会话）的调用方覆写决定怎么推。
         */
        default void onRequestThinking() {
        }

        /**
         * 朗读音频回调，与 {@link #onTranslate} 同节奏逐句触发（配合 enableTTS 使用）。
         * 参数为一句可朗读文本合成出的音频 mp3 base64（格式见 engine.tts.format）。
         * 默认 no-op；由持有输出通道（如 WebSocket 会话）的调用方覆写决定怎么推。
         */
        default void onTTSAudio(String audioBase64) {
        }
    }
}
