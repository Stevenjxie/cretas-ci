/**
 * 调度员 Tab 导航器
 *
 * 6个主要标签页:
 * - 首页 (HomeTab) - 调度工作台
 * - 计划 (PlanTab) - 生产计划管理
 * - AI调度 (AITab) - AI智能调度中心
 * - 智能分析 (SmartBITab) - SmartBI智能分析
 * - 人员 (PersonnelTab) - 人员管理
 * - 我的 (ProfileTab) - 个人中心
 *
 * @version 1.1.0
 * @since 2025-12-28
 */

import { useTranslation } from 'react-i18next';
import React from 'react';
import { createBottomTabNavigator } from '@react-navigation/bottom-tabs';
import { MaterialCommunityIcons } from '@expo/vector-icons';
import { DispatcherTabParamList, DISPATCHER_THEME } from '../types/dispatcher';
import { useFactoryFeatureStore } from '../store/factoryFeatureStore';

// Stack Navigators
import DSHomeStackNavigator from './dispatcher/DSHomeStackNavigator';
import DSPlanStackNavigator from './dispatcher/DSPlanStackNavigator';
import DSAIStackNavigator from './dispatcher/DSAIStackNavigator';
import SmartBIStackNavigator from './SmartBIStackNavigator';
import DSPersonnelStackNavigator from './dispatcher/DSPersonnelStackNavigator';
import DSProfileStackNavigator from './dispatcher/DSProfileStackNavigator';
import { screenErrorBoundary } from '../components/common/ScreenErrorBoundary';
import { useMyTodoEntry } from '../hooks/useMyTodos';
import { todoTabScreen } from './todoTab';

const Tab = createBottomTabNavigator<DispatcherTabParamList>();

export function DispatcherTabNavigator() {
  const { t } = useTranslation('home');
  const todoEntry = useMyTodoEntry();
  const { isScreenEnabled, loaded } = useFactoryFeatureStore();

  const schedulingOn = isScreenEnabled('ProductionPlanning');
  const smartbiOn = isScreenEnabled('SmartBI');

  return (
    <Tab.Navigator screenLayout={screenErrorBoundary}
      screenOptions={{
        headerShown: false,
        tabBarActiveTintColor: DISPATCHER_THEME.primary,
        tabBarInactiveTintColor: DISPATCHER_THEME.textMuted,
        tabBarStyle: {
          backgroundColor: DISPATCHER_THEME.cardBackground,
          borderTopColor: DISPATCHER_THEME.border,
          paddingBottom: 5,
          paddingTop: 5,
          height: 60,
        },
        tabBarLabelStyle: {
          fontSize: 11,
          fontWeight: '500',
        },
      }}
    >
      <Tab.Screen
        name="HomeTab"
        component={DSHomeStackNavigator}
        options={{
          tabBarLabel: t('navigation.home'),
          tabBarIcon: ({ color, size }) => (
            <MaterialCommunityIcons name="view-dashboard" size={size} color={color} />
          ),
        }}
      />
      <Tab.Screen
        name="PlanTab"
        component={DSPlanStackNavigator}
        options={{
          tabBarLabel: t('navigation.plans'),
          tabBarIcon: ({ color, size }) => (
            <MaterialCommunityIcons name="clipboard-list" size={size} color={color} />
          ),
        }}
      />
      {todoTabScreen(Tab, todoEntry, 'dispatcher-tab-oa-todo', t('frontlineNavigation.todo'))}
      <Tab.Screen
        name="ProfileTab"
        component={DSProfileStackNavigator}
        options={{
          tabBarLabel: t('frontlineNavigation.profile'),
          tabBarIcon: ({ color, size }) => (
            <MaterialCommunityIcons name="account-circle" size={size} color={color} />
          ),
        }}
      />
    </Tab.Navigator>
  );
}

export default DispatcherTabNavigator;
