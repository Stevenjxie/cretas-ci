/**
 * Factory Admin Tab 导航器
 * 6个主Tab: 首页、AI分析、报表、智能分析、管理、我的
 */

import { useTranslation } from 'react-i18next';
import React from "react";
import { createBottomTabNavigator } from "@react-navigation/bottom-tabs";
import { Icon } from "react-native-paper";
import { FactoryAdminTabParamList } from "../types/navigation";
import { useFactoryFeatureStore } from "../store/factoryFeatureStore";
import { useAuthStore } from "../store/authStore";
import { useMyTodoEntry } from "../hooks/useMyTodos";
import { todoTabScreen } from "./todoTab";

// 导入6个Stack导航器
import FAHomeStackNavigator from "./factory-admin/FAHomeStackNavigator";
import FAAIStackNavigator from "./factory-admin/FAAIStackNavigator";
import SmartBIStackNavigator from "./SmartBIStackNavigator";
import FAManagementStackNavigator from "./factory-admin/FAManagementStackNavigator";
import FAProfileStackNavigator from "./factory-admin/FAProfileStackNavigator";
import { screenErrorBoundary } from '../components/common/ScreenErrorBoundary';

const Tab = createBottomTabNavigator<FactoryAdminTabParamList>();

// Tab栏配色
const TAB_COLORS = {
  active: "#2196F3",
  inactive: "#757575",
};

export function FactoryAdminTabNavigator() {
  const { t } = useTranslation('home');
  const { isScreenEnabled } = useFactoryFeatureStore();
  const user = useAuthStore(state => state.user);
  const todoEntry = useMyTodoEntry();

  return (
    <Tab.Navigator screenLayout={screenErrorBoundary}
      screenOptions={{
        headerShown: false,
        tabBarActiveTintColor: TAB_COLORS.active,
        tabBarInactiveTintColor: TAB_COLORS.inactive,
        tabBarStyle: {
          backgroundColor: "#ffffff",
          borderTopWidth: 1,
          borderTopColor: "#e0e0e0",
          paddingBottom: 5,
          paddingTop: 5,
          height: 60,
        },
        tabBarLabelStyle: {
          fontSize: 12,
          fontWeight: "500",
        },
      }}
    >
      {/* 首页Tab */}
      <Tab.Screen
        name="FAHomeTab"
        component={FAHomeStackNavigator}
        options={{
          title: t('navigation.home'),
          tabBarIcon: ({ color, size }) => (
            <Icon source="home" size={size} color={color} />
          ),
        }}
      />

      {/* AI分析Tab */}
      {isScreenEnabled('AIAnalysis') && (
      <Tab.Screen
        name="FAAITab"
        component={FAAIStackNavigator}
        options={{
          title: t('navigation.aiAnalytics'),
          tabBarIcon: ({ color, size }) => (
            <Icon source="chart-line" size={size} color={color} />
          ),
        }}
      />
      )}

      {/* 🔴 2026-08-27: 报表 Tab 删除。原条件是
          `isScreenEnabled('Reports') && !isRestaurantMode` —— 而本 navigator 只在
          isRestaurant(user) 为真时挂载（AppNavigator:92），所以它**从没渲染过**。
          ⛔ 不要加回来：条件恒假。餐饮场景本来就没有生产报表，
          工厂用户走的是 BossNavigator，不经过这里。
          守它的闸：__tests__/gates/navigatorMountContextReachability.test.ts */}

      {/* 智能分析Tab (SmartBI) */}
      {isScreenEnabled('SmartBI') && (
      <Tab.Screen
        name="FASmartBITab"
        component={SmartBIStackNavigator}
        options={{
          title: t('navigation.smartAnalytics'),
          tabBarIcon: ({ color, size }) => (
            <Icon source="chart-timeline-variant" size={size} color={color} />
          ),
        }}
      />
      )}

      {/* 管理Tab */}
      <Tab.Screen
        name="FAManagementTab"
        component={FAManagementStackNavigator}
        options={{
          title: t('navigation.management'),
          tabBarIcon: ({ color, size }) => (
            <Icon source="cog" size={size} color={color} />
          ),
        }}
      />

      {/* 待办Tab: 显不显示只认后端 /my-todos/types (B4) */}
      {todoTabScreen(Tab, todoEntry, 'fa-tab-oa-todo', t('frontlineNavigation.todo'))}

      {/* 我的Tab */}
      <Tab.Screen
        name="FAProfileTab"
        component={FAProfileStackNavigator}
        options={{
          title: t('frontlineNavigation.profile'),
          tabBarIcon: ({ color, size }) => (
            <Icon source="account" size={size} color={color} />
          ),
        }}
      />
    </Tab.Navigator>
  );
}

export default FactoryAdminTabNavigator;
