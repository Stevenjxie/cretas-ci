import { useTranslation } from 'react-i18next';
import React from 'react';
import { createNativeStackNavigator } from '@react-navigation/native-stack';
import { AttendanceStackParamList } from '../types/navigation';  // ✅ 统一命名
import {
  TimeClockScreen,
  AttendanceStatisticsScreen,
  AttendanceHistoryScreen,
  DepartmentAttendanceScreen,
} from '../screens/attendance';
import { screenErrorBoundary } from '../components/common/ScreenErrorBoundary';

const Stack = createNativeStackNavigator<AttendanceStackParamList>();  // ✅ 使用新类型

/**
 * 考勤模块导航器
 * Phase 2新增
 * ✅ 使用统一的AttendanceStackParamList类型
 */
export function AttendanceStackNavigator() {
  const { t } = useTranslation('home');
  return (
    <Stack.Navigator screenLayout={screenErrorBoundary}
      screenOptions={{
        headerShown: false,
      }}
    >
      <Stack.Screen
        name="TimeClockScreen"
        component={TimeClockScreen}
        options={{ title: t('navigation.clockIn') }}
      />

      {/* 工时统计页面 */}
      <Stack.Screen
        name="TimeStatistics"
        component={AttendanceStatisticsScreen}
        options={{ title: t('navigation.workHoursStats') }}
      />

      {/* Phase 3 P2 - 工时查询 */}
      <Stack.Screen
        name="AttendanceHistory"
        component={AttendanceHistoryScreen}
        options={{ title: t('navigation.workHoursSearch') }}
      />

      {/* P2-考勤 - 部门考勤查询 */}
      <Stack.Screen
        name="DepartmentAttendance"
        component={DepartmentAttendanceScreen}
        options={{ title: t('navigation.departmentAttendance') }}
      />
    </Stack.Navigator>
  );
}

export default AttendanceStackNavigator;
