package com.cretas.aims.ai.tool;

import com.cretas.aims.service.entity.FactoryEntityResolver;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 口径规则 8 (Steve 2026-11-12, INTENT-DISTILL-20261111): 只读查询里名字命中多个人/物时,
 * ⛔ 不先问、不只取第一个, 全部列出来并标出区分字段 (车间/部门、工号、规格…); 超过
 * {@link #LIST_LIMIT} 个时默认列前 {@value #LIST_LIMIT} 个, 说共几个、请说得更具体。档案查询列出全部精确命中。
 *
 * <p>工具把匹配情况写进结果顶层的 {@link #KEY} (与 StatusFilter/TimeRangeFilter 的标记同一层),
 * {@link #reply} 由结果格式化在两个入口共用 —— 不靠各意图的模板, 否则同名列表会被
 * 「查询成功」之类的模板吞掉。
 *
 * <p>⚠️ 只给只读工具用。写工具遇到同名仍须让用户选, 不能自动多选。
 */
public final class SameNameMatches {

    public static final String KEY = "_sameName";
    /** 全名零命中时「你是不是要找」的候选 (在 {@link #KEY} 标记里): 只列出让人选, ⛔ 不自动选, 哪怕只有一个。 */
    static final String SUGGESTED = "suggested";
    public static final int LIST_LIMIT = 5;

    private SameNameMatches() {
    }

    /** 一个命中: 显示名、区分字段 (已拼好, 如「部门：加工车间，工号 012」)、该对象的查询摘要。 */
    public record Match(Object id, String name, String distinguishing, String summary) {
        Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id);
            m.put("name", name);
            m.put("distinguishing", distinguishing);
            m.put("summary", summary);
            return m;
        }
    }

    /**
     * 把匹配情况记到工具结果上。
     *
     * @param kind     「员工」「物料」…, 用于回复措辞
     * @param name     用户说的名字
     * @param total    命中总数 (不是列出来的数)
     * @param listed   实际列出的 (≤ {@link #LIST_LIMIT})
     */
    public static Map<String, Object> annotate(Map<String, Object> result, String kind, String name,
                                               int total, List<Match> listed) {
        Map<String, Object> marker = new LinkedHashMap<>();
        marker.put("kind", kind);
        marker.put("name", name);
        marker.put("total", total);
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Match m : listed) {
            rows.add(m.toMap());
        }
        marker.put("listed", rows);
        result.put(KEY, marker);
        return result;
    }

    /**
     * 同名列表里要列的那几个 (前 {@link #LIST_LIMIT} 个)。命中本身只来自 {@link FactoryEntityResolver}
     * (本厂主数据规范化后精确匹配) —— 工具 ⛔ 不自己按名字搜。
     */
    public static List<FactoryEntityResolver.Candidate> listedCandidates(FactoryEntityResolver.Resolution resolution) {
        List<FactoryEntityResolver.Candidate> all = resolution.matches();
        return all.subList(0, Math.min(LIST_LIMIT, all.size()));
    }

    /** 解析出的一个对象 -> 同名列表的一行 (区分字段用解析器拼好的那份)。 */
    public static Match matchOf(FactoryEntityResolver.Candidate candidate, String summary) {
        return new Match(candidate.id(), candidate.name(), candidate.distinguishing(), summary);
    }

    /** 按解析结果记标记: 总数 = 本厂全部命中数, 名字 = 用户说的。 */
    public static Map<String, Object> annotate(Map<String, Object> result, String kind,
                                               FactoryEntityResolver.Resolution resolution, List<Match> listed) {
        return annotate(result, kind, resolution.query(), resolution.matches().size(), listed);
    }

    /** 档案查询把每个精确命中列出来，包括恰好一个命中的情况。 */
    public static Map<String, Object> archiveResult(String kind, FactoryEntityResolver.Resolution resolution,
                                                    List<Match> rows) {
        Map<String, Object> result = new LinkedHashMap<>();
        if (!annotateSuggestions(result, kind, resolution)) {
            annotate(result, kind, resolution, rows);
        }
        result.put("archiveLookup", true);
        result.put("message", reply(result));
        return result;
    }

    public static Map<String, Object> archiveNameRequired(String kind) {
        String question = "请说清要查询的" + kind + "名称，一次查询一个名称。";
        return Map.of(KEY, Map.of("clarification", question), "message", question);
    }

    /**
     * 全名零命中、但有候选 (称呼核心 / 包含): 记 total=0 + 候选 (前 {@link #LIST_LIMIT} 个, 带区分字段)。
     * 没有候选时返回 false, 结果不动 (工具走它原来的「没找到」)。
     */
    public static boolean annotateSuggestions(Map<String, Object> result, String kind,
                                              FactoryEntityResolver.Resolution resolution) {
        if (!resolution.matches().isEmpty() || resolution.suggestions().isEmpty()) {
            return false;
        }
        annotate(result, kind, resolution.query(), 0, List.of());
        @SuppressWarnings("unchecked")
        Map<String, Object> marker = (Map<String, Object>) result.get(KEY);
        List<Map<String, Object>> rows = new ArrayList<>();
        List<FactoryEntityResolver.Candidate> all = resolution.suggestions();
        for (FactoryEntityResolver.Candidate c : all.subList(0, Math.min(LIST_LIMIT, all.size()))) {
            rows.add(new Match(c.id(), c.name(), suggestionLabel(resolution.kind(), c), null).toMap());
        }
        marker.put(SUGGESTED, rows);
        marker.put("suggestedTotal", all.size());
        marker.put("suggestionBasis", resolution.basis().name());
        return true;
    }

    /**
     * 「你是不是要找」候选只给名称 + 编码 (+ 停用标记), ⛔ 不带地址 / 电话尾号: 候选是用户没说准的名字猜出来的,
     * 不该顺带把别家的联系信息报出来 (同名多个命中时的区分字段照旧, 不走这里)。
     */
    static String suggestionLabel(com.cretas.aims.service.entity.EntityKind kind,
                                  FactoryEntityResolver.Candidate c) {
        String[] labelAndKey = switch (kind) {
            case CUSTOMER -> new String[]{"客户编码 ", "customerCode"};
            case SUPPLIER -> new String[]{"供应商编码 ", "supplierCode"};
            case PRODUCT, MATERIAL -> new String[]{"编码 ", "code"};
            case EMPLOYEE -> new String[]{"工号 ", "employeeCode"};
        };
        String code = c.fields().get(labelAndKey[1]);
        List<String> parts = new ArrayList<>();
        if (code != null && !code.isBlank()) {
            parts.add(labelAndKey[0] + code.trim());
        }
        if (!c.active()) {
            parts.add("已停用");
        }
        return String.join("，", parts);
    }

    /** 回复文本: 档案单条或同名、零命中走共用正文；单条标记没有档案行时走原来的格式化。 */
    public static String reply(Object resultData) {
        resultData = TimeRangeFilter.toolResultOf(resultData);
        if (!(resultData instanceof Map<?, ?> data) || !(data.get(KEY) instanceof Map<?, ?> marker)) {
            return null;
        }
        if (marker.get("clarification") instanceof String question) {
            return question;
        }
        int total = marker.get("total") instanceof Number n ? n.intValue() : -1;
        String kind = String.valueOf(marker.get("kind"));
        String name = String.valueOf(marker.get("name"));
        if (total == 0 && marker.get(SUGGESTED) instanceof List<?> suggested && !suggested.isEmpty()) {
            int all = marker.get("suggestedTotal") instanceof Number n ? n.intValue() : suggested.size();
            StringBuilder sb = new StringBuilder();
            sb.append("本厂没有名称正好是「").append(name).append("」的").append(kind).append("。你是不是要找");
            sb.append(all > suggested.size() ? "（共 " + all + " 个，列出前 " + suggested.size() + " 个）" : "");
            sb.append("：");
            appendRows(sb, suggested);
            sb.append("\n没有替你选，请说完整名称或编码。");
            return sb.toString();
        }
        if (total == 0) {
            return "本厂没有找到叫「" + name + "」的" + kind + "，请核对名称，或改用编号/工号。";
        }
        List<?> listed = marker.get("listed") instanceof List<?> l ? l : List.of();
        if (total < 1 || (total == 1 && (!Boolean.TRUE.equals(data.get("archiveLookup")) || listed.isEmpty()))) {
            return null;
        }
        if (total == 1) {
            StringBuilder single = new StringBuilder(kind + "档案：");
            appendRows(single, listed);
            return single.toString();
        }
        // 人: 「2 位叫「张三」的员工」; 物/单位按名称搜索 (可能是包含匹配): 「2 个名称匹配「华联」的客户」
        boolean person = kind.contains("员工");
        String unit = person ? "位" : "个";
        StringBuilder sb = new StringBuilder();
        sb.append("本厂有 ").append(total).append(" ").append(unit)
                .append(person ? "叫「" : "名称匹配「").append(name).append("」的").append(kind);
        if (total > listed.size()) {
            sb.append("，这里列出前 ").append(listed.size()).append(" ").append(unit)
                    .append("；想看其他的请说得更具体一些（").append(person ? "比如车间或工号" : "比如完整名称或编码").append("）");
        } else {
            sb.append("，都列出来了");
        }
        sb.append("：");
        appendRows(sb, listed);
        return sb.toString();
    }

    private static void appendRows(StringBuilder sb, List<?> listed) {
        int i = 1;
        for (Object o : listed) {
            Map<?, ?> row = (Map<?, ?>) o;
            sb.append("\n").append(i++).append(". ").append(row.get("name"));
            Object dist = row.get("distinguishing");
            if (dist != null && !String.valueOf(dist).isBlank()) {
                sb.append("（").append(dist).append("）");
            }
            Object summary = row.get("summary");
            if (summary != null && !String.valueOf(summary).isBlank()) {
                sb.append("：").append(summary);
            }
        }
    }
}
