import React from 'react';
import { fireEvent, render } from '@testing-library/react-native';
import { BaseNavigationContainer as NavigationContainer } from '@react-navigation/native';
import { useAuthStore } from '../../../store/authStore';
import type { FactoryUser } from '../../../types/auth';
import BossNavigator from '../../../navigation/BossNavigator';
import WorkshopSupervisorNavigator from '../../../navigation/WorkshopSupervisorNavigator';
import { costDetail } from '../../../navigation/batchCostTab';
import { apiClient } from '../../../services/api/apiClient';
import FinanceNavigator from '../../../navigation/FinanceNavigator';

jest.unmock('@react-navigation/native');
jest.unmock('../../../utils/factoryIdHelper');
// Keep React Navigation's state, dispatch and route params. Replace only the native views.
function mockNavigator(tabs: boolean) {
  const R = require('react');
  const { View, Pressable, Text } = require('react-native');
  const { createNavigatorFactory, useNavigationBuilder, TabRouter, StackRouter } = require('@react-navigation/native');
  return createNavigatorFactory(function TestView(props: object) {
    const { state, descriptors, navigation, NavigationContent } =
      useNavigationBuilder(tabs ? TabRouter : StackRouter, props);
    return R.createElement(NavigationContent, null, R.createElement(View, null,
      tabs && state.routes.map(({ key, name }: { key: string; name: string }) =>
        R.createElement(Pressable, { key, testID: descriptors[key].options.tabBarButtonTestID,
          onPress: () => navigation.navigate(name) }, R.createElement(Text, null, name))),
      descriptors[state.routes[state.index].key].render()));
  })();
}
jest.mock('@react-navigation/bottom-tabs', () => ({ createBottomTabNavigator: () => mockNavigator(true) }));
jest.mock('@react-navigation/native-stack', () => ({ createNativeStackNavigator: () => mockNavigator(false) }));
jest.mock('../../../hooks/useMyTodos', () => ({ useMyTodoEntry: () => ({ visible: false, count: 0 }) }));
jest.mock('../../../services/api/apiClient', () => ({ apiClient: { get: jest.fn() } }));
jest.mock('../../../services/api/processingApiClient', () => ({
  processingApiClient: { getBatchById: async () => ({ success: true, data: {
    id: 87, factoryId: 'F006', batchNumber: 'LOT-87', unit: 'kg', costIncomplete: false, unitCost: 18.0775, totalCost: 144.62,
  } }), getBatches: async () => ({
    success: true, data: { content: [{ id: 87, batchNumber: 'LOT-87' }], totalPages: 1 },
  }) },
}));
jest.mock('../../../screens/processing/AIAnalysisScreen', () => {
  const R = require('react');
  const { Text } = require('react-native');
  const { useRoute } = require('@react-navigation/native');
  return { __esModule: true, default: () => R.createElement(Text, null, 'analysis-' + useRoute().params.batchId) };
});
jest.mock('../../../navigation/OperatingReportStackNavigator', () => () => null);
jest.mock('../../../navigation/AnalyticsReportStackNavigator', () => () => null);
jest.mock('../../../navigation/ProfileStackNavigator', () => () => null);
jest.mock('../../../navigation/OATodoStackNavigator', () => () => null);
jest.mock('../../../navigation/SmartBIStackNavigator', () => () => null);
jest.mock('../../../navigation/factory-admin/FAReportsStackNavigator', () => () => null);
jest.mock('../../../screens/main/HomeScreen', () => () => null);
jest.mock('../../../screens/common/MobileAccountScreen', () => () => null);
jest.mock('../../../screens/factory-admin/home/BossOverviewScreen', () => () => null);
jest.mock('../../../screens/processing/ProductionPlanManagementScreen', () => () => null);
jest.mock('../../../screens/factory-admin/inventory/SalesOrderListScreen', () => () => null);
jest.mock('../../../screens/factory-admin/inventory/SalesOrderDetailScreen', () => () => null);
jest.mock('../../../screens/factory-admin/inventory/PurchaseOrderListScreen', () => () => null);
jest.mock('../../../screens/factory-admin/inventory/PurchaseOrderDetailScreen', () => () => null);
jest.mock('../../../screens/factory-admin/inventory/FinishedGoodsListScreen', () => () => null);
jest.mock('../../../screens/factory-admin/inventory/ArApOverviewScreen', () => () => null);
jest.mock('../../../screens/factory-admin/inventory/PriceListScreen', () => () => null);
jest.mock('../../../screens/factory-admin/finance/CashierPaymentListScreen', () => () => null);
jest.mock('../../../screens/shared/VisionVerifyScreen', () => () => null);
jest.mock('../../../screens/shared/SourceIndividualFormScreen', () => () => null);
jest.mock('../../../screens/shared/SourceIndividualDetailScreen', () => () => null);
jest.mock('../../../screens/shared/SourceIndividualListScreen', () => () => null);
jest.mock('../../../screens/processing/AIReportListScreen', () => () => null);
jest.mock('../../../screens/processing/AIAnalysisDetailScreen', () => () => null);
jest.mock('../../../screens/processing/TimeRangeCostAnalysisScreen', () => () => null);
jest.mock('../../../screens/factory-admin/ai-analysis/AIChatScreen', () => () => null);
jest.mock('../../../navigation/workshop-supervisor/WSHomeStackNavigator', () => () => null);
jest.mock('../../../navigation/workshop-supervisor/WSBatchesStackNavigator', () => () => null);
jest.mock('../../../navigation/workshop-supervisor/WSWorkersStackNavigator', () => () => null);
jest.mock('../../../navigation/workshop-supervisor/WSEquipmentStackNavigator', () => () => null);
jest.mock('../../../navigation/workshop-supervisor/WSProfileStackNavigator', () => () => null);
jest.mock('../../../screens/traceability', () => ({ TraceabilityScreen: () => null, TraceabilityDetailScreen: () => null }));

function mount(Navigator: React.ComponentType, role: FactoryUser['factoryUser']['role'], level?: 'r' | 'rw' | '-') {
  const user: FactoryUser = {
    id: 5, userType: 'factory', username: 'example', email: '', fullName: '', createdAt: '', updatedAt: '', isActive: true,
    factoryUser: { factoryId: 'F006', permissions: [], role,
      modulePermissions: level ? { batch_cost_analysis: level, procurement: role === 'quality_inspector' ? '-' : 'r', finance: '-' } : {} },
  };
  useAuthStore.setState({ user, isAuthenticated: true });
  return render(<NavigationContainer><Navigator /></NavigationContainer>);
}

it.each([
  [FinanceNavigator, 'finance_manager', 'r'],
  [BossNavigator, 'factory_super_admin', 'rw'],
] as const)('opens the selected batch through %p for %s', async (Navigator, role, level) => {
  const view = mount(Navigator, role, level);
  fireEvent.press(view.getByTestId('batch-cost-tab'));
  fireEvent.press(await view.findByTestId('analyze-87'));
  expect(await view.findByText('analysis-87')).toBeTruthy();
});

const optional = { finishedBatchNumber: 'LOT-87', priceMasked: false, hasData: true, calculationStatus: 'PARTIAL',
  costComplete: true, totalCost: 144.66, perBoxCost: 18.08, costDenominatorUnit: 'kg',
  missingCostItems: ['EQUIPMENT_COST:LOT-87', 'OTHER_COST:LOT-87'] };

it.each(['quality_inspector', 'production_manager'] as const)('denies detail to %s even with a tab grant', async role => {
  (apiClient.get as jest.Mock).mockClear().mockResolvedValue({ success: true, data: optional });
  const view = mount(FinanceNavigator, role, 'r');
  fireEvent.press(view.getByTestId('batch-cost-tab'));
  fireEvent.press(await view.findByText('LOT-87'));
  expect(await view.findByText('—')).toBeTruthy();
  expect(view.queryByText(/CNY|18\.08|18\.0775|^0$/)).toBeNull();
  expect(apiClient.get).not.toHaveBeenCalled();
});

it('opens the cost breakdown without AI', async () => {
  (apiClient.get as jest.Mock).mockResolvedValueOnce({ success: true, data: optional });
  const view = mount(FinanceNavigator, 'finance_manager', 'r');
  fireEvent.press(view.getByTestId('batch-cost-tab'));
  fireEvent.press(await view.findByText('LOT-87'));
  expect(await view.findByText('18.0775 CNY/kg')).toBeTruthy();
  expect(view.getByText('18.08 CNY/kg')).toBeTruthy();
  expect(apiClient.get).toHaveBeenCalledWith('/api/mobile/F006/production/batches/LOT-87/cost-breakdown');
  expect(view.queryByText('analysis-87')).toBeNull();
});

it.each<[Record<string, unknown>, string]>([
  [{ priceMasked: true }, 'masked'], [{ processSecret: { hiddenFields: ['totalCost'] } }, 'secret'],
  [{ hasData: false }, 'noData'], [{ totalCost: -1 }, 'unverified'], [{ perBoxCost: NaN }, 'unverified'],
  [{ missingCostItems: ['RAW_MATERIAL_PRICE'] }, 'unverified'], [{ finishedBatchNumber: 'wrong' }, 'unverified'],
])('withholds the rate for %p', (patch, state) => {
  expect(costDetail({ ...optional, ...patch }, 'LOT-87')).toEqual({ state });
});

it.each(['cashier', 'workshop_supervisor', 'viewer', 'finance_manager'] as const)(
  'hides the entry without a grant for %s', role => {
    const view = mount(role === 'workshop_supervisor' ? WorkshopSupervisorNavigator : FinanceNavigator,
      role, role === 'finance_manager' ? '-' : undefined);
    if (role === 'workshop_supervisor') expect(view.getByText('WSHomeTab')).toBeTruthy();
    expect(view.queryByTestId('batch-cost-tab')).toBeNull();
  },
);
