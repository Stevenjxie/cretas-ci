/**
 * Factory Admin 报表 Stack 导航器
 * 包含: 报表仪表盘及11个报表子页面
 */

import { useTranslation } from 'react-i18next';
import React from "react";
import { createNativeStackNavigator } from "@react-navigation/native-stack";
import { ReportStackParamList } from "../../types/navigation";

// 导入报表页面组件
import ReportDashboardScreen from "../../screens/reports/ReportDashboardScreen";
import ProductionReportScreen from "../../screens/reports/ProductionReportScreen";
import QualityReportScreen from "../../screens/reports/QualityReportScreen";
import CostReportScreen from "../../screens/reports/CostReportScreen";
import EfficiencyReportScreen from "../../screens/reports/EfficiencyReportScreen";
import TrendReportScreen from "../../screens/reports/TrendReportScreen";
import PersonnelReportScreen from "../../screens/reports/PersonnelReportScreen";
import KPIReportScreen from "../../screens/reports/KPIReportScreen";
import ForecastReportScreen from "../../screens/reports/ForecastReportScreen";
import AnomalyReportScreen from "../../screens/reports/AnomalyReportScreen";
import RealtimeReportScreen from "../../screens/reports/RealtimeReportScreen";
import DataExportScreen from "../../screens/reports/DataExportScreen";
// 独立生产分析 & 人效分析 (2026-02-13)
import ProductionAnalysisScreen from "../../screens/analytics/ProductionAnalysisScreen";
import EfficiencyAnalysisScreen from "../../screens/analytics/EfficiencyAnalysisScreen";
// 新增报表页面 (2026-01-14)
import OeeReportScreen from "../../screens/reports/OeeReportScreen";
import CostVarianceReportScreen from "../../screens/reports/CostVarianceReportScreen";
import CapacityUtilizationReportScreen from "../../screens/reports/CapacityUtilizationReportScreen";
import OnTimeDeliveryReportScreen from "../../screens/reports/OnTimeDeliveryReportScreen";
import { screenErrorBoundary } from '../../components/common/ScreenErrorBoundary';

const Stack = createNativeStackNavigator<ReportStackParamList>();

export function FAReportsStackNavigator() {
  const { t } = useTranslation('home');
  return (
    <Stack.Navigator screenLayout={screenErrorBoundary}
      screenOptions={{
        headerShown: false,
      }}
    >
      {/* 报表仪表盘 (入口) */}
      <Stack.Screen
        name="ReportDashboard"
        component={ReportDashboardScreen}
      />

      {/* 生产报表 */}
      <Stack.Screen
        name="ProductionReport"
        component={ProductionReportScreen}
        options={{ title: t('navigation.productionReports') }}
      />

      {/* 质量报表 */}
      <Stack.Screen
        name="QualityReport"
        component={QualityReportScreen}
        options={{ title: t('navigation.qualityReports') }}
      />

      {/* 成本报表 */}
      <Stack.Screen
        name="CostReport"
        component={CostReportScreen}
        options={{ title: t('navigation.costReports') }}
      />

      {/* 效率报表 */}
      <Stack.Screen
        name="EfficiencyReport"
        component={EfficiencyReportScreen}
        options={{ title: t('navigation.efficiencyReports') }}
      />

      {/* 趋势报表 */}
      <Stack.Screen
        name="TrendReport"
        component={TrendReportScreen}
        options={{ title: t('navigation.trendReports') }}
      />

      {/* 人员报表 */}
      <Stack.Screen
        name="PersonnelReport"
        component={PersonnelReportScreen}
        options={{ title: t('navigation.staffReports') }}
      />

      {/* KPI报表 */}
      <Stack.Screen
        name="KPIReport"
        component={KPIReportScreen}
        options={{ title: t('navigation.kpiReports') }}
      />

      {/* 预测报表 */}
      <Stack.Screen
        name="ForecastReport"
        component={ForecastReportScreen}
        options={{ title: t('navigation.forecastReports') }}
      />

      {/* 异常报表 */}
      <Stack.Screen
        name="AnomalyReport"
        component={AnomalyReportScreen}
        options={{ title: t('navigation.exceptionReports') }}
      />

      {/* 实时报表 */}
      <Stack.Screen
        name="RealtimeReport"
        component={RealtimeReportScreen}
        options={{ title: t('navigation.liveReports') }}
      />

      {/* 数据导出 */}
      <Stack.Screen
        name="DataExport"
        component={DataExportScreen}
        options={{ title: t('navigation.exportData') }}
      />

      {/* OEE设备综合效率报表 (2026-01-14) */}
      <Stack.Screen
        name="OeeReport"
        component={OeeReportScreen}
        options={{ title: t('navigation.oeeReports') }}
      />

      {/* 成本差异报表 (2026-01-14) */}
      <Stack.Screen
        name="CostVarianceReport"
        component={CostVarianceReportScreen}
        options={{ title: t('navigation.costVarianceReports') }}
      />

      {/* 产能利用率报表 (2026-01-14) */}
      <Stack.Screen
        name="CapacityUtilizationReport"
        component={CapacityUtilizationReportScreen}
        options={{ title: t('navigation.capacityUtilization') }}
      />

      {/* 准时交付率报表 (2026-01-14) */}
      <Stack.Screen
        name="OnTimeDeliveryReport"
        component={OnTimeDeliveryReportScreen}
        options={{ title: t('navigation.onTimeDelivery') }}
      />

      {/* 生产数据分析 (2026-02-13) */}
      <Stack.Screen
        name="ProductionAnalysis"
        component={ProductionAnalysisScreen}
        options={{ title: t('navigation.productionAnalytics') }}
      />

      {/* 人效分析 (2026-02-13) */}
      <Stack.Screen
        name="EfficiencyAnalysis"
        component={EfficiencyAnalysisScreen}
        options={{ title: t('navigation.laborProductivity') }}
      />
    </Stack.Navigator>
  );
}

export default FAReportsStackNavigator;
