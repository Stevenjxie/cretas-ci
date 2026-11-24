/**
 * SmartBI Stack 导航器
 *
 * 智能商业分析模块的导航堆栈
 * 包含: 首页、经营驾驶舱、销售分析、财务分析、Excel上传、AI问答
 * 新增: 生产分析、质量分析、库存分析、采购分析、销售漏斗、客户RFM、现金流、财务比率
 *
 * @version 1.1.0
 * @since 2026-01-18
 */

import { useTranslation } from 'react-i18next';
import React from 'react';
import { createNativeStackNavigator } from '@react-navigation/native-stack';
import { SmartBIStackParamList } from '../types/smartbi';

// 屏幕组件 - 基础模块
import SmartBIHomeScreen from '../screens/smartbi/SmartBIHomeScreen';
import ExecutiveDashboardScreen from '../screens/smartbi/ExecutiveDashboardScreen';
import SalesAnalysisScreen from '../screens/smartbi/SalesAnalysisScreen';
import FinanceAnalysisScreen from '../screens/smartbi/FinanceAnalysisScreen';
import ExcelUploadScreen from '../screens/smartbi/ExcelUploadScreen';
import AIChatScreen from '../screens/factory-admin/ai-analysis/AIChatScreen';
import { SmartBIDataAnalysisScreen } from '../screens/smartbi/SmartBIDataAnalysisScreen';

// 屏幕组件 - 生产与质量
import ProductionDashboardScreen from '../screens/smartbi/ProductionDashboardScreen';
import QualityDashboardScreen from '../screens/smartbi/QualityDashboardScreen';

// 屏幕组件 - 库存与采购
import InventoryDashboardScreen from '../screens/smartbi/InventoryDashboardScreen';
import ProcurementDashboardScreen from '../screens/smartbi/ProcurementDashboardScreen';

// 屏幕组件 - 销售与客户
import SalesFunnelScreen from '../screens/smartbi/SalesFunnelScreen';
import CustomerRFMScreen from '../screens/smartbi/CustomerRFMScreen';

// 屏幕组件 - 财务深度分析
import CashFlowScreen from '../screens/smartbi/CashFlowScreen';
import FinancialRatiosScreen from '../screens/smartbi/FinancialRatiosScreen';
import FactoryChartsScreen from '../screens/smartbi/FactoryChartsScreen';
import FactoryAnalysisChatScreen from '../screens/smartbi/FactoryAnalysisChatScreen';
import FactoryChartDetails from '../screens/smartbi/FactoryChartDetails';
import { screenErrorBoundary } from '../components/common/ScreenErrorBoundary';

const Stack = createNativeStackNavigator<SmartBIStackParamList>();

export function SmartBIStackNavigator() {
  const { t } = useTranslation('home');
  return (
    <Stack.Navigator screenLayout={screenErrorBoundary}
      screenOptions={{
        headerShown: true,
        headerBackTitle: t('navigation.back'),
        headerTitleStyle: {
          fontWeight: '600',
        },
      }}
    >
      {/* SmartBI 首页 */}
      <Stack.Screen
        name="SmartBIHome"
        component={SmartBIHomeScreen}
        options={{ headerShown: false }}
      />

      {/* 经营驾驶舱 */}
      <Stack.Screen
        name="ExecutiveDashboard"
        component={ExecutiveDashboardScreen}
        options={{ title: t('navigation.businessDashboard') }}
      />

      {/* 销售分析 */}
      <Stack.Screen
        name="SalesAnalysis"
        component={SalesAnalysisScreen}
        options={{ title: t('navigation.salesAnalytics') }}
      />

      {/* 财务分析 */}
      <Stack.Screen
        name="FinanceAnalysis"
        component={FinanceAnalysisScreen}
        options={{ title: t('navigation.financialAnalytics') }}
      />

      {/* Excel 上传 */}
      <Stack.Screen
        name="ExcelUpload"
        component={ExcelUploadScreen}
        options={{ title: t('navigation.legacyExcelUpload') }}
      />

      {/* 智能数据分析 */}
      <Stack.Screen
        name="SmartBIDataAnalysis"
        component={SmartBIDataAnalysisScreen}
        options={{ title: t('navigation.smartDataAnalytics') }}
      />

      {/* AI 问答 — 统一使用 AIChatScreen */}
      <Stack.Screen
        name="NLQuery"
        component={AIChatScreen as React.ComponentType<any>}
        options={{ title: t('navigation.aiQuestions') }}
      />

      {/* ==================== 生产与质量分析 ==================== */}

      {/* OEE生产分析 */}
      <Stack.Screen
        name="ProductionDashboard"
        component={ProductionDashboardScreen}
        options={{ title: t('navigation.oeeAnalytics') }}
      />

      {/* 质量分析 */}
      <Stack.Screen
        name="QualityDashboard"
        component={QualityDashboardScreen}
        options={{ title: t('navigation.qualityAnalytics') }}
      />

      {/* ==================== 库存与采购分析 ==================== */}

      {/* 库存分析 */}
      <Stack.Screen
        name="InventoryDashboard"
        component={InventoryDashboardScreen}
        options={{ title: t('navigation.inventoryAnalytics') }}
      />

      {/* 采购分析 */}
      <Stack.Screen
        name="ProcurementDashboard"
        component={ProcurementDashboardScreen}
        options={{ title: t('navigation.purchasingAnalytics') }}
      />

      {/* ==================== 销售与客户分析 ==================== */}

      {/* 销售漏斗 */}
      <Stack.Screen
        name="SalesFunnel"
        component={SalesFunnelScreen}
        options={{ title: t('navigation.salesFunnel') }}
      />

      {/* 客户RFM分析 */}
      <Stack.Screen
        name="CustomerRFM"
        component={CustomerRFMScreen}
        options={{ title: t('navigation.customerRfm') }}
      />

      {/* ==================== 财务深度分析 ==================== */}

      {/* 现金流分析 */}
      <Stack.Screen
        name="CashFlow"
        component={CashFlowScreen}
        options={{ title: t('navigation.cashFlow') }}
      />

      {/* 财务比率分析 */}
      <Stack.Screen
        name="FinancialRatios"
        component={FinancialRatiosScreen}
        options={{ title: t('navigation.financialRatios') }}
      />

      <Stack.Screen
        name="FactoryCharts"
        component={FactoryChartsScreen}
        options={{ title: t('navigation.factoryAnalytics') }}
      />
      <Stack.Screen
        name="FactoryAnalysisChat"
        component={FactoryAnalysisChatScreen}
        options={{ title: t('navigation.factoryAnalyticsAi') }}
      />
      <Stack.Screen
        name="FactoryChartDetails"
        component={FactoryChartDetails}
        options={{ title: t('navigation.sourceRows') }}
      />
    </Stack.Navigator>
  );
}

export default SmartBIStackNavigator;
