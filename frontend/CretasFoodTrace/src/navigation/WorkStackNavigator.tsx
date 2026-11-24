import { useTranslation } from 'react-i18next';
import React from 'react';
import { createNativeStackNavigator } from '@react-navigation/native-stack';
// import { WorkStackParamList } from '../types/navigation';
import { WorkTypeListScreen, WorkTypeFormScreen } from '../screens/work';
import { screenErrorBoundary } from '../components/common/ScreenErrorBoundary';

const Stack = createNativeStackNavigator<any>();

/**
 * 工作模块导航器
 * Operator专用 - 工作类型和工作记录
 */
export function WorkStackNavigator() {
  const { t } = useTranslation('home');
  return (
    <Stack.Navigator screenLayout={screenErrorBoundary}
      screenOptions={{
        headerShown: true,
        headerStyle: {
          backgroundColor: '#2196F3',
        },
        headerTintColor: '#fff',
        headerTitleStyle: {
          fontWeight: 'bold',
        },
      }}
    >
      {/* 工作类型列表 */}
      <Stack.Screen
        name="WorkTypeList"
        component={WorkTypeListScreen}
        options={{
          title: t('navigation.myWork'),
          headerShown: false, // 列表页自己有标题
        }}
      />

      {/* 工作记录表单 */}
      <Stack.Screen
        name="WorkTypeForm"
        component={WorkTypeFormScreen}
        options={({ route }) => ({
          title: route.params?.workTypeName || t('navigation.workHistory'),
        })}
      />
    </Stack.Navigator>
  );
}

export default WorkStackNavigator;
