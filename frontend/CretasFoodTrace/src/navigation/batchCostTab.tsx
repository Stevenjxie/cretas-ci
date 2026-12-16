import React, { useEffect, useState } from 'react';
import { ActivityIndicator, FlatList } from 'react-native';
import { Button, List } from 'react-native-paper';
import { useTranslation } from 'react-i18next';
import { createNativeStackNavigator, type NativeStackScreenProps } from '@react-navigation/native-stack';
import type { ProcessingStackParamList } from '../types/navigation';
import { screenErrorBoundary } from '../components/common/ScreenErrorBoundary';
import { processingApiClient, type ProcessingBatch } from '../services/api/processingApiClient';

type Routes = Pick<ProcessingStackParamList, 'AIAnalysis'> & { BatchCostList: undefined };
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
          onPress={() => navigation.navigate('AIAnalysis', { batchId: String(item.id) })} />
      )}
      ListEmptyComponent={!loading && !failed ? <List.Item title={t('batchCost.empty')} /> : null}
      ListFooterComponent={loading ? <ActivityIndicator /> : failed
        ? <Button onPress={() => setRetry(value => value + 1)}>{t('batchCost.retry')}</Button>
        : !last ? <Button onPress={() => setPage(value => value + 1)}>{t('batchCost.more')}</Button> : null}
    />
  );
}

export default function BatchCostStack() {
  const { t } = useTranslation('home');
  return (
    <Stack.Navigator screenLayout={screenErrorBoundary}>
      <Stack.Screen name="BatchCostList" component={BatchCostList} options={{ title: t('batchCost.select') }} />
      <Stack.Screen name="AIAnalysis" options={{ headerShown: false }}
        getComponent={() => require('../screens/processing/AIAnalysisScreen').default} />
    </Stack.Navigator>
  );
}
