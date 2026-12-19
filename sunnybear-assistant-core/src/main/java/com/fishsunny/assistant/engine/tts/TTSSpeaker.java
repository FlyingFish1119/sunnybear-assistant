package com.fishsunny.assistant.engine.tts;

/*
 * @Usage TTS 句子合成器：纯文本进、洗净的可朗读句子与音频字节出，协议无关。
 *       断句与 Markdown 清洗状态随实例存在，每 AI 回合一个实例。
 *       核心能力：
 *       1. 行感知流式 Markdown 清洗：支持跨 chunk 拆断围栏、任意长度反引号/波浪线嵌套围栏、
 *          缩进/引用块内围栏（跳过代码块并提示「这里略过一段代码。」）、块级公式、表格、分割线；
 *          有序列表（1. 2. 3.）转自然口语（「第一，」「第二，」），剥离无序符号/标题/引用/加粗/链接 URL 等杂音。
 *       2. 两段式断句节奏：首句遇强标点即出声抢低延迟；后续句适度攒字合并短行，连贯自然且减少请求数。
 *       3. MP3 / WAV 整轮字节累积：流式逐句合成时顺手攒齐整轮原始字节（MP3 续段自动剥离 ID3v2 头），
 *          流结束直接输出整轮完整音频，省去二次全量合成的费用与尾延迟。
 *
 * @Project sunnybear-assistant-core
 * @Author FlyingFish-SunnyBear
 * @Date 2026/9/10
 */

import lombok.extern.slf4j.Slf4j;
import org.springframework.util.StringUtils;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Slf4j
public class TTSSpeaker {

    /** 强句末标点：天然构成完整语义边界 */
    private static final String STRONG_TERMINATORS = "。！？!?；;";
    /** 吞并到句尾的连续标点与右括号/引号，避免下一句以孤立右引号开头 */
    private static final String TRAILING_CLOSERS = "。！？!?；;…\"'”’）)」』》】";
    /** 无终止符时的软断点：攒超 MAX_SENTENCE_CHARS 时优先在此切 */
    private static final String SOFT_BREAKS = "，,、：: ";

    /** 首句遇到换行时至少攒够的有效字数（避免孤立短标题/空行碎切） */
    private static final int FIRST_NEWLINE_MIN_CHARS = 10;
    /** 后续句遇强标点时至少攒够的有效字数（首句播着的时候从容攒长句，更连贯） */
    private static final int SUBSEQUENT_MIN_CHARS = 20;
    /** 后续句遇换行时至少攒够的有效字数 */
    private static final int SUBSEQUENT_NEWLINE_MIN_CHARS = 30;
    /** 单次合成文本上限：防止无标点长句憋着不出声 */
    private static final int MAX_SENTENCE_CHARS = 120;

    /** 代码围栏跳过时的语音提示 */
    static final String CODE_BLOCK_SKIP_HINT = "这里略过一段代码。";

    private static final String[] CN_DIGITS = {"零", "一", "二", "三", "四", "五", "六", "七", "八", "九"};

    // 行内 Markdown 清洗正则（按句执行，避免流式跨 chunk 拆断导致漏洗）
    private static final Pattern MD_IMAGE = Pattern.compile("!\\[[^\\]]*]\\([^)]*\\)");
    private static final Pattern MD_LINK = Pattern.compile("\\[([^\\]]+)]\\([^)]*\\)");
    private static final Pattern BARE_URL = Pattern.compile("https?://[^\\s\\u4e00-\\u9fa5，。！？、；：（）【】《》\"']+");
    private static final Pattern INLINE_CODE = Pattern.compile("`([^`\\n]+)`");
    private static final Pattern CODE_NOISE_CHARS = Pattern.compile("[/\\\\={};()<>]|->|::");
    private static final Pattern INLINE_ITALIC_STAR = Pattern.compile("(?<!\\w)\\*([^*\\n]+?)\\*(?!\\w)");
    private static final Pattern HTML_BR = Pattern.compile("<br\\s*/?>", Pattern.CASE_INSENSITIVE);
    private static final Pattern HTML_TAG = Pattern.compile("</?[a-zA-Z][a-zA-Z0-9]*(?:\\s[^>]*)?/?>");
    private static final Pattern MULTI_SPACE = Pattern.compile("[ \\t]{2,}");

    private final TTSClient ttsClient;
    private final String audioFormat;

    /** 待断句正文缓冲（已剔除围栏/表格/公式等块级不可读区域） */
    private final StringBuilder pending = new StringBuilder();
    /** 行首试探缓冲（判断围栏、列表、标题、表格、分割线、公式块） */
    private final StringBuilder lineBuf = new StringBuilder();

    /** 正在代码围栏内 */
    private boolean inFence = false;
    /** 当前围栏符号（'`' 或 '~'）与开启长度（关闭需同符号且长度 >= fenceLen） */
    private char fenceChar = 0;
    private int fenceLen = 0;
    /** 正在块级公式（$$...$$）内 */
    private boolean inMathBlock = false;
    /** 当前行已确定跳过剩余字符（如开围栏后的语言名、表格行） */
    private boolean skipRestOfLine = false;
    /** 当前行已确定是普通正文，直接写入 pending 直到换行 */
    private boolean lineCommitted = false;

    /** 本轮已切出待合成的句子数（用于区分首句快、后续稳） */
    private int emittedSentences = 0;
    /** 刚进入代码围栏时置为 true：立即把「这里略过一段代码。」连同前导短句放出，避免写长代码期间一直憋不出声 */
    private boolean urgentFlush = false;

    /** 本轮流式已合成音频的原始字节累积（结束直接拼成整轮音频，免二次调用） */
    private final ByteArrayOutputStream fullAudioBuffer = new ByteArrayOutputStream();
    /** 已成功写入 fullAudioBuffer 的分段数 */
    private int audioSegmentCount = 0;

    private volatile boolean cancelled = false;

    public TTSSpeaker(TTSClient ttsClient) {
        this.ttsClient = ttsClient;
        this.audioFormat = (ttsClient != null && ttsClient.getSettings() != null
                && StringUtils.hasText(ttsClient.getSettings().getFormat()))
                ? ttsClient.getSettings().getFormat().trim().toLowerCase()
                : "mp3";
    }

    // ------------------------------------------------------------------
    // 纯文本流式清洗与断句（无网络 IO，可供异步队列在收流线程极速调用）
    // ------------------------------------------------------------------

    /**
     * 喂入一段流式正文，执行 Markdown 清洗与两段式断句，返回本次就绪的可朗读句子列表。
     */
    public List<String> feed(String text) {
        if (cancelled || !StringUtils.hasText(text)) {
            return List.of();
        }
        scan(text);
        return extractReadySentences(false);
    }

    /**
     * 流结束冲刷：结算残留行缓冲与全部待读文本，返回尾部可朗读句子列表。
     */
    public List<String> flushSentences() {
        if (cancelled) {
            return List.of();
        }
        finishCurrentLineAtEof();
        return extractReadySentences(true);
    }

    // ------------------------------------------------------------------
    // 单句合成与整轮音频累积
    // ------------------------------------------------------------------

    /**
     * 合成单条已清洗的句子：同步调用 TTSClient，把原始字节累积进整轮缓冲，返回该句的 Base64。
     * 失败或已取消时返回 null（不中断整轮朗读）。
     */
    public String speakSentence(String speakable) {
        if (cancelled || ttsClient == null || !StringUtils.hasText(speakable)) {
            return null;
        }
        byte[] bytes = synthesizeBytes(speakable);
        if (bytes == null || bytes.length == 0 || cancelled) {
            return null;
        }
        synchronized (fullAudioBuffer) {
            appendAudioBytes(fullAudioBuffer, bytes, audioFormat, audioSegmentCount > 0);
            audioSegmentCount++;
        }
        return Base64.getEncoder().encodeToString(bytes);
    }

    /**
     * 获取本轮已合成累积的整轮完整音频（Base64），零额外 API 调用。
     * 未合成过任何句子或已取消时返回 null。
     */
    public String getFullAudioBase64() {
        if (cancelled) {
            return null;
        }
        synchronized (fullAudioBuffer) {
            if (fullAudioBuffer.size() == 0) {
                return null;
            }
            byte[] merged = fullAudioBuffer.toByteArray();
            if ("wav".equals(audioFormat) && audioSegmentCount > 1) {
                merged = fixWavHeaderLengths(merged);
            }
            return Base64.getEncoder().encodeToString(merged);
        }
    }

    // ------------------------------------------------------------------
    // 同步便捷入口（适合单测或同步调用方直接驱动）
    // ------------------------------------------------------------------

    /**
     * 同步喂入文本并合成所有就绪句子；多句时按原始字节安全拼接后返回单个 Base64。
     */
    public String feedText(String text) {
        List<String> sentences = feed(text);
        return speakAllMerged(sentences);
    }

    /**
     * 同步冲刷尾部剩余文本并合成返回；缓冲为空返回 null。
     */
    public String flush() {
        List<String> sentences = flushSentences();
        return speakAllMerged(sentences);
    }

    /** 中断/异常：丢弃所有缓冲，不再合成。幂等 */
    public void cancel() {
        cancelled = true;
        pending.setLength(0);
        lineBuf.setLength(0);
        synchronized (fullAudioBuffer) {
            fullAudioBuffer.reset();
            audioSegmentCount = 0;
        }
    }

    // ------------------------------------------------------------------
    // 静态工具：复用同一套状态机，保证流式与整段口径完全一致
    // ------------------------------------------------------------------

    /**
     * 从完整文本中清洗出可读正文（复用同一套流式状态机与行内清洗规则）。
     *
     * @return 可读正文；无可读内容返回 null
     */
    public static String filterSpeakableText(String raw) {
        if (!StringUtils.hasText(raw)) {
            return null;
        }
        TTSSpeaker filter = new TTSSpeaker(null);
        filter.scan(raw);
        filter.finishCurrentLineAtEof();
        String cleaned = cleanInlineMarkdown(filter.pending.toString());
        return hasSpeakableContent(cleaned) ? cleaned : null;
    }

    /**
     * 整段文本清洗后一次性合成，返回 Base64（仅作未走流式时的兜底）。
     */
    public static String synthesizeSpeakable(TTSClient ttsClient, String rawText) {
        if (ttsClient == null) {
            return null;
        }
        String speakable = filterSpeakableText(rawText);
        if (speakable == null) {
            return null;
        }
        try {
            byte[] bytes = ttsClient.synthesize(speakable);
            return (bytes != null && bytes.length > 0) ? Base64.getEncoder().encodeToString(bytes) : null;
        } catch (Exception e) {
            log.warn("TTS full synth failed: {}", e.getMessage());
            return null;
        }
    }

    // ------------------------------------------------------------------
    // 行感知流式 Markdown 状态机
    // ------------------------------------------------------------------

    private void scan(String text) {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '\r') {
                continue;
            }
            if (skipRestOfLine) {
                if (c == '\n') {
                    skipRestOfLine = false;
                }
                continue;
            }
            if (inFence) {
                if (c == '\n') {
                    if (isFenceCloseLine(lineBuf.toString())) {
                        inFence = false;
                        fenceChar = 0;
                        fenceLen = 0;
                    }
                    lineBuf.setLength(0);
                } else {
                    lineBuf.append(c);
                }
                continue;
            }
            if (inMathBlock) {
                if (c == '\n') {
                    String rest = stripQuoteAndIndent(lineBuf.toString()).trim();
                    if (rest.startsWith("$$") || rest.endsWith("$$")) {
                        inMathBlock = false;
                    }
                    lineBuf.setLength(0);
                } else {
                    lineBuf.append(c);
                }
                continue;
            }
            if (lineCommitted) {
                if (c == '\n') {
                    appendNewlineIfNeeded();
                    lineCommitted = false;
                } else {
                    pending.append(c);
                }
                continue;
            }
            // 行首试探阶段
            if (c == '\n') {
                resolveLinePrefix(true);
            } else {
                lineBuf.append(c);
                resolveLinePrefix(false);
            }
        }
    }

    /** 流结束时结算尚未换行的行首试探缓冲 */
    private void finishCurrentLineAtEof() {
        if (inFence || inMathBlock || skipRestOfLine) {
            lineBuf.setLength(0);
            return;
        }
        if (!lineCommitted && !lineBuf.isEmpty()) {
            resolveLinePrefix(true);
        }
    }

    /**
     * 判定当前行首试探缓冲属于哪种 Markdown 块/行首语法。
     * 一旦能够确定就立刻提交（正文直通 pending，非正文进入对应块状态），绝不无谓憋字。
     */
    private void resolveLinePrefix(boolean lineEnded) {
        String raw = lineBuf.toString();
        String rest = stripQuoteAndIndent(raw);

        // 1. 纯空白或仅引用符号
        if (rest.isEmpty()) {
            if (lineEnded) {
                appendNewlineIfNeeded();
                lineBuf.setLength(0);
            }
            return;
        }

        char first = rest.charAt(0);

        // 2. 代码围栏（``` 或 ~~~，支持任意长度 >= 3、跨 chunk 拆断、缩进/引用内围栏）
        if (first == '`' || first == '~') {
            int run = countLeading(rest, first);
            if (run == rest.length()) {
                if (!lineEnded && run < 16) {
                    return; // 继续等，确认是 1/2/3/4... 个围栏符
                }
                if (run >= 3) {
                    enterFence(first, run, lineEnded);
                } else {
                    commitProse(rest, lineEnded);
                }
                return;
            }
            if (run >= 3) {
                // 反引号围栏的 info string 内若再出现反引号，按行内代码处理而非围栏
                if (first == '`' && rest.indexOf('`', run) >= 0) {
                    commitProse(rest, lineEnded);
                } else {
                    enterFence(first, run, lineEnded);
                }
            } else {
                commitProse(rest, lineEnded);
            }
            return;
        }

        // 3. 块级公式（$$）
        if (first == '$') {
            if (rest.equals("$") && !lineEnded) {
                return;
            }
            if (rest.startsWith("$$")) {
                if (!lineEnded) {
                    return; // 等整行结束，区分单行 $$x$$ 与多行块
                }
                String trimmed = rest.trim();
                if (!(trimmed.length() >= 4 && trimmed.endsWith("$$"))) {
                    inMathBlock = true;
                }
                lineBuf.setLength(0);
                return;
            }
            commitProse(rest, lineEnded);
            return;
        }

        // 4. 表格行（| ... | 或 |---|---|）
        if (first == '|') {
            skipRestOfLine = !lineEnded;
            lineBuf.setLength(0);
            return;
        }

        // 5. 标题（# ～ ###### 后跟空格）
        if (first == '#') {
            int hashes = countLeading(rest, '#');
            if (hashes == rest.length() && hashes <= 6 && !lineEnded) {
                return;
            }
            if (hashes >= 1 && hashes <= 6 && hashes < rest.length() && isHorizontalSpace(rest.charAt(hashes))) {
                String body = stripLeadingHorizontalSpaces(rest.substring(hashes));
                commitProse(body, lineEnded);
                return;
            }
            commitProse(rest, lineEnded);
            return;
        }

        // 6. 无序列表 + 号
        if (first == '+') {
            if (rest.length() == 1 && !lineEnded) {
                return;
            }
            if (rest.length() >= 2 && isHorizontalSpace(rest.charAt(1))) {
                commitProse(stripLeadingHorizontalSpaces(rest.substring(1)), lineEnded);
                return;
            }
            commitProse(rest, lineEnded);
            return;
        }

        // 7. 水平分割线（--- / *** / ___）或无序列表（- / *，含任务复选框 [ ] / [x]）
        if (first == '-' || first == '*' || first == '_') {
            if (isOnlySymbolAndSpace(rest, first)) {
                if (!lineEnded) {
                    return; // 继续等，分辨 --- 分割线、- 列表、**加粗**
                }
                int symCount = countChar(rest, first);
                if (symCount >= 3) {
                    // 纯水平分割线，整行丢弃
                    lineBuf.setLength(0);
                    return;
                }
                commitProse(rest, true);
                return;
            }
            if ((first == '-' || first == '*') && rest.length() >= 2 && isHorizontalSpace(rest.charAt(1))) {
                String afterBullet = stripLeadingHorizontalSpaces(rest.substring(1));
                // 识别任务列表前缀 [ ] / [x] / [X]
                if (afterBullet.startsWith("[")) {
                    if (!lineEnded && isIncompleteTaskCheckbox(afterBullet)) {
                        return;
                    }
                    afterBullet = stripTaskCheckbox(afterBullet);
                }
                commitProse(afterBullet, lineEnded);
                return;
            }
            commitProse(rest, lineEnded);
            return;
        }

        // 8. 有序列表（1. / 2. / 3) → 转为「第一，」「第二，」「第三，」）
        if (first >= '0' && first <= '9') {
            int digits = countLeadingDigits(rest);
            if (digits == rest.length()) {
                if (digits <= 3 && !lineEnded) {
                    return;
                }
                commitProse(rest, lineEnded);
                return;
            }
            if (digits <= 3) {
                char sep = rest.charAt(digits);
                if (sep == '.' || sep == ')') {
                    if (digits + 1 == rest.length() && !lineEnded) {
                        return; // 多等一个字符，避免把 3.14 当有序列表
                    }
                    boolean boundary = (digits + 1 == rest.length()) || isHorizontalSpace(rest.charAt(digits + 1));
                    if (boundary) {
                        int num = Integer.parseInt(rest.substring(0, digits));
                        if (num >= 1 && num <= 99) {
                            String afterNum = digits + 1 < rest.length()
                                    ? stripLeadingHorizontalSpaces(rest.substring(digits + 1))
                                    : "";
                            appendNewlineIfNeeded();
                            pending.append(toChineseOrdinal(num)).append('，');
                            if (!afterNum.isEmpty()) {
                                pending.append(afterNum);
                            }
                            // 仅 "1.\n" 这种序号独占一行的情况不追加换行，让「第一，」直接粘住下一行正文
                            if (lineEnded && !afterNum.isEmpty()) {
                                appendNewlineIfNeeded();
                            }
                            lineCommitted = !lineEnded;
                            lineBuf.setLength(0);
                            return;
                        }
                    }
                }
            }
            commitProse(rest, lineEnded);
            return;
        }

        // 9. 其他任意普通正文开头：立刻直通，零等待
        commitProse(rest, lineEnded);
    }

    private void enterFence(char ch, int len, boolean lineEnded) {
        inFence = true;
        fenceChar = ch;
        fenceLen = len;
        skipRestOfLine = !lineEnded;
        lineBuf.setLength(0);
        // 跳过代码块时注入自然语音提示，并允许立刻出声（不等写完几十行代码）
        appendNewlineIfNeeded();
        pending.append(CODE_BLOCK_SKIP_HINT).append('\n');
        urgentFlush = true;
    }

    private boolean isFenceCloseLine(String rawLine) {
        String rest = stripQuoteAndIndent(rawLine);
        int run = countLeading(rest, fenceChar);
        if (run < fenceLen) {
            return false;
        }
        // 关闭围栏符后只能有空白
        for (int i = run; i < rest.length(); i++) {
            if (!isHorizontalSpace(rest.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    private void commitProse(String prose, boolean lineEnded) {
        if (!prose.isEmpty()) {
            pending.append(prose);
        }
        if (lineEnded) {
            appendNewlineIfNeeded();
            lineCommitted = false;
        } else {
            lineCommitted = true;
        }
        lineBuf.setLength(0);
    }

    private void appendNewlineIfNeeded() {
        if (!pending.isEmpty() && pending.charAt(pending.length() - 1) != '\n') {
            pending.append('\n');
        }
    }

    // ------------------------------------------------------------------
    // 两段式断句与行内清洗
    // ------------------------------------------------------------------

    /**
     * 从 pending 中切出所有就绪句子（循环切干净，不积压）。
     * flushAll=true 时冲刷全部剩余文本（超长时仍按 MAX_SENTENCE_CHARS 切段）。
     */
    private List<String> extractReadySentences(boolean flushAll) {
        List<String> result = new ArrayList<>();
        while (!cancelled && StringUtils.hasText(pending)) {
            int cut = findCutPosition(flushAll);
            if (cut <= 0) {
                break;
            }
            String rawSlice = pending.substring(0, cut);
            pending.delete(0, cut);
            String cleaned = cleanInlineMarkdown(rawSlice);
            if (hasSpeakableContent(cleaned)) {
                result.add(cleaned);
                emittedSentences++;
            }
            if (urgentFlush && !StringUtils.hasText(pending)) {
                urgentFlush = false;
            }
        }
        if (flushAll) {
            pending.setLength(0);
            urgentFlush = false;
        }
        return result;
    }

    /**
     * 查找下一次切分点：
     * - 首句（emittedSentences == 0）或刚进入代码块（urgentFlush）：遇强标点立刻出句；
     * - 后续句：遇强标点需满 SUBSEQUENT_MIN_CHARS；遇换行需满 SUBSEQUENT_NEWLINE_MIN_CHARS；
     * - 任一时候超 MAX_SENTENCE_CHARS：优先在软断点切，否则硬切；
     * - 处于行内代码 `...` 或链接 URL ](...) 内部时跳过标点，避免劈断 URL。
     */
    private int findCutPosition(boolean flushAll) {
        boolean isFirst = (emittedSentences == 0);
        int strongMin = (isFirst || urgentFlush) ? 1 : SUBSEQUENT_MIN_CHARS;
        int newlineMin = isFirst ? FIRST_NEWLINE_MIN_CHARS : SUBSEQUENT_NEWLINE_MIN_CHARS;

        int effectiveChars = 0;
        boolean inInlineCode = false;
        boolean inLinkUrl = false;

        int len = pending.length();
        for (int i = 0; i < len; i++) {
            char c = pending.charAt(i);
            if (c == '`') {
                inInlineCode = !inInlineCode;
                continue;
            }
            if (!inInlineCode) {
                if (c == '(' && i > 0 && pending.charAt(i - 1) == ']') {
                    inLinkUrl = true;
                    continue;
                }
                if (inLinkUrl) {
                    if (c == ')' || c == '\n') {
                        inLinkUrl = false;
                    }
                    continue;
                }
            }
            if (Character.isLetterOrDigit(c)) {
                effectiveChars++;
            }
            if (inInlineCode) {
                continue;
            }

            if (STRONG_TERMINATORS.indexOf(c) >= 0 && effectiveChars >= strongMin) {
                return consumeTrailingClosers(i + 1);
            }
            if (c == '\n' && effectiveChars >= newlineMin) {
                return i + 1;
            }
        }

        // 未命中自然断点，但长度超上限：按软断点或硬切
        if (len >= MAX_SENTENCE_CHARS) {
            int limit = Math.min(len, MAX_SENTENCE_CHARS);
            for (int i = limit - 1; i >= 0; i--) {
                char c = pending.charAt(i);
                if (STRONG_TERMINATORS.indexOf(c) >= 0 || c == '\n') {
                    return consumeTrailingClosers(i + 1);
                }
            }
            for (int i = limit - 1; i >= 0; i--) {
                if (SOFT_BREAKS.indexOf(pending.charAt(i)) >= 0) {
                    return i + 1;
                }
            }
            return limit;
        }

        // 流结束冲刷：剩余不足上限直接整段出
        return flushAll ? len : -1;
    }

    /** 把紧跟在终止符后的连续标点/右引号一并划入本句 */
    private int consumeTrailingClosers(int pos) {
        while (pos < pending.length() && TRAILING_CLOSERS.indexOf(pending.charAt(pos)) >= 0) {
            pos++;
        }
        return pos;
    }

    /** 清洗行内 Markdown 杂音（图片、链接 URL、裸 URL、加粗/斜体/删除线、长行内代码、简单 HTML 标签） */
    static String cleanInlineMarkdown(String text) {
        if (!StringUtils.hasText(text)) {
            return "";
        }
        String s = text;
        s = MD_IMAGE.matcher(s).replaceAll("");
        s = MD_LINK.matcher(s).replaceAll("$1");
        s = BARE_URL.matcher(s).replaceAll("");

        // 行内代码：短标识符去掉反引号自然念出；长路径/带代码符号的直接跳过
        Matcher codeMatcher = INLINE_CODE.matcher(s);
        StringBuilder codeBuf = new StringBuilder();
        while (codeMatcher.find()) {
            String inner = codeMatcher.group(1).trim();
            String replacement = (inner.length() > 24 && CODE_NOISE_CHARS.matcher(inner).find()) ? "" : inner;
            codeMatcher.appendReplacement(codeBuf, Matcher.quoteReplacement(replacement));
        }
        codeMatcher.appendTail(codeBuf);
        s = codeBuf.toString();

        // 剥离成对修饰符
        s = s.replace("***", "")
                .replace("**", "")
                .replace("~~", "")
                .replace("__", "");
        s = INLINE_ITALIC_STAR.matcher(s).replaceAll("$1");

        // 简单 HTML 标签
        s = HTML_BR.matcher(s).replaceAll("，");
        s = HTML_TAG.matcher(s).replaceAll("");

        // 把句内残留换行折为自然停顿，避免 TTS 停顿怪异或念出孤立碎片
        s = normalizeNewlinesForSpeech(s);
        s = MULTI_SPACE.matcher(s).replaceAll(" ").trim();
        return s;
    }

    /** 把合并在同一句里的内部换行折成自然停顿（已有标点则仅留空格，无标点补逗号） */
    private static String normalizeNewlinesForSpeech(String text) {
        StringBuilder out = new StringBuilder(text.length());
        String[] lines = text.split("\n+");
        for (String rawLine : lines) {
            String line = rawLine.trim();
            if (line.isEmpty()) {
                continue;
            }
            if (!out.isEmpty()) {
                char prev = out.charAt(out.length() - 1);
                if (Character.isLetterOrDigit(prev)) {
                    out.append('，');
                } else if (prev != ' ') {
                    out.append(' ');
                }
            }
            out.append(line);
        }
        return out.toString();
    }

    private static boolean hasSpeakableContent(String text) {
        if (!StringUtils.hasText(text)) {
            return false;
        }
        for (int i = 0; i < text.length(); i++) {
            if (Character.isLetterOrDigit(text.charAt(i))) {
                return true;
            }
        }
        return false;
    }

    // ------------------------------------------------------------------
    // 合成与音频字节拼接（MP3 剥离续段 ID3v2 / WAV 合并 data 块）
    // ------------------------------------------------------------------

    private String speakAllMerged(List<String> sentences) {
        if (sentences.isEmpty() || cancelled || ttsClient == null) {
            return null;
        }
        ByteArrayOutputStream batch = new ByteArrayOutputStream();
        int count = 0;
        for (String sentence : sentences) {
            if (cancelled) {
                return null;
            }
            byte[] bytes = synthesizeBytes(sentence);
            if (bytes == null || bytes.length == 0) {
                continue;
            }
            synchronized (fullAudioBuffer) {
                appendAudioBytes(fullAudioBuffer, bytes, audioFormat, audioSegmentCount > 0);
                audioSegmentCount++;
            }
            appendAudioBytes(batch, bytes, audioFormat, count > 0);
            count++;
        }
        if (batch.size() == 0) {
            return null;
        }
        byte[] out = batch.toByteArray();
        if ("wav".equals(audioFormat) && count > 1) {
            out = fixWavHeaderLengths(out);
        }
        return Base64.getEncoder().encodeToString(out);
    }

    private byte[] synthesizeBytes(String speakable) {
        try {
            return ttsClient.synthesize(speakable);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } catch (Exception e) {
            log.warn("TTS synth failed: {}", e.getMessage());
            return null;
        }
    }

    /**
     * 把一段音频原始字节追加进目标流：
     * - 首段原样写入；
     * - 续段为 MP3 时跳过开头可能存在的 ID3v2 标签，保持帧流连续无杂音；
     * - 续段为 WAV 时跳过 RIFF/fmt 头只追加 PCM data 体。
     */
    static void appendAudioBytes(ByteArrayOutputStream target, byte[] chunk, String format, boolean isContinuation) {
        if (chunk == null || chunk.length == 0) {
            return;
        }
        if (!isContinuation) {
            target.write(chunk, 0, chunk.length);
            return;
        }
        if ("wav".equalsIgnoreCase(format)) {
            int dataOffset = findWavDataOffset(chunk);
            if (dataOffset > 0 && dataOffset < chunk.length) {
                target.write(chunk, dataOffset, chunk.length - dataOffset);
                return;
            }
        } else {
            int offset = skipId3v2Header(chunk);
            if (offset < chunk.length) {
                target.write(chunk, offset, chunk.length - offset);
                return;
            }
        }
        target.write(chunk, 0, chunk.length);
    }

    /** 若 MP3 字节以 ID3v2 头开头，返回其之后的音频帧起始偏移；否则返回 0 */
    static int skipId3v2Header(byte[] bytes) {
        if (bytes.length < 10 || bytes[0] != 'I' || bytes[1] != 'D' || bytes[2] != '3') {
            return 0;
        }
        int tagSize = ((bytes[6] & 0x7F) << 21)
                | ((bytes[7] & 0x7F) << 14)
                | ((bytes[8] & 0x7F) << 7)
                | (bytes[9] & 0x7F);
        boolean hasFooter = (bytes[5] & 0x10) != 0;
        int total = 10 + tagSize + (hasFooter ? 10 : 0);
        return (total > 0 && total <= bytes.length) ? total : 0;
    }

    /** 查找标准 RIFF WAV 字节里 "data" 子块正文起始偏移；找不到返回 -1 */
    private static int findWavDataOffset(byte[] wav) {
        if (wav.length < 44 || !asciiEquals(wav, 0, "RIFF") || !asciiEquals(wav, 8, "WAVE")) {
            return -1;
        }
        int pos = 12;
        while (pos + 8 <= wav.length) {
            int chunkSize = readLeInt(wav, pos + 4);
            if (asciiEquals(wav, pos, "data")) {
                return pos + 8;
            }
            if (chunkSize < 0) {
                return -1;
            }
            pos += 8 + chunkSize + (chunkSize & 1);
        }
        return -1;
    }

    /** 合并多段 WAV 后回写 RIFF chunk size 与 data chunk size */
    static byte[] fixWavHeaderLengths(byte[] wav) {
        int dataOffset = findWavDataOffset(wav);
        if (dataOffset < 8) {
            return wav;
        }
        writeLeInt(wav, 4, wav.length - 8);
        writeLeInt(wav, dataOffset - 4, wav.length - dataOffset);
        return wav;
    }

    private static boolean asciiEquals(byte[] buf, int offset, String tag) {
        byte[] t = tag.getBytes(StandardCharsets.US_ASCII);
        if (offset + t.length > buf.length) {
            return false;
        }
        for (int i = 0; i < t.length; i++) {
            if (buf[offset + i] != t[i]) {
                return false;
            }
        }
        return true;
    }

    private static int readLeInt(byte[] b, int o) {
        return (b[o] & 0xFF)
                | ((b[o + 1] & 0xFF) << 8)
                | ((b[o + 2] & 0xFF) << 16)
                | ((b[o + 3] & 0xFF) << 24);
    }

    private static void writeLeInt(byte[] b, int o, int v) {
        b[o] = (byte) (v & 0xFF);
        b[o + 1] = (byte) ((v >>> 8) & 0xFF);
        b[o + 2] = (byte) ((v >>> 16) & 0xFF);
        b[o + 3] = (byte) ((v >>> 24) & 0xFF);
    }

    // ------------------------------------------------------------------
    // 字符串辅助
    // ------------------------------------------------------------------

    /** 1..99 转中文口语序数：「第一」「第二」...「第十」「第十一」...「第九十九」 */
    static String toChineseOrdinal(int n) {
        if (n <= 0 || n > 99) {
            return "第" + n;
        }
        if (n < 10) {
            return "第" + CN_DIGITS[n];
        }
        int tens = n / 10;
        int ones = n % 10;
        StringBuilder sb = new StringBuilder("第");
        if (tens > 1) {
            sb.append(CN_DIGITS[tens]);
        }
        sb.append('十');
        if (ones > 0) {
            sb.append(CN_DIGITS[ones]);
        }
        return sb.toString();
    }

    private static String stripQuoteAndIndent(String raw) {
        int i = 0;
        int len = raw.length();
        while (i < len) {
            while (i < len && isHorizontalSpace(raw.charAt(i))) {
                i++;
            }
            if (i < len && raw.charAt(i) == '>') {
                i++;
                continue;
            }
            break;
        }
        return raw.substring(i);
    }

    private static String stripLeadingHorizontalSpaces(String s) {
        int i = 0;
        while (i < s.length() && isHorizontalSpace(s.charAt(i))) {
            i++;
        }
        return s.substring(i);
    }

    private static boolean isHorizontalSpace(char c) {
        return c == ' ' || c == '\t';
    }

    private static int countLeading(String s, char target) {
        int i = 0;
        while (i < s.length() && s.charAt(i) == target) {
            i++;
        }
        return i;
    }

    private static int countLeadingDigits(String s) {
        int i = 0;
        while (i < s.length() && s.charAt(i) >= '0' && s.charAt(i) <= '9') {
            i++;
        }
        return i;
    }

    private static boolean isOnlySymbolAndSpace(String s, char sym) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c != sym && !isHorizontalSpace(c)) {
                return false;
            }
        }
        return true;
    }

    private static int countChar(String s, char sym) {
        int count = 0;
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) == sym) {
                count++;
            }
        }
        return count;
    }

    private static boolean isIncompleteTaskCheckbox(String s) {
        return s.equals("[")
                || s.equals("[ ") || s.equals("[x") || s.equals("[X")
                || s.equals("[ ]") || s.equals("[x]") || s.equals("[X]");
    }

    private static String stripTaskCheckbox(String s) {
        if (s.length() >= 3 && s.charAt(0) == '[' && s.charAt(2) == ']') {
            char mark = s.charAt(1);
            if (mark == ' ' || mark == 'x' || mark == 'X') {
                if (s.length() == 3) {
                    return "";
                }
                if (isHorizontalSpace(s.charAt(3))) {
                    return stripLeadingHorizontalSpaces(s.substring(3));
                }
            }
        }
        return s;
    }
}
