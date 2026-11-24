/**
 * Workshop Supervisor 首页 Stack 导航器
 * 包含: 首页Dashboard、批次详情、员工详情、设备详情、通知、任务引导
 */

import { useTranslation } from 'react-i18next';
import React from "react";
import { createNativeStackNavigator } from "@react-navigation/native-stack";
import { WSHomeStackParamList } from "../../types/navigation";

// 导入首页相关页面组件
import WSHomeScreen from "../../screens/workshop-supervisor/home/WSHomeScreen";

// 复用现有详情页
import BatchDetailScreen from "../../screens/processing/BatchDetailScreen";
import EquipmentDetailScreen from "../../screens/processing/EquipmentDetailScreen";

// 任务引导流程 (可复用或新建)
import TaskGuideScreen from "../../screens/workshop-supervisor/home/TaskGuideScreen";
import TaskGuideStep2Screen from "../../screens/workshop-supervisor/home/TaskGuideStep2Screen";
import TaskGuideStep3Screen from "../../screens/workshop-supervisor/home/TaskGuideStep3Screen";

// 通知页面 (新建或复用)
import NotificationsScreen from "../../screens/workshop-supervisor/home/NotificationsScreen";

// 员工详情 (复用或新建)
import WorkerDetailScreen from "../../screens/workshop-supervisor/workers/WorkerDetailScreen";

// 快捷操作入口页面
import TeamBatchReportScreen from "../../screens/processing/TeamBatchReportScreen";
import DraftReportsScreen from "../../screens/processing/DraftReportsScreen";

// 生产报工
import DynamicReportScreen from "../../screens/processing/DynamicReportScreen";
import NfcCheckinScreen from "../../screens/processing/NfcCheckinScreen";
import MyWorkReportsScreen from "../../screens/processing/MyWorkReportsScreen";
import ProcessTaskListScreen from "../../screens/processing/ProcessTaskListScreen";
import ProcessTaskDetailScreen from "../../screens/processing/ProcessTaskDetailScreen";
import ProcessRunOverviewScreen from "../../screens/processing/ProcessRunOverviewScreen";
import YieldBatchSelectScreen from "../../screens/processing/YieldBatchSelectScreen";
import YieldStepReportScreen from "../../screens/processing/YieldStepReportScreen";
import ProcessOperationScreen from "../../screens/processing/ProcessOperationScreen";

/*
 * 生产计划管理。
 * 2026-08-25 补登记：WSHomeScreen 顶部的业务流程图 (WorkflowVisualizer) 点节点时
 * navigate('ProductionPlanManagement')，而这个路由只注册在 ProcessingStackNavigator /
 * FAHomeStackNavigator 上 —— 车间主管在 AppNavigator 里是 early return，到不了那两棵树，
 * 于是点节点是个静默 no-op（不报错、不跳转）。
 * 它本来就已经写进 WSHomeStackParamList 了，说明当初就打算给这个角色用，只是漏了注册。
 */
import ProductionPlanManagementScreen from "../../screens/processing/ProductionPlanManagementScreen";
/*
 * 2026-08-26 补登记：审批屏本身是完整的（通过 / 驳回 / 批量 / 五个驳回原因），
 * 但此前**只注册在 FAManagementStackNavigator（工厂管理员树）**上。
 * 车间主管在 AppNavigator 里是 early return，到不了那棵树 ——
 * 于是 ProcessTaskListScreen 顶栏那个审批图标点了**没有任何反应**。
 * 审批本来就是主管的日常动作（后端 approve 端点要 production:read_write，
 * 而 permissionHelper 里 workshop_supervisor 正是 read_write）。
 */
import ProcessTaskApprovalScreen from "../../screens/processing/ProcessTaskApprovalScreen";
/*
 * 2026-11-04 开放「AI 分析报告」「时间范围成本分析」给有经营分析读权限的车间主管。
 * 这三条此前只注册在 ProcessingStackNavigator（只挂 MainNavigator），主管进不去。
 * 联通图：AIReportList → AIAnalysisDetail / TimeRangeCostAnalysis，⛔ 不能只注册入口屏。
 * 入口在首页快捷操作（受 analytics 读权限控制，见 utils/analyticsEntries.ts）。
 * 由 __tests__/gates/analyticsEntriesReachableByFactoryRoles.test.ts 钉住。
 */
import AIReportListScreen from "../../screens/processing/AIReportListScreen";
import AIAnalysisDetailScreen from "../../screens/processing/AIAnalysisDetailScreen";
import TimeRangeCostAnalysisScreen from "../../screens/processing/TimeRangeCostAnalysisScreen";
import { screenErrorBoundary } from '../../components/common/ScreenErrorBoundary';

const Stack = createNativeStackNavigator<WSHomeStackParamList>();

export function WSHomeStackNavigator() {
  const { t } = useTranslation('home');
  return (
    <Stack.Navigator screenLayout={screenErrorBoundary}
      /*
       * 2026-08-26：落地屏从 ProcessTaskList 换成 WSHome。
       *
       * 原来车间主管打开 App 直接落在「工序任务」—— 一个**答不了他问题**的屏：
       * 卡片没有日期、筛选只有三个状态、第一个弹窗写的还是给工人看的
       * 「提交后等待主管审批」（而看的人就是主管）。
       *
       * WSHome 一直存在（1107 行、调真接口、15 个导航目标全部可达），
       * 只是**从来不是初始路由** ⇒ 它连带的通知收件箱、快捷操作宫格、
       * AI 对话、新手引导**全部到不了**；WSProfileScreen 那个写着「去首页」的按钮
       * 跳 WSHomeTab 之后，也是被这一行送回工序任务。
       *
       * ⚠️ 这一行的来历查不到 —— 它来自 4f8f09c051「Initial company baseline」
       * (2026-08-23 仓库压平重建)，原始意图连同历史一起没了。
       * 仓管角色已经做过同样的收敛并用测试钉住 (warehouseNavSimplification.test.ts)。
       *
       * ProcessTaskList 仍在本栈注册，WSHome 上有入口，主管照样一步到达。
       */
      initialRouteName="WSHome"
      screenOptions={{
        headerShown: false,
      }}
    >
      {/* 首页Dashboard */}
      <Stack.Screen name="WSHome" component={WSHomeScreen} />

      {/* 批次详情 (复用现有) */}
      <Stack.Screen
        name="BatchDetail"
        component={BatchDetailScreen}
        options={{ title: t('navigation.batchDetail') }}
      />

      {/* 员工详情 */}
      <Stack.Screen
        name="WorkerDetail"
        component={WorkerDetailScreen}
        options={{ title: t('navigation.employeeDetail') }}
      />

      {/* 设备详情 (复用现有) */}
      <Stack.Screen
        name="EquipmentDetail"
        component={EquipmentDetailScreen}
        options={{ title: t('navigation.equipmentDetail') }}
      />

      {/* 通知 */}
      <Stack.Screen
        name="Notifications"
        component={NotificationsScreen}
        options={{ title: t('navigation.notifications') }}
      />

      {/* 任务引导流程 - 步骤1: 前往工位 */}
      <Stack.Screen
        name="TaskGuide"
        component={TaskGuideScreen}
        options={{ title: t('navigation.taskGuide') }}
      />

      {/* 任务引导流程 - 步骤2: 确认设备 */}
      <Stack.Screen
        name="TaskGuideStep2"
        component={TaskGuideStep2Screen}
        options={{ title: t('navigation.confirmEquipment') }}
      />

      {/* 任务引导流程 - 步骤3: 召集人员 */}
      <Stack.Screen
        name="TaskGuideStep3"
        component={TaskGuideStep3Screen}
        options={{ title: t('navigation.assembleStaff') }}
      />

      {/* 快捷操作入口 */}
      <Stack.Screen name="TeamBatchReport" component={TeamBatchReportScreen} options={{ title: t('navigation.teamReporting') }} />
      <Stack.Screen name="DraftReports" component={DraftReportsScreen} options={{ title: t('navigation.draftManagement') }} />

      {/* 生产报工 */}
      <Stack.Screen name="DynamicReport" component={DynamicReportScreen} options={{ title: t('navigation.productionReporting') }} />
      <Stack.Screen name="NfcCheckin" component={NfcCheckinScreen} options={{ title: t('navigation.scanCheckIn') }} />
      <Stack.Screen name="MyWorkReports" component={MyWorkReportsScreen} options={{ title: t('navigation.myReports') }} />
      <Stack.Screen name="ProcessTaskList" component={ProcessTaskListScreen} options={{ title: t('navigation.processTasks') }} />
      <Stack.Screen name="ProcessTaskApproval" component={ProcessTaskApprovalScreen} options={{ title: t('navigation.reportApproval') }} />
      <Stack.Screen name="ProcessTaskDetail" component={ProcessTaskDetailScreen} options={{ title: t('navigation.taskDetail') }} />
      <Stack.Screen name="ProcessRunOverview" component={ProcessRunOverviewScreen} options={{ title: t('navigation.productionOrderOverview') }} />
      <Stack.Screen name="YieldBatchSelect" component={YieldBatchSelectScreen} options={{ title: t('navigation.stepReporting') }} />
      <Stack.Screen name="YieldStepReport" component={YieldStepReportScreen} options={{ title: t('navigation.stepReporting') }} />
      <Stack.Screen name="ProcessOperation" component={ProcessOperationScreen} options={{ title: t('navigation.processOperation') }} />

      {/* 业务流程图节点的下钻目标 */}
      <Stack.Screen name="ProductionPlanManagement" component={ProductionPlanManagementScreen} options={{ title: t('navigation.productionPlans') }} />

      {/* 经营分析 (2026-11-04): 入口屏 + 全部下一跳 */}
      <Stack.Screen name="AIReportList" component={AIReportListScreen} options={{ title: t('navigation.aiAnalysisReport') }} />
      <Stack.Screen name="AIAnalysisDetail" component={AIAnalysisDetailScreen} options={{ title: t('navigation.reportDetail') }} />
      <Stack.Screen name="TimeRangeCostAnalysis" component={TimeRangeCostAnalysisScreen} options={{ title: t('navigation.periodCostAnalysis') }} />
    </Stack.Navigator>
  );
}

export default WSHomeStackNavigator;
