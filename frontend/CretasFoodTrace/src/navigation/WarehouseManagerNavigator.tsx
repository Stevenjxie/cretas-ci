/**
 * Warehouse Manager 导航器入口
 * 仅 warehouse_manager 和 warehouse_worker 角色使用
 * 现场模式 4 个 Tab: 首页 | 入库 | 发货 | 我的（库存能力保留但不显示）
 */

import { useTranslation } from 'react-i18next';
import React from 'react';
import { createNativeStackNavigator } from '@react-navigation/native-stack';
import WarehouseManagerTabNavigator from './WarehouseManagerTabNavigator';
// AI 对话 (U-NAV-1 跨角色复用 FA 端 AIChatScreen, Sprint 2 Track G Day 9)
import AIChatScreen from '../screens/factory-admin/ai-analysis/AIChatScreen';
import { screenErrorBoundary } from '../components/common/ScreenErrorBoundary';

const Stack = createNativeStackNavigator();

export function WarehouseManagerNavigator() {
  const { t } = useTranslation('home');
  return (
    <Stack.Navigator screenLayout={screenErrorBoundary} screenOptions={{ headerShown: false }}>
      <Stack.Screen name="WarehouseManagerMain" component={WarehouseManagerTabNavigator} />
      {/* AI 对话 (U-NAV-1 Sprint 2 Track G Day 9) */}
      <Stack.Screen name="AIChat" component={AIChatScreen} options={{ headerShown: true, title: t('navigation.aiChatWithSpace') }} />
    </Stack.Navigator>
  );
}

export default WarehouseManagerNavigator;
