package com.cretas.aims.service.scheduling.daily;

import com.cretas.aims.dto.scheduling.AutoScheduleItem;
import com.cretas.aims.dto.scheduling.ConstrainedSchedulePreview;
import com.cretas.aims.dto.scheduling.SchedulePreviewRequest;
import com.cretas.aims.dto.scheduling.DailyCapacityOverride;
import com.cretas.aims.dto.scheduling.DailyCapacityRequiredDTO;
import com.cretas.aims.dto.scheduling.GenerateScheduleRequest;
import com.cretas.aims.dto.scheduling.SchedulingPlanDTO;
import com.cretas.aims.dto.scheduling.StandardCapacityPreview;
import com.cretas.aims.entity.ProductType;
import com.cretas.aims.entity.ProductionBatch;
import com.cretas.aims.entity.ProductionLine;
import com.cretas.aims.entity.ProductionPlan;
import com.cretas.aims.entity.SchedulingPlan;
import com.cretas.aims.entity.enums.ProductionBatchStatus;
import com.cretas.aims.entity.enums.ProductionPlanStatus;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.repository.ProductTypeRepository;
import com.cretas.aims.repository.ProductionBatchRepository;
import com.cretas.aims.repository.ProductionLineRepository;
import com.cretas.aims.repository.ProductionPlanRepository;
import com.cretas.aims.repository.RawMaterialTypeRepository;
import com.cretas.aims.repository.SchedulingPlanRepository;
import com.cretas.aims.repository.inventory.FinishedGoodsBatchRepository;
import com.cretas.aims.service.bom.PlanBomItems;
import com.cretas.aims.service.scheduling.core.SchedulingPlanCrudService;
import com.cretas.aims.service.scheduling.daily.DailyCapacityEngine.DayOut;
import com.cretas.aims.service.scheduling.daily.DailyCapacityEngine.Job;
import com.cretas.aims.service.scheduling.daily.DailyCapacityEngine.JobOut;
import com.cretas.aims.service.scheduling.daily.DailyCapacityEngine.Status;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * APS v2: 选几个生产计划 → 按产品「一天能做多少」按天排出哪天做哪个计划、做多少,
 * 落成一份调度计划 (每个排出的生产计划一条 {@code LineSchedule}, 按天分配存 {@code daily_allocations})。
 *
 * <p>口径 (Steve 2026-10-28 裁定, 不要改):
 * <ul>
 *   <li>日产能按产品取 (计划的 {@code product_type_id}): <b>人工优先</b> —— 产品填了日产能 (单位能换成计划单位) 就用人工的;
 *       没填用经验日产能 ({@link ExperienceCapacityService}), 结果标「按历史估算」;
 *       两者都有且相差超过 {@link #DIFF_WARN_RATIO} 时提示 (仍用人工)。</li>
 *   <li>两样都没有: ⛔ 不拦住不排, 也 ⛔ 不拿默认值猜 —— 返回 {@code outcome=CAPACITY_REQUIRED} 与需补清单, 什么都不落
 *       (落了的话同一天再提交会撞「该日期已存在调度计划」409, 用户补完也排不了)。
 *       前端当场让人填, 带 {@code dailyCapacityOverrides} 重新提交: 先保存到产品, 再排。</li>
 *   <li>联产计划 (一张图出多个成品, {@link PlanBomItems#isMultiOutput}): 计划量是计划单位下的投入 / 合并量
 *       (原料归属锚点的计划单位是原料 kg), 单个成品的入库量折不回去 ⇒ 不用成品入库估算, 问
 *       「这个计划一天能做多少」, 存在计划主产品 (锚点) 上。Steve 2026-10-29: 问的时候带建议值
 *       {@code suggestedPerDay} = 近 90 天每天实际投入这种原料的中位数 ({@link ExperienceCapacityService#rawInput}),
 *       前端预填、人可改; ⛔ 后端不自动拿建议值排, 没有人工值就仍返回 CAPACITY_REQUIRED。</li>
 *   <li>历史不足 3 天: 门槛不变, 照样问; 需补清单带上那 1–2 天的实际量 ({@code sampleDays}), 普通产品与联产都适用。</li>
 *   <li>只排剩余量 = 计划量 − 已入库成品 (本计划的生产成品入库, 换得成计划单位的部分)。</li>
 *   <li>按天排, 不排到每道工序几点; 排程的计划开始 = 第一天 00:00, 计划结束 = 最后一天 23:59。⛔ 不自动派工。</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class DailyCapacityScheduleGenerator {

    /** 人工与历史相差超过这个比例 (以历史为基准) 时提示。 */
    static final BigDecimal DIFF_WARN_RATIO = new BigDecimal("0.30");
    static final String SOURCE_MANUAL = "MANUAL";
    static final String SOURCE_EXPERIENCE = "EXPERIENCE";
    static final String LABEL_MANUAL = "人工填写";
    static final String LABEL_EXPERIENCE = "按历史估算";
    static final LocalTime DAY_END = LocalTime.of(23, 59);

    private final ProductionPlanRepository productionPlanRepository;
    private final ProductionBatchRepository batchRepository;
    private final ProductionLineRepository lineRepository;
    private final ProductTypeRepository productTypeRepository;
    private final RawMaterialTypeRepository rawMaterialTypeRepository;
    private final FinishedGoodsBatchRepository finishedGoodsBatchRepository;
    private final SchedulingPlanRepository schedulingPlanRepository;
    private final ExperienceCapacityService experienceCapacityService;
    private final ProductDailyCapacityService productDailyCapacityService;
    private final SchedulingPlanCrudService crudService;
    private final ScheduleConstraintReader constraintReader;

    /** 一个计划要排的东西。 */
    record PlanWork(ProductionPlan plan, String label, String unit, boolean joint,
                    BigDecimal reported, BigDecimal remaining, Capacity capacity, Long firstBatchId, List<String> notes) {
    }

    /** 一个 (产品, 计划单位) 的日产能判定。perDay 为空 = 要人补。 */
    record Capacity(BigDecimal perDay, String source, BigDecimal manualPerDay, ExperienceCapacity experience,
                    DailyCapacityRequiredDTO required) {
    }

    @Transactional
    public SchedulingPlanDTO generate(String factoryId, GenerateScheduleRequest request, Long userId) {
        if (request == null || request.getPlanDate() == null) {
            throw new BusinessException(400, "计划日期不能为空");
        }
        LocalDate firstDay = request.getPlanDate();
        List<ProductionPlan> plans = resolvePlans(factoryId, request.getPlanIds(), request.getBatchIds());
        ProductionLine line = resolveLine(factoryId, request.getProductionLineId());
        // 先判同日已有调度计划: 不要等人补完日产能才告诉他这天已经排过了。
        // 已取消的不拦: 落库时重开它 (唯一约束是 工厂+日期, 拦了这一天就永远排不了), 最终判定在落库那一步加锁再做。
        SchedulingPlan sameDay = schedulingPlanRepository.findByFactoryIdAndPlanDateAndDeletedAtIsNull(factoryId, firstDay)
                .orElse(null);
        if (sameDay != null && sameDay.getStatus() != SchedulingPlan.PlanStatus.cancelled) {
            throw new BusinessException(409, "该日期已存在调度计划, 请勿重复创建")
                    .withHint("如需查看请打开该日期已有的调度计划")
                    .withHintTarget(sameDay.getId());
        }
        // 要重开的那天: 它名下已开工的排程重开后保留, 排的时候就当固定占用
        String reopening = sameDay == null ? null : sameDay.getId();

        List<String> warnings = new ArrayList<>();
        List<ProductionPlan> active = activePlans(plans, warnings);
        applyOverrides(factoryId, request.getDailyCapacityOverrides(), active, userId, true);

        Computation c = compute(factoryId, firstDay, line, active, List.of(), Set.of(), Map.of(), warnings, reopening);
        if (!c.required().isEmpty()) {
            SchedulingPlanDTO pending = new SchedulingPlanDTO();
            pending.setFactoryId(factoryId);
            pending.setPlanDate(firstDay);
            pending.setOutcome(SchedulingPlanDTO.OUTCOME_CAPACITY_REQUIRED);
            pending.setCapacityRequired(new ArrayList<>(c.required().values()));
            pending.setLineSchedules(List.of());
            pending.setWarnings(warnings);
            log.info("APS 自动排程: factoryId={}, 需补日产能 {} 个产品, 本次不落库", factoryId, c.required().size());
            return pending;
        }

        List<AutoScheduleItem> items = new ArrayList<>();
        for (PlanWork w : c.ordered()) {
            JobOut out = c.outs().get(w.plan().getId());
            String text = outcomeWarning(w, out);
            if (text != null) {
                warnings.add(text);
            }
            if (out.status() != Status.SCHEDULED) {
                continue;
            }
            warnings.addAll(constraintWarnings(w, out));
            Integer quantity = roundedQuantity(out.totalQuantity());
            items.add(new AutoScheduleItem(line.getId(), w.plan().getId(), w.firstBatchId(), items.size(),
                    out.firstDay().atStartOfDay(), out.lastDay().atTime(DAY_END), quantity,
                    allocationJson(w, out)));
        }

        if (items.isEmpty()) {
            throw new BusinessException(422, "没有能排出的计划：" + String.join("；", warnings))
                    .withCode("APS_NOTHING_SCHEDULABLE")
                    .withHint("原因见上面每个计划的说明（已完成、已取消、已入库达到计划量、设备报废、依赖的计划没排出，或日产能填得明显不对）")
                    .withSeverity("warning");
        }

        String notes = "按产品日产能按天排程，已避开设备占用、原料到货前与半成品依赖（不自动派工）";
        SchedulingPlanDTO created = crudService.createAutoSchedulePlan(factoryId, firstDay,
                firstDay + " 自动排程", notes, items, userId);
        SchedulingPlanDTO result = crudService.getPlan(factoryId, created.getId());
        if (created.getWarnings() != null) {
            warnings.addAll(0, created.getWarnings()); // 重开了已取消的调度计划: 这句放最前
        }
        result.setWarnings(warnings);
        result.setOutcome(SchedulingPlanDTO.OUTCOME_SCHEDULED);
        result.setCapacityRequired(List.of());
        log.info("APS 自动排程: factoryId={}, schedulingPlanId={}, 排出 {} 个计划, 提示 {} 条",
                factoryId, result.getId(), items.size(), warnings.size());
        return result;
    }

    /**
     * 只算不落库 (食品 DAG 缺口 18; 插单 / 局部重排调用)。补的日产能只用于这次计算, ⛔ 不写库;
     * 不判「这天已有调度计划」(预览不建新调度计划)。结果与 {@code planIds} 同序。
     */
    @Transactional(readOnly = true)
    public ConstrainedSchedulePreview preview(String factoryId, SchedulePreviewRequest request) {
        if (request == null || request.firstDay() == null) {
            throw new BusinessException(400, "排程开始日期不能为空");
        }
        LocalDate firstDay = request.firstDay();
        List<ProductionPlan> plans = resolvePlans(factoryId, request.planIds(), null);
        Set<String> planIds = new LinkedHashSet<>();
        plans.forEach(p -> planIds.add(p.getId()));
        List<String> pins = request.pinFirstPlanIds() == null ? List.of() : request.pinFirstPlanIds().stream()
                .filter(id -> id != null && !id.isBlank()).map(String::trim).distinct().toList();
        for (String pin : pins) {
            if (!planIds.contains(pin)) {
                throw new BusinessException(400, "要排在最前面的计划不在本次要排的计划里: " + pin);
            }
        }
        ProductionLine line = resolveLine(factoryId, request.productionLineId());
        List<String> warnings = new ArrayList<>();
        List<ProductionPlan> active = activePlans(plans, warnings);
        Map<String, DailyCapacityOverride> overrides = applyOverrides(factoryId, request.dailyCapacityOverrides(),
                active, null, false);
        Set<String> movable = request.movableLineScheduleIds() == null ? Set.of() : request.movableLineScheduleIds();

        Computation c = compute(factoryId, firstDay, line, active, pins, movable, overrides, warnings, null);
        if (!c.required().isEmpty()) {
            return new ConstrainedSchedulePreview(SchedulingPlanDTO.OUTCOME_CAPACITY_REQUIRED, line.getId(), firstDay,
                    new ArrayList<>(c.required().values()), List.of(), warnings);
        }
        Map<String, PlanWork> works = new HashMap<>();
        c.ordered().forEach(w -> works.put(w.plan().getId(), w));
        List<ConstrainedSchedulePreview.PlanResult> results = new ArrayList<>();
        for (ProductionPlan plan : plans) {
            PlanWork w = works.get(plan.getId());
            if (w == null) {
                results.add(new ConstrainedSchedulePreview.PlanResult(plan.getId(), planLabel(plan),
                        active.contains(plan) ? STATUS_PRODUCT_MISSING : STATUS_PLAN_CLOSED, List.of(), List.of(),
                        List.of(), null));
                continue;
            }
            JobOut out = c.outs().get(plan.getId());
            List<ConstrainedSchedulePreview.Day> days = out.days().stream()
                    .map(d -> new ConstrainedSchedulePreview.Day(d.date(), d.quantity(), d.shareOfDay())).toList();
            List<ConstrainedSchedulePreview.Delay> delays = out.delays().stream()
                    .map(d -> new ConstrainedSchedulePreview.Delay(d.code().name(), d.from(), d.to(), d.detail())).toList();
            results.add(new ConstrainedSchedulePreview.PlanResult(plan.getId(), w.label(), out.status().name(), days,
                    delays, planNotes(w, out), out.status() == Status.SCHEDULED ? allocationJson(w, out) : null));
        }
        return new ConstrainedSchedulePreview(SchedulingPlanDTO.OUTCOME_SCHEDULED, line.getId(), firstDay, List.of(),
                results, warnings);
    }

    /** 预览结果里「这个计划没进排程」的两种原因 (引擎状态之外)。 */
    public static final String STATUS_PLAN_CLOSED = "PLAN_CLOSED";
    public static final String STATUS_PRODUCT_MISSING = "PRODUCT_MISSING";

    private record Computation(List<PlanWork> ordered, Map<String, JobOut> outs,
                               Map<String, DailyCapacityRequiredDTO> required) {
    }

    /** Read-only B preview. Never accept overrides or promote historical output to a standard. */
    @Transactional(readOnly = true)
    public StandardCapacityPreview previewStandardCapacity(String factoryId, StandardCapacityPreview.Request request) {
        if (request == null || request.firstDay() == null || request.days() < 1
                || request.days() > DailyCapacityEngine.MAX_DAYS) {
            throw new BusinessException(400, "请选择开始日期和有效的排程天数");
        }
        LocalDate start = request.firstDay();
        LocalDate end = start.plusDays(request.days());
        BigDecimal period = BigDecimal.valueOf(request.days());
        ProductionLine line = resolveLine(factoryId, request.productionLineId());
        List<ProductionPlan> plans = resolvePlans(factoryId, request.planIds(), null);
        if (activePlans(plans, new ArrayList<>()).size() != plans.size()) {
            throw new BusinessException(400, "计划已关闭，请刷新后重新选择");
        }
        Map<String, ProductType> products = new HashMap<>();
        Map<String, String> issues = new HashMap<>();
        List<PlanWork> works = new ArrayList<>();
        LocalDate today = LocalDate.now();
        for (ProductionPlan plan : plans) {
            ProductType product = products.computeIfAbsent(plan.getProductTypeId(),
                    id -> productDailyCapacityService.requireOwnProduct(factoryId, id));
            String unit = planUnit(plan);
            boolean joint = PlanBomItems.isMultiOutput(plan);
            BigDecimal stored = product.getDailyCapacity();
            BigDecimal daily = null;
            if (stored == null || stored.signum() <= 0) {
                issues.put(plan.getId(), "MISSING_STANDARD");
            } else {
                daily = CapacityUnits.convert(stored, product.getDailyCapacityUnit(), unit).orElse(null);
                if (daily == null) issues.put(plan.getId(), "UNIT_MISMATCH");
            }
            ExperienceCapacity history = joint
                    ? jointInputExperience(factoryId, product, displayName(factoryId, product), unit, today)
                    : experienceCapacityService.experience(factoryId, product.getId(), unit, today);
            Reported reported = reportedOutput(factoryId, plan, unit);
            if (reported.note() != null) issues.put(plan.getId(), "UNIT_MISMATCH");
            if (plan.getPlannedQuantity() == null) throw new BusinessException(400, "计划数量缺失");
            BigDecimal remaining = plan.getPlannedQuantity().subtract(reported.quantity()).max(BigDecimal.ZERO);
            Capacity capacity = new Capacity(daily, SOURCE_MANUAL, daily, history, null);
            works.add(new PlanWork(plan, planLabel(plan), unit, joint, reported.quantity(), remaining,
                    capacity, null, new ArrayList<>()));
        }
        List<PlanWork> ordered = priorityOrder(works, List.of());
        var inputs = ordered.stream().map(w -> new ScheduleConstraintReader.PlanInput(
                w.plan(), w.label(), w.unit(), w.remaining(), w.joint())).toList();
        var constraints = constraintReader.read(factoryId, start, line.getId(), inputs, Set.of(), null);
        // An existing slot cannot be turned into outstanding demand a second time.
        constraints.alreadyScheduled().forEach(id -> issues.putIfAbsent(id, "ALREADY_SCHEDULED"));
        BigDecimal occupied = constraints.fixed().stream()
                .filter(f -> f.sameLine() && !f.date().isBefore(start) && f.date().isBefore(end))
                .map(DailyCapacityEngine.FixedOccupancy::shareOfDay).reduce(BigDecimal.ZERO, BigDecimal::add);
        // Keep unresolved predecessors in the dependency graph, with no usable capacity.
        Map<String, JobOut> outputs = allocate(start, ordered, constraints, true, issues.keySet());
        BigDecimal demandDays = occupied;
        List<StandardCapacityPreview.Item> items = new ArrayList<>();
        for (PlanWork w : ordered) {
            String id = w.plan().getId();
            ProductType product = products.get(w.plan().getProductTypeId());
            JobOut out = outputs.get(id);
            BigDecimal daily = w.capacity().perDay();
            if (!issues.containsKey(id)) {
                demandDays = demandDays.add(w.remaining().divide(daily, 12, RoundingMode.HALF_UP));
            }
            String status = issues.getOrDefault(id, out.status().name());
            boolean canSuggest = !issues.containsKey(id)
                    && (out.status() == Status.SCHEDULED || out.status() == Status.NOTHING_REMAINING);
            BigDecimal suggested = canSuggest
                    ? out.days().stream().filter(day -> day.date().isBefore(end))
                            .map(DayOut::quantity).reduce(BigDecimal.ZERO, BigDecimal::add)
                    : null;
            items.add(new StandardCapacityPreview.Item(id, w.label(), product.getId(), displayName(factoryId, product),
                    w.unit(), product.getDailyCapacityUnit(), daily, daily == null ? null : daily.multiply(period),
                    w.capacity().experience().perDay(), w.joint(),
                    "UNIT_MISMATCH".equals(status) || "ALREADY_SCHEDULED".equals(status) ? null : w.remaining(),
                    suggested, status));
        }
        BigDecimal load = issues.isEmpty() ? demandDays.divide(period, 6, RoundingMode.HALF_UP) : null;
        return new StandardCapacityPreview(line.getId(), line.getName(), start, request.days(), occupied, load, items);
    }

    private List<ProductionPlan> activePlans(List<ProductionPlan> plans, List<String> warnings) {
        List<ProductionPlan> active = new ArrayList<>();
        for (ProductionPlan plan : plans) {
            if (plan.getStatus() == ProductionPlanStatus.COMPLETED || plan.getStatus() == ProductionPlanStatus.CANCELLED) {
                warnings.add("计划「" + planLabel(plan) + "」" + plan.getStatus().getDisplayName() + "，不排");
                continue;
            }
            active.add(plan);
        }
        return active;
    }

    /**
     * 日产能判定 → 剩余量 → 排序 (钉在最前的 → 交期早的 → 没交期的按传入顺序) → 读约束 → 原料到货 → 引擎。
     * 有产品要补日产能时只返回需补清单, 不跑引擎。
     */
    private Computation compute(String factoryId, LocalDate firstDay, ProductionLine line, List<ProductionPlan> active,
                                List<String> pins, Set<String> movable, Map<String, DailyCapacityOverride> overrides,
                                List<String> warnings, String reopeningPlanId) {
        LocalDate today = LocalDate.now();
        Map<String, Capacity> capacityByKey = new HashMap<>();
        Map<String, DailyCapacityRequiredDTO> required = new LinkedHashMap<>();
        List<PlanWork> works = new ArrayList<>();
        for (ProductionPlan plan : active) {
            String unit = planUnit(plan);
            boolean joint = PlanBomItems.isMultiOutput(plan);
            ProductType product = productTypeRepository.findByIdAndFactoryId(plan.getProductTypeId(), factoryId)
                    .orElse(null);
            if (product == null) {
                warnings.add("计划「" + planLabel(plan) + "」的产品不存在或已删除，没有排");
                continue;
            }
            // 同一产品同一单位: 联产与单品计划的经验值口径不同 (联产按原料投入且只作建议), 分开判
            Capacity capacity = capacityByKey.computeIfAbsent(capacityKey(product.getId(), unit) + (joint ? "|J" : ""),
                    k -> resolveCapacity(factoryId, product, unit, joint, today, overrides.get(product.getId()), warnings));
            if (capacity.perDay() == null) {
                DailyCapacityRequiredDTO item = required.computeIfAbsent(capacityKey(product.getId(), unit),
                        k -> capacity.required());
                item.getPlanNumbers().add(planLabel(plan));
            }
            Reported reported = reportedOutput(factoryId, plan, unit);
            if (reported.note() != null) {
                warnings.add("计划「" + planLabel(plan) + "」" + reported.note());
            }
            BigDecimal planned = plan.getPlannedQuantity() == null ? BigDecimal.ZERO : plan.getPlannedQuantity();
            BigDecimal remaining = planned.subtract(reported.quantity()).max(BigDecimal.ZERO);
            works.add(new PlanWork(plan, planLabel(plan), unit, joint, reported.quantity(), remaining, capacity,
                    firstOpenBatchId(factoryId, plan), new ArrayList<>()));
        }
        if (!required.isEmpty()) {
            return new Computation(works, Map.of(), required);
        }

        List<PlanWork> ordered = priorityOrder(works, pins);
        List<ScheduleConstraintReader.PlanInput> inputs = ordered.stream()
                .map(w -> new ScheduleConstraintReader.PlanInput(w.plan(), w.label(), w.unit(), w.remaining(), w.joint()))
                .toList();
        ScheduleConstraintReader.Constraints constraints = constraintReader.read(factoryId, firstDay, line.getId(),
                inputs, movable, reopeningPlanId);
        warnings.addAll(constraints.warnings());

        return new Computation(ordered, allocate(firstDay, ordered, constraints, false, Set.of()), required);
    }

    private Map<String, JobOut> allocate(LocalDate firstDay, List<PlanWork> ordered,
                                         ScheduleConstraintReader.Constraints constraints, boolean standardOnly,
                                         Set<String> excluded) {
        List<Job> jobs = new ArrayList<>();
        for (PlanWork w : ordered) {
            ScheduleConstraintReader.PlanConstraint pc = constraints.byPlan().get(w.plan().getId());
            w.notes().addAll(pc.notes());
            BigDecimal perDay = excluded.contains(w.plan().getId()) ? null : w.capacity().perDay();
            // Match the manual capacity used by generate after converting to the plan unit.
            if (standardOnly && perDay != null) {
                perDay = perDay.setScale(DailyCapacityEngine.QTY_SCALE, RoundingMode.HALF_UP);
            }
            jobs.add(new Job(w.plan().getId(), w.label(), w.plan().getProductTypeId(), w.remaining(), perDay,
                    null, null, null, pc.equipmentIds(), pc.predecessorPlanIds(),
                    pc.unavailableReason()));
        }
        // 原料按执行顺序 (依赖先排) 先到先得。已知排不了的 (设备报废) 不分料; 跑完发现排不出的
        // (超期 / 依赖没排出) 把料让出来再算一遍 —— 排不了的计划不该让别的计划等采购。
        Map<String, Job> byKey = new LinkedHashMap<>();
        jobs.forEach(j -> byKey.put(j.key(), j));
        List<String> execution = DailyCapacityEngine.executionOrder(jobs, byKey, new HashMap<>()).stream()
                .map(Job::key).toList();
        Set<String> noMaterial = new HashSet<>(excluded);
        jobs.stream().filter(j -> j.unavailableReason() != null).forEach(j -> noMaterial.add(j.key()));
        List<JobOut> outs = null;
        Map<String, MaterialReadiness.Ready> ready = Map.of();
        for (int pass = 0; pass < 2; pass++) {
            Map<String, List<MaterialReadiness.Need>> needs = new LinkedHashMap<>(constraints.materialNeeds());
            needs.keySet().removeAll(noMaterial);
            ready = MaterialReadiness.compute(execution, needs, constraints.materialSupply());
            List<Job> constrained = new ArrayList<>();
            for (Job j : jobs) {
                MaterialReadiness.Ready r = ready.get(j.key());
                constrained.add(r == null || r.earliestStart() == null ? j
                        : new Job(j.key(), j.label(), j.productTypeId(), j.quantity(), j.capacityPerDay(),
                        r.earliestStart(), DailyCapacityEngine.DelayCode.MATERIAL_ARRIVAL, r.reason(), j.equipmentIds(),
                        j.predecessorKeys(), j.unavailableReason()));
            }
            outs = DailyCapacityEngine.schedule(new DailyCapacityEngine.Input(firstDay, constrained,
                    constraints.fixed(), constraints.blocks(), constraints.equipmentLabels()), standardOnly);
            Set<String> failed = new HashSet<>();
            for (JobOut out : outs) {
                if (out.status() == Status.EXCEEDS_HORIZON || out.status() == Status.PREDECESSOR_NOT_SCHEDULED) {
                    failed.add(out.key());
                }
            }
            if (!noMaterial.addAll(failed)) {
                break; // 没有新的排不出的计划: 原料分配已稳定
            }
        }
        for (int i = 0; i < jobs.size(); i++) {
            MaterialReadiness.Ready r = ready.get(jobs.get(i).key());
            if (r != null) {
                ordered.get(i).notes().addAll(r.notes());
            }
        }
        Map<String, JobOut> byPlan = new LinkedHashMap<>();
        for (JobOut out : outs) {
            byPlan.put(out.key(), out);
        }
        return byPlan;
    }

    /** Steve 2026-11-09: 交期 (计划预计完成日) 早的先; 没有交期的排在后面, 保持传入顺序。钉住的永远最前。 */
    static List<PlanWork> priorityOrder(List<PlanWork> works, List<String> pins) {
        List<PlanWork> pinned = new ArrayList<>();
        for (String id : pins) {
            works.stream().filter(w -> w.plan().getId().equals(id)).findFirst().ifPresent(pinned::add);
        }
        List<PlanWork> rest = new ArrayList<>(works);
        rest.removeAll(pinned);
        rest.sort(Comparator.comparing((PlanWork w) -> w.plan().getExpectedCompletionDate(),
                Comparator.nullsLast(Comparator.naturalOrder()))); // List.sort 稳定: 同交期保持传入顺序
        List<PlanWork> out = new ArrayList<>(pinned);
        out.addAll(rest);
        return out;
    }

    /** 没排出来的计划给一句话; 排出来的返回 null。 */
    private static String outcomeWarning(PlanWork w, JobOut out) {
        return switch (out.status()) {
            case SCHEDULED -> null;
            case NOTHING_REMAINING -> "计划「" + w.label() + "」已入库 " + plain(w.reported()) + " " + w.unit()
                    + "，达到计划量，不需要排";
            case EXCEEDS_HORIZON -> "计划「" + w.label() + "」按日产能 " + plain(w.capacity().perDay()) + " " + w.unit()
                    + "/天，加上设备 / 原料 / 依赖的等待，要排 " + DailyCapacityEngine.MAX_DAYS
                    + " 天以上，没有排；请核对日产能是否填错";
            case EQUIPMENT_UNAVAILABLE, PREDECESSOR_NOT_SCHEDULED -> "计划「" + w.label() + "」没有排："
                    + String.join("；", out.notes());
            // NEEDS_CAPACITY 已在 compute 里整体返回需补清单, 走不到这里; 防御: 不静默丢
            case NEEDS_CAPACITY -> throw new IllegalStateException("unexpected NEEDS_CAPACITY for " + w.label());
        };
    }

    /** 排出来的计划: 推迟原因与没核对的约束, 各一句, 前缀计划号。 */
    private static List<String> constraintWarnings(PlanWork w, JobOut out) {
        List<String> list = new ArrayList<>();
        for (DailyCapacityEngine.Delay d : out.delays()) {
            list.add("计划「" + w.label() + "」" + delayRange(d) + "没排：" + d.detail());
        }
        for (String n : planNotes(w, out)) {
            list.add("计划「" + w.label() + "」" + n);
        }
        return list;
    }

    private static List<String> planNotes(PlanWork w, JobOut out) {
        List<String> notes = new ArrayList<>(w.notes());
        for (String n : out.notes()) {
            if (!notes.contains(n)) {
                notes.add(n);
            }
        }
        return notes;
    }

    private static String delayRange(DailyCapacityEngine.Delay d) {
        return d.from().equals(d.to()) ? d.from() + " " : d.from() + " 至 " + d.to() + " ";
    }

    // ==================== 日产能 ====================

    private Capacity resolveCapacity(String factoryId, ProductType product, String unit, boolean joint,
                                     LocalDate today, DailyCapacityOverride override, List<String> warnings) {
        String name = displayName(factoryId, product);
        BigDecimal manual = null;
        boolean unitMismatch = false;
        // 预览时补的日产能不写库, 在这里顶替产品上存的值 (generate 已先保存到产品, 这里为 null)
        BigDecimal storedQty = override != null ? override.getQuantityPerDay() : product.getDailyCapacity();
        String storedUnit = override != null ? override.getUnit() : product.getDailyCapacityUnit();
        if (storedQty != null && storedQty.signum() > 0) {
            Optional<BigDecimal> converted = CapacityUnits.convert(storedQty, storedUnit, unit);
            if (converted.isPresent()) {
                manual = converted.get().setScale(DailyCapacityEngine.QTY_SCALE, RoundingMode.HALF_UP);
                if (manual.signum() <= 0) {
                    manual = null;
                }
            } else {
                unitMismatch = true;
            }
        }
        ExperienceCapacity experience = joint
                ? jointInputExperience(factoryId, product, name, unit, today)
                : experienceCapacityService.experience(factoryId, product.getId(), unit, today);

        // 人工优先: 填了 (且单位对得上) 就用人工的; 经验值只做参考
        if (manual != null) {
            if (experience.available() && differsTooMuch(manual, experience.perDay())) {
                warnings.add("「" + name + "」人工填的日产能 " + plain(manual) + " " + unit + "/天，历史估算 "
                        + plain(experience.perDay()) + " " + unit + "/天（" + experience.note() + "），相差超过 30%，"
                        + "按人工的排；请核对");
            }
            return new Capacity(manual, SOURCE_MANUAL, manual, experience, null);
        }
        // 普通产品: 算得出就自动用。联产计划: 按原料投入算出的只作建议 (⛔ 不自动用), 照样问, 预填给人改
        if (!joint && experience.available()) {
            warnings.add("「" + name + "」没有填日产能，" + LABEL_EXPERIENCE + " " + plain(experience.perDay()) + " "
                    + unit + "/天（" + experience.note() + "）");
            return new Capacity(experience.perDay(), SOURCE_EXPERIENCE, null, experience, null);
        }
        List<DailyCapacityRequiredDTO.SampleDay> sampleDays = new ArrayList<>();
        for (ExperienceCapacity.DaySample s : experience.samples()) {
            sampleDays.add(new DailyCapacityRequiredDTO.SampleDay(s.date().toString(), s.quantity(), s.unit()));
        }
        DailyCapacityRequiredDTO item = DailyCapacityRequiredDTO.builder()
                .productTypeId(product.getId())
                .productName(name)
                .unit(unit)
                .jointPlan(joint)
                .question(joint
                        ? "这个联产计划（" + name + "）一天能做多少 " + unit + "？"
                        : "「" + name + "」一天能做多少 " + unit + "？")
                .reason(unitMismatch ? "UNIT_MISMATCH" : "MISSING")
                .currentQuantityPerDay(unitMismatch ? storedQty : null)
                .currentUnit(unitMismatch ? storedUnit : null)
                .experienceQuantityPerDay(null)
                .experienceNote(experience.note())
                .suggestedPerDay(joint && experience.available() ? experience.perDay() : null)
                .historyBasis(experience.basis().name())
                .historyWindowDays(ExperienceCapacity.WINDOW_DAYS)
                .sampleDays(sampleDays)
                .planNumbers(new ArrayList<>())
                .build();
        return new Capacity(null, null, null, experience, item);
    }

    /**
     * 联产计划的建议值来源 (Steve 2026-10-29): 计划主产品是原料归属锚点, id 与原料 {@code raw_material_types.id} 相同;
     * 按这种原料近 90 天每天实际投入的量算。主产品对不上本厂原料时给不出建议。
     */
    private ExperienceCapacity jointInputExperience(String factoryId, ProductType product, String name, String unit,
                                                    LocalDate today) {
        if (rawMaterialTypeRepository.findByIdAndFactoryId(product.getId(), factoryId).isEmpty()) {
            return ExperienceCapacity.unavailable("联产计划的主产品（" + name + "）不是本厂的原料，查不到投入记录，给不出建议值",
                    ExperienceCapacity.Basis.RAW_INPUT);
        }
        return experienceCapacityService.rawInput(factoryId, product.getId(), name, unit, today);
    }

    static boolean differsTooMuch(BigDecimal manual, BigDecimal experience) {
        if (experience == null || experience.signum() <= 0) {
            return false;
        }
        return manual.subtract(experience).abs().compareTo(experience.multiply(DIFF_WARN_RATIO)) > 0;
    }

    /** 排程页当场补的日产能: 整批校验 (本厂产品 / 本次计划用到 / 单位对得上) 通过后才写, 不留半截。 */
    /**
     * 补的日产能整批校验 (本厂产品 / 本次计划用到 / 单位对得上)。{@code persist} 时通过后才写 (不留半截);
     * 否则 (预览) 只返回「产品 → 补的值」供本次计算用, ⛔ 不写库。
     */
    private Map<String, DailyCapacityOverride> applyOverrides(String factoryId, List<DailyCapacityOverride> overrides,
                                                              List<ProductionPlan> plans, Long userId, boolean persist) {
        if (overrides == null || overrides.isEmpty()) {
            return Map.of();
        }
        Map<String, Set<String>> unitsByProduct = new HashMap<>();
        for (ProductionPlan plan : plans) {
            unitsByProduct.computeIfAbsent(plan.getProductTypeId(), k -> new LinkedHashSet<>()).add(planUnit(plan));
        }
        Set<String> seen = new LinkedHashSet<>();
        List<DailyCapacityOverride> validated = new ArrayList<>();
        for (DailyCapacityOverride o : overrides) {
            if (o == null) {
                throw new BusinessException(400, "日产能明细不能为空");
            }
            ProductType product = productDailyCapacityService.requireOwnProduct(factoryId, o.getProductTypeId());
            ProductDailyCapacityService.normalizeQuantity(o.getQuantityPerDay());
            String unit = ProductDailyCapacityService.normalizeUnit(o.getUnit());
            if (!seen.add(product.getId())) {
                throw new BusinessException(400, "同一个产品的日产能填了两次: " + product.getId());
            }
            Set<String> planUnits = unitsByProduct.get(product.getId());
            if (planUnits == null) {
                throw new BusinessException(400, "产品「" + product.getName() + "」不在本次要排的计划里，不能在这里改它的日产能")
                        .withHintTarget("dailyCapacityOverrides");
            }
            boolean matches = planUnits.stream().anyMatch(pu -> CapacityUnits.factor(unit, pu).isPresent());
            if (!matches) {
                throw new BusinessException(400, "「" + product.getName() + "」的日产能单位应为 "
                        + String.join(" / ", planUnits) + "（与计划单位一致），填的是 " + unit)
                        .withHintTarget("dailyCapacityOverrides");
            }
            DailyCapacityOverride normalized = new DailyCapacityOverride();
            normalized.setProductTypeId(product.getId());
            normalized.setQuantityPerDay(o.getQuantityPerDay());
            normalized.setUnit(unit);
            validated.add(normalized);
        }
        Map<String, DailyCapacityOverride> byProduct = new HashMap<>();
        for (DailyCapacityOverride o : validated) {
            if (persist) {
                productDailyCapacityService.save(factoryId, o.getProductTypeId(), o.getQuantityPerDay(), o.getUnit(),
                        userId);
            } else {
                byProduct.put(o.getProductTypeId(), o);
            }
        }
        return byProduct;
    }

    // ==================== 已入库 (已报产出) ====================

    private record Reported(BigDecimal quantity, String note) {
    }

    /** 本计划已入库的成品 (计划主产品与目标成品), 换成计划单位; 换不了的不扣并提示。副产 (不在目标里) 不算。 */
    private Reported reportedOutput(String factoryId, ProductionPlan plan, String unit) {
        Set<String> products = new LinkedHashSet<>();
        products.add(plan.getProductTypeId());
        if (plan.getTargetFinishedGoodIds() != null) {
            products.addAll(plan.getTargetFinishedGoodIds());
        }
        BigDecimal sum = BigDecimal.ZERO;
        Map<String, BigDecimal> unconvertible = new LinkedHashMap<>();
        for (Object[] r : finishedGoodsBatchRepository.sumProductionOutputByPlan(factoryId, plan.getId())) {
            String productTypeId = (String) r[0];
            String rowUnit = (String) r[1];
            BigDecimal qty = ExperienceCapacityService.toDecimal(r[2]);
            if (!products.contains(productTypeId) || qty == null || qty.signum() <= 0) {
                continue;
            }
            Optional<BigDecimal> converted = CapacityUnits.convert(qty, rowUnit, unit);
            if (converted.isPresent()) {
                sum = sum.add(converted.get());
            } else {
                unconvertible.merge(rowUnit == null ? "未填单位" : rowUnit, qty, BigDecimal::add);
            }
        }
        String note = null;
        if (!unconvertible.isEmpty()) {
            List<String> parts = new ArrayList<>();
            unconvertible.forEach((u, q) -> parts.add(plain(q) + " " + u));
            note = "已入库成品 " + String.join("、", parts) + " 折不成计划单位 " + unit + "，没有从计划量里扣";
        }
        return new Reported(sum.setScale(DailyCapacityEngine.QTY_SCALE, RoundingMode.HALF_UP), note);
    }

    // ==================== 入参解析 ====================

    private List<ProductionPlan> resolvePlans(String factoryId, List<String> planIds, List<Long> batchIds) {
        Set<String> ids = new LinkedHashSet<>();
        if (planIds != null) {
            for (String id : planIds) {
                if (id != null && !id.isBlank()) {
                    ids.add(id.trim());
                }
            }
        }
        if (batchIds != null) {
            for (Long batchId : batchIds) {
                if (batchId == null) {
                    continue;
                }
                ProductionBatch batch = batchRepository.findByIdAndFactoryId(batchId, factoryId)
                        .orElseThrow(() -> new BusinessException(404, "批次不存在或不属于当前工厂: " + batchId));
                if (batch.getProductionPlanId() == null) {
                    throw new BusinessException(400, "批次 " + batch.getBatchNumber() + " 没有关联生产计划，不能自动排程");
                }
                ids.add(batch.getProductionPlanId());
            }
        }
        if (ids.isEmpty()) {
            throw new BusinessException(400, "请至少选择一个生产计划");
        }
        List<ProductionPlan> plans = new ArrayList<>();
        for (String id : ids) {
            plans.add(productionPlanRepository.findByIdAndFactoryId(id, factoryId)
                    .orElseThrow(() -> new BusinessException(404, "生产计划不存在或不属于当前工厂: " + id)));
        }
        return plans;
    }

    private ProductionLine resolveLine(String factoryId, String productionLineId) {
        if (productionLineId != null && !productionLineId.isBlank()) {
            ProductionLine line = lineRepository.findByIdAndFactoryIdAndDeletedAtIsNull(productionLineId, factoryId)
                    .orElseThrow(() -> new BusinessException(404, "产线不存在或不属于当前工厂: " + productionLineId));
            if (line.getStatus() != ProductionLine.LineStatus.active) {
                throw new BusinessException(400, "产线「" + line.getName() + "」当前不可排程，请换一条产线");
            }
            return line;
        }
        List<ProductionLine> active = lineRepository.findByFactoryIdAndStatusAndDeletedAtIsNull(
                factoryId, ProductionLine.LineStatus.active);
        if (active.size() == 1) {
            return active.get(0);
        }
        if (active.isEmpty()) {
            throw new BusinessException(409, "工厂还没有可用的产线，不能自动排程")
                    .withCode("APS_NO_PRODUCTION_LINE")
                    .withHint("先到「产线管理」新建一条产线");
        }
        throw new BusinessException(400, "工厂有 " + active.size() + " 条产线，请选择要排在哪条产线上")
                .withCode("APS_PRODUCTION_LINE_REQUIRED")
                .withSeverity("warning");
    }

    // ==================== 小工具 ====================

    private Long firstOpenBatchId(String factoryId, ProductionPlan plan) {
        return batchRepository.findByFactoryIdAndProductionPlanId(factoryId, plan.getId()).stream()
                .filter(b -> b.getStatus() != ProductionBatchStatus.COMPLETED
                        && b.getStatus() != ProductionBatchStatus.CANCELLED)
                .map(ProductionBatch::getId)
                .min(Comparator.naturalOrder())
                .orElse(null);
    }

    private String displayName(String factoryId, ProductType product) {
        return ScheduleProductNames.displayName(rawMaterialTypeRepository, factoryId, product);
    }

    private static Map<String, Object> allocationJson(PlanWork w, JobOut out) {
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("unit", w.unit());
        json.put("capacityPerDay", w.capacity().perDay());
        json.put("capacitySource", w.capacity().source());
        json.put("capacitySourceLabel", SOURCE_MANUAL.equals(w.capacity().source()) ? LABEL_MANUAL : LABEL_EXPERIENCE);
        ExperienceCapacity exp = w.capacity().experience();
        json.put("experiencePerDay", exp != null && exp.available() ? exp.perDay() : null);
        json.put("experienceNote", exp != null ? exp.note() : null);
        json.put("jointPlan", w.joint());
        json.put("plannedQuantity", w.plan().getPlannedQuantity());
        json.put("reportedQuantity", w.reported());
        json.put("remainingQuantity", w.remaining());
        List<Map<String, Object>> days = new ArrayList<>();
        for (DayOut d : out.days()) {
            Map<String, Object> day = new LinkedHashMap<>();
            day.put("date", d.date().toString());
            day.put("quantity", d.quantity());
            day.put("shareOfDay", d.shareOfDay());
            days.add(day);
        }
        json.put("days", days);
        // 缺口 18: 为什么推迟 / 没核对的约束, 详情页逐条显示
        List<Map<String, Object>> delays = new ArrayList<>();
        for (DailyCapacityEngine.Delay d : out.delays()) {
            Map<String, Object> delay = new LinkedHashMap<>();
            delay.put("code", d.code().name());
            delay.put("from", d.from().toString());
            delay.put("to", d.to().toString());
            delay.put("text", d.detail());
            delays.add(delay);
        }
        json.put("delays", delays);
        json.put("constraintNotes", planNotes(w, out));
        return json;
    }

    private static String capacityKey(String productTypeId, String unit) {
        return productTypeId + "\u0000" + unit;
    }

    private static String planUnit(ProductionPlan plan) {
        return plan.getPlannedUnit() == null ? "" : plan.getPlannedUnit().trim();
    }

    private static String planLabel(ProductionPlan plan) {
        return plan.getPlanNumber() != null ? plan.getPlanNumber() : plan.getId();
    }

    static String plain(BigDecimal value) {
        return value == null ? "-" : value.stripTrailingZeros().toPlainString();
    }

    /** 排程数量取整 (四舍五入), 为正但不足 0.5 时记 1; 没有量 → null。 */
    static Integer roundedQuantity(BigDecimal quantity) {
        if (quantity == null || quantity.signum() <= 0) {
            return null;
        }
        int rounded = quantity.setScale(0, RoundingMode.HALF_UP).intValue();
        return Math.max(rounded, 1);
    }
}
