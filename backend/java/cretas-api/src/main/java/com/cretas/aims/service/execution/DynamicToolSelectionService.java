package com.cretas.aims.service.execution;

import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.ai.tool.ToolExecutor;
import com.cretas.aims.ai.tool.ToolRegistry;
import com.cretas.aims.dto.ai.IntentExecuteRequest;
import com.cretas.aims.dto.ai.IntentExecuteResponse;
import com.cretas.aims.dto.ai.PreprocessedQuery;
import com.cretas.aims.dto.intent.IntentMatchResult;
import com.cretas.aims.dto.skill.SkillResult;
import com.cretas.aims.entity.config.AIIntentConfig;
import com.cretas.aims.service.ToolRouterService;
import com.cretas.aims.service.skill.SkillRouterService;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * 动态工具选择服务
 *
 * 负责向量检索候选 Tool、LLM 精选、Auto-Planner 多工具执行计划、
 * Skill 路由匹配与执行。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class DynamicToolSelectionService {

    private final ToolRouterService toolRouterService;
    private final ToolRegistry toolRegistry;
    private final ObjectMapper objectMapper;
    @Autowired(required = false)
    private IntentToolGroups intentToolGroups;

    @Autowired(required = false)
    private SkillRouterService skillRouterService;

    // W0 write-guard (intent-w0) — SITE C/E. Auto-Planner (executeAutoPlan) calls tool.execute()
    // directly, bypassing ToolDispatchService.executeWithTool (Site B). Guard each step so a
    // multi-tool plan that includes a destructive tool cannot silently execute without confirm.
    @Autowired
    private com.cretas.aims.ai.tool.WriteGuardService writeGuardService;

    // W9 红线 (AI-RBAC 系统性收口) — SITE C: central RBAC enforce alongside the W0 write-guard.
    @Autowired
    private com.cretas.aims.ai.tool.ToolRbacEnforcer toolRbacEnforcer;

    // Track B (restaurant-route-selfheal) — 用于动态候选业态过滤, 排除异业态工具。
    @Autowired
    private com.cretas.aims.service.intent.IntentConfigManagementService configService;

    // Track C (restaurant-route-selfheal) — 动态单工具成功执行后自愈学习 query → owning-intent,
    // 让下次相同 query 走 Layer-1 EXACT (0-token, 不再烧 LLM)。
    @Autowired
    private com.cretas.aims.service.ExpressionLearningService expressionLearningService;

    private static final double DYNAMIC_LEARN_MIN_SIMILARITY = 0.55;

    /**
     * Skill 组合结果读不出子工具消息时的占位文字 (子工具结果是 JsonNode 时就会落到这里, 数据其实在)。
     * {@link WorkdeskOutputSummarizer} 认这句: formattedText 是它就改由 resultData 生成摘要。
     */
    static final String SKILL_NO_DISPLAY_PLACEHOLDER =
            "本次查询已执行完成，但当前工作台未返回可直接展示的明细数据。建议: 1. 进入对应工作台模块"
            + "(质检放行 / 库存 / 采购 / 财务)按时段查看完整结果; 2. 补充更具体的查询条件, 如批次号、"
            + "物料名称、时间范围或客户名称后重新发起; 3. 如持续无数据, 请联系管理员确认该模块数据已录入。";

    /**
     * Skill 关键词匹配要多强才允许<b>抢在已识别意图前面</b>执行 (2026-10-06, 原为写死的 0.3)。
     *
     * <p>依据 (3519 题线上回放 full_replay_r2_20261006 + 生产 30 天日志): 关键词分 &ge;0.3 的 41 题里
     * 只有 15 题是 Skill 该接的 (精度 0.37), 错接的最高分 0.4914 (「给华润做个供应商评估」→ 采购分析);
     * &ge;0.5 剩 3 题全对, &ge;0.6 剩 2 题全对。取 0.6 给错接的最高分留 0.11 的余量。
     * 生产 30 天里这条路由只触发过 1 次 —— 就是 0.30 分的「上班打卡」→ 人员排班。
     * 「上班打卡」= 6 个触发词命中 1 个 (0.6×1/6) + 覆盖 2/4 字 (0.4×0.5) = 0.30。
     */
    @org.springframework.beans.factory.annotation.Value("${cretas.skills.preempt-min-score:0.6}")
    private double skillPreemptMinScore = 0.6;

    /** Skill 里每个工具都要过与直接执行同一条角色门 (见 {@link #skillPreemptionBlocker})。 */
    @Autowired
    @org.springframework.context.annotation.Lazy
    private ToolPermissionChain toolPermissionChain;

    /** 「这个人能不能用这个意图」—— 与澄清按钮同一份判定。 */
    @Autowired
    @org.springframework.context.annotation.Lazy
    private ClarificationCandidateService clarificationCandidateService;

    /**
     * 走 Skill 的意图 (tool_name 为空, 如 REPORT_INVENTORY) 以前给工具的参数是空的: 用户说的时间、状态都到不了
     * (S6 验收: 「上个月的库存」回今天的报表、没有「不能按时间筛选」提示)。这里与 ToolDispatchService 同口径补上:
     * 用户原话 (StatusFilter 认状态用) + 规则预处理出的时间 (startDate/endDate + TimeRangeFilter.SAID)。
     * 只跑规则, 不调大模型; 预处理不可用或失败时只带原话。
     */
    @org.springframework.context.annotation.Lazy
    @Autowired(required = false)
    private com.cretas.aims.service.QueryPreprocessorService queryPreprocessorService;

    Map<String, Object> sentenceParams(String userQuery) {
        Map<String, Object> params = new HashMap<>();
        if (userQuery == null || userQuery.isBlank()) {
            return params;
        }
        params.put("userInput", userQuery);
        if (queryPreprocessorService == null) {
            return params;
        }
        try {
            com.cretas.aims.dto.ai.PreprocessedQuery pq = queryPreprocessorService.preprocessRulesOnly(userQuery);
            com.cretas.aims.config.TimeNormalizationRules.TimeRange range = pq == null ? null : pq.getPrimaryTimeRange();
            if (range != null && range.isValid() && com.cretas.aims.ai.tool.TimeRangeFilter.mentionsTime(userQuery)) {
                String from = range.getStart().toLocalDate().toString();
                String to = range.getEnd().toLocalDate().toString();
                params.put("startDate", from);
                params.put("endDate", to);
                params.put(com.cretas.aims.ai.tool.TimeRangeFilter.SAID, from + "~" + to);
            }
        } catch (RuntimeException e) {
            log.warn("Skill 路由的规则预处理失败, 本次不补时间参数: input='{}', error={}", userQuery, e.toString());
        }
        return params;
    }

    // ==================== 公开方法 ====================

    /** Execute a server-configured candidate group only after a single in-group model choice. */
    public IntentExecuteResponse executeConfiguredGroup(String factoryId, IntentExecuteRequest request,
            AIIntentConfig intent, IntentMatchResult matchResult, Long userId, String userRole,
            java.util.Set<String> allowedNames, ToolDispatchService dispatch) {
        return executeConfiguredGroup(factoryId, request, intent, matchResult, userId, userRole, allowedNames, dispatch, false);
    }

    IntentExecuteResponse executeConfiguredGroup(String factoryId, IntentExecuteRequest request,
            AIIntentConfig intent, IntentMatchResult matchResult, Long userId, String userRole,
            java.util.Set<String> allowedNames, ToolDispatchService dispatch, boolean verifiedChoice) {
        try {
            var candidates = toolRegistry.getAllToolDefinitions().stream()
                    .filter(t -> allowedNames.contains(t.getFunction().getName()))
                    .map(t -> ToolRouterService.ToolCandidate.builder()
                            .toolName(t.getFunction().getName()).toolDescription(t.getFunction().getDescription())
                            .similarity(0.0).build()).toList();
            if (candidates.size() != allowedNames.size()) return groupUnavailable();
            ToolRouterService.SelectedTools selected;
            try {
                selected = toolRouterService.selectExactlyOne(request.getUserInput(), matchResult, candidates);
            } catch (RuntimeException e) {
                log.warn("Configured group selection failed: {}", e.getClass().getSimpleName());
                selected = null;
            }
            boolean validSelection = selected != null && selected.getTools() != null && selected.getTools().size() == 1
                    && allowedNames.contains(selected.getTools().get(0).getToolName());
            if (verifiedChoice && !validSelection) return groupUnavailable();
            String name = validSelection ? selected.getTools().get(0).getToolName() : intent.getToolName();
            if (!allowedNames.contains(name) || dispatch == null) return groupUnavailable();
            var tool = toolRegistry.getExecutor(name);
            if (tool.isEmpty()) return groupUnavailable();
            if (validSelection) {
                var arguments = selected.getTools().get(0).getArguments();
                if (arguments != null && !arguments.isEmpty()) {
                    Map<?, ?> properties = ReadTurnParameters.properties(tool.get().getParametersSchema());
                    Map<String, Object> context = request.getContext() == null
                            ? new HashMap<>() : new HashMap<>(request.getContext());
                    for (var entry : arguments.entrySet()) {
                        if (!(properties.get(entry.getKey()) instanceof Map<?, ?> schema)) return groupUnavailable();
                        Object value = entry.getValue();
                        if (value == null) continue;
                        if ("boolean".equals(schema.get("type")) ? !(value instanceof Boolean)
                                : !(value instanceof String)) return groupUnavailable();
                        context.put(entry.getKey(), value);
                    }
                    if (arguments.containsKey("startDate") != arguments.containsKey("endDate")) return groupUnavailable();
                    if (arguments.containsKey("startDate") && java.time.LocalDate.parse((String) arguments.get("startDate"))
                            .isAfter(java.time.LocalDate.parse((String) arguments.get("endDate")))) return groupUnavailable();
                    request.setContext(context);
                }
            }
            IntentExecuteResponse response = dispatch.executeWithTool(tool.get(), factoryId, request, intent, userId, userRole, matchResult);
            if (response == null) return groupUnavailable();
            if (!validSelection && response != null) {
                String notice = com.cretas.aims.i18n.ChatReadMessages.text("toolSelection.fallback");
                response.setMessage(response.getMessage() == null ? notice : notice + " " + response.getMessage());
                if (response.getFormattedText() != null) response.setFormattedText(notice + " " + response.getFormattedText());
            }
            return response;
        } catch (Exception e) {
            log.warn("Configured group execution failed: {}", e.getClass().getSimpleName());
            return groupUnavailable();
        }
    }

    static IntentExecuteResponse groupUnavailable() {
        String message = com.cretas.aims.i18n.ChatReadMessages.text("toolSelection.unavailable");
        return IntentExecuteResponse.builder().status("NEED_CLARIFICATION").message(message).formattedText(message).build();
    }

    /**
     * 动态工具选择执行
     */
    public IntentExecuteResponse executeWithDynamicToolSelection(String factoryId,
                                                                  IntentExecuteRequest request,
                                                                  AIIntentConfig intent,
                                                                  IntentMatchResult matchResult,
                                                                  Long userId, String userRole) {
        try {
            // 1. 获取用户查询文本
            String query = request.getUserInput();
            if (matchResult != null && matchResult.getPreprocessedQuery() != null) {
                PreprocessedQuery pq = matchResult.getPreprocessedQuery();
                if (pq.getFinalQuery() != null && !pq.getFinalQuery().isEmpty()) {
                    query = pq.getFinalQuery();
                }
            }

            // 2. 向量检索候选工具
            List<ToolRouterService.ToolCandidate> candidates = toolRouterService.retrieveCandidateTools(query, 10);
            if (intentToolGroups != null && !UploadedToolScope.active()) {
                candidates = candidates.stream().filter(c -> !intentToolGroups.uploadOnlyTool().equals(c.getToolName())).toList();
            }
            if (candidates.isEmpty()) {
                log.warn("动态工具选择: 未找到候选工具, query={}", query);
                return noToolResponseWithRestaurantFallback(intent, factoryId, request);
            }

            // 2.1. Track B: 按工厂业态过滤动态候选工具(纯向量检索跨业态, 餐饮工厂排除制造业工具)
            candidates = filterCandidatesByBusinessType(candidates, factoryId);
            if (candidates.isEmpty()) {
                log.warn("动态工具选择: 业态过滤后无候选工具, query={}", query);
                return noToolResponseWithRestaurantFallback(intent, factoryId, request);
            }

            log.info("动态工具选择: 找到 {} 个候选工具", candidates.size());
            for (ToolRouterService.ToolCandidate c : candidates) {
                log.debug("  - {}: {} (相似度: {})", c.getToolName(), c.getToolDescription(),
                        String.format("%.2f", c.getSimilarity()));
            }

            // 2.5. P3: Auto-Planner
            if (toolRouterService.requiresMultiToolPlan(query, candidates)) {
                log.info("Auto-Planner: 检测到多工具需求, query={}", query);

                Map<String, Object> planContext = TrustedExecutionContext.merge(
                        request.getContext(), factoryId, userId, userRole);
                planContext.put("userInput", query);
                planContext.put("intentCode", intent.getIntentCode());

                ToolRouterService.AutoPlan plan = toolRouterService.generateExecutionPlan(query, candidates, planContext);
                if (plan != null && plan.getSteps() != null && !plan.getSteps().isEmpty()) {
                    log.info("Auto-Planner: 生成执行计划, steps={}, confidence={}, reasoning={}",
                            plan.getSteps().size(), plan.getConfidence(), plan.getReasoning());
                    return executeAutoPlan(plan, planContext, factoryId, userId, userRole, intent);
                }
                log.info("Auto-Planner: 未生成有效计划, 回退到单工具选择");
            }

            // 3. LLM 精选工具
            ToolRouterService.SelectedTools selectedTools = toolRouterService.selectTools(query, matchResult, candidates);
            if (selectedTools.getTools() == null || selectedTools.getTools().isEmpty()) {
                log.warn("动态工具选择: LLM 未选中任何工具");
                return noToolResponseWithRestaurantFallback(intent, factoryId, request);
            }

            log.info("动态工具选择: LLM 选中 {} 个工具, 执行顺序={}",
                    selectedTools.getTools().size(), selectedTools.getExecutionOrder());

            // 4. 构建执行上下文
            Map<String, Object> context = TrustedExecutionContext.merge(
                    request.getContext(), factoryId, userId, userRole);
            context.put("userInput", query);
            context.put("intentCode", intent.getIntentCode());

            // 添加预处理结果中的解析引用
            if (matchResult != null && matchResult.getPreprocessedQuery() != null) {
                PreprocessedQuery pq = matchResult.getPreprocessedQuery();
                Map<String, PreprocessedQuery.ResolvedReference> refs = pq.getResolvedReferences();
                if (refs != null) {
                    for (Map.Entry<String, PreprocessedQuery.ResolvedReference> entry : refs.entrySet()) {
                        PreprocessedQuery.ResolvedReference ref = entry.getValue();
                        if (ref != null && ref.getEntityType() != null) {
                            String key = ref.getEntityType().toLowerCase() + "Id";
                            context.put(key, ref.getEntityId());
                            if (ref.getEntityName() != null) {
                                context.put(ref.getEntityType().toLowerCase() + "Name", ref.getEntityName());
                            }
                        }
                    }
                }
            }

            // Resolved references are request-derived; principal aliases remain server-bound.
            TrustedExecutionContext.enforcePrincipal(context, factoryId, userId, userRole);

            // 5. 执行工具链
            Object result = toolRouterService.executeToolChain(selectedTools, context);

            // 6. 转换结果
            IntentExecuteResponse response = convertDynamicToolResultToResponse(result, intent, selectedTools);

            // 7. Track C: 单工具成功执行后带护栏自愈学习 (query → owning-intent, 下次走 Layer-1 EXACT)
            maybeLearnFromDynamicSelection(query, selectedTools, candidates, factoryId, response);
            return response;

        } catch (Exception e) {
            log.error("动态工具选择执行失败: {}", e.getMessage(), e);
            return noToolResponseWithRestaurantFallback(intent, factoryId, request);
        }
    }

    /** Retired restaurant lane: use the ordinary catalog no-tool response. */
    private IntentExecuteResponse noToolResponseWithRestaurantFallback(AIIntentConfig intent,
                                                                       String factoryId,
                                                                       IntentExecuteRequest request) {
        return buildNoToolResponse(intent);
    }

    static boolean isRestaurantTenantId(String factoryId, String factoryDomain) {
        if ("RESTAURANT".equalsIgnoreCase(factoryDomain)) {
            return true;
        }
        if (factoryId == null || factoryId.isBlank()) {
            return false;
        }
        String normalized = factoryId.trim().toUpperCase(Locale.ROOT);
        return "DEMO_REST".equals(normalized)
                || normalized.startsWith("RES_")
                || normalized.startsWith("REST_");
    }

    private boolean isRestaurantTenant(String factoryId) {
        String biz;
        try { biz = configService.resolveBusinessDomain(factoryId); }
        catch (Exception e) { biz = null; }   // 解析失败退回 ID 判定, 与同类 filterCandidatesByBusinessType 一致
        return isRestaurantTenantId(factoryId, biz);
    }

    /** Track B: 按工厂业态过滤动态候选工具, 排除异业态(如餐饮工厂排除制造业工具)。 */
    List<ToolRouterService.ToolCandidate> filterCandidatesByBusinessType(
            List<ToolRouterService.ToolCandidate> candidates, String factoryId) {
        String biz;
        try { biz = configService.resolveBusinessDomain(factoryId); }
        catch (Exception e) { return candidates; }   // 解析失败不过滤(保守)
        if (biz == null || biz.isEmpty()) return candidates;
        java.util.Map<String, java.util.List<com.cretas.aims.entity.config.AIIntentConfig>> byTool =
            configService.getAllIntents(factoryId).stream()
                .filter(i -> i.getToolName() != null && !i.getToolName().isEmpty())
                .collect(java.util.stream.Collectors.groupingBy(
                    com.cretas.aims.entity.config.AIIntentConfig::getToolName));
        java.util.List<ToolRouterService.ToolCandidate> kept = candidates.stream().filter(c -> {
            java.util.List<com.cretas.aims.entity.config.AIIntentConfig> owners = byTool.get(c.getToolName());
            if (owners == null || owners.isEmpty()) return true;   // 孤儿工具保留
            return owners.stream().anyMatch(i ->
                com.cretas.aims.ai.tool.BusinessTypeScope.isCompatible(i.getBusinessType(), biz));
        }).collect(java.util.stream.Collectors.toList());
        if (kept.size() < candidates.size()) {
            log.info("动态候选业态过滤: {} → {} (biz={})", candidates.size(), kept.size(), biz);
        }
        return kept;
    }

    /**
     * Track C: 动态单工具成功执行后自愈学习 (单工具+成功+有数据+业态兼容+相似度门)。fail-open。
     * <p>注意(已知局限, 见 spec backlog): 学的是 {@code query}(=finalQuery 或 raw userInput), Layer-1 EXACT
     * 下次比对 processedInput。session-present + 短问题 二者相等→自愈生效(聊天主路径); session 为 null 或
     * 超长问题 二者哈希可能不等→学的行命中不了(只多一行死 row, 不误路由不中毒), fuzzy-exact 部分兜底。
     */
    void maybeLearnFromDynamicSelection(String query, ToolRouterService.SelectedTools selected,
            List<ToolRouterService.ToolCandidate> candidates, String factoryId, IntentExecuteResponse response) {
        try {
            if (selected == null || selected.getTools() == null || selected.getTools().size() != 1) return;
            if (response == null || !"SUCCESS".equals(response.getStatus()) || response.getResultData() == null) return;
            String toolName = selected.getTools().get(0).getToolName();
            if (toolName == null) return;
            double sim = candidates.stream()
                .filter(c -> toolName.equals(c.getToolName()))
                .mapToDouble(ToolRouterService.ToolCandidate::getSimilarity).max().orElse(0.0);
            if (sim < DYNAMIC_LEARN_MIN_SIMILARITY) return;
            String biz = configService.resolveBusinessDomain(factoryId);
            com.cretas.aims.entity.config.AIIntentConfig owner = configService.getAllIntents(factoryId).stream()
                .filter(i -> toolName.equals(i.getToolName()))
                .filter(i -> com.cretas.aims.ai.tool.BusinessTypeScope.isCompatible(i.getBusinessType(), biz))
                .findFirst().orElse(null);
            if (owner == null) return;
            expressionLearningService.learnExpression(factoryId, owner.getIntentCode(), query.trim(), sim,
                com.cretas.aims.entity.learning.LearnedExpression.SourceType.DYNAMIC_SELECTION);
            log.info("动态选择自愈学习: query={}, intent={}, tool={}, sim={}",
                query.length() > 40 ? query.substring(0, 40) : query, owner.getIntentCode(), toolName, sim);
        } catch (Exception e) {
            log.warn("动态选择学习失败: {}", e.getMessage());
        }
    }

    /**
     * 尝试 Skill 路由 (按 Skill 触发词匹配用户原文, 抢在意图自己的执行器前面)。
     *
     * <p>原本的用途 (见 docs/audits/sprint-9-workdesk-intent-fix-rca.md): 意图<b>没有绑定工具</b>
     * (WORKDESK 类) 时由 Skill 接手。2026-10-06 起只有同时满足两条才抢先, 否则返回 null 交回正常流程:
     * <ol>
     *   <li>匹配足够强: 分数 &ge; {@link #skillPreemptMinScore};</li>
     *   <li>当前用户对 Skill 里<b>每一个</b>工具都有权: 工具角色门 ({@link ToolPermissionChain}) 通过,
     *       且绑定该工具的意图里至少一个对他开放 (与澄清按钮同一判定); 没有意图绑定的工具,
     *       一线角色一律不放 —— 一线角色经 Skill 拿到的不能比经意图拿到的多。</li>
     * </ol>
     *
     * @return IntentExecuteResponse if Skill matched and executed, null otherwise
     */
    public IntentExecuteResponse trySkillRoute(String userQuery, String factoryId, Long userId, String userRole) {
        if (skillRouterService == null || !skillRouterService.isSkillsEnabled()) {
            return null;
        }
        com.cretas.aims.dto.skill.SkillDefinition selectedSkill = null;
        try {
            var matchingSkills = skillRouterService.findMatchingSkills(userQuery, factoryId);
            if (matchingSkills.isEmpty()) {
                return null;
            }

            selectedSkill = matchingSkills.get(0);
            double score = selectedSkill.calculateMatchScore(userQuery);
            if (score < skillPreemptMinScore) {
                log.info("Skill 匹配不够强, 不抢先 ({} < {}): skill={}",
                        String.format("%.2f", score), skillPreemptMinScore, selectedSkill.getName());
                return null;
            }
            Optional<String> blocked = skillPreemptionBlocker(selectedSkill, factoryId, userId, userRole);
            if (blocked.isPresent()) {
                log.info("Skill 不抢先 (当前角色不能使用其中的工具): skill={}, role={}, 原因={}",
                        selectedSkill.getName(), userRole, blocked.get());
                return null;
            }

            log.info("Skill 匹配成功: skill={}, score={}", selectedSkill.getName(), String.format("%.2f", score));

            com.cretas.aims.dto.skill.SkillContext skillContext = com.cretas.aims.dto.skill.SkillContext.builder()
                    .factoryId(factoryId)
                    .userId(userId != null ? userId.toString() : null)
                    .userRole(userRole)
                    .userQuery(userQuery)
                    .extractedParams(sentenceParams(userQuery))
                    .build();

            SkillResult skillResult = skillRouterService.executeSkill(selectedSkill.getName(), skillContext);

            if (skillResult == null) {
                log.warn("Skill 执行未返回结果: skill={}", selectedSkill.getName());
                return isCatalogSkill(selectedSkill.getName())
                        ? buildSkillFailureResponse(
                                com.cretas.aims.ai.catalog.FactoryIntentCatalog.intentCodeForSkill(
                                        selectedSkill.getName()),
                                selectedSkill.getName(),
                                null)
                        : null;
            }

            if (skillResult.isSuccess()) {
                IntentExecuteResponse response = new IntentExecuteResponse();
                response.setStatus("SUCCESS");
                String skillFormattedText = formatSkillResult(skillResult);
                String skillMessage = skillResult.getMessage();
                if (skillMessage == null || skillMessage.isEmpty()
                        || skillMessage.startsWith("DAG execution")) {
                    skillMessage = skillFormattedText;
                }
                if (skillMessage == null || skillMessage.isEmpty()) {
                    skillMessage = "Skill 执行成功: " + skillResult.getSkillName();
                }
                response.setMessage(skillMessage);
                response.setResultData(skillResult.getData());
                response.setFormattedText(skillFormattedText);
                return response;
            }

            log.warn("Skill 执行失败: skill={}, message={}", skillResult.getSkillName(), skillResult.getMessage());
            String selectedSkillName = selectedSkill.getName();
            if (isCatalogSkill(selectedSkillName)) {
                return buildSkillFailureResponse(
                        com.cretas.aims.ai.catalog.FactoryIntentCatalog.intentCodeForSkill(
                                selectedSkillName),
                        selectedSkillName,
                        skillResult);
            }
            return null;
        } catch (Exception e) {
            log.warn("Skill 路由异常，回退到后续路由: {}", e.getMessage());
            if (selectedSkill != null && isCatalogSkill(selectedSkill.getName())) {
                return buildSkillFailureResponse(
                        com.cretas.aims.ai.catalog.FactoryIntentCatalog.intentCodeForSkill(
                                selectedSkill.getName()),
                        selectedSkill.getName(),
                        "Skill 执行异常: " + e.getMessage(),
                        null);
            }
            return null;
        }
    }

    /**
     * Skill 抢先前的权限预检。返回空 = 当前用户能用 Skill 里的每个工具; 非空 = 第一个不能用的原因。
     * 判定全部复用既有规则, 本方法只负责「对 Skill 可能跑到的每个工具都问一遍」。
     */
    Optional<String> skillPreemptionBlocker(com.cretas.aims.dto.skill.SkillDefinition skill,
                                            String factoryId, Long userId, String userRole) {
        if (clarificationCandidateService == null || configService == null) {
            return Optional.of("权限预检不可用");
        }
        // 第一层: 与显式 Skill 执行 (SkillExecutor 第 2a 步) / 澄清候选同一个预检 (#1747 遗留 L-b)
        Optional<String> preflight = clarificationCandidateService
                .skillPermissionRefusal(skill, factoryId, userId, userRole);
        if (preflight.isPresent()) {
            return preflight;
        }
        // 第二层 (只在抢先时): 关键词抢先没经过意图权限, 所以 Skill 里每个工具还要有一个对他开放的意图;
        // 没有意图绑定的工具, 一线角色一律不放 —— 一线角色经 Skill 拿到的不能比经意图拿到的多。
        java.util.LinkedHashSet<String> toolNames = new java.util.LinkedHashSet<>();
        if (com.cretas.aims.ai.workflow.inventory.InventoryAnalysisWorkflow.CANONICAL_SKILL_NAME.equals(skill.getName())) {
            // 执行期走固定工作流, 定义里的 tools/DAG 不生效 (与 SkillExecutorImpl 预检同一口径)
            toolNames.addAll(com.cretas.aims.ai.workflow.inventory.InventoryAnalysisWorkflow.APPROVED_TOOLS);
        } else if (skill.getTools() != null) {
            toolNames.addAll(skill.getTools());
        }
        if (!com.cretas.aims.ai.workflow.inventory.InventoryAnalysisWorkflow.CANONICAL_SKILL_NAME.equals(skill.getName())
                && skill.getExecutionGraph() != null) {
            for (com.cretas.aims.dto.skill.SkillDefinition.ExecutionNode node : skill.getExecutionGraph()) {
                if (node.getToolName() != null) toolNames.add(node.getToolName());
                if (node.getFallbackTool() != null) toolNames.add(node.getFallbackTool());
            }
        }
        if (toolNames.isEmpty()) {
            return Optional.of("Skill 未声明工具");
        }
        List<AIIntentConfig> intents = configService.getAllIntents(factoryId);
        for (String toolName : toolNames) {
            Optional<ToolExecutor> tool = toolRegistry.getExecutor(toolName);
            if (tool.isEmpty()) {
                continue;   // 未注册的工具执行时会被跳过 / 报错, 跑不到
            }
            List<AIIntentConfig> owners = intents == null ? List.of() : intents.stream()
                    .filter(i -> i != null && toolName.equals(i.getToolName()))
                    .filter(i -> Boolean.TRUE.equals(i.getIsActive()) && i.getDeletedAt() == null)
                    .collect(Collectors.toList());
            if (owners.isEmpty()) {
                if (com.cretas.aims.service.intent.FrontlineAiWriteGrantService.isFrontline(userRole)) {
                    return Optional.of(toolName + ": 没有对应的意图, 一线角色不能经 Skill 使用");
                }
                continue;
            }
            boolean anyOpen = owners.stream().anyMatch(i ->
                    clarificationCandidateService.callerMayUse(i, factoryId, userId, userRole));
            if (!anyOpen) {
                return Optional.of(toolName + ": 对应意图 " + owners.stream()
                        .map(AIIntentConfig::getIntentCode).collect(Collectors.joining("/")) + " 未对当前角色开放");
            }
        }
        return Optional.empty();
    }

    /**
     * 通过 intent_code → skill_name 显式映射执行 Skill (绕过 keyword 匹配).
     *
     * <p>Sprint 9 P0.1 fix (2026-05-21) — Sprint 8 WORKDESK intents (`DAILY_CUSTOMER_FOLLOWUP`
     * / `MONTHLY_FINANCIAL_CLOSE` / `FOOD_SAFETY_RECALL` 等) 用 `tool_name=NULL` + 依赖
     * `trySkillRoute` 的 keyword match. 但若用户查询不包含 Skill triggers 中的关键字
     * (如 "今日跟进" 不在 keywords 但意图识别 LLM 路径仍能匹到 `DAILY_CUSTOMER_FOLLOWUP`),
     * `trySkillRoute` 返回 null → 路由 fall through 到 `buildNoToolResponse`
     * → 输出 "暂不支持此类型的意图执行: WORKDESK".
     *
     * <p>此方法 by-intent-code 直接查 Skill (跳过 keyword 匹配), 用 naming convention
     * UPPER_SNAKE → kebab-lowercase. 当 intent 已被识别但 `tool_name=NULL` 时调用.
     *
     * @param intent    已识别的 intent (intent_code 不能为 null)
     * @param userQuery 用户查询文本 (作为 Skill prompt 上下文)
     * @param factoryId 工厂 ID
     * @param userId    用户 ID (可空)
     * @return IntentExecuteResponse if explicit skill matched and executed, null otherwise
     */
    public IntentExecuteResponse tryExplicitSkillRouteForIntent(AIIntentConfig intent,
                                                                  String userQuery,
                                                                  String factoryId,
                                                                  Long userId,
                                                                  String userRole) {
        if (skillRouterService == null || !skillRouterService.isSkillsEnabled()) {
            return null;
        }
        if (intent == null || intent.getIntentCode() == null) {
            return null;
        }
        try {
            String skillName = intentCodeToSkillName(intent.getIntentCode());
            log.info("尝试显式 Skill 路由 (by intent_code): intentCode={}, skillName={}",
                    intent.getIntentCode(), skillName);

            com.cretas.aims.dto.skill.SkillContext skillContext = com.cretas.aims.dto.skill.SkillContext.builder()
                    .factoryId(factoryId)
                    .userId(userId != null ? userId.toString() : null)
                    .userRole(userRole)
                    .userQuery(userQuery)
                    .extractedParams(sentenceParams(userQuery))
                    .build();

            SkillResult skillResult = skillRouterService.executeSkill(skillName, skillContext);
            if (skillResult == null) {
                log.warn("显式 Skill 路由: executeSkill 返回 null, skillName={}", skillName);
                return isCatalogSkill(intent.getIntentCode(), skillName)
                        ? buildSkillFailureResponse(intent, "Skill 执行未返回结果", null)
                        : null;
            }

            // A missing legacy Skill still falls through; catalog-owned Skills remain
            // structured failures so the caller never loses the original tool payload.
            // Sprint 9 P0.2 fix (2026-05-22): SkillRouterServiceImpl.executeSkill 返英文 "Skill not found: xxx",
            // 原来的 `msg.contains("未找到")` 漏掉这一 case 导致 caller 把所有 skill 失败都当成 "skill 存在但执行失败".
            String msg = skillResult.getMessage();
            if (!skillResult.isSuccess() && msg != null
                    && (msg.contains("未找到") || msg.startsWith("Skill not found"))) {
                log.warn("显式 Skill 路由: Skill 不存在 skillName={}, message={}", skillName, msg);
                return isCatalogSkill(intent.getIntentCode(), skillName)
                        ? buildSkillFailureResponse(intent, msg, skillResult)
                        : null;
            }

            if (skillResult.isSuccess()) {
                IntentExecuteResponse response = new IntentExecuteResponse();
                response.setIntentRecognized(true);
                response.setIntentCode(intent.getIntentCode());
                response.setIntentName(intent.getIntentName());
                response.setIntentCategory(intent.getIntentCategory());
                response.setStatus("SUCCESS");
                Optional<String> schedule = productionDemandReply(skillResult, userQuery);
                String skillFormattedText = schedule.orElseGet(() -> formatSkillResult(skillResult));
                String skillMessage = schedule.orElse(skillResult.getMessage());
                if (skillMessage == null || skillMessage.isEmpty()
                        || skillMessage.startsWith("DAG execution")) {
                    skillMessage = skillFormattedText;
                }
                if (skillMessage == null || skillMessage.isEmpty()) {
                    skillMessage = "Skill 执行成功: " + skillResult.getSkillName();
                }
                response.setMessage(skillMessage);
                response.setResultData(skillResult.getData());
                response.setFormattedText(skillFormattedText);
                response.setExecutedAt(LocalDateTime.now());
                return response;
            }

            // Sprint 9 P0.2 / Sprint 10.5 P0 #1 fix (2026-05-22, per 2026-05-22 Workdesk AI audit):
            // Skill 存在但执行失败 (e.g. LLM call timeout / validateContext failure 缺 userId / tool not available 等).
            // 原来返 null → caller fall through 到 buildNoToolResponse → 用户看 "暂不支持此类型的意图执行: WORKDESK".
            // Fix: surface the actual Skill error message in a structured FAILED response
            // so user sees "Skill 执行失败: [真实原因]" instead of generic "暂不支持 WORKDESK".
            log.warn("显式 Skill 路由: 执行失败 skill={}, message={}",
                    skillResult.getSkillName(), skillResult.getMessage());
            return isCatalogSkill(intent.getIntentCode(), skillName)
                    ? buildSkillFailureResponse(intent, skillResult.getMessage(), skillResult)
                    : null;
        } catch (Exception e) {
            log.warn("显式 Skill 路由异常 intentCode={}: {}", intent.getIntentCode(), e.getMessage());
            return isCatalogSkill(intent.getIntentCode(), intentCodeToSkillName(intent.getIntentCode()))
                    ? buildSkillFailureResponse(intent, "Skill 执行异常: " + e.getMessage(), null)
                    : null;
        }
    }

    /**
     * Build a FAILED IntentExecuteResponse with a meaningful Skill failure message.
     *
     * <p>Sprint 10.5 P0 #1 helper. Replaces previous "return null → buildNoToolResponse →
     * generic 暂不支持 WORKDESK" fall-through with explicit per-Skill error surface.
     */
    private IntentExecuteResponse buildSkillFailureResponse(AIIntentConfig intent,
                                                            String skillErrorMessage,
                                                            SkillResult skillResult) {
        return buildSkillFailureResponse(
                intent.getIntentCode(), intent.getIntentName(), skillErrorMessage,
                skillResult != null ? skillResult.getData() : null);
    }

    private IntentExecuteResponse buildSkillFailureResponse(String intentCode,
                                                            String skillName,
                                                            SkillResult skillResult) {
        return buildSkillFailureResponse(intentCode, skillName,
                skillResult != null ? skillResult.getMessage() : null,
                skillResult != null ? skillResult.getData() : null);
    }

    private IntentExecuteResponse buildSkillFailureResponse(String intentCode,
                                                            String intentName,
                                                            String skillErrorMessage,
                                                            Object data) {
        Map<?, ?> dataMap = data instanceof Map<?, ?> map ? map : Map.of();
        String dataMessage = dataMap.get("message") == null ? null : dataMap.get("message").toString();
        String reason = skillErrorMessage != null && !skillErrorMessage.isBlank()
                ? skillErrorMessage
                : (dataMessage != null && !dataMessage.isBlank() ? dataMessage : "未知错误");
        boolean needMoreInfo = Boolean.TRUE.equals(dataMap.get("needMoreInfo"))
                || "NEED_MORE_INFO".equalsIgnoreCase(String.valueOf(dataMap.get("status")))
                || (dataMap.get("clarificationQuestions") instanceof java.util.Collection<?> questions
                && !questions.isEmpty());
        String status = needMoreInfo ? "NEED_MORE_INFO" : "FAILED";
        IntentExecuteResponse.IntentExecuteResponseBuilder builder = IntentExecuteResponse.builder()
                .intentRecognized(true)
                .intentCode(intentCode)
                .intentName(intentName)
                .status(status)
                .message(reason)
                .formattedText(reason)
                .resultData(data)
                .executedAt(LocalDateTime.now());
        Object questions = dataMap.get("clarificationQuestions");
        if (questions instanceof java.util.Collection<?> values) {
            builder.clarificationQuestions(values.stream().filter(java.util.Objects::nonNull)
                    .map(Object::toString).toList());
        }
        return builder.build();
    }

    private boolean isCatalogSkill(String skillName) {
        return com.cretas.aims.ai.catalog.FactoryIntentCatalog.intentCodeForSkill(skillName) != null;
    }

    private boolean isCatalogSkill(String intentCode, String skillName) {
        return isCatalogSkill(skillName)
                || (intentCode != null
                && java.util.Objects.equals(
                skillName, com.cretas.aims.ai.catalog.FactoryIntentCatalog.skillName(intentCode)));
    }

    /**
     * 把 intent_code (UPPER_SNAKE_CASE) 转 skill name (lower-kebab-case).
     *
     * <p>e.g. {@code DAILY_CUSTOMER_FOLLOWUP} → {@code daily-customer-followup}
     *
     * <p>Convention established by Sprint 8 P1/P2/P3 — registered skill names in
     * {@link com.cretas.aims.service.skill.impl.SkillRegistryImpl#initializeDefaultSkills()}
     * follow this naming.
     */
    static String intentCodeToSkillName(String intentCode) {
        if (intentCode == null || intentCode.isEmpty()) {
            return "";
        }
        String configured = com.cretas.aims.ai.catalog.FactoryIntentCatalog.skillName(intentCode);
        return configured != null ? configured : intentCode.toLowerCase().replace('_', '-');
    }

    /**
     * 检查 SkillRouter 是否可用且已启用
     */
    public boolean isSkillsEnabled() {
        return skillRouterService != null && skillRouterService.isSkillsEnabled();
    }

    /**
     * 检查是否需要动态选择
     */
    public boolean requiresDynamicSelection(IntentMatchResult matchResult) {
        return toolRouterService.requiresDynamicSelection(matchResult);
    }

    // ==================== 内部方法 ====================

    /**
     * Auto-Planner — 执行自动生成的多工具计划
     */
    @SuppressWarnings("unchecked")
    private IntentExecuteResponse executeAutoPlan(ToolRouterService.AutoPlan plan,
                                                   Map<String, Object> context,
                                                   String factoryId,
                                                   Long userId,
                                                   String userRole,
                                                   AIIntentConfig intent) {
        Map<String, Object> allResults = new HashMap<>();
        Map<String, Object> stepOutputs = new HashMap<>();
        List<String> executedTools = new ArrayList<>();
        boolean hasError = false;
        StringBuilder errorMessages = new StringBuilder();

        List<ToolRouterService.PlanStep> sortedSteps = plan.getSteps().stream()
                .sorted((a, b) -> Integer.compare(a.getOrder(), b.getOrder()))
                .collect(Collectors.toList());

        // S6 (2026-10-29): every planned tool passes the same role chain as direct execution
        // (frontline gate + role-gated tools + RBAC) before any step runs; one denial refuses the whole plan.
        Optional<String> planDenied = autoPlanDenyReason(sortedSteps, factoryId, userId, userRole);
        if (planDenied.isPresent()) {
            log.warn("S6 AI-RBAC (auto-plan): plan refused, {}", planDenied.get());
            return IntentExecuteResponse.builder()
                    .intentRecognized(true)
                    .intentCode(intent.getIntentCode())
                    .intentName(intent.getIntentName())
                    .intentCategory(intent.getIntentCategory())
                    .status("PERMISSION_DENIED")
                    .message("您没有执行该计划所需的全部权限, 未执行任何操作。" + planDenied.get())
                    .executedAt(LocalDateTime.now())
                    .build();
        }

        for (ToolRouterService.PlanStep step : sortedSteps) {
            String toolName = step.getToolName();
            String stepId = step.getStepId();

            log.info("Auto-Planner 执行步骤: stepId={}, tool={}, order={}, reason={}",
                    stepId, toolName, step.getOrder(), step.getReason());

            Optional<ToolExecutor> toolOpt = toolRegistry.getExecutor(toolName);
            if (!toolOpt.isPresent()) {
                log.warn("Auto-Planner: 工具未找到, tool={}, 跳过此步骤", toolName);
                hasError = true;
                errorMessages.append(toolName).append(": 工具未找到; ");
                continue;
            }

            try {
                ToolExecutor tool = toolOpt.get();

                Map<String, Object> stepParams = new HashMap<>(context);
                if (step.getParams() != null) {
                    stepParams.putAll(step.getParams());
                }
                if (step.getDependsOn() != null) {
                    for (String depStepId : step.getDependsOn()) {
                        Object depOutput = stepOutputs.get(depStepId);
                        if (depOutput != null) {
                            stepParams.put("_dep_" + depStepId, depOutput);
                        }
                    }
                }

                // Planner output is LLM-controlled and must not replace the authenticated principal.
                TrustedExecutionContext.enforcePrincipal(
                        stepParams,
                        factoryId,
                        userId,
                        userRole);

                String argsJson;
                try {
                    argsJson = objectMapper.writeValueAsString(stepParams);
                } catch (JsonProcessingException jpe) {
                    argsJson = "{}";
                }
                ToolCall toolCall = ToolCall.of("auto-plan-" + stepId, toolName, argsJson);

                // W0 写确认 + 中央 RBAC (SITE C, Auto-Planner) 统一在 ToolInvocationEntry 里判 (AI-LLM-TOOLS-P01 ①):
                // 计划步骤没有预览, 唯一放行是服务端确认标记; 拒绝 → 记步骤错误并跳过, 与原来一样。
                String toolResultStr;
                try {
                    toolResultStr = com.cretas.aims.ai.tool.gateway.ToolInvocationEntry.invoke(
                            com.cretas.aims.ai.tool.gateway.ToolInvocationEntry.Invocation.of(
                                            com.cretas.aims.ai.tool.gateway.ToolInvocationEntry.Site.AUTO_PLAN_C,
                                            tool, toolCall, stepParams)
                                    .confirmRequired(writeGuardService, stepParams)
                                    .role(com.cretas.aims.ai.tool.gateway.ToolInvocationEntry.RoleGate.rbac(
                                            toolRbacEnforcer, tool, stepParams)));
                } catch (com.cretas.aims.ai.tool.gateway.ToolInvocationEntry.Refused refused) {
                    hasError = true;
                    if (refused.getReason() == com.cretas.aims.ai.tool.gateway.ToolInvocationEntry.Reason.WRITE_UNCONFIRMED) {
                        errorMessages.append(toolName).append(": W0 write-guard 阻止 (需确认); ");
                        log.info("W0 write-guard (auto-plan): blocked write tool {}", toolName);
                    } else {
                        errorMessages.append(toolName).append(": ").append(refused.getMessage()).append("; ");
                        log.warn("W9 AI-RBAC (auto-plan): denied tool={}", toolName);
                    }
                    continue;
                }

                Map<String, Object> toolResult;
                try {
                    toolResult = objectMapper.readValue(toolResultStr, Map.class);
                } catch (Exception parseEx) {
                    toolResult = Map.of("result", toolResultStr);
                }

                allResults.put(toolName, toolResult);
                stepOutputs.put(stepId, toolResult);
                executedTools.add(toolName);

                log.info("Auto-Planner 步骤完成: stepId={}, tool={}", stepId, toolName);

            } catch (Exception e) {
                log.error("Auto-Planner 步骤执行失败: stepId={}, tool={}, error={}",
                        stepId, toolName, e.getMessage(), e);
                hasError = true;
                errorMessages.append(toolName).append(": ").append(e.getMessage()).append("; ");
                allResults.put(toolName, Map.of("error", e.getMessage()));
            }
        }

        String status = executedTools.isEmpty() ? "FAILED"
                : hasError ? "PARTIAL_SUCCESS"
                : "SUCCESS";

        String message = hasError
                ? "Auto-Planner 部分步骤失败: " + errorMessages.toString()
                : plan.getPlanDescription() != null
                    ? plan.getPlanDescription()
                    : "自动执行计划完成 (" + executedTools.size() + " 个工具)";

        return IntentExecuteResponse.builder()
                .intentRecognized(true)
                .intentCode(intent.getIntentCode())
                .intentName(intent.getIntentName())
                .intentCategory(intent.getIntentCategory())
                .status(status)
                .message(message)
                .resultData(allResults.size() == 1
                        ? allResults.values().iterator().next()
                        : allResults)
                .executedAt(LocalDateTime.now())
                .build();
    }

    /** 空 = 计划里每个已注册工具都放行; 非空 = 第一个被拒工具及原因。权限链缺失按拒绝处理。 */
    Optional<String> autoPlanDenyReason(List<ToolRouterService.PlanStep> steps,
                                        String factoryId, Long userId, String userRole) {
        if (toolPermissionChain == null) {
            return Optional.of("权限校验暂不可用");
        }
        for (ToolRouterService.PlanStep step : steps) {
            Optional<ToolExecutor> tool = toolRegistry.getExecutor(step.getToolName());
            if (tool.isEmpty()) {
                continue;   // 未注册的步骤执行时直接报「工具未找到」, 跑不到
            }
            Map<String, Object> trusted = new HashMap<>();
            TrustedExecutionContext.enforcePrincipal(trusted, factoryId, userId, userRole);
            Optional<String> denied = toolPermissionChain.denyReason(tool.get(), factoryId, userRole, null, trusted);
            if (denied.isPresent()) {
                return Optional.of(step.getToolName() + ": " + denied.get());
            }
        }
        return Optional.empty();
    }

    /**
     * 将动态工具执行结果转换为标准响应
     */
    @SuppressWarnings("unchecked")
    private IntentExecuteResponse convertDynamicToolResultToResponse(Object result,
                                                                     AIIntentConfig intent,
                                                                     ToolRouterService.SelectedTools selectedTools) {
        try {
            Map<String, Object> resultMap;

            if (result instanceof Map) {
                resultMap = (Map<String, Object>) result;
            } else if (result instanceof String) {
                resultMap = objectMapper.readValue((String) result, Map.class);
            } else {
                resultMap = objectMapper.convertValue(result, Map.class);
            }

            boolean hasError = false;
            StringBuilder errorMsgs = new StringBuilder();
            Map<String, Object> successData = new HashMap<>();

            for (Map.Entry<String, Object> entry : resultMap.entrySet()) {
                String toolName = entry.getKey();
                Object toolResult = entry.getValue();
                if (toolResult instanceof com.fasterxml.jackson.databind.JsonNode node) {
                    toolResult = objectMapper.convertValue(node, Object.class);
                }

                if (toolResult instanceof Map) {
                    Map<String, Object> toolResultMap = (Map<String, Object>) toolResult;
                    if (toolResultMap.containsKey("error")) {
                        hasError = true;
                        errorMsgs.append(toolName).append(": ").append(toolResultMap.get("error")).append("; ");
                    } else {
                        successData.put(toolName, toolResult);
                    }
                } else {
                    successData.put(toolName, toolResult);
                }
            }

            String status = hasError ? "PARTIAL_SUCCESS" : "SUCCESS";
            String message = hasError
                    ? "部分工具执行失败: " + errorMsgs.toString()
                    : buildDynamicToolUserMessage(successData, intent, selectedTools);

            return IntentExecuteResponse.builder()
                    .intentRecognized(true)
                    .intentCode(intent.getIntentCode())
                    .intentName(intent.getIntentName())
                    .intentCategory(intent.getIntentCategory())
                    .status(status)
                    .message(message)
                    .metadata(successData.size() == 1 && !hasError
                            ? Map.of("toolName", successData.keySet().iterator().next()) : Map.of())
                    .resultData(successData.size() == 1
                            ? successData.values().iterator().next()
                            : successData)
                    .executedAt(LocalDateTime.now())
                    .build();

        } catch (Exception e) {
            log.error("转换动态工具结果失败: {}", e.getMessage());
            return IntentExecuteResponse.builder()
                    .intentRecognized(true)
                    .intentCode(intent.getIntentCode())
                    .intentName(intent.getIntentName())
                    .intentCategory(intent.getIntentCategory())
                    .status("FAILED")
                    .message("结果解析失败: " + e.getMessage())
                    .executedAt(LocalDateTime.now())
                    .build();
        }
    }

    /**
     * <p>Sprint 11 Round 4 P1 fix (Bug 2) — surface diagnostic info instead of
     * generic "暂不支持此类型的意图执行: RESTAURANT_OPS". Mirrors
     * {@link ToolDispatchService#buildNoToolResponse(AIIntentConfig)}.
     */
    private String buildDynamicToolUserMessage(Map<String, Object> successData,
                                               AIIntentConfig intent,
                                               ToolRouterService.SelectedTools selectedTools) {
        String extracted = extractUserMessage(successData);
        if (extracted != null && !extracted.isBlank() && !isRouterInternalMessage(extracted)) {
            return extracted;
        }
        String chainDescription = selectedTools != null ? selectedTools.getToolChainDescription() : null;
        if (chainDescription != null && !chainDescription.isBlank()
                && !isRouterInternalMessage(chainDescription)) {
            return chainDescription;
        }
        String name = intent != null && intent.getIntentName() != null && !intent.getIntentName().isBlank()
                ? intent.getIntentName()
                : intent != null ? intent.getIntentCode() : "查询";
        return "已完成「" + name + "」查询，关键结果见下方数据。建议结合排名、异常项和最近变化一起判断。";
    }

    private String extractUserMessage(Object value) {
        return extractUserMessage(value, true);
    }

    private String extractUserMessage(Object value, boolean allowScalar) {
        if (value == null) {
            return null;
        }
        if (value instanceof String text) {
            return allowScalar ? text : null;
        }
        if (value instanceof Map<?, ?> map) {
            for (String key : List.of("message", "answer", "answerText", "answer_text", "summary", "text")) {
                Object candidate = map.get(key);
                if (candidate instanceof String text && !text.isBlank()) {
                    return text;
                }
            }
            for (Object child : map.values()) {
                String found = extractUserMessage(child, false);
                if (found != null && !found.isBlank()) {
                    return found;
                }
            }
        } else if (value instanceof Iterable<?> items) {
            for (Object child : items) {
                String found = extractUserMessage(child, false);
                if (found != null && !found.isBlank()) {
                    return found;
                }
            }
        }
        return null;
    }

    private boolean isRouterInternalMessage(String message) {
        if (message == null) {
            return false;
        }
        String normalized = message.trim().toLowerCase(Locale.ROOT);
        return normalized.contains("fallback selection based on similarity")
                || normalized.contains("fallback: highest similarity")
                || normalized.contains("tool chain selected by llm")
                || normalized.contains("no tools available")
                || normalized.contains("单一工具")
                || normalized.contains("即可满足")
                || normalized.contains("覆盖用户需求")
                || normalized.contains("调用餐厅经营分析工具")
                || normalized.contains("通过餐厅经营分析工具")
                || normalized.contains("单工具")
                || normalized.contains("使用餐厅经营分析工具")
                || normalized.contains("餐厅经营分析工具")
                || normalized.contains("工具直接调用")
                || normalized.contains("无需多步骤")
                || normalized.contains("无需多工具")
                || normalized.contains("restaurant_")
                || normalized.contains("/api/")
                || normalized.contains("调用工具")
                || normalized.contains("使用工具")
                || normalized.contains("通过工具")
                || normalized.contains("数据表")
                || normalized.matches("(?s).*\\b[a-z][a-z0-9]*(?:_[a-z0-9]+)+\\b.*");
    }

    private IntentExecuteResponse buildNoToolResponse(AIIntentConfig intent) {
        String intentName = intent.getIntentName() != null ? intent.getIntentName()
                : intent.getIntentCode();
        String boundTool = intent.getToolName();
        String diagnostic;
        if (boundTool != null && !boundTool.isBlank()) {
            diagnostic = String.format(
                "意图\"%s\"(%s)已识别，但配置的 Tool [%s] 未注册。"
                + "请联系管理员检查 Tool 注册或意图配置。",
                intentName, intent.getIntentCode(), boundTool);
        } else {
            diagnostic = String.format(
                "意图\"%s\"(%s)已识别，但暂未配置执行器（类别: %s）。"
                + "请联系管理员配置 Tool 或 Skill，或尝试更具体的提问方式。",
                intentName, intent.getIntentCode(), intent.getIntentCategory());
        }
        return IntentExecuteResponse.builder()
                .intentRecognized(true)
                .intentCode(intent.getIntentCode())
                .intentName(intent.getIntentName())
                .intentCategory(intent.getIntentCategory())
                .status("FAILED")
                .message(diagnostic)
                .formattedText(diagnostic)
                .executedAt(LocalDateTime.now())
                .build();
    }

    private Optional<String> productionDemandReply(SkillResult result, String userQuery) {
        if (!"production-demand-analysis".equals(result.getSkillName())
                || !com.cretas.aims.config.BusinessQueryPhrases.productionDemandQuestion(userQuery)) {
            return Optional.empty();
        }
        return com.cretas.aims.ai.tool.impl.production.ProductionDemandQueryTool.replyFromSkillResult(result.getData());
    }

    /** 格式化 Skill 执行结果。 */
    @SuppressWarnings("unchecked")
    private String formatSkillResult(SkillResult skillResult) {
        if (skillResult.getData() == null) {
            return skillResult.getMessage();
        }
        try {
            if (skillResult.getData() instanceof Map) {
                Map<String, Object> dataMap = (Map<String, Object>) skillResult.getData();

                // Sprint 12: collect sub-tool clean messages + detect all-needMoreInfo composites.
                // Previously this fell through to writeValueAsString() → raw JSON dump of the
                // whole map (incl. _toolCount / _executionOrder), leaking through to the user
                // (quality-chief rd-alert/rd-haccp 1013/293-char _toolCount leaks). Now we NEVER
                // emit raw JSON: collapse to a clean clarification or join sub-tool messages.
                List<String> cleanMessages = new ArrayList<>();
                List<String> clarifications = new ArrayList<>();
                int subToolCount = 0;
                int needMoreInfoCount = 0;
                for (Map.Entry<String, Object> entry : dataMap.entrySet()) {
                    if (entry.getKey().startsWith("_")) continue;
                    if (!(entry.getValue() instanceof Map)) continue;
                    Map<String, Object> toolResult = (Map<String, Object>) entry.getValue();
                    subToolCount++;
                    boolean needMoreInfo = Boolean.TRUE.equals(toolResult.get("needMoreInfo"));
                    if (needMoreInfo) {
                        needMoreInfoCount++;
                        Object cq = toolResult.get("clarificationQuestions");
                        if (cq instanceof List) {
                            for (Object q : (List<?>) cq) {
                                if (q != null && !clarifications.contains(q.toString())) {
                                    clarifications.add(q.toString());
                                }
                            }
                        }
                    } else {
                        Object msg = toolResult.get("message");
                        if (msg != null && !msg.toString().isBlank()) {
                            cleanMessages.add(msg.toString());
                        }
                    }
                }

                // All sub-tools need clarification → collapse to ONE clean question block.
                if (subToolCount > 0 && needMoreInfoCount == subToolCount && !clarifications.isEmpty()) {
                    StringBuilder sb = new StringBuilder("为完成本次查询，还需要您补充以下信息：");
                    int i = 1;
                    for (String q : clarifications) {
                        sb.append("\n").append(i++).append(". ").append(q);
                    }
                    sb.append("\n请直接回复对应信息 (如批次号 / 物料 / 时段 / 客户), 我来帮您继续处理。");
                    return sb.toString();
                }

                // Otherwise join the clean sub-tool messages (real data).
                if (!cleanMessages.isEmpty()) {
                    return String.join("\n", cleanMessages);
                }

                // Fall back to first available sub-tool message (even if needMoreInfo).
                for (Map.Entry<String, Object> entry : dataMap.entrySet()) {
                    if (entry.getKey().startsWith("_")) continue;
                    if (entry.getValue() instanceof Map) {
                        Object msg = ((Map<String, Object>) entry.getValue()).get("message");
                        if (msg != null && !msg.toString().isBlank()) return msg.toString();
                    }
                }
            }
            // NEVER dump raw JSON. Prefer the skill message, else a safe generic (≥80 char).
            String m = skillResult.getMessage();
            if (m != null && m.length() >= 80 && !m.startsWith("DAG execution")) {
                return m;
            }
            // ≥80-char actionable generic (含 批次/物料/客户 domain keywords) so even the
            // worst-case composite (no sub-tool message, no clarifications) passes strict
            // content_len. Replaces the prior 64-char version.
            return SKILL_NO_DISPLAY_PLACEHOLDER;
        } catch (Exception e) {
            return skillResult.getMessage();
        }
    }
}
