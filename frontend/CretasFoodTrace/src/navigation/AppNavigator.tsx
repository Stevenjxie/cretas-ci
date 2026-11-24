/**
 * 应用根导航器
 * 处理认证状态和角色路由
 */
import React, { useCallback, useEffect } from "react";
import { ActivityIndicator, View } from "react-native";
import { NavigationContainer, createNavigationContainerRef } from "@react-navigation/native";
import { createNativeStackNavigator } from "@react-navigation/native-stack";
import { Provider as PaperProvider } from "react-native-paper";
import * as Notifications from "expo-notifications";
import { useAuthStore } from "../store/authStore";
import { useFactoryFeatureStore } from "../store/factoryFeatureStore";
import { getUserRole, getFactoryId } from "../types/auth";
import { theme } from "../theme";
import { usePushNotifications } from "../hooks/usePushNotifications";
import { logger } from "../utils/logger";

const pushLogger = logger.createContextLogger('PushNotifications');

// 认证页面
import EnhancedLoginScreen from "../screens/auth/EnhancedLoginScreen";
import RegisterScreen from "../screens/auth/RegisterScreen";
import ForgotPasswordScreen from "../screens/auth/ForgotPasswordScreen";

// 主导航器
import MainNavigator from "./MainNavigator";
import WorkshopSupervisorNavigator from "./WorkshopSupervisorNavigator";
import WarehouseManagerNavigator from "./WarehouseManagerNavigator";
import HRNavigator from "./HRNavigator";
import DispatcherNavigator from "./DispatcherNavigator";
import QualityInspectorNavigator from "./QualityInspectorNavigator";
import OperatorNavigator from "./OperatorNavigator";
import SalesManagerNavigator from "./SalesManagerNavigator";
import ProcurementManagerNavigator from "./ProcurementManagerNavigator";
import ViewerNavigator from "./ViewerNavigator";
import FinanceNavigator from "./FinanceNavigator";
import OperationsNavigator from "./OperationsNavigator";
import ProductionManagerNavigator from "./ProductionManagerNavigator";
import RestrictedRoleNavigator from "./RestrictedRoleNavigator";
import BossNavigator from "./BossNavigator";
import WarehouseWorkerNavigator from "./WarehouseWorkerNavigator";
import EquipmentAdminNavigator from "./EquipmentAdminNavigator";
import QualityManagerNavigator from "./QualityManagerNavigator";
import { screenErrorBoundary } from '../components/common/ScreenErrorBoundary';
import { beginTouch, endTouch, logScreen, startActivityTracker } from '../services/activityTracker';

const Stack = createNativeStackNavigator();

/**
 * 全局导航 ref。
 *
 * 用途一：从 React 树之外触发导航（推送通知点击、深链）——目前那条路径只打日志。
 * 用途二：开发期把导航树暴露给自动化，逐屏截图走查需要跳转到任意已注册路由。
 *
 * ⚠️ 只在 __DEV__ 下挂到全局。生产包里这个 ref 仍然存在（供通知导航用），
 * 但不对外暴露。
 */
export const navigationRef = createNavigationContainerRef();

if (__DEV__ && typeof globalThis !== "undefined") {
  (globalThis as Record<string, unknown>).__CRETAS_NAV__ = navigationRef;
}

/**
 * 根据用户角色选择导航器
 */
function RoleBasedNavigator() {
  const { user } = useAuthStore();
  const userRole = getUserRole(user);

  // 处理收到前台通知
  const handleNotificationReceived = useCallback(
    (notification: Notifications.Notification) => {
      pushLogger.info("Received foreground notification", {
        title: notification.request.content.title,
        body: notification.request.content.body,
        data: notification.request.content.data,
      });
    },
    []
  );

  // 处理用户点击通知
  const handleNotificationTapped = useCallback(
    (response: Notifications.NotificationResponse) => {
      const data = response.notification.request.content.data as Record<string, unknown>;
      pushLogger.info("User tapped notification", { data });

      // 根据通知数据进行导航
      if (data?.screen) {
        pushLogger.info("Attempting navigation to", { screen: data.screen });
        // 通知导航由各个 Navigator 内部处理
        // 这里记录日志用于调试
      }
    },
    []
  );

  // 集成推送通知 Hook
  usePushNotifications({
    onNotificationReceived: handleNotificationReceived,
    onNotificationTapped: handleNotificationTapped,
    autoRegisterOnLogin: true,
    autoUnregisterOnLogout: true,
  });

  // 工厂超管进入工厂 Boss 工作台；餐饮专属 FactoryAdmin 树已退休。
  if (userRole === "factory_super_admin") {
    return <BossNavigator />;
  }

  // hr_admin (HR管理员) 使用HR专属界面
  if (userRole === "hr_admin") {
    return <HRNavigator />;
  }

  // workshop_supervisor (车间主任) 使用车间主任专属界面
  if (userRole === "workshop_supervisor" || userRole === "department_admin") {
    return <WorkshopSupervisorNavigator />;
  }

  // 仓储主管保留完整仓储工作台；仓库员直接进入现场任务
  if (userRole === "warehouse_manager") {
    return <WarehouseManagerNavigator />;
  }
  if (userRole === "warehouse_worker") {
    return <WarehouseWorkerNavigator />;
  }

  // dispatcher (调度员) 使用调度专属界面
  if (userRole === "dispatcher") {
    return <DispatcherNavigator />;
  }

  // production_manager 是历史兼容角色；RN 只查看计划与现场进度
  if (userRole === "production_manager") {
    return <ProductionManagerNavigator />;
  }

  // 运营协调员只进入有限写入的运营工作台
  if (userRole === "operations_coordinator") {
    return <OperationsNavigator />;
  }

  // quality_inspector (质检员) 使用质检专属界面
  if (userRole === "quality_inspector") {
    return <QualityInspectorNavigator />;
  }

  if (userRole === "equipment_admin") {
    return <EquipmentAdminNavigator />;
  }
  if (userRole === "quality_manager") {
    return <QualityManagerNavigator />;
  }

  // operator (操作员) 使用操作员专属界面
  if (userRole === "operator" || userRole === "yield_operator") {
    return <OperatorNavigator />;
  }

  // sales_manager (销售经理) 使用销售专属界面
  if (userRole === "sales_manager") {
    return <SalesManagerNavigator />;
  }

  // procurement_manager (采购经理) 使用采购专属界面
  if (userRole === "procurement_manager") {
    return <ProcurementManagerNavigator />;
  }

  if (userRole === "finance_manager" || userRole === "cashier") {
    return <FinanceNavigator />;
  }

  // viewer (查看员) 使用只读界面
  if (userRole === "viewer") {
    return <ViewerNavigator />;
  }
  // 已知的管理/平台兼容角色继续使用原有界面；未知角色进入锁定页
  if (
    userRole === "platform_admin"
    || userRole === "permission_admin"
  ) {
    return <MainNavigator />;
  }

  return <RestrictedRoleNavigator />;
}

function FeatureLoadingScreen() {
  return (
    <View style={{ flex: 1, justifyContent: 'center', alignItems: 'center', backgroundColor: '#fff' }}>
      <ActivityIndicator size="large" color="#4A7C59" />
    </View>
  );
}

export function AppNavigator() {
  const { isAuthenticated, user } = useAuthStore();
  const { loaded: featuresLoaded, loadFeatures } = useFactoryFeatureStore();

  // App启动时恢复工厂特性配置（防止persist恢复后权限绕过）
  useEffect(() => {
    startActivityTracker();
    if (isAuthenticated && user && !featuresLoaded) {
      const factoryId = getFactoryId(user);
      if (factoryId) {
        loadFeatures(factoryId);
      } else {
        // platform_admin has no factoryId — skip feature loading, all modules enabled by default
        useFactoryFeatureStore.setState({ loaded: true });
      }
    }
  }, [isAuthenticated, user, featuresLoaded]);

  return (
    <PaperProvider theme={theme}>
      <View style={{ flex: 1 }} onTouchStart={beginTouch} onTouchEnd={endTouch}>
      <NavigationContainer ref={navigationRef} onReady={() => {
        const current = navigationRef.getCurrentRoute();
        if (current) logScreen(current.name);
      }} onStateChange={() => {
        const current = navigationRef.getCurrentRoute();
        if (current) logScreen(current.name);
      }}>
        <Stack.Navigator screenLayout={screenErrorBoundary}
          screenOptions={{
            headerShown: false,
          }}
        >
          {!isAuthenticated ? (
            // 未登录 - 显示登录流程
            <>
              <Stack.Screen
                name="Login"
                component={EnhancedLoginScreen}
              />
              <Stack.Screen
                name="EnhancedLogin"
                component={EnhancedLoginScreen}
              />
              <Stack.Screen
                name="LoginScreen"
                component={EnhancedLoginScreen}
              />
              <Stack.Screen
                name="RegisterScreen"
                component={RegisterScreen}
              />
              <Stack.Screen
                name="ForgotPassword"
                component={ForgotPasswordScreen}
              />
            </>
          ) : !featuresLoaded ? (
            // 已登录但特性配置未加载 - 等待加载完成
            <Stack.Screen
              name="Loading"
              component={FeatureLoadingScreen}
            />
          ) : (
            // 已登录且特性已加载 - 根据角色显示不同界面
            <Stack.Screen
              name="Main"
              component={RoleBasedNavigator}
            />
          )}
        </Stack.Navigator>
      </NavigationContainer>
      </View>
    </PaperProvider>
  );
}

export default AppNavigator;
