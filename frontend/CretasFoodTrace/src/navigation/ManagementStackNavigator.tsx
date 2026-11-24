import { useTranslation } from 'react-i18next';
import React from 'react';
import { createNativeStackNavigator } from '@react-navigation/native-stack';
import { ManagementStackParamList } from '../types/navigation';
import {
  ManagementScreen,
  // HRDashboardScreen and HREmployeeAIScreen moved to /screens/legacy/hr/
  // HR admin now uses HRNavigator with dedicated screens
  ProductTypeManagementScreen,
  ConversionRateScreen,
  MaterialConversionDetailScreen,
  UserManagementScreen,
  WhitelistManagementScreen,
  SupplierManagementScreen,
  SupplierAdmissionScreen,
  CustomerManagementScreen,
  MaterialTypeManagementScreen,
  WorkTypeManagementScreen,
  DepartmentManagementScreen,
  ShipmentManagementScreen,
  DisposalRecordManagementScreen,
  WorkSessionManagementScreen,
  SopConfigScreen,  // S4-2 SOP配置
} from '../screens/management';
import AISettingsScreen from '../screens/management/AISettingsScreen';
import IntentConfigScreen from '../screens/management/IntentConfigScreen';

// Phase 3 P2 - 工厂设置
import FactorySettingsScreen from '../screens/management/FactorySettingsScreen';

// Track D2 — 工序管理 (M-WP-1) + 产品工序配置 (M-WP-2)
import WorkProcessListScreen from '../screens/factory/workprocess/WorkProcessListScreen';
import WorkProcessCreateScreen from '../screens/factory/workprocess/WorkProcessCreateScreen';
import ProductWorkProcessConfigScreen from '../screens/factory/workprocess/ProductWorkProcessConfigScreen';
import { screenErrorBoundary } from '../components/common/ScreenErrorBoundary';

// Phase 4启用：规格配置管理
// import MaterialSpecManagementScreen from '../screens/management/MaterialSpecManagementScreen';

const Stack = createNativeStackNavigator<ManagementStackParamList>();

/**
 * 管理模块导航器
 */
export function ManagementStackNavigator() {
  const { t } = useTranslation('home');
  return (
    <Stack.Navigator screenLayout={screenErrorBoundary}
      screenOptions={{
        headerShown: false,
      }}
    >
      <Stack.Screen
        name="ManagementHome"
        component={ManagementScreen}
      />
      <Stack.Screen
        name="ProductTypeManagement"
        component={ProductTypeManagementScreen}
      />
      <Stack.Screen
        name="MaterialTypeManagement"
        component={MaterialTypeManagementScreen}
        options={{ title: t('navigation.materialTypeManagement') }}
      />
      <Stack.Screen
        name="ConversionRate"
        component={ConversionRateScreen}
      />
      <Stack.Screen
        name="MaterialConversionDetail"
        component={MaterialConversionDetailScreen}
        options={{ title: t('navigation.conversionRateDetail') }}
      />
      <Stack.Screen
        name="WorkTypeManagement"
        component={WorkTypeManagementScreen}
        options={{ title: t('navigation.workTypes') }}
      />
      <Stack.Screen
        name="AISettings"
        component={AISettingsScreen}
        options={{ title: t('navigation.aiAnalyticsSettings') }}
      />
      <Stack.Screen
        name="IntentConfig"
        component={IntentConfigScreen}
        options={{ title: t('navigation.aiIntentConfiguration') }}
      />
      <Stack.Screen
        name="DepartmentManagement"
        component={DepartmentManagementScreen}
        options={{ title: t('navigation.departments') }}
      />
      <Stack.Screen
        name="UserManagement"
        component={UserManagementScreen}
        options={{ title: t('navigation.users') }}
      />
      <Stack.Screen
        name="WhitelistManagement"
        component={WhitelistManagementScreen}
        options={{ title: t('navigation.allowlistManagement') }}
      />
      <Stack.Screen
        name="SupplierManagement"
        component={SupplierManagementScreen}
        options={{ title: t('navigation.supplierManagement') }}
      />
      <Stack.Screen
        name="SupplierAdmission"
        component={SupplierAdmissionScreen}
        options={{ title: t('navigation.supplierAdmission') }}
      />
      <Stack.Screen
        name="CustomerManagement"
        component={CustomerManagementScreen}
        options={{ title: t('navigation.customerManagement') }}
      />
      <Stack.Screen
        name="ShipmentManagement"
        component={ShipmentManagementScreen}
        options={{ title: t('navigation.shipmentManagement') }}
      />
      <Stack.Screen
        name="DisposalRecordManagement"
        component={DisposalRecordManagementScreen}
        options={{ title: t('navigation.scrapRecordManagement') }}
      />
      <Stack.Screen
        name="WorkSessionManagement"
        component={WorkSessionManagementScreen}
        options={{ title: t('navigation.workSessions') }}
      />

      {/* Phase 3 P2 - 工厂设置 */}
      <Stack.Screen
        name="FactorySettings"
        component={FactorySettingsScreen}
        options={{ title: t('navigation.factorySettings') }}
      />

      {/* S4-2 SOP配置 */}
      <Stack.Screen
        name="SopConfig"
        component={SopConfigScreen}
        options={{ title: t('navigation.sopConfiguration') }}
      />

      {/* HR管理员模块 - 已迁移到 HRNavigator
      HR admin now has dedicated navigation: HRNavigator.tsx
      HRDashboardScreen and HREmployeeAIScreen moved to /screens/legacy/hr/
      */}
      <Stack.Screen
        name="UserCreate"
        component={UserManagementScreen}
        options={{ title: t('navigation.addEmployee') }}
      />
      <Stack.Screen
        name="AttendanceStats"
        component={ManagementScreen}
        options={{ title: t('navigation.attendanceStats') }}
      />

      {/* Phase 4启用：规格配置管理
      <Stack.Screen
        name="MaterialSpecManagement"
        component={MaterialSpecManagementScreen}
        options={{ title: '规格配置管理' }}
      />
      */}

      {/* 🔴 2026-08-14 退役: RN 侧 BOM 配方主子表(BomConfigList / BomConfigEdit)。
          BOM 已于 2026-08-07 阶段 5 收敛为「画布即 BOM」—— 只在 web-admin 的
          产品-工序配置画布上通过辅料/包材 cell 维护。手机端不设 BOM(owner 判定)。
          屏幕与 API 客户端一并删除, 不留「代码还在就会被当成还在用」的残留。 */}
      {/* Track D2 — 工序管理 + 产品工序配置 (六扇门第四次会议) */}
      <Stack.Screen
        name="WorkProcessList"
        component={WorkProcessListScreen}
        options={{ title: t('navigation.processManagement') }}
      />
      <Stack.Screen
        name="WorkProcessCreate"
        component={WorkProcessCreateScreen}
        options={{ title: t('navigation.addProcess') }}
      />
      <Stack.Screen
        name="ProductWorkProcessConfig"
        component={ProductWorkProcessConfigScreen}
        options={{ title: t('navigation.productProcessConfiguration') }}
      />
    </Stack.Navigator>
  );
}

export default ManagementStackNavigator;
