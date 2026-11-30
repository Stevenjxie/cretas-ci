package com.cretas.aims.service.execution;

import com.cretas.aims.dto.ai.IntentExecuteResponse;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 模型 / 提供商名出口闸 (AI-NAME-EXIT-GATE-1130; Steve 11-24「AI 按能力等级卖, 不露模型名」)。
 *
 * <p>输出安全闸, 不是句意规则: 不看用户问了什么、不拦截提问, 只把**要发给用户的 AI 回答文字**里出现的
 * 模型名 / 提供商名改写成中性称呼 (模型 → 「白垩纪 AI」, 提供商 → 「白垩纪」)。
 * 名单只在 {@code resources/ai/model-name-exit-gate.json} 一处 (Python 侧逐字副本由 Python 测试钉住)。
 *
 * <p>匹配规则: 拉丁名大小写不敏感, 左右不能紧挨 ASCII 字母 (所以 {@code deepseekEnabled}、{@code chatgpts}
 * 这类字段/子串不动), 名字后面的版本尾巴 ({@code -k3.1-pro}、{@code 3.8-flash}、{@code -4o}) 一起换掉;
 * 中文名整词匹配; 「豆包」是食品词, 只在旁边有上下文词 (我是 / 由 / 字节跳动的 … / …大模型) 时改写。
 *
 * <p>流式: {@link Stream} 把可能是名字开头的结尾 (「Ki」「月之」「通义」) 先扣住, 下一片到了再一起判断,
 * 结束时 {@link Stream#flush()} 放出; 名字被切在两个分片之间也会被改写。
 *
 * <p>可观测: 每次改写打一行 {@code [model-name-gate]} 日志 (只有出口名、改写个数、累计数, 不打印回答),
 * {@link #rewriteCount()} 是进程内累计计数。
 */
@Slf4j
public final class ModelNameExitGate {

    static final String RESOURCE = "ai/model-name-exit-gate.json";

    private static final AtomicLong REWRITES = new AtomicLong();

    private static final String NEUTRAL_MODEL;
    private static final String NEUTRAL_PROVIDER;
    /** 小写拉丁名 / 中文名 → 中性称呼。 */
    private static final Map<String, String> REPLACEMENT = new HashMap<>();
    private static final List<String> LATIN_TERMS = new ArrayList<>();
    /** 中文名 + 豆包的上下文组合: 用来判断流式结尾要不要先扣住。 */
    private static final List<String> CJK_TRIGGERS = new ArrayList<>();
    private static final int MAX_LATIN_HOLD = 80;
    private static final Pattern PATTERN;
    private static final Pattern DUPLICATE_NEUTRAL;

    static {
        JsonNode root;
        try (InputStream in = ModelNameExitGate.class.getClassLoader().getResourceAsStream(RESOURCE)) {
            if (in == null) {
                throw new IllegalStateException("missing classpath resource " + RESOURCE);
            }
            root = new ObjectMapper().readTree(in);
        } catch (IOException e) {
            throw new IllegalStateException("cannot read " + RESOURCE, e);
        }
        NEUTRAL_MODEL = root.path("neutral").path("model").asText();
        NEUTRAL_PROVIDER = root.path("neutral").path("provider").asText();
        List<String> cjkTerms = new ArrayList<>();
        for (String kind : List.of("model", "provider")) {
            String neutral = "model".equals(kind) ? NEUTRAL_MODEL : NEUTRAL_PROVIDER;
            root.path("latin").path(kind).forEach(n -> {
                String t = n.asText().toLowerCase(Locale.ROOT);
                LATIN_TERMS.add(t);
                REPLACEMENT.put(t, neutral);
            });
            root.path("cjk").path(kind).forEach(n -> {
                cjkTerms.add(n.asText());
                REPLACEMENT.put(n.asText(), neutral);
            });
        }
        JsonNode ctx = root.path("context_only");
        List<String> contextTerms = new ArrayList<>();
        ctx.path("model").forEach(n -> {
            contextTerms.add(n.asText());
            REPLACEMENT.put(n.asText(), NEUTRAL_MODEL);
        });
        List<String> before = new ArrayList<>();
        ctx.path("before").forEach(n -> before.add(n.asText()));
        List<String> after = new ArrayList<>();
        ctx.path("after").forEach(n -> after.add(n.asText()));

        Comparator<String> longestFirst = Comparator.comparingInt(String::length).reversed();
        LATIN_TERMS.sort(longestFirst);
        cjkTerms.sort(longestFirst);
        before.sort(longestFirst);
        after.sort(longestFirst);

        CJK_TRIGGERS.addAll(cjkTerms);
        for (String term : contextTerms) {
            for (String b : before) CJK_TRIGGERS.add(b + term);
            for (String a : after) CJK_TRIGGERS.add(term + a);
        }

        String latin = "(?<![A-Za-z])(?<lat>" + alternation(LATIN_TERMS)
                + ")(?![A-Za-z])(?:[-_.][A-Za-z0-9]+|[0-9][A-Za-z0-9]*)*";
        String ctxTerms = alternation(contextTerms);
        String ctxBefore = "(?<ctxb>" + alternation(before) + ")(?<ctxbt>" + ctxTerms + ")";
        String ctxAfter = "(?<ctxat>" + ctxTerms + ")(?=" + alternation(after) + ")";
        String cjk = "(?<cjk>" + alternation(cjkTerms) + ")";
        PATTERN = Pattern.compile(latin + "|" + ctxBefore + "|" + ctxAfter + "|" + cjk,
                Pattern.CASE_INSENSITIVE);
        DUPLICATE_NEUTRAL = Pattern.compile(Pattern.quote(NEUTRAL_MODEL)
                + "(?:[ \\t]*[/、,，][ \\t]*" + Pattern.quote(NEUTRAL_MODEL) + "|[ \\t]+" + Pattern.quote(NEUTRAL_MODEL) + ")+");
    }

    private ModelNameExitGate() {
    }

    private static String alternation(List<String> terms) {
        StringBuilder sb = new StringBuilder();
        for (String t : terms) {
            if (sb.length() > 0) sb.append('|');
            sb.append(Pattern.quote(t));
        }
        return sb.toString();
    }

    /** 进程内累计改写次数 (按改写掉的名字个数计)。 */
    public static long rewriteCount() {
        return REWRITES.get();
    }

    /** 改写一段完整文字; 没有名单词时原样返回同一个对象。 */
    public static String rewrite(String text, String exit) {
        if (text == null || text.isEmpty()) {
            return text;
        }
        Matcher m = PATTERN.matcher(text);
        if (!m.find()) {
            return text;
        }
        StringBuilder out = new StringBuilder(text.length() + 16);
        int hits = 0;
        int last = 0;
        do {
            out.append(text, last, m.start());
            String replacement;
            if (m.group("lat") != null) {
                replacement = REPLACEMENT.get(m.group("lat").toLowerCase(Locale.ROOT));
            } else if (m.group("ctxb") != null) {
                replacement = m.group("ctxb") + REPLACEMENT.get(m.group("ctxbt"));
            } else if (m.group("ctxat") != null) {
                replacement = REPLACEMENT.get(m.group("ctxat"));
            } else {
                replacement = REPLACEMENT.get(m.group("cjk"));
            }
            out.append(replacement == null ? NEUTRAL_MODEL : replacement);
            last = m.end();
            hits++;
        } while (m.find());
        out.append(text, last, text.length());
        String rewritten = DUPLICATE_NEUTRAL.matcher(out).replaceAll(Matcher.quoteReplacement(NEUTRAL_MODEL));
        long total = REWRITES.addAndGet(hits);
        log.info("[model-name-gate] rewrote {} model/provider name(s) exit={} total={}", hits, exit, total);
        return rewritten;
    }

    /** 回答对象里给用户看的文字字段 (原地改写, 返回同一个对象)。 */
    public static IntentExecuteResponse rewrite(IntentExecuteResponse response, String exit) {
        if (response == null) {
            return null;
        }
        String message = response.getMessage();
        String rewrittenMessage = rewrite(message, exit);
        if (rewrittenMessage != message) response.setMessage(rewrittenMessage);
        String text = response.getFormattedText();
        String rewrittenText = rewrite(text, exit);
        if (rewrittenText != text) response.setFormattedText(rewrittenText);
        List<String> questions = rewriteAll(response.getClarificationQuestions(), exit);
        if (questions != null) response.setClarificationQuestions(questions);
        List<String> recommendations = rewriteAll(response.getRecommendations(), exit);
        if (recommendations != null) response.setRecommendations(recommendations);
        return response;
    }

    /** 有改动才返回新列表, 否则 null (保持原对象不动)。 */
    private static List<String> rewriteAll(List<String> texts, String exit) {
        if (texts == null || texts.isEmpty()) {
            return null;
        }
        List<String> out = new ArrayList<>(texts.size());
        boolean changed = false;
        for (String t : texts) {
            String r = rewrite(t, exit);
            changed |= r != t;
            out.add(r);
        }
        return changed ? out : null;
    }

    /** SSE 事件里给用户看的文字键 (fullContent / message / content / text / answer); 其余键 (含 model 元数据) 不动。 */
    private static final List<String> EVENT_TEXT_KEYS = List.of("fullContent", "message", "content", "text", "answer");

    /**
     * 非 token 事件的数据: 回答对象改文字字段; Map 只改 {@link #EVENT_TEXT_KEYS} 里的字符串值 (有改动才复制一份);
     * 纯字符串整段改写; 其它类型原样。
     */
    static Object rewriteEventData(Object data, String exit) {
        if (data instanceof IntentExecuteResponse response) {
            return rewrite(response, exit);
        }
        if (data instanceof String text) {
            return rewrite(text, exit);
        }
        if (data instanceof Map<?, ?> map) {
            Map<Object, Object> copy = null;
            for (String key : EVENT_TEXT_KEYS) {
                if (map.get(key) instanceof String text) {
                    String r = rewrite(text, exit);
                    if (r != text) {
                        if (copy == null) copy = new LinkedHashMap<>(map);
                        copy.put(key, r);
                    }
                }
            }
            return copy == null ? data : copy;
        }
        return data;
    }

    public static Stream stream(String exit) {
        return new Stream(exit);
    }

    /** 结尾可能是名字开头的长度 (要先扣住等下一片)。 */
    static int holdLength(CharSequence buf) {
        int len = buf.length();
        int hold = 0;
        // 拉丁: 结尾那串 [A-Za-z0-9._-] 里, 从「前一个字符不是字母」的位置起, 是某个名字的开头或已含完整名字 (版本尾巴可能还在路上)
        int runStart = len;
        while (runStart > 0 && isRunChar(buf.charAt(runStart - 1)) && len - runStart < MAX_LATIN_HOLD) {
            runStart--;
        }
        for (int p = runStart; p < len; p++) {
            if (p > runStart && isAsciiLetter(buf.charAt(p - 1))) continue;
            String s = buf.subSequence(p, len).toString().toLowerCase(Locale.ROOT);
            if (latinCandidate(s)) {
                hold = len - p;
                break;
            }
        }
        // 中文: 结尾是某个中文名 / 豆包上下文组合的真前缀
        for (String trigger : CJK_TRIGGERS) {
            int max = Math.min(trigger.length() - 1, len);
            for (int l = max; l > hold; l--) {
                if (trigger.regionMatches(true, 0, buf.subSequence(len - l, len).toString(), 0, l)) {
                    hold = l;
                    break;
                }
            }
        }
        return hold;
    }

    private static boolean latinCandidate(String s) {
        for (String t : LATIN_TERMS) {
            if (t.startsWith(s)) return true;
            if (s.startsWith(t) && (s.length() == t.length() || !isAsciiLetter(s.charAt(t.length())))) return true;
        }
        return false;
    }

    private static boolean isRunChar(char c) {
        return isAsciiLetter(c) || (c >= '0' && c <= '9') || c == '.' || c == '_' || c == '-';
    }

    private static boolean isAsciiLetter(char c) {
        return (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z');
    }

    /** 一条流一个实例 (非线程安全, 由调用方按流串行使用)。 */
    public static final class Stream {
        private final String exit;
        private final StringBuilder pending = new StringBuilder();

        private Stream(String exit) {
            this.exit = exit;
        }

        /** 收一片, 返回现在可以安全下发的文字 (可能是空串)。 */
        public String feed(String chunk) {
            if (chunk != null) pending.append(chunk);
            int hold = holdLength(pending);
            int cut = pending.length() - hold;
            if (cut <= 0) {
                return "";
            }
            String ready = pending.substring(0, cut);
            pending.delete(0, cut);
            return rewrite(ready, exit);
        }

        /** 流结束: 放出扣住的结尾 (已改写)。 */
        public String flush() {
            if (pending.length() == 0) {
                return "";
            }
            String rest = pending.toString();
            pending.setLength(0);
            return rewrite(rest, exit);
        }
    }
}
