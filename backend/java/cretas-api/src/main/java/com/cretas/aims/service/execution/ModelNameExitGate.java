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
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 模型 / 提供商名出口闸 (AI-NAME-EXIT-GATE-1130; Steve 11-24「AI 按能力等级卖, 不露模型名」)。
 *
 * <p>输出安全闸, 不是句意规则: 不看用户问了什么、不拦截提问, 只把**要发给用户的 AI 回答文字**里出现的
 * 模型名 / 提供商名改写成中性称呼 (模型 → 「白垩纪 AI」, 提供商 → 「白垩纪」)。业务数据字段一律不经过这里。
 * 名单与规则只在 {@code resources/ai/model-name-exit-gate.json} 一处 (Python 侧逐字副本由 Python 测试钉住,
 * Python {@code common/model_name_exit_gate.py} 用同一套拼法)。
 *
 * <p>匹配规则 (r2, 复审 P2-1/P2-2/P2-6):
 * <ul>
 *   <li>always: 拉丁名大小写不敏感, 左右不能紧挨字母/数字/下划线/斜杠, 也不能是 {@code -x}/{@code .x} 的一段
 *       (所以 {@code deepseekEnabled}、{@code file_qwen_report.xlsx}、{@code api.openai.com}、{@code PO-glm-12-A}、
 *       {@code GLM2.5kg}、{@code GPT-4o-100kg}、{@code SKU GLM-001} 都不动); 版本尾巴只认已知形状
 *       (数字段 {@code 3.8}/{@code -4o}/{@code -k3.1}/{@code -72b}, 词段 flash/plus/pro…), 数字后面跟单位就整体不认。</li>
 *   <li>context_only: 也会是客户/产品/食品/云厂商名的词 (Claude、Luna、Moonshot、豆包、阿里云…), 只在明确的模型语境里改:
 *       「我是 X」「X 大模型 / X AI」「由 X 开发/提供」「字节跳动的豆包」「claude-3.5-sonnet」这种带版本尾巴的拉丁名。
 *       所以「Pasta Luna 500g」「Moonshot 牌月饼」「客户 Claude Rossi」「由豆包车间生产」「红豆包大模型」都不动。</li>
 * </ul>
 *
 * <p>流式: {@link Stream} 把可能是名字 / 语境组合开头的结尾 (「Ki」「月之」「我是豆」「阿里云的」) 先扣住, 下一片到了
 * 再一起判断, 结束时 {@link Stream#flush()} 放出; 已经发出的最后几个字留作左边界上下文。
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
    /** 所有拉丁名 (小写): 流式扣尾判断用。 */
    private static final List<String> LATIN_TERMS = new ArrayList<>();
    /** 所有「可能跨片」的组合的前缀 (小写, 含完整组合本身): 结尾落在这里就先扣住。 */
    private static final Set<String> TRIGGER_PREFIXES = new HashSet<>();
    /** 触发组合最长字数 (折叠空白后); 包内可见供测试钉住。 */
    static int maxTrigger;
    /** 流式扣尾原文总长度上限; 包内可见供测试钉住。 */
    static int maxTriggerRaw;
    /** r7: 一段空白 (空格 / Tab / U+3000) 最多认几个 (整句正则与流式扣尾同一上限)。 */
    static final int MAX_WS = 16;
    private static final int MAX_LATIN_HOLD = 80;
    /** 改写已发出文字的左边界只看前 2 个字符。 */
    private static final int CONTEXT_CHARS = 2;
    private static final Pattern PATTERN;
    private static final Pattern SPACED_HOLD;
    /** 回答对象 / SSE 事件里属于 AI 回答文字的键 (名单 answer_fields); 其余键一律不动。 */
    static final List<String> ANSWER_FIELDS;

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

        List<String> alwaysLatinModel = texts(root.path("always").path("latin").path("model"), true);
        List<String> alwaysLatinProvider = texts(root.path("always").path("latin").path("provider"), true);
        List<String> alwaysCjkModel = texts(root.path("always").path("cjk").path("model"), false);
        List<String> alwaysCjkProvider = texts(root.path("always").path("cjk").path("provider"), false);
        JsonNode ctx = root.path("context_only");
        List<String> ctxLatinModel = texts(ctx.path("latin").path("model"), true);
        List<String> ctxLatinProvider = texts(ctx.path("latin").path("provider"), true);
        List<String> ctxCjkModel = texts(ctx.path("cjk").path("model"), false);
        List<String> ctxCjkProvider = texts(ctx.path("cjk").path("provider"), false);
        List<String> selfPrefix = texts(ctx.path("self_prefix"), false);
        // r7b: 叫做 / 名叫 (命名前缀) 后面只改拉丁型号名, 不按自报身份改中文名 (这种面点叫做豆包 / 他名叫百度 原样)
        List<String> namingPrefix = texts(ctx.path("naming_prefix"), false);
        List<String> modelSuffix = texts(ctx.path("model_suffix"), false);
        List<String> makerVerbs = texts(ctx.path("maker_verbs"), false);
        List<String> links = texts(ctx.path("provider_links"), false);
        String leftOk = ctx.path("cjk_left_ok").asText();
        // r7c: 「叫做」按两字词整体认, 不是单字「做」
        StringBuilder leftOkWords = new StringBuilder();
        for (String w : texts(ctx.path("cjk_left_ok_words"), false)) {
            leftOkWords.append("|(?<=").append(Pattern.quote(w)).append(")");
        }
        List<String> versionSuffixes = texts(root.path("version_suffixes"), true);
        List<String> notBefore = texts(root.path("not_before"), false);
        ANSWER_FIELDS = List.copyOf(texts(root.path("answer_fields"), false));

        for (String t : concat(alwaysLatinModel, alwaysCjkModel, ctxLatinModel, ctxCjkModel)) {
            REPLACEMENT.put(t, NEUTRAL_MODEL);
        }
        for (String t : concat(alwaysLatinProvider, alwaysCjkProvider, ctxLatinProvider, ctxCjkProvider)) {
            REPLACEMENT.put(t, NEUTRAL_PROVIDER);
        }
        LATIN_TERMS.addAll(concat(alwaysLatinModel, alwaysLatinProvider, ctxLatinModel, ctxLatinProvider));
        LATIN_TERMS.sort(Comparator.comparingInt(String::length).reversed());

        List<String> ctxLatin = concat(ctxLatinModel, ctxLatinProvider);
        List<String> ctxCjk = concat(ctxCjkModel, ctxCjkProvider);
        List<String> ctxAll = concat(ctxLatin, ctxCjk);
        List<String> providersAll = concat(alwaysLatinProvider, ctxLatinProvider, alwaysCjkProvider, ctxCjkProvider);
        List<String> modelsLatin = concat(alwaysLatinModel, ctxLatinModel);
        List<String> modelsCjk = concat(alwaysCjkModel, ctxCjkModel);

        String llb = "(?<![A-Za-z0-9_/\\\\])(?<![A-Za-z0-9][-.])";
        String rb = "(?![A-Za-z0-9_/\\\\])(?![-.][A-Za-z0-9])";
        String cjkLetter = "[\\u4e00-\\u9fff]";
        // r7 (P2-1/P2-2): 空白 = 半角空格 / Tab / 全角 U+3000, 一段最多 MAX_WS 个。整句正则与流式扣尾用同一个上限:
        // 流式扣尾时把结尾的每段空白折叠成一个半角空格再查触发前缀表 (collapsedWs), 超过上限的空白段整句不认、流式也不扣,
        // 所以扣住的长度有界 (≤ maxTrigger + 2 段空白 × (MAX_WS - 1)), 不会无限扣住输出。与 Python 相同。
        String ws = "[ \\t\\u3000]";
        String sp = ws + "{0," + MAX_WS + "}";
        String segNum = "(?:[vkra]?(?:0|[1-9][0-9]{0,2})(?:\\.[0-9]{1,2})*[obks]?(?![0-9]))";
        String segWord = "(?:" + alternation(versionSuffixes) + ")(?![A-Za-z])";
        // r3 P1: 日期段 (0902 / 20241022 / 2026-01-23) 只认在第一段之后, 所以 Luna-2024-001 这种首段即年份的批号不动
        String segDate = "(?:[0-9]{4}-[0-9]{2}-[0-9]{2}|[0-9]{4,8})(?![0-9])";
        String tail = "(?:[-_]?" + segNum + "|[-_]" + segWord + ")(?:[-_]" + segNum + "|[-_]" + segWord
                + "|[-_]" + segDate + ")*";
        // r3 P3: 带空格的写法。「数字 + 已知词」(Claude 3.5 Sonnet) 到处认; 光一个数字 (Llama 3) 只在已确定的模型语境
        // (我是 X / 某厂商的 X) 里认, 免得「deepseek 3 次」「客户 Claude 3 箱」被吃掉数字
        String spWordTail = "(?: " + segNum + "(?: " + segWord + ")+)";
        String spNumTail = "(?: " + segNum + ")";
        String tailAny = "(?:" + tail + "|" + spWordTail + "|" + spNumTail + ")";
        String tailWord = "(?:" + tail + "|" + spWordTail + ")";
        // r4: 拉丁型号词后面 (可隔空格) 紧跟「牌 / 品牌 / 牌子」或多字食品品类词 = 品牌 / 商品名, 不改。
        // r5 (复审 P1): 豁免只挂在「单独出现、不带版本尾巴」的 always 名 (latin) 和单独出现 / 我是 + 不带尾巴的
        // context_only 名上; 「我是 + always 名」「厂商的 X」「带数字/版本/日期尾巴的 always 名」一律不豁免;
        // 单字品类词 (油/面/酱/奶/酒/茶/醋/汁) 已从名单去掉 (会命中 面向/面临/面板/油腻/酒店/茶话会/奶茶)
        // r6 (复审 P1): 自报身份 (我是/我叫/我的名字是 ...) 后面的任何型号名一律不豁免, 含 context_only 名 (我是 Luna 饮品助手)
        String nb = "(?!" + sp + "(?:" + alternation(notBefore) + "))";
        StringBuilder suffix = new StringBuilder();
        for (String s : sorted(modelSuffix)) {
            if (suffix.length() > 0) suffix.append('|');
            suffix.append(Pattern.quote(s));
            if (isAsciiLetter(s.charAt(s.length() - 1))) suffix.append("(?![A-Za-z])");
        }

        String pv = llb + "(?<pvp>(?:" + alternation(providersAll) + ")" + sp + "(?:" + alternation(links) + ")" + sp
                + ")(?:(?<pvl>" + alternation(modelsLatin) + ")" + tailAny + "?" + rb
                + "|(?<pvc>" + alternation(modelsCjk) + "))";
        // r7 (P2-3): 英文前缀 (I am / I'm / I’m) 左边不能是字母数字 (Hi am / AIM 不算); 中文前缀不加左边界
        String selfAlt = prefixAlternation(selfPrefix);
        // r7 (P2-4): 自报身份前缀之后一律不豁免, 中文型号名后面紧跟汉字也改 (我是豆包饮料助手); 无前缀的「豆包子」不走这条。
        // selfc 同时列 always 中文名并按长度优先, 免得「我是讯飞星火」只吃到 context_only 的「讯飞」留下「星火」
        String self = "(?<selfp>(?:" + selfAlt + ")" + sp + ")(?:(?<sela>"
                + alternation(concat(alwaysLatinModel, alwaysLatinProvider)) + ")" + tailWord + "?" + rb
                + "|(?<selfl>" + alternation(ctxLatin) + ")" + tailAny + "?" + rb
                + "|(?<selfc>" + alternation(concat(ctxCjk, alwaysCjkModel, alwaysCjkProvider)) + "))";
        // r7b (复审: 「这种面点叫做豆包」「这道菜名叫豆包」被改写): 命名前缀 叫做 / 名叫 也用来给食品、产品、人起名,
        // 后面只改拉丁型号名 (拉丁规则与自报身份相同: 叫做 Claude / 名叫 Luna 的助手), 没有中文名分支。中文名两类:
        //   always 中文名 (通义千问 千问 通义 文心一言 文心 智谱清言 腾讯混元 讯飞星火 / 月之暗面 深度求索 智谱 百川智能 阶跃星辰
        //     零一万物 科大讯飞): 本来就由 cjk 分支在任何位置改, 叫做通义 照样改;
        //   context_only 中文名 (豆包 混元 星火 百川 / 字节跳动 火山引擎 阿里云 阿里巴巴 百炼 百度 腾讯 讯飞): 只在语境里改,
        //     命名前缀不算语境 (这种面点叫做豆包 / 他名叫百度 / 这款酱叫做百川牌 原样); 「我叫做」「我名叫」是自报身份前缀, 照改。
        String naming = "(?<namp>(?:" + prefixAlternation(namingPrefix) + ")" + sp + ")(?:(?<nama>"
                + alternation(concat(alwaysLatinModel, alwaysLatinProvider)) + ")" + tailWord + "?" + rb
                + "|(?<naml>" + alternation(ctxLatin) + ")" + tailAny + "?" + rb + ")";
        String maker = "(?<mkp>由" + sp + ")(?:(?<mkl>" + alternation(ctxLatin) + ")|(?<mkc>" + alternation(ctxCjk)
                + "))(?=" + sp + "(?:公司)?(?:" + alternation(makerVerbs) + "))";
        String latin = llb + "(?<lat>" + alternation(concat(alwaysLatinModel, alwaysLatinProvider)) + ")(?:" + tailWord + rb + "|"
                + rb + nb + ")";
        String cjk = "(?<cjk>" + alternation(concat(alwaysCjkModel, alwaysCjkProvider)) + ")";
        String sfx = "(?:" + llb + "(?<sfxl>" + alternation(ctxLatin) + ")" + tailWord + "?|(?:(?<!" + cjkLetter
                + ")|(?<=[" + leftOk.replaceAll("[\\\\\\[\\]^-]", "") + "])" + leftOkWords + ")(?<sfxc>" + alternation(ctxCjk) + "))(?=" + sp + "(?:"
                + suffix + "))";
        String versioned = llb + "(?<verl>" + alternation(ctxLatin) + ")" + tailWord + rb + nb;
        PATTERN = Pattern.compile(String.join("|", pv, self, naming, maker, latin, cjk, sfx, versioned),
                Pattern.CASE_INSENSITIVE);
        // 流式: 结尾是「名字 + 空格 [+ 数字 [+ 词]]」或「名字 + 品类词的开头」(「Kimi 品」+「牌番茄酱」) 时先扣住
        List<String> notBeforeHeads = new ArrayList<>();
        for (String w : notBefore) for (int i = 1; i < w.length(); i++) notBeforeHeads.add(w.substring(0, i));
        SPACED_HOLD = Pattern.compile(llb + "(?<term>" + alternation(LATIN_TERMS) + ")(?:" + tail
                + ")?(?: [0-9][0-9.]*[a-z]?(?: [a-z]*){0,2}|" + sp + "(?:" + alternation(notBeforeHeads)
                + ")|" + ws + "{1," + MAX_WS + "})\\z", Pattern.CASE_INSENSITIVE);

        // 流式扣尾: 会跨片的组合 (中文名 / 我是X / X大模型 / 由X开发 / 某厂商的某模型) 的全部前缀
        List<String> triggers = new ArrayList<>(concat(alwaysCjkModel, alwaysCjkProvider));
        // 表里只放 0 / 1 个半角空格; 结尾任意空白 (≤ MAX_WS 个空格/Tab/U+3000) 查表前先折成一个半角空格 (collapsedWs)
        List<String> spaces = List.of("", " ");
        // r5: 「我是 + always 名」不豁免, 所以「我是 」也要扣住等名字 (不然「我是 」先发出, 后片「Kimi 品牌」单独看会被豁免)
        for (String p : selfPrefix) for (String s : spaces)
            for (String t : concat(ctxAll, alwaysLatinModel, alwaysLatinProvider)) triggers.add(p + s + t);
        // r7b: 命名前缀后面只有拉丁名才改, 所以只为拉丁名扣住 (「叫做豆」不因命名前缀扣)
        for (String p : namingPrefix) for (String s : spaces)
            for (String t : concat(ctxLatin, alwaysLatinModel, alwaysLatinProvider)) triggers.add(p + s + t);
        for (String t : ctxAll) for (String s : spaces) for (String x : modelSuffix) triggers.add(t + s + x);
        for (String s1 : spaces) for (String t : ctxAll) for (String s2 : spaces) for (String co : List.of("", "公司"))
            for (String v : makerVerbs) triggers.add("由" + s1 + t + s2 + co + v);
        for (String pr : providersAll) for (String s1 : spaces) for (String l : links) for (String s2 : spaces)
            for (String m : concat(modelsLatin, modelsCjk)) triggers.add(pr + s1 + l + s2 + m);
        for (String t : triggers) {
            String low = t.toLowerCase(Locale.ROOT);
            maxTrigger = Math.max(maxTrigger, low.length());
            for (int i = 1; i <= low.length(); i++) TRIGGER_PREFIXES.add(low.substring(0, i));
        }
        // 触发组合最多两段空白 (厂商 _ 的 _ 模型 / 由 _ X _ 开发), 每段原文最多 MAX_WS 个、折叠后 1 个: 原文扣尾上限。
        // r7b: 不是死代码。名字 / 前缀内部的单个空格 (mistral ai / I am) 在整句正则里只认 1 个, 但 collapsedWs 会把
        // 「Mistral{16 空格}AI」也折成触发前缀, 不设总上限时会多扣 (测试 r7bStreamHoldTotalCapIsPinned 钉 59 / 12 / 0)
        maxTriggerRaw = maxTrigger + 2 * (MAX_WS - 1);
    }

    private ModelNameExitGate() {
    }

    private static List<String> texts(JsonNode array, boolean lower) {
        List<String> out = new ArrayList<>();
        array.forEach(n -> out.add(lower ? n.asText().toLowerCase(Locale.ROOT) : n.asText()));
        return out;
    }

    @SafeVarargs
    private static List<String> concat(List<String>... lists) {
        List<String> out = new ArrayList<>();
        for (List<String> l : lists) out.addAll(l);
        return out;
    }

    private static List<String> sorted(List<String> terms) {
        List<String> copy = new ArrayList<>(terms);
        copy.sort(Comparator.comparingInt(String::length).reversed());
        return copy;
    }

    /** 前缀二选一; 英文前缀 (I am / I'm) 左边不能是字母数字。 */
    private static String prefixAlternation(List<String> prefixes) {
        StringBuilder sb = new StringBuilder();
        for (String p : sorted(prefixes)) {
            if (sb.length() > 0) sb.append('|');
            if (isAsciiLetter(p.charAt(0))) sb.append("(?<![A-Za-z0-9_])");
            sb.append(Pattern.quote(p));
        }
        return sb.toString();
    }

    private static String alternation(List<String> terms) {
        StringBuilder sb = new StringBuilder();
        for (String t : sorted(terms)) {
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
        return rewriteFrom(text, 0, exit);
    }

    private static String neutral(String term) {
        return REPLACEMENT.getOrDefault(term.toLowerCase(Locale.ROOT), NEUTRAL_MODEL);
    }

    private static String firstGroup(Matcher m, String a, String b) {
        return m.group(a) != null ? m.group(a) : m.group(b);
    }

    /** 只改写 {@code text[from..]} (前面的字符只作左边界上下文), 返回改写后的这一段; 没命中时返回原段。 */
    private static String rewriteFrom(String text, int from, String exit) {
        Matcher m = PATTERN.matcher(text);
        m.useTransparentBounds(true);
        m.useAnchoringBounds(false);
        m.region(from, text.length());
        if (!m.find()) {
            return from == 0 ? text : text.substring(from);
        }
        StringBuilder out = new StringBuilder(text.length() - from + 16);
        int hits = 0;
        int last = from;
        do {
            out.append(text, last, m.start());
            String replacement;
            if (m.group("pvp") != null) {
                replacement = neutral(firstGroup(m, "pvl", "pvc"));
            } else if (m.group("selfp") != null) {
                String name = m.group("sela") != null ? m.group("sela") : firstGroup(m, "selfl", "selfc");
                replacement = m.group("selfp") + neutral(name);
            } else if (m.group("namp") != null) {
                replacement = m.group("namp") + neutral(firstGroup(m, "nama", "naml"));
            } else if (m.group("mkp") != null) {
                replacement = m.group("mkp") + neutral(firstGroup(m, "mkl", "mkc"));
            } else if (m.group("lat") != null) {
                replacement = neutral(m.group("lat"));
            } else if (m.group("cjk") != null) {
                replacement = neutral(m.group("cjk"));
            } else if (m.group("sfxl") != null || m.group("sfxc") != null) {
                replacement = neutral(firstGroup(m, "sfxl", "sfxc"));
            } else {
                replacement = neutral(m.group("verl"));
            }
            out.append(replacement);
            last = m.end();
            hits++;
        } while (m.find());
        out.append(text, last, text.length());
        // r2: 不再合并相邻的「白垩纪 AI」: 合并会跨流式分片, 让流式与整段结果不一致
        String rewritten = out.toString();
        long total = REWRITES.addAndGet(hits);
        log.info("[model-name-gate] rewrote {} model/provider name(s) exit={} total={}", hits, exit, total);
        return rewritten;
    }

    /** 回答对象里给用户看的文字字段 (原地改写, 返回同一个对象)。resultData 等业务数据不动。 */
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

    /**
     * 非 token 事件的数据: 回答对象改文字字段; Map 只改 {@link #ANSWER_FIELDS} 里的字符串值 (有改动才复制一份);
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
            for (String key : ANSWER_FIELDS) {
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

    /** 结尾可能是名字 / 语境组合开头的长度 (要先扣住等下一片)。与 Python {@code hold_length} 相同。 */
    static int holdLength(CharSequence buf) {
        int len = buf.length();
        String lower = buf.toString().toLowerCase(Locale.ROOT);
        int hold = 0;
        // 拉丁: 结尾那串 [A-Za-z0-9._-] 里, 从「前一个字符不是字母」的位置起, 是某个名字的开头或已含完整名字 (版本尾巴可能还在路上)
        int runStart = len;
        while (runStart > 0 && isRunChar(lower.charAt(runStart - 1)) && len - runStart < MAX_LATIN_HOLD) {
            runStart--;
        }
        for (int p = runStart; p < len; p++) {
            if (p > runStart && isAsciiLetter(lower.charAt(p - 1))) continue;
            String run = lower.substring(p);
            String full = fullTermAtStart(run);
            if (full != null || isTermPrefix(run)) {
                hold = len - p;
                if (full != null) hold = withLeadingTrigger(lower, p, full, hold);
                break;
            }
        }
        Matcher spaced = SPACED_HOLD.matcher(lower);
        spaced.useTransparentBounds(true);
        spaced.region(Math.max(0, len - MAX_LATIN_HOLD), len);
        if (spaced.find() && len - spaced.start() > hold) {
            hold = withLeadingTrigger(lower, spaced.start(), spaced.group("term").toLowerCase(Locale.ROOT),
                    len - spaced.start());
        }
        for (int l = Math.min(maxTriggerRaw, len); l > hold; l--) {
            if (triggerAt(lower.substring(len - l))) {
                hold = l;
                break;
            }
        }
        return hold;
    }

    /**
     * 每段空白 (空格/Tab/U+3000) 折成一个半角空格再查触发前缀表; 有一段超过 {@link #MAX_WS} 个返回 null
     * (整句正则也只认到 MAX_WS 个, 超过的不扣, 扣尾有界)。与 Python {@code _collapsed_ws} 相同。
     */
    static String collapsedWs(String s) {
        boolean any = false;
        for (int i = 0; i < s.length() && !any; i++) any = isWs(s.charAt(i));
        if (!any) return s;
        StringBuilder out = new StringBuilder(s.length());
        int run = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (isWs(c)) {
                run++;
                if (run > MAX_WS) return null;
                if (run == 1) out.append(' ');
            } else {
                run = 0;
                out.append(c);
            }
        }
        return out.toString();
    }

    private static boolean isWs(char c) {
        return c == ' ' || c == '\t' || c == '　';
    }

    private static boolean triggerAt(String s) {
        String c = collapsedWs(s);
        return c != null && TRIGGER_PREFIXES.contains(c);
    }

    /** 「阿里云的」+「qwen3.8-fl」: 名字前面的厂商 / 我是 / 由 也要一起扣住。 */
    private static int withLeadingTrigger(String lower, int p, String full, int hold) {
        int len = lower.length();
        String virtual = lower.substring(0, p) + full;
        int vlen = virtual.length();
        for (int l = Math.min(maxTriggerRaw, vlen); l > full.length(); l--) {
            if (triggerAt(virtual.substring(vlen - l))) {
                return Math.max(hold, len - (vlen - l));
            }
        }
        return hold;
    }

    private static boolean isTermPrefix(String s) {
        for (String t : LATIN_TERMS) {
            if (t.startsWith(s)) return true;
        }
        return false;
    }

    /** {@code s} 以某个完整拉丁名开头且名字后面不是字母: 返回最长的那个名字。 */
    private static String fullTermAtStart(String s) {
        for (String t : LATIN_TERMS) {
            if (s.startsWith(t) && (s.length() == t.length() || !isAsciiLetter(s.charAt(t.length())))) return t;
        }
        return null;
    }

    private static boolean isRunChar(char c) {
        return isAsciiLetter(c) || (c >= '0' && c <= '9') || c == '.' || c == '_' || c == '-';
    }

    private static boolean isAsciiLetter(char c) {
        return (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z');
    }

    /** 切口不能落在一个已成形的匹配中间 (「字节跳动的豆包」+「大」): 落在里面就退到匹配开头。与 Python {@code _safe_cut} 相同。 */
    static int safeCut(CharSequence buf, int cut) {
        if (cut <= 0) return cut;
        Matcher m = PATTERN.matcher(buf);
        while (m.find()) {
            if (m.start() >= cut) break;
            if (m.end() > cut) return m.start();
        }
        return cut;
    }

    /** 一条流一个实例 (非线程安全, 由调用方按流串行使用)。 */
    public static final class Stream {
        private final String exit;
        private final StringBuilder pending = new StringBuilder();
        /** 已经发出去的最后几个原文字符: 只当左边界上下文, 不再改写。 */
        private String emitted = "";

        private Stream(String exit) {
            this.exit = exit;
        }

        /** 收一片, 返回现在可以安全下发的文字 (可能是空串)。 */
        public String feed(String chunk) {
            if (chunk != null) pending.append(chunk);
            int cut = safeCut(pending, pending.length() - holdLength(pending));
            if (cut <= 0) {
                return "";
            }
            String ready = pending.substring(0, cut);
            pending.delete(0, cut);
            return release(ready);
        }

        /** 流结束: 放出扣住的结尾 (已改写)。 */
        public String flush() {
            if (pending.length() == 0) {
                return "";
            }
            String rest = pending.toString();
            pending.setLength(0);
            return release(rest);
        }

        private String release(String ready) {
            String withContext = emitted + ready;
            String out = rewriteFrom(withContext, emitted.length(), exit);
            emitted = withContext.substring(Math.max(0, withContext.length() - CONTEXT_CHARS));
            return out;
        }
    }
}
