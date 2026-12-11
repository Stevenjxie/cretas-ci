package com.cretas.aims.service.execution;

import com.cretas.aims.service.entity.FactoryEntityResolver;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 读工具新路径 × 采购价历史 (ARCH-LLM-TOOLS-P2 第二批, B635-2): 模型填的原料落到本厂主数据, 缺原料时追问。
 *
 * <p>工具的原料参数是原料类型 ID, 用户说的是原料名 / 编码 / 别名。这里用本厂原料主数据 ({@link FactoryEntityResolver},
 * 与原料批次查询同一个解析器, 只查调用者所在工厂) 把模型照抄的原字换成 ID:
 * 唯一 → 换; 多个 → 列出来让人选; 没有 → 如实说没找到 (有相近的列出来), 都不查价格。⛔ 不猜、不取第一个。
 *
 * <p>模型同时给了原料和「涨幅排名」: 两者互斥, 追问是哪一种, 不执行。
 * 没说原料: 模型用判别参数说明这是「涨幅排名」时照旧出全厂排名; 否则追问是哪种原料, 不拿排名顶替。
 * 判据只有模型填的结构化参数, 不看句子里的词。
 */
final class ReadToolPathPriceHistory {

    static final String MATERIAL_KEY = "materialTypeId";
    static final String ASK_MATERIAL = "请告诉我要查哪一种原料的采购价历史（例如「牛前腱最近三个月的采购价」）。没有指定原料，未执行查询。";
    static final String ASK_MODE_CONFLICT = "您同时给了一种原料和「涨幅排名」，这是两种不同的查询：查这一种原料的采购价历史，还是看全厂哪些原料涨得最多？请说明，未执行查询。";
    static final String RESOLVER_UNAVAILABLE = "暂时没能在本厂原料主数据里核对这个原料，没有执行查询。请稍后再试。";
    private static final int MAX_LISTED = 8;

    private ReadToolPathPriceHistory() {
    }

    /**
     * @param queryMode 选工具时模型填的判别值 ({@link ReadToolPathCatalog#QUERY_MODE}); 已从参数里拿掉
     * @return 非空 = 要回给用户的追问 / 说明 (不执行查询); 空 = 参数已就绪 (原料已换成本厂 ID, 或确认是排名查询)
     */
    static Optional<String> prepare(Map<String, Object> params, Object queryMode, FactoryEntityResolver resolver,
                                    String factoryId) {
        Object raw = params.get(MATERIAL_KEY);
        String said = raw == null ? "" : String.valueOf(raw).trim();
        if (said.isEmpty()) {
            params.remove(MATERIAL_KEY);
            return ReadToolPathCatalog.MODE_RISE_RANKING.equals(queryMode) ? Optional.empty() : Optional.of(ASK_MATERIAL);
        }
        if (ReadToolPathCatalog.MODE_RISE_RANKING.equals(queryMode)) {
            // 排名与单一原料互斥: 不悄悄丢掉原料去出排名, 也不悄悄忽略排名去出单一原料, 问清楚
            return Optional.of(ASK_MODE_CONFLICT);
        }
        if (resolver == null || factoryId == null || factoryId.isBlank()) {
            return Optional.of(RESOLVER_UNAVAILABLE);
        }
        FactoryEntityResolver.Resolution resolution;
        try {
            resolution = resolver.materialReadCatalog(factoryId).resolveExplicit(said);
        } catch (RuntimeException unavailable) {
            return Optional.of(RESOLVER_UNAVAILABLE);
        }
        if (resolution.unique().isPresent()) {
            params.put(MATERIAL_KEY, resolution.unique().get().id());
            return Optional.empty();
        }
        if (resolution.status() == FactoryEntityResolver.Status.MULTIPLE) {
            return Optional.of("本厂有 " + resolution.matches().size() + " 种原料都叫「" + said + "」："
                    + listed(resolution.matches()) + "。请说明要查哪一种，未执行查询。");
        }
        if (!resolution.suggestions().isEmpty()) {
            return Optional.of("本厂原料里没有「" + said + "」。名称相近的有：" + listed(resolution.suggestions())
                    + "。请说明要查哪一种，未执行查询。");
        }
        return Optional.of("本厂原料里没有找到「" + said + "」，未执行查询。请核对原料名称后再问。");
    }

    private static String listed(List<FactoryEntityResolver.Candidate> candidates) {
        StringBuilder text = new StringBuilder();
        int shown = Math.min(MAX_LISTED, candidates.size());
        for (int i = 0; i < shown; i++) {
            FactoryEntityResolver.Candidate candidate = candidates.get(i);
            if (i > 0) text.append("、");
            text.append(candidate.name());
            if (candidate.distinguishing() != null && !candidate.distinguishing().isBlank()) {
                text.append("（").append(candidate.distinguishing()).append("）");
            }
        }
        if (candidates.size() > shown) {
            text.append(" 等 ").append(candidates.size()).append(" 种");
        }
        return text.toString();
    }
}
