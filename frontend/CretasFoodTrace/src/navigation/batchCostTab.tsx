import React, { useEffect, useState } from 'react';
import { ActivityIndicator, FlatList, ScrollView } from 'react-native';
import { Button, List } from 'react-native-paper';
import { useTranslation } from 'react-i18next';
import { createNativeStackNavigator, type NativeStackScreenProps } from '@react-navigation/native-stack';
import { useAuthStore } from '../store/authStore';
import { canViewPrice } from '../utils/priceViewAccess';
import { hasModulePermission } from '../utils/permissionHelper';
import { getUserRole } from '../types/auth';
import { apiClient } from '../services/api/apiClient';
import { requireFactoryId } from '../utils/factoryIdHelper';
import { isProcessSecretHidden } from '../utils/processSecretField';
import type { ProcessingStackParamList } from '../types/navigation';
import { screenErrorBoundary } from '../components/common/ScreenErrorBoundary';
import { processingApiClient, type ProcessingBatch } from '../services/api/processingApiClient';

type Routes = Pick<ProcessingStackParamList, 'AIAnalysis'> & {
  BatchCostList: undefined;
  BatchCostDetail: { batchId: string; batchNumber: string };
};
const Stack = createNativeStackNavigator<Routes>();

function BatchCostList({ navigation }: NativeStackScreenProps<Routes, 'BatchCostList'>) {
  const { t } = useTranslation('home');
  const [page, setPage] = useState(1);
  const [rows, setRows] = useState<ProcessingBatch[]>([]);
  const [last, setLast] = useState(false);
  const [failed, setFailed] = useState(false);
  const [loading, setLoading] = useState(true);
  const [retry, setRetry] = useState(0);

  useEffect(() => {
    let active = true;
    setLoading(true);
    setFailed(false);
    processingApiClient.getBatches({ page, size: 30 }).then(({ success, data }) => {
      if (!active) return;
      if (!success || !data) {
        setFailed(true);
        return;
      }
      setRows(previous => page === 1 ? data.content : previous.concat(data.content));
      setLast(data.last || page >= data.totalPages || !data.content.length);
    }).catch(() => { if (active) setFailed(true); })
      .finally(() => { if (active) setLoading(false); });
    return () => { active = false; };
  }, [page, retry]);

  return (
    <FlatList
      data={rows}
      keyExtractor={item => String(item.id)}
      renderItem={({ item }) => (
        <List.Item title={item.batchNumber} description={item.productType}
          onPress={() => navigation.navigate('BatchCostDetail', { batchId: String(item.id), batchNumber: item.batchNumber })}
          right={() => <Button testID={`analyze-${item.id}`} onPress={() => navigation.navigate('AIAnalysis', { batchId: String(item.id) })}>
            {t('batchCost.analyze')}
          </Button>} />
      )}
      ListEmptyComponent={!loading && !failed ? <List.Item title={t('batchCost.empty')} /> : null}
      ListFooterComponent={loading ? <ActivityIndicator /> : failed
        ? <Button onPress={() => setRetry(value => value + 1)}>{t('batchCost.retry')}</Button>
        : !last ? <Button onPress={() => setPage(value => value + 1)}>{t('batchCost.more')}</Button> : null}
    />
  );
}

type Breakdown = {
  finishedBatchNumber?: string;
  priceMasked?: boolean;
  hasData?: boolean;
  costComplete?: boolean;
  calculationStatus?: string;
  totalCost?: number;
  perBoxCost?: number;
  knownPerBoxCost?: number;
  costDenominatorUnit?: string;
  outputUnit?: string;
  missingCostItems?: string[];
};

function validAmount(value: unknown): value is number {
  return typeof value === 'number' && Number.isFinite(value) && value >= 0;
}

export function costDetail(data: Breakdown | null, number: string) {
  if (data?.priceMasked) return { state: 'masked' };
  if (data && ['totalCost', 'knownCostSubtotal'].some(key => isProcessSecretHidden(data, key))) return { state: 'secret' };
  if (!data || data.hasData === false || data.calculationStatus === 'NO_DATA') return { state: 'noData' };
  if (data.hasData !== true || data.finishedBatchNumber !== number || data.priceMasked !== false) return { state: 'unverified' };
  if (data.calculationStatus === 'PARTIAL' && data.costComplete === false) {
    return { state: 'partial', rate: data.knownPerBoxCost };
  }
  if (data.costComplete === true && validAmount(data.totalCost) && validAmount(data.perBoxCost)) {
    if (data.calculationStatus === 'COMPLETE') return { state: 'complete', rate: data.perBoxCost };
    const items = Array.isArray(data.missingCostItems)
      ? [...new Set(data.missingCostItems.map(item => item.split(':')[0]))] : [];
    if (data.calculationStatus === 'PARTIAL' && items.length &&
      items.every(key => key === 'EQUIPMENT_COST' || key === 'OTHER_COST')) {
      return { state: 'optional', rate: data.perBoxCost, items };
    }
  }
  return { state: 'unverified' };
}

export function BatchCostDetail({ route }: NativeStackScreenProps<Routes, 'BatchCostDetail'>) {
  const user = useAuthStore(state => state.user);
  const { t } = useTranslation('home');
  const allowed = canViewPrice(user) && hasModulePermission(user, 'procurement')
    && (getUserRole(user) !== 'production_manager' || (hasModulePermission(user, 'finance') && hasModulePermission(user, 'finance', 'write')));
  if (!allowed) return <List.Item title={t('batchCost.masked')} description="—" />;
  return <CostAmounts key={`${user?.id}-${requireFactoryId()}-${route.params.batchId}`} {...route.params} />;
}

function CostAmounts({ batchNumber, batchId }: Routes['BatchCostDetail']) {
  const { t } = useTranslation('home');
  const [result, setResult] = useState<{ detail: ReturnType<typeof costDetail>; unit?: string; recorded?: number }>();
  const [failed, setFailed] = useState(false);
  const [retry, setRetry] = useState(0);
  useEffect(() => {
    let active = true;
    setFailed(false);
    setResult(undefined);
    async function load() {
      const factory = requireFactoryId();
      const response = await apiClient.get<{ success: boolean; data: Breakdown | null }>(
        `/api/mobile/${factory}/production/batches/${encodeURIComponent(batchNumber)}/cost-breakdown`);
      if (!response.success) throw new Error();
      const data = response.data;
      const detail = costDetail(data, batchNumber);
      const unit = data?.costDenominatorUnit || data?.outputUnit;
      let recorded: number | undefined;
      if (active && detail.state === 'optional') {
        const snapshot = await processingApiClient.getBatchById(batchId, factory).catch(() => null);
        const row = snapshot?.data;
        if (snapshot?.success && row && String(row.id) === batchId && row.batchNumber === batchNumber
          && row.factoryId === factory && row.costIncomplete === false && !row.priceMasked && unit && row.unit === unit
          && !isProcessSecretHidden(row, 'unitCost') && !isProcessSecretHidden(row, 'totalCost')
          && validAmount(row.unitCost) && validAmount(row.totalCost)) recorded = row.unitCost;
      }
      if (active) setResult({ detail, unit, recorded });
    }
    load().catch(() => { if (active) setFailed(true); });
    return () => { active = false; };
  }, [batchId, batchNumber, retry]);

  if (failed) return <Button onPress={() => setRetry(value => value + 1)}>{t('batchCost.retry')}</Button>;
  if (!result) return <ActivityIndicator />;
  const { detail, unit, recorded } = result;
  return (
    <ScrollView>
      <List.Subheader>{batchNumber}</List.Subheader>
      <List.Item title={t(`batchCost.${detail.state}`)}
        description={validAmount(detail.rate) && unit ? `${detail.rate} CNY/${unit}` : '—'} />
      {recorded != null && <List.Item title={t('batchCost.recorded')} description={`${recorded.toFixed(4)} CNY/${unit}`} />}
      {detail.items && <List.Item title={t('batchCost.missing')}
        description={detail.items.map(key => t(`batchCost.${key}`)).join(', ')} />}
    </ScrollView>
  );
}

export default function BatchCostStack() {
  const { t } = useTranslation('home');
  return (
    <Stack.Navigator screenLayout={screenErrorBoundary}>
      <Stack.Screen name="BatchCostList" component={BatchCostList} options={{ title: t('batchCost.select') }} />
      <Stack.Screen name="BatchCostDetail" component={BatchCostDetail} options={{ title: t('batchCost.title') }} />
      <Stack.Screen name="AIAnalysis" options={{ headerShown: false }}
        getComponent={() => require('../screens/processing/AIAnalysisScreen').default} />
    </Stack.Navigator>
  );
}
