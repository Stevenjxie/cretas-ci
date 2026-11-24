/**
 * Factory Admin AI分析 Stack 导航器
 * 包含: AI分析中心、成本分析、AI报告、AI对话、质量分析、生产计划
 */

import { useTranslation } from 'react-i18next';
import React from "react";
import { createNativeStackNavigator } from "@react-navigation/native-stack";
import { FAAIStackParamList } from "../../types/navigation";

// 导入AI分析模块页面
import AIAnalysisCenterScreen from "../../screens/factory-admin/ai-analysis/AIAnalysisCenterScreen";
import AICostAnalysisScreen from "../../screens/factory-admin/ai-analysis/AICostAnalysisScreen";
import AIReportScreen from "../../screens/factory-admin/ai-analysis/AIReportScreen";
import QualityAnalysisScreen from "../../screens/factory-admin/ai-analysis/QualityAnalysisScreen";
import CreatePlanScreen from "../../screens/factory-admin/ai-analysis/CreatePlanScreen";
import IntentSuggestionsListScreen from "../../screens/factory-admin/ai-analysis/IntentSuggestionsListScreen";
import IntentSuggestionDetailScreen from "../../screens/factory-admin/ai-analysis/IntentSuggestionDetailScreen";

import AIReportDetailScreen from "../../screens/factory-admin/ai-analysis/AIReportDetailScreen";
// 使用新的独立AI对话屏幕
import AIChatScreen from "../../screens/factory-admin/ai-analysis/AIChatScreen";
import { screenErrorBoundary } from '../../components/common/ScreenErrorBoundary';

const Stack = createNativeStackNavigator<FAAIStackParamList>();

export function FAAIStackNavigator() {
  const { t } = useTranslation('home');
  return (
    <Stack.Navigator screenLayout={screenErrorBoundary}
      screenOptions={{
        headerShown: true,
        headerBackTitle: t('navigation.back'),
      }}
    >
      {/* AI分析中心 - 主页 */}
      <Stack.Screen
        name="AIAnalysisCenter"
        component={AIAnalysisCenterScreen}
        options={{ headerShown: false }}
      />

      {/* 成本分析 */}
      <Stack.Screen
        name="AICostAnalysis"
        component={AICostAnalysisScreen}
        options={{ title: t('navigation.costAnalytics') }}
      />

      {/* AI报告列表 */}
      <Stack.Screen
        name="AIReport"
        component={AIReportScreen}
        options={{ title: t('navigation.dataReports') }}
      />

      {/* AI对话 (使用新的独立聊天屏幕) */}
      <Stack.Screen
        name="AIChat"
        component={AIChatScreen}
        options={{ title: t('navigation.aiChat') }}
      />

      {/* 质量分析 */}
      <Stack.Screen
        name="QualityAnalysis"
        component={QualityAnalysisScreen}
        options={{ title: t('navigation.qualityAnalytics') }}
      />

      {/* 创建生产计划 */}
      <Stack.Screen
        name="CreatePlan"
        component={CreatePlanScreen}
        options={{ title: t('navigation.newPlan') }}
      />

      {/* AI报告详情 */}
      <Stack.Screen
        name="AIReportDetail"
        component={AIReportDetailScreen}
        options={{ title: t('navigation.reportDetail') }}
      />

      {/* 意图建议列表 */}
      <Stack.Screen
        name="IntentSuggestionsList"
        component={IntentSuggestionsListScreen}
        options={{ title: t('navigation.intentSuggestions') }}
      />

      {/* 意图建议详情 */}
      <Stack.Screen
        name="IntentSuggestionDetail"
        component={IntentSuggestionDetailScreen}
        options={{ title: t('navigation.suggestionDetail') }}
      />
    </Stack.Navigator>
  );
}

export default FAAIStackNavigator;
