/**
 * 调度模块 API
 * 提供调度计划、排程、工人分配、告警等功能的API接口
 */
import { get, post, put, del } from './request';
import type { ApiResponse } from '@/types/api';
import { toDateString } from '@/utils/dateFormat';

// ==================== 类型定义 ====================

export interface StandardCapacityPreview {
  productionLineId: string;
  lineName: string;
  firstDay: string;
  days: number;
  occupiedDays: number;
  loadRate?: number | null;
  items: Array<{
    planId: string;
    planNumber: string;
    productName: string;
    unit: string;
    standardUnit?: string;
    standardPerDay?: number | null;
    theoretical?: number | null;
    historyPerDay?: number | null;
    rawInputHistory: boolean;
    remaining?: number | null;
    suggested?: number | null;
    status: string;
  }>;
}

export function previewStandardCapacity(factoryId: string, request: {
  firstDay: string; days: number; productionLineId: string; planIds: string[];
}) {
  return post<StandardCapacityPreview>(`/${factoryId}/scheduling/standard-capacity/preview`, request);
}

export interface SchedulingPlan {
  id: string;
  factoryId: string;
  planDate: string;
  status: 'draft' | 'confirmed' | 'in_progress' | 'completed' | 'cancelled';
  totalBatches: number;
  totalWorkers: number;
  averageCompletionProbability: number;
  lineSchedules: LineSchedule[];
  createdBy: number;
  createdAt: string;
  confirmedBy?: number;
  confirmedAt?: string;
  notes?: string | null;
  /** 自动排程的提示 (按历史估算 / 人工与历史相差大 / 计划已完成不排等); 只在生成那次返回。 */
  warnings?: string[];
  /**
   * 自动排程结果 (只在生成那次返回): SCHEDULED = 已排出并保存;
   * CAPACITY_REQUIRED = 有产品要先补日产能, 什么都没保存 (id 为空), 见 capacityRequired。
   */
  outcome?: 'SCHEDULED' | 'CAPACITY_REQUIRED' | null;
  capacityRequired?: DailyCapacityRequired[] | null;
}

/** 自动排程需要当场补日产能的一个产品。 */
export interface DailyCapacityRequired {
  productTypeId: string;
  productName: string;
  /** 要填的单位 = 计划单位。 */
  unit: string;
  /** 联产计划: 问的是「这个计划一天能做多少」。 */
  jointPlan: boolean;
  question: string;
  /** MISSING = 没填; UNIT_MISMATCH = 填了但单位与计划单位不一致。 */
  reason: 'MISSING' | 'UNIT_MISMATCH' | string;
  currentQuantityPerDay?: number | null;
  currentUnit?: string | null;
  experienceQuantityPerDay?: number | null;
  /** 历史口径说明 (有建议值时说明怎么算的, 没有时是原因)。 */
  experienceNote?: string | null;
  /**
   * 建议值 (联产计划: 近 90 天实际投入计划主原料的中位数, 计划单位/天)。只作建议: 预填到输入框,
   * 人可改, 点「保存日产能并排程」才保存为人工值; 后端不会自动拿它排。
   */
  suggestedPerDay?: number | null;
  /** FINISHED_OUTPUT = 成品入库; RAW_INPUT = 原料投入 (联产计划)。 */
  historyBasis?: 'FINISHED_OUTPUT' | 'RAW_INPUT' | string | null;
  /** 历史窗口天数 (近多少天)。 */
  historyWindowDays?: number | null;
  /** 有记录的日子不足 3 天时那几天的实际量 (计划单位, 日期升序; 0 天为空)。 */
  sampleDays?: DailyCapacitySampleDay[] | null;
  planNumbers: string[];
}

/** 某一天的实际量 (成品入库或原料投入)。 */
export interface DailyCapacitySampleDay {
  /** yyyy-MM-dd */
  date: string;
  quantity: number;
  unit: string;
}

/** 排程页当场补的日产能 (先保存到产品, 再参与本次排程)。 */
export interface DailyCapacityOverride {
  productTypeId: string;
  quantityPerDay: number;
  unit: string;
}

/** 按天排程 (APS v2) 某一天给这个计划的量。 */
export interface DailyAllocationDay {
  date: string;
  quantity: number;
  /** 占当天产线产能的比例 (0, 1]。 */
  shareOfDay: number;
}

/** 按天排程 (APS v2) 一条排程的按天分配。 */
export interface DailyAllocations {
  unit: string;
  capacityPerDay: number;
  capacitySource: 'MANUAL' | 'EXPERIENCE' | string;
  /** 人工填写 / 按历史估算 */
  capacitySourceLabel: string;
  experiencePerDay?: number | null;
  experienceNote?: string | null;
  jointPlan?: boolean;
  plannedQuantity?: number | null;
  reportedQuantity?: number | null;
  remainingQuantity?: number | null;
  days: DailyAllocationDay[];
  /** 缺口 18: 为什么比开始日晚开工 / 中途跳过哪几天 (设备被占、原料到货、等半成品、保养、产线排满)。旧排程没有。 */
  delays?: DailyAllocationDelay[];
  /** 缺口 18: 缺数据没核对的约束 (没配设备、原料用量算不出、采购没填到货日 等), 照排并提示。旧排程没有。 */
  constraintNotes?: string[];
}

export interface DailyAllocationDelay {
  code: 'MATERIAL_ARRIVAL' | 'PREDECESSOR' | 'EQUIPMENT_BUSY' | 'MAINTENANCE' | 'LINE_FULL' | string;
  /** yyyy-MM-dd, 含 */
  from: string;
  /** yyyy-MM-dd, 含 */
  to: string;
  text: string;
}

/** 自动排程 (按工艺图) 每道工序的排程时间; start / end 为本地时间 ISO 字符串。 */
export interface ScheduleTaskTimelineEntry {
  taskName: string;
  processOrder: number;
  workProcessId?: string | null;
  start: string | null;
  end: string | null;
  status: 'SCHEDULED' | 'DONE' | 'MISSING_DURATION' | 'BLOCKED_BY_MISSING' | string;
}

export interface LineSchedule {
  id: string;
  planId: string;
  productionLineId: string;
  productionLineName: string;
  batchId: number;
  batchNumber: string;
  sequenceOrder: number;
  plannedStartTime: string;
  plannedEndTime: string;
  actualStartTime?: string;
  actualEndTime?: string;
  assignedWorkerCount?: number;
  completedQuantity?: number;
  targetQuantity?: number;
  predictedEfficiency?: number;
  predictedCompletionProb?: number;
  status: 'pending' | 'in_progress' | 'completed' | 'delayed';
  workerAssignments: WorkerAssignment[];
  completionRate?: number;
  isDelayed?: boolean;
  /** 自动排程: 对应的生产计划; 手工排程为空。 */
  productionPlanId?: string | null;
  planNumber?: string | null;
  taskTimeline?: ScheduleTaskTimelineEntry[] | null;
  dailyAllocations?: DailyAllocations | null;
  /** 乐观锁版本号: 改排程时原样回传, 别人先改过就返回 409。 */
  version?: number;
  /** SCHEDULE = 调度排程行; WORKFLOW_BATCH = 工作流直接开出的在产批次 (仅调度 Dashboard, 无计划时间/数量) */
  source?: LineScheduleSource;
}

export type LineScheduleSource = 'SCHEDULE' | 'WORKFLOW_BATCH';

export interface WorkerAssignment {
  id: string;
  scheduleId: string;
  userId: number;
  userName?: string;
  role?: string;
  skillLevel?: number;
  isTemporary?: boolean;
  assignedAt: string;
  checkedInAt?: string;
  checkedOutAt?: string;
  workedHours?: number;
  performanceScore?: number;
  laborCost?: number;
  status?: 'assigned' | 'checked_in' | 'checked_out';
}

export interface ProductionLine {
  id: string;
  factoryId: string;
  departmentId?: number;
  name: string;
  lineType: string;
  lineCode?: string;
  minWorkers: number;
  /** 最多人数; 网页人数配置可清空 */
  maxWorkers: number | null;
  /** 插单比较用的「最少人数」(网页人数配置写这一列); 空 = 不比较 */
  standardWorkers?: number | null;
  /** 所需技能等级 1-5; 网页人数配置可清空 */
  requiredSkillLevel: number | null;
  hourlyCapacity: number;
  status: 'active' | 'maintenance' | 'inactive';
  createdAt: string;
}

/**
 * 产线人数配置: 整体替换, null = 清空。
 * insertMinWorkers = 紧急插单比较当天排班用的最少人数 (存 standard_workers, 不够只提示、不拦)。
 * ⚠️ 不是 ProductionLine.minWorkers (min_workers 列, APS 内部特征, 建表默认 1)。
 */
export interface ProductionLineStaffing {
  insertMinWorkers: number | null;
  maxWorkers: number | null;
  requiredSkillLevel: number | null;
}

export interface SchedulingAlert {
  id: string;
  factoryId: string;
  scheduleId?: string;
  planId?: string;
  alertType: 'low_probability' | 'resource_conflict' | 'deadline_risk' | 'efficiency_drop';
  severity: 'info' | 'warning' | 'critical';
  message: string;
  suggestedAction?: string;
  isResolved: boolean;
  acknowledgedBy?: number;
  acknowledgedAt?: string;
  resolvedBy?: number;
  resolvedAt?: string;
  resolutionNotes?: string;
  createdAt: string;
}

export interface CompletionProbability {
  scheduleId: string;
  probability: number;
  meanHours: number;
  stdHours: number;
  percentile90: number;
  confidenceLower: number;
  confidenceUpper: number;
  riskLevel: 'low' | 'medium' | 'high' | 'critical';
  suggestedActions: string[];
}

export interface SchedulingDashboard {
  planStats: {
    totalPlans: number;
    draftPlans: number;
    confirmedPlans: number;
    inProgressPlans: number;
    completedPlans: number;
  };
  workerStats: {
    totalAssigned: number;
    checkedIn: number;
    temporaryWorkers: number;
    /** 今日派工还没有任何绩效打分 → null (原因见 unavailableReasons) */
    averagePerformance: number | null;
  };
  lineStats: {
    activeLines: number;
    /** 今日有任务的启用产线数 */
    occupiedLines?: number;
    /** 今日排程里没有产线归属的批次数 (未计入利用率) */
    unattributedBatches?: number;
    /** 有任务的启用产线 ÷ 启用产线 (0~1); 没有启用产线或今日任务全都没有产线 → null */
    utilizationRate: number | null;
    /** 后端暂不汇总 → null (原因见 unavailableReasons) */
    averageEfficiency: number | null;
  };
  alerts: SchedulingAlert[];
  todaySchedules: LineSchedule[];
  /** 跨日在产且今日无活动的批次数 (不进今日排程与利用率); 只在看今天时有值, 否则 null */
  carryOverIdleBatches?: number | null;
  /** 取值为 null 的指标 → 原因, 键如 "lineStats.utilizationRate" */
  unavailableReasons?: Record<string, string>;
}

interface SchedulingWireWorkerAssignment {
  id: string;
  scheduleId: string;
  userId: number;
  userName?: string;
  assignedAt?: string;
  actualStartTime?: string;
  actualEndTime?: string;
  isTemporary?: boolean;
  laborCost?: number;
  performanceScore?: number;
  status?: WorkerAssignment['status'];
}

interface SchedulingWireLineSchedule {
  id: string;
  planId: string;
  productionLineId: string;
  productionLineName: string;
  batchId: number;
  batchNumber: string;
  sequenceOrder: number;
  plannedStartTime: string;
  plannedEndTime: string;
  actualStartTime?: string;
  actualEndTime?: string;
  assignedWorkers?: number;
  plannedQuantity?: number;
  completedQuantity?: number;
  predictedEfficiency?: number;
  predictedCompletionProb?: number;
  status: LineSchedule['status'];
  workerAssignments?: SchedulingWireWorkerAssignment[];
  completionRate?: number;
  isDelayed?: boolean;
  productionPlanId?: string | null;
  planNumber?: string | null;
  taskTimeline?: ScheduleTaskTimelineEntry[] | null;
  dailyAllocations?: DailyAllocations | null;
  /** 乐观锁版本号: 改排程时原样回传, 别人先改过就返回 409。 */
  version?: number;
  source?: LineScheduleSource;
}

function mapWorkerAssignment(wire: SchedulingWireWorkerAssignment): WorkerAssignment {
  return {
    id: wire.id,
    scheduleId: wire.scheduleId,
    userId: wire.userId,
    userName: wire.userName,
    assignedAt: wire.assignedAt,
    checkedInAt: wire.actualStartTime,
    checkedOutAt: wire.actualEndTime,
    isTemporary: wire.isTemporary,
    laborCost: wire.laborCost,
    performanceScore: wire.performanceScore,
    status: wire.status,
  };
}

export function mapSchedulingLineSchedule(wire: SchedulingWireLineSchedule): LineSchedule {
  return {
    id: wire.id,
    planId: wire.planId,
    productionLineId: wire.productionLineId,
    productionLineName: wire.productionLineName,
    batchId: wire.batchId,
    batchNumber: wire.batchNumber,
    sequenceOrder: wire.sequenceOrder,
    plannedStartTime: wire.plannedStartTime,
    plannedEndTime: wire.plannedEndTime,
    actualStartTime: wire.actualStartTime,
    actualEndTime: wire.actualEndTime,
    assignedWorkerCount: wire.assignedWorkers,
    completedQuantity: wire.completedQuantity,
    targetQuantity: wire.plannedQuantity,
    predictedEfficiency: wire.predictedEfficiency,
    predictedCompletionProb: wire.predictedCompletionProb,
    status: wire.status,
    workerAssignments: (wire.workerAssignments || []).map(mapWorkerAssignment),
    completionRate: wire.completionRate,
    isDelayed: wire.isDelayed,
    productionPlanId: wire.productionPlanId ?? null,
    planNumber: wire.planNumber ?? null,
    taskTimeline: wire.taskTimeline ?? null,
    dailyAllocations: wire.dailyAllocations ?? null,
    version: wire.version,
    source: wire.source,
  };
}

interface SchedulingWirePlan extends Omit<SchedulingPlan, 'lineSchedules'> {
  lineSchedules?: SchedulingWireLineSchedule[];
}

function mapSchedulingPlan(wire: SchedulingWirePlan): SchedulingPlan {
  return { ...wire, lineSchedules: (wire.lineSchedules || []).map(mapSchedulingLineSchedule) };
}

interface SchedulingWireDashboard extends Omit<SchedulingDashboard, 'todaySchedules'> {
  todaySchedules?: SchedulingWireLineSchedule[];
}

function mapSchedulingDashboard(wire: SchedulingWireDashboard): SchedulingDashboard {
  return { ...wire, todaySchedules: (wire.todaySchedules || []).map(mapSchedulingLineSchedule) };
}

export type SchedulingCapabilityStatus = 'AVAILABLE' | 'UNAVAILABLE';

export interface SchedulingCapability {
  status: SchedulingCapabilityStatus;
  mode: string;
  reason: string;
}

export interface SchedulingCapabilities {
  contractVersion: 'scheduling-capabilities/v1' | string;
  aiGeneration: SchedulingCapability;
  workerOptimization: SchedulingCapability;
  reschedule: SchedulingCapability;
  manualCreation: SchedulingCapability;
}

function ok<T>(data: T, message = 'OK'): Promise<ApiResponse<T>> {
  return Promise.resolve({ success: true, data, message });
}

export function isDemoSchedulingFactory(factoryId?: string): boolean {
  // 2026-08-07: `F001` 随 V20261029_68 的租户收敛一起物理删除了, 这个 disjunct 已是死分支。
  // 保留 /^DEMO_/ —— DEMO_REST 等演示租户仍在。
  return /^DEMO_/.test(factoryId || '');
}

/** Read the server-owned scheduling capability contract. */
export function getSchedulingCapabilities(factoryId: string) {
  return get<SchedulingCapabilities>(`/${factoryId}/scheduling/capabilities`);
}

function todayDate(): string {
  return toDateString(new Date());
}

function atTime(hour: number, minute = 0): string {
  const date = new Date();
  date.setHours(hour, minute, 0, 0);
  return date.toISOString();
}

function demoAssignments(scheduleId: string): WorkerAssignment[] {
  return [
    {
      id: `${scheduleId}-w1`,
      scheduleId,
      userId: 3101,
      userName: '赵明',
      role: '卤制主操',
      skillLevel: 5,
      isTemporary: false,
      assignedAt: atTime(8, 10),
      checkedInAt: atTime(8, 20),
      workedHours: 3.5,
      performanceScore: 92,
      laborCost: 210,
      status: 'checked_in',
    },
    {
      id: `${scheduleId}-w2`,
      scheduleId,
      userId: 3102,
      userName: '李蓉',
      role: '包装线长',
      skillLevel: 4,
      isTemporary: false,
      assignedAt: atTime(8, 12),
      checkedInAt: atTime(8, 25),
      workedHours: 3.2,
      performanceScore: 88,
      laborCost: 180,
      status: 'checked_in',
    },
  ];
}

function demoSchedules(planId: string): LineSchedule[] {
  const scheduleA = `${planId}-s1`;
  const scheduleB = `${planId}-s2`;
  return [
    {
      id: scheduleA,
      planId,
      productionLineId: 'line-luzhi-01',
      productionLineName: '一号卤制线',
      batchId: 240701,
      batchNumber: 'B-2407-卤味礼盒',
      sequenceOrder: 1,
      plannedStartTime: atTime(9, 0),
      plannedEndTime: atTime(13, 30),
      actualStartTime: atTime(9, 8),
      assignedWorkerCount: 8,
      completedQuantity: 3200,
      targetQuantity: 5200,
      predictedEfficiency: 0.94,
      predictedCompletionProb: 0.91,
      status: 'in_progress',
      workerAssignments: demoAssignments(scheduleA),
      completionRate: 62,
      isDelayed: false,
    },
    {
      id: scheduleB,
      planId,
      productionLineId: 'line-pack-02',
      productionLineName: '包装线 B',
      batchId: 240702,
      batchNumber: 'B-2407-休闲小包',
      sequenceOrder: 2,
      plannedStartTime: atTime(13, 40),
      plannedEndTime: atTime(17, 30),
      assignedWorkerCount: 6,
      completedQuantity: 0,
      targetQuantity: 4600,
      predictedEfficiency: 0.87,
      predictedCompletionProb: 0.78,
      status: 'pending',
      workerAssignments: [
        {
          id: `${scheduleB}-w1`,
          scheduleId: scheduleB,
          userId: 3103,
          userName: '王磊',
          role: '包装操作',
          skillLevel: 4,
          isTemporary: false,
          assignedAt: atTime(8, 18),
          status: 'assigned',
        },
        {
          id: `${scheduleB}-w2`,
          scheduleId: scheduleB,
          userId: 4101,
          userName: '顺达人力 / 陈师傅',
          role: '临时包装',
          skillLevel: 3,
          isTemporary: true,
          assignedAt: atTime(8, 24),
          status: 'assigned',
        },
      ],
      completionRate: 0,
      isDelayed: false,
    },
  ];
}

function demoPlans(factoryId: string): SchedulingPlan[] {
  const planDate = todayDate();
  const plans: SchedulingPlan[] = [
    {
      id: 'demo-plan-main',
      factoryId,
      planDate,
      status: 'confirmed',
      totalBatches: 2,
      totalWorkers: 14,
      averageCompletionProbability: 0.85,
      lineSchedules: demoSchedules('demo-plan-main'),
      createdBy: 1,
      createdAt: atTime(8, 0),
      confirmedBy: 1,
      confirmedAt: atTime(8, 20),
    },
    {
      id: 'demo-plan-risk',
      factoryId,
      planDate,
      status: 'draft',
      totalBatches: 1,
      totalWorkers: 5,
      averageCompletionProbability: 0.68,
      lineSchedules: demoSchedules('demo-plan-risk').slice(0, 1),
      createdBy: 1,
      createdAt: atTime(9, 15),
    },
  ];
  return plans;
}

function demoAlerts(factoryId: string): SchedulingAlert[] {
  return [
    {
      id: 'demo-alert-worker-gap',
      factoryId,
      planId: 'demo-plan-main',
      scheduleId: 'demo-plan-main-s2',
      alertType: 'resource_conflict',
      severity: 'warning',
      message: '包装线 B 15:30 后存在 2 人缺口',
      suggestedAction: '建议调入临时包装工，或将休闲小包拆成两段排程',
      isResolved: false,
      createdAt: atTime(9, 42),
    },
    {
      id: 'demo-alert-deadline',
      factoryId,
      planId: 'demo-plan-risk',
      scheduleId: 'demo-plan-risk-s1',
      alertType: 'deadline_risk',
      severity: 'critical',
      message: '临时加单与客户交付时间窗冲突',
      suggestedAction: '建议优先锁定包装线并减少换线次数',
      isResolved: false,
      createdAt: atTime(9, 55),
    },
  ];
}

function demoDashboard(factoryId: string): SchedulingDashboard {
  const plans = demoPlans(factoryId);
  const schedules = plans.flatMap(plan => plan.lineSchedules);
  const alerts = demoAlerts(factoryId);
  return {
    planStats: {
      totalPlans: plans.length,
      draftPlans: plans.filter(plan => plan.status === 'draft').length,
      confirmedPlans: plans.filter(plan => plan.status === 'confirmed').length,
      inProgressPlans: 1,
      completedPlans: 0,
    },
    workerStats: {
      totalAssigned: 19,
      checkedIn: 14,
      temporaryWorkers: 4,
      averagePerformance: 89.2,
    },
    lineStats: {
      activeLines: 3,
      utilizationRate: 0.82,
      averageEfficiency: 0.91,
    },
    alerts,
    todaySchedules: schedules,
  };
}

// ==================== API 函数 ====================

/**
 * 获取调度计划列表
 */
export function getSchedulingPlans(
  factoryId: string,
  params?: {
    startDate?: string;
    endDate?: string;
    status?: string;
    page?: number;
    size?: number;
  }
) {
  if (isDemoSchedulingFactory(factoryId)) {
    const plans = demoPlans(factoryId).filter(plan => !params?.status || plan.status === params.status);
    return ok({
      content: plans,
      totalElements: plans.length,
      totalPages: 1,
    });
  }
  return get<{
    content: SchedulingWirePlan[];
    totalElements: number;
    totalPages: number;
  }>(`/${factoryId}/scheduling/plans`, { params }).then(response => ({
    ...response,
    data: { ...response.data, content: (response.data?.content || []).map(mapSchedulingPlan) }
  }));
}

/**
 * 获取调度计划详情
 */
export function getSchedulingPlan(factoryId: string, planId: string) {
  if (isDemoSchedulingFactory(factoryId)) {
    const plan = demoPlans(factoryId).find(item => item.id === planId) || demoPlans(factoryId)[0];
    return ok(plan);
  }
  return get<SchedulingWirePlan>(`/${factoryId}/scheduling/plans/${planId}`)
    .then(response => ({ ...response, data: mapSchedulingPlan(response.data) }));
}

/**
 * 创建调度计划
 */
export function createSchedulingPlan(
  factoryId: string,
  data: {
    planDate: string;
    planName?: string;
    schedules: Array<{
      productionLineId: string;
      batchId: number;
      sequenceOrder?: number;
      plannedStartTime: string;
      plannedEndTime: string;
      plannedQuantity: number;
      workerIds?: number[];
    }>;
    notes?: string;
  }
) {
  return post<SchedulingWirePlan>(`/${factoryId}/scheduling/plans`, data)
    .then(response => ({ ...response, data: mapSchedulingPlan(response.data) }));
}

/**
 * 更新调度计划
 */
export function updateSchedulingPlan(
  factoryId: string,
  planId: string,
  data: {
    planDate?: string;
    planName?: string;
    schedules?: Array<{
      productionLineId: string;
      batchId: number;
      sequenceOrder?: number;
      plannedStartTime?: string;
      plannedEndTime?: string;
      plannedQuantity?: number;
      workerIds?: number[];
    }>;
    notes?: string;
  }
) {
  return put<SchedulingWirePlan>(`/${factoryId}/scheduling/plans/${planId}`, data)
    .then(response => ({ ...response, data: mapSchedulingPlan(response.data) }));
}

/**
 * 确认调度计划
 */
export function confirmSchedulingPlan(factoryId: string, planId: string) {
  if (isDemoSchedulingFactory(factoryId)) {
    const plan = demoPlans(factoryId).find(item => item.id === planId) || demoPlans(factoryId)[0];
    return ok({ ...plan, status: 'confirmed' as const, confirmedAt: new Date().toISOString() });
  }
  return post<SchedulingWirePlan>(`/${factoryId}/scheduling/plans/${planId}/confirm`)
    .then(response => ({ ...response, data: mapSchedulingPlan(response.data) }));
}

/**
 * 取消调度计划
 */
export function cancelSchedulingPlan(factoryId: string, planId: string, reason: string) {
  if (isDemoSchedulingFactory(factoryId)) {
    void reason;
    const plan = demoPlans(factoryId).find(item => item.id === planId) || demoPlans(factoryId)[0];
    return ok({ ...plan, status: 'cancelled' as const });
  }
  return post<void>(`/${factoryId}/scheduling/plans/${planId}/cancel`, null, {
    params: { reason }
  });
}

export interface GenerateScheduleRequest {
  planDate: string;
  /** 要排的生产计划 id, 按顺序先到先排 (同一条产线一天的产能按顺序分着用)。 */
  planIds: string[];
  /** 可选: 产线; 工厂只有 1 条可用产线时可不传。 */
  productionLineId?: string;
  /** 当场补的日产能: 先保存到产品, 再参与本次排程。 */
  dailyCapacityOverrides?: DailyCapacityOverride[];
}

/**
 * 按产品日产能自动排程 (APS v2): 按天排出哪天做哪个计划、做多少, 一天做不完顺延。
 * 产品填了日产能用人工的, 没填用历史估算; 两样都没有时返回 outcome = CAPACITY_REQUIRED
 * 与 capacityRequired 清单 (什么都没保存), 当场补填后带 dailyCapacityOverrides 重新提交。不自动派工。
 */
export function generateSchedule(factoryId: string, data: GenerateScheduleRequest) {
  return post<SchedulingWirePlan>(`/${factoryId}/scheduling/generate`, data)
    .then(response => ({ ...response, data: mapSchedulingPlan(response.data) }));
}

/**
 * 设置 / 清掉产品人工日产能 (一天能做多少 + 单位, 单位与该产品计划的计划单位一致)。
 * quantityPerDay 传 null = 清掉 (排程改用历史估算或当场问)。
 */
export function setProductDailyCapacity(
  factoryId: string,
  productTypeId: string,
  quantityPerDay: number | null,
  unit: string | null,
) {
  return put<Record<string, unknown>>(
    `/${factoryId}/product-types/${encodeURIComponent(productTypeId)}/daily-capacity`,
    quantityPerDay == null ? { quantityPerDay: null, unit: null } : { quantityPerDay, unit },
  );
}

/** 待排产的生产计划 (后端 pending-batches 返回的是生产计划列表)。 */
export interface PendingProductionPlan {
  id: string;
  planNumber: string;
  productTypeId?: string;
  productTypeName?: string | null;
  plannedQuantity?: number | null;
  expectedCompletionDate?: string | null;
  status?: string;
  isUrgent?: boolean;
}

export function getPendingProductionPlans(factoryId: string) {
  return get<PendingProductionPlan[]>(`/${factoryId}/scheduling/pending-batches`);
}

/**
 * 获取排程详情
 */
export function getSchedule(factoryId: string, scheduleId: string) {
  if (isDemoSchedulingFactory(factoryId)) {
    const dashboard = demoDashboard(factoryId);
    const schedule = dashboard.todaySchedules.find(item => item.id === scheduleId) || dashboard.todaySchedules[0];
    return ok(schedule);
  }
  return get<SchedulingWireLineSchedule>(`/${factoryId}/scheduling/schedules/${scheduleId}`)
    .then(response => ({ ...response, data: mapSchedulingLineSchedule(response.data) }));
}

/**
 * 更新排程
 */
export function updateSchedule(
  factoryId: string,
  scheduleId: string,
  data: {
    plannedStartTime?: string;
    plannedEndTime?: string;
    sequenceOrder?: number;
    /** 读到的排程版本号; 别人在这之后改过, 后端返回 409「排程已被别人修改，请刷新后再改」。 */
    version?: number;
  }
) {
  return put<SchedulingWireLineSchedule>(`/${factoryId}/scheduling/schedules/${scheduleId}`, data)
    .then(response => ({ ...response, data: mapSchedulingLineSchedule(response.data) }));
}

/**
 * 开始排程生产
 */
export function startSchedule(factoryId: string, scheduleId: string) {
  return post<SchedulingWireLineSchedule>(`/${factoryId}/scheduling/schedules/${scheduleId}/start`)
    .then(response => ({ ...response, data: mapSchedulingLineSchedule(response.data) }));
}

/**
 * 完成排程
 */
export function completeSchedule(factoryId: string, scheduleId: string, completedQuantity: number) {
  return post<SchedulingWireLineSchedule>(`/${factoryId}/scheduling/schedules/${scheduleId}/complete`, null, {
    params: { completedQuantity }
  }).then(response => ({ ...response, data: mapSchedulingLineSchedule(response.data) }));
}

/**
 * 更新排程进度
 */
export function updateScheduleProgress(factoryId: string, scheduleId: string, completedQuantity: number) {
  return post<SchedulingWireLineSchedule>(`/${factoryId}/scheduling/schedules/${scheduleId}/progress`, null, {
    params: { completedQuantity }
  }).then(response => ({ ...response, data: mapSchedulingLineSchedule(response.data) }));
}

/**
 * 计算完成概率
 */
export function calculateProbability(factoryId: string, scheduleId: string) {
  return get<CompletionProbability>(`/${factoryId}/scheduling/schedules/${scheduleId}/probability`);
}

/**
 * 批量计算完成概率
 */
export function calculateBatchProbabilities(factoryId: string, planId: string) {
  return get<CompletionProbability[]>(`/${factoryId}/scheduling/plans/${planId}/probabilities`);
}

/**
 * 分配工人
 */
export function assignWorkers(
  factoryId: string,
  data: {
    scheduleId: string;
    workerIds: number[];
  }
) {
  if (isDemoSchedulingFactory(factoryId)) {
    const assignments = data.workerIds.map((userId, index) => ({
      id: `${data.scheduleId}-assigned-${userId}`,
      scheduleId: data.scheduleId,
      userId,
      userName: `演示工人 ${index + 1}`,
      role: '操作员',
      skillLevel: 4,
      isTemporary: false,
      assignedAt: new Date().toISOString(),
      status: 'assigned' as const,
    }));
    return ok(assignments);
  }
  return post<SchedulingWireWorkerAssignment[]>(`/${factoryId}/scheduling/workers/assign`, data)
    .then(response => ({ ...response, data: (response.data || []).map(mapWorkerAssignment) }));
}

/**
 * 移除工人分配
 */
export function removeWorkerAssignment(factoryId: string, assignmentId: string) {
  if (isDemoSchedulingFactory(factoryId)) {
    void assignmentId;
    return ok(undefined);
  }
  return del<void>(`/${factoryId}/scheduling/workers/assignments/${assignmentId}`);
}

/**
 * 工人签到
 */
export function workerCheckIn(factoryId: string, assignmentId: string) {
  if (isDemoSchedulingFactory(factoryId)) {
    return ok({
      id: assignmentId,
      scheduleId: 'demo-plan-main-s2',
      userId: 3103,
      userName: '王磊',
      role: '包装操作',
      skillLevel: 4,
      isTemporary: false,
      assignedAt: atTime(8, 18),
      checkedInAt: new Date().toISOString(),
      status: 'checked_in' as const,
    });
  }
  return post<SchedulingWireWorkerAssignment>(`/${factoryId}/scheduling/workers/assignments/${assignmentId}/check-in`)
    .then(response => ({ ...response, data: mapWorkerAssignment(response.data) }));
}

/**
 * 工人签退
 */
export function workerCheckOut(factoryId: string, assignmentId: string, performanceScore?: number) {
  if (isDemoSchedulingFactory(factoryId)) {
    return ok({
      id: assignmentId,
      scheduleId: 'demo-plan-main-s2',
      userId: 3103,
      userName: '王磊',
      role: '包装操作',
      skillLevel: 4,
      isTemporary: false,
      assignedAt: atTime(8, 18),
      checkedInAt: atTime(9, 0),
      checkedOutAt: new Date().toISOString(),
      workedHours: 4,
      performanceScore: performanceScore || 88,
      status: 'checked_out' as const,
    });
  }
  return post<SchedulingWireWorkerAssignment>(`/${factoryId}/scheduling/workers/assignments/${assignmentId}/check-out`, null, {
    params: { performanceScore }
  }).then(response => ({ ...response, data: mapWorkerAssignment(response.data) }));
}

/**
 * 获取工人分配
 */
export function getWorkerAssignments(factoryId: string, userId: number, date?: string) {
  return get<SchedulingWireWorkerAssignment[]>(`/${factoryId}/scheduling/workers/${userId}/assignments`, {
    params: { date }
  }).then(response => ({ ...response, data: (response.data || []).map(mapWorkerAssignment) }));
}

/**
 * 优化工人分配 (OR-Tools)
 */
export function optimizeWorkers(
  factoryId: string,
  data: {
    scheduleIds: string[];
    objective?: 'minimize_cost' | 'maximize_efficiency' | 'balanced';
    maxTemporaryRatio?: number;
    minSkillMatch?: number;
  }
) {
  if (isDemoSchedulingFactory(factoryId)) {
    const assignments = data.scheduleIds.flatMap(scheduleId => demoAssignments(scheduleId));
    return ok(assignments);
  }
  return post<SchedulingWireWorkerAssignment[]>(`/${factoryId}/scheduling/optimize-workers`, data)
    .then(response => ({ ...response, data: (response.data || []).map(mapWorkerAssignment) }));
}

/**
 * 重新调度
 */
export function reschedule(
  factoryId: string,
  data: {
    planId: string;
    reason: string;
    adjustments?: Array<{
      scheduleId: string;
      newStartTime?: string;
      newEndTime?: string;
      additionalWorkers?: number;
    }>;
  }
) {
  return post<SchedulingWirePlan>(`/${factoryId}/scheduling/reschedule`, data)
    .then(response => ({ ...response, data: mapSchedulingPlan(response.data) }));
}

/**
 * 获取告警列表
 */
export function getAlerts(
  factoryId: string,
  params?: {
    severity?: string;
    alertType?: string;
    page?: number;
    size?: number;
  }
) {
  if (isDemoSchedulingFactory(factoryId)) {
    const alerts = demoAlerts(factoryId)
      .filter(alert => !params?.severity || alert.severity === params.severity)
      .filter(alert => !params?.alertType || alert.alertType === params.alertType);
    return ok({
      content: alerts,
      totalElements: alerts.length,
      totalPages: 1,
    });
  }
  return get<{
    content: SchedulingAlert[];
    totalElements: number;
    totalPages: number;
  }>(`/${factoryId}/scheduling/alerts`, { params });
}

/**
 * 获取未解决告警
 */
export function getUnresolvedAlerts(factoryId: string) {
  if (isDemoSchedulingFactory(factoryId)) {
    return ok(demoAlerts(factoryId));
  }
  return get<SchedulingAlert[]>(`/${factoryId}/scheduling/alerts/unresolved`);
}

/**
 * 确认告警
 */
export function acknowledgeAlert(factoryId: string, alertId: string) {
  if (isDemoSchedulingFactory(factoryId)) {
    const alert = demoAlerts(factoryId).find(item => item.id === alertId) || demoAlerts(factoryId)[0];
    return ok({ ...alert, acknowledgedAt: new Date().toISOString(), acknowledgedBy: 1 });
  }
  return post<SchedulingAlert>(`/${factoryId}/scheduling/alerts/${alertId}/acknowledge`);
}

/**
 * 解决告警
 */
export function resolveAlert(factoryId: string, alertId: string, resolutionNotes: string) {
  if (isDemoSchedulingFactory(factoryId)) {
    const alert = demoAlerts(factoryId).find(item => item.id === alertId) || demoAlerts(factoryId)[0];
    return ok({
      ...alert,
      isResolved: true,
      resolvedAt: new Date().toISOString(),
      resolvedBy: 1,
      resolutionNotes,
    });
  }
  return post<SchedulingAlert>(`/${factoryId}/scheduling/alerts/${alertId}/resolve`, null, {
    params: { resolutionNotes }
  });
}

/**
 * 获取产线列表
 */
export function getProductionLines(factoryId: string, status?: string) {
  if (isDemoSchedulingFactory(factoryId)) {
    const allLines: ProductionLine[] = [
      {
        id: 'line-luzhi-01',
        factoryId,
        name: '一号卤制线',
        lineType: '卤制',
        minWorkers: 6,
        maxWorkers: 10,
        requiredSkillLevel: 4,
        hourlyCapacity: 1200,
        status: 'active',
        createdAt: atTime(8, 0),
      },
      {
        id: 'line-pack-02',
        factoryId,
        name: '包装线 B',
        lineType: '包装',
        minWorkers: 5,
        maxWorkers: 9,
        requiredSkillLevel: 3,
        hourlyCapacity: 1500,
        status: 'active',
        createdAt: atTime(8, 0),
      },
    ];
    const lines = allLines.filter(line => !status || line.status === status);
    return ok(lines);
  }
  return get<ProductionLine[]>(`/${factoryId}/scheduling/production-lines`, {
    params: { status }
  });
}

/**
 * 创建产线
 */
export function createProductionLine(factoryId: string, data: Partial<ProductionLine>) {
  return post<ProductionLine>(`/${factoryId}/scheduling/production-lines`, data);
}

/**
 * 更新产线
 */
export function updateProductionLine(factoryId: string, lineId: string, data: Partial<ProductionLine>) {
  return put<ProductionLine>(`/${factoryId}/scheduling/production-lines/${lineId}`, data);
}

/**
 * 设置产线人数配置 (最少/最多人数、所需技能等级)
 */
export function setProductionLineStaffing(factoryId: string, lineId: string, data: ProductionLineStaffing) {
  return put<ProductionLine>(`/${factoryId}/scheduling/production-lines/${lineId}/staffing`, data);
}

/**
 * 更新产线状态
 */
export function updateProductionLineStatus(factoryId: string, lineId: string, status: string) {
  return put<ProductionLine>(`/${factoryId}/scheduling/production-lines/${lineId}/status`, null, {
    params: { status }
  });
}

/**
 * 获取调度 Dashboard
 */
export function getSchedulingDashboard(factoryId: string, date?: string) {
  if (isDemoSchedulingFactory(factoryId)) {
    void date;
    return ok(demoDashboard(factoryId));
  }
  return get<SchedulingDashboard & { todaySchedules?: SchedulingWireLineSchedule[] }>(`/${factoryId}/scheduling/dashboard`, {
    params: { date }
  }).then(response => ({ ...response, data: mapSchedulingDashboard(response.data) }));
}

/**
 * 获取实时监控数据
 */
export function getRealtimeMonitor(factoryId: string, planId: string) {
  if (isDemoSchedulingFactory(factoryId)) {
    void planId;
    return ok(demoDashboard(factoryId));
  }
  return get<SchedulingDashboard & { todaySchedules?: SchedulingWireLineSchedule[] }>(`/${factoryId}/scheduling/realtime/${planId}`)
    .then(response => ({ ...response, data: mapSchedulingDashboard(response.data) }));
}

// ==================== 排产自动化设置 (R31) ====================

export interface SchedulingSettings {
  autoSchedulingMode: 'DISABLED' | 'MANUAL_CONFIRM' | 'FULLY_AUTO';
  lowRiskThreshold: number;
  mediumRiskThreshold: number;
  enableNotifications: boolean;
  autoTriggerEnabled: boolean;
}

export function getSchedulingSettings(factoryId: string) {
  if (isDemoSchedulingFactory(factoryId)) {
    return ok({
      autoSchedulingMode: 'MANUAL_CONFIRM' as const,
      lowRiskThreshold: 0.85,
      mediumRiskThreshold: 0.7,
      enableNotifications: true,
      autoTriggerEnabled: false,
    });
  }
  return get<SchedulingSettings>(`/${factoryId}/scheduling/settings`);
}

export function updateSchedulingSettings(factoryId: string, settings: Partial<SchedulingSettings>) {
  if (isDemoSchedulingFactory(factoryId)) {
    return ok({
      autoSchedulingMode: settings.autoSchedulingMode || 'MANUAL_CONFIRM',
      lowRiskThreshold: settings.lowRiskThreshold ?? 0.85,
      mediumRiskThreshold: settings.mediumRiskThreshold ?? 0.7,
      enableNotifications: settings.enableNotifications ?? true,
      autoTriggerEnabled: settings.autoTriggerEnabled ?? false,
    });
  }
  return put<SchedulingSettings>(`/${factoryId}/scheduling/settings`, settings);
}

// ==================== S4 产线产能与产品所需设备 ====================

/**
 * 产能单位: 件 / 千克 / 批。插单只认与订单同单位的配置, 不换算。
 * PACKAGE = 本厂自己的包装单位 (袋 / 盒 …), 单位名在 packageUnit; 只有工厂把
 * production.capacity.package_unit_mode 设成 FACTORY_UNIT 时后端才接受 (2026-11-11)。
 */
export type CapacityUnit = 'PIECE' | 'KG' | 'BATCH' | 'PACKAGE';

export interface LineCapacityConfig {
  id: number;
  productionLineId: string;
  /** 为空 = 该线通用 */
  productTypeId: string | null;
  capacityPerHour: number;
  capacityUnit: CapacityUnit;
  /** 仅 PACKAGE 行有值: 本厂自己的单位名 */
  packageUnit: string | null;
  source: 'CONVERSATIONAL_BUILD' | 'FACTORY_CONFIG';
  /** 谁配的: 工厂用户或平台管理员 (对话建厂) */
  actorType: 'FACTORY_USER' | 'PLATFORM_ADMIN';
  /** 只在工厂用户配置时有值 */
  configuredBy: number | null;
  effectiveFrom: string;
  upcoming: boolean;
}

export interface ProductEquipmentRequirement {
  id: number;
  productTypeId: string;
  equipmentId: number;
  source: 'CONVERSATIONAL_BUILD' | 'FACTORY_CONFIG';
  /** 只在工厂用户配置时有值 */
  configuredBy: number | null;
}

export function getLineCapacityConfigs(factoryId: string) {
  return get<LineCapacityConfig[]>(`/${factoryId}/scheduling/line-capacity/capacity`);
}

export function setLineCapacity(factoryId: string, data: {
  effectiveFrom?: string;
  productionLineId: string;
  productTypeId?: string | null;
  capacityPerHour: number;
  /** PIECE / KG / BATCH, 或本厂包装单位名 (如「袋」, 须开 FACTORY_UNIT) */
  capacityUnit: string;
}) {
  return put<LineCapacityConfig>(`/${factoryId}/scheduling/line-capacity/capacity`, data);
}

export function deleteLineCapacity(factoryId: string, configId: number) {
  return del<void>(`/${factoryId}/scheduling/line-capacity/capacity/${configId}`);
}

export function getProductEquipmentRequirements(factoryId: string) {
  return get<ProductEquipmentRequirement[]>(`/${factoryId}/scheduling/line-capacity/equipment`);
}

export function setProductEquipment(factoryId: string, productTypeId: string, equipmentIds: number[]) {
  return put<ProductEquipmentRequirement[]>(
    `/${factoryId}/scheduling/line-capacity/equipment/${encodeURIComponent(productTypeId)}`,
    { equipmentIds },
  );
}
