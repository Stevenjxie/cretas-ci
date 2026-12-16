import BatchCostStack from './batchCostTab';
import { hasModulePermission } from '../utils/permissionHelper';
import { useTranslation } from 'react-i18next';
import OperatingReportStackNavigator from './OperatingReportStackNavigator';
import { canAccessOperatingReports } from '../utils/operatingReportAccess';
import { useFactoryFeatureStore } from '../store/factoryFeatureStore';
import React, { useRef } from "react";
import { createBottomTabNavigator } from "@react-navigation/bottom-tabs";
import { createNativeStackNavigator } from "@react-navigation/native-stack";
import { Icon, Text } from "react-native-paper";
import { View } from 'react-native';

import HomeScreen from "../screens/main/HomeScreen";
import CashierPaymentListScreen from "../screens/factory-admin/finance/CashierPaymentListScreen";
import ArApOverviewScreen from '../screens/factory-admin/inventory/ArApOverviewScreen';
import PriceListScreen from '../screens/factory-admin/inventory/PriceListScreen';
import OATodoStackNavigator from "./OATodoStackNavigator";
import AnalyticsReportStackNavigator from './AnalyticsReportStackNavigator';
import ProfileStackNavigator from "./ProfileStackNavigator";
import { useAuthStore } from "../store/authStore";
import { getUserRole } from "../types/auth";
import { useMyTodoEntry } from "../hooks/useMyTodos";
import { screenErrorBoundary } from '../components/common/ScreenErrorBoundary';
import { getMobileFinancialScope } from '../utils/mobileFinancialAccess';

const Tab = createBottomTabNavigator<any>();
const PaymentStack = createNativeStackNavigator<any>();
type FinancialStackParamList = { ArApOverview: undefined; PriceList: undefined };
const FinancialStack = createNativeStackNavigator<FinancialStackParamList>();

function FinancialWorkspaceNavigator() {
  const { t } = useTranslation('home');
  const user = useAuthStore((state) => state.user);
  const financeScope = getMobileFinancialScope(user, 'finance');
  const priceScope = getMobileFinancialScope(user, 'price');
  if (!financeScope && !priceScope) {
    return <View testID="finance-workspace-unavailable" style={{ flex: 1, justifyContent: 'center', alignItems: 'center' }}>
      <Text>{t('navigation.financeReadRequired')}</Text>
    </View>;
  }
  return (
    <FinancialStack.Navigator screenLayout={screenErrorBoundary} screenOptions={{ headerShown: false }}
      key={JSON.stringify([financeScope?.key, priceScope?.key])}
      initialRouteName={financeScope ? 'ArApOverview' : 'PriceList'}>
      {financeScope && <FinancialStack.Screen name="ArApOverview" component={ArApOverviewScreen} />}
      {priceScope && <FinancialStack.Screen name="PriceList" component={PriceListScreen} />}
    </FinancialStack.Navigator>
  );
}

function CashierPaymentStackNavigator() {
  return (
    <PaymentStack.Navigator screenLayout={screenErrorBoundary} screenOptions={{ headerShown: false }}>
      <PaymentStack.Screen name="CashierPaymentList" component={CashierPaymentListScreen} />
    </PaymentStack.Navigator>
  );
}

export default function FinanceNavigator() {
  const { t } = useTranslation('home');
  const { user } = useAuthStore();
  const actorRef = useRef({ user, generation: 0 });
  if (actorRef.current.user !== user) {
    actorRef.current = { user, generation: actorRef.current.generation + 1 };
  }
  const financeScope = getMobileFinancialScope(user, 'finance');
  const priceScope = getMobileFinancialScope(user, 'price');
  const role = getUserRole(user);
  // B4 第二步: 待办入口只认后端 /my-todos/types (同各岗位底栏); 路由名仍是 FinanceTodoTab (首页「待办审批」卡指向它)
  const todoEntry = useMyTodoEntry();
  const isCashier = role === "cashier";
  const smartBiEnabled = useFactoryFeatureStore((state) => state.isScreenEnabled('SmartBI'));
  const operatingReportsEnabled = smartBiEnabled && canAccessOperatingReports(user);

  return (
    <Tab.Navigator key={`${actorRef.current.generation}:${user?.id ?? 'none'}`}
      screenLayout={screenErrorBoundary}
      screenOptions={{
        headerShown: false,
        tabBarActiveTintColor: "#1B65A8",
        tabBarInactiveTintColor: "#757575",
      }}
    >
      <Tab.Screen
        name="FinanceHomeTab"
        component={HomeScreen}
        initialParams={{ moduleSet: 'finance' }}
        options={{
          title: t('navigation.home'),
          tabBarButtonTestID: "finance-tab-home",
          tabBarIcon: ({ color, size }) => <Icon source="home" size={size} color={color} />,
        }}
      />
      {(financeScope || priceScope) && (
        <Tab.Screen name="FinanceWorkspaceTab" component={FinancialWorkspaceNavigator}
          options={{ title: t('navigation.accounts'), tabBarButtonTestID: 'finance-tab-workspace',
            tabBarIcon: ({ color, size }) => <Icon source="book-open-outline" color={color} size={size} /> }} />
      )}
      {todoEntry.visible && (
        <Tab.Screen
          name="FinanceTodoTab"
          component={OATodoStackNavigator}
          options={{
            title: t('frontlineNavigation.todo'),
            tabBarButtonTestID: "finance-tab-oa-todo",
            tabBarIcon: ({ color, size }) => <Icon source="clipboard-check-outline" size={size} color={color} />,
            tabBarBadge: todoEntry.count > 0 ? todoEntry.count : undefined,
          }}
        />
      )}
      {isCashier && (
        <Tab.Screen
          name="CashierPaymentTab"
          component={CashierPaymentStackNavigator}
          options={{
            title: t('navigation.payments'),
            tabBarButtonTestID: "cashier-tab-payment",
            tabBarIcon: ({ color, size }) => <Icon source="bank-transfer-out" size={size} color={color} />,
          }}
        />
      )}
      {/*
        2026-11-04 隐藏 Tab：承载「AI 分析报告 / 时间范围成本分析」三条路由，不占底栏
        （底栏已有 首页/账务/待办/付款/经营/我的）。入口是首页功能卡
        （homeModules.ts 的 aiReports / timeRangeCost，受 analytics 读权限控制）。
        路由无条件注册；授权由入口可见性 + 页面内判断 + 后端承担。
        ⚠️ 只写 tabBarButton: () => null 底栏仍留一格空位，要同时 display: 'none'。
      */}
      <Tab.Screen
        name="FinanceAnalyticsTab"
        component={AnalyticsReportStackNavigator}
        options={{ title: t('navigation.analytics'), tabBarButton: () => null, tabBarItemStyle: { display: 'none' } }}
      />
      {hasModulePermission(user, 'batch_cost_analysis') && (
        <Tab.Screen name="BatchCostTab" component={BatchCostStack}
          options={{ title: t('batchCost.title'), tabBarButtonTestID: 'batch-cost-tab',
            tabBarIcon: ({ color, size }) => <Icon source="calculator-outline" color={color} size={size} /> }} />
      )}
      {operatingReportsEnabled && (
        <Tab.Screen name="FinanceOperatingReportsTab" component={OperatingReportStackNavigator}
          options={{ title: t('navigation.operations'), tabBarButtonTestID: 'finance-tab-operating-reports',
            tabBarIcon: ({ color, size }) => <Icon source="file-chart-outline" color={color} size={size} /> }} />
      )}
      <Tab.Screen
        name="FinanceProfileTab"
        component={ProfileStackNavigator}
        options={{
          title: t('frontlineNavigation.profile'),
          tabBarButtonTestID: "finance-tab-profile",
          tabBarIcon: ({ color, size }) => <Icon source="account" size={size} color={color} />,
        }}
      />
    </Tab.Navigator>
  );
}
