import React, { useCallback, useEffect, useRef, useState } from 'react';
import 'react-native-get-random-values';
import { v4 as uuidv4 } from 'uuid';
import { ActivityIndicator, ScrollView, StyleSheet, Text, View } from 'react-native';
import { SafeAreaView } from 'react-native-safe-area-context';
import { useNavigation, useRoute, RouteProp } from '@react-navigation/native';
import { Button, Icon, IconButton, TextInput, TouchableRipple } from 'react-native-paper';
import { useTranslation } from 'react-i18next';
import { appAlert } from '../../../components/ui/AppDialog';
import { WSBatchesStackParamList } from '../../../types/navigation';
import { materialConsumptionApiClient as consumption } from '../../../services/api/materialConsumptionApiClient';
import { materialBatchApiClient } from '../../../services/api/materialBatchApiClient';
import { processingApiClient, ProcessingBatch } from '../../../services/api/processingApiClient';
import { productionPlanApiClient } from '../../../services/api/productionPlanApiClient';
import { todayIso } from '../../../utils/orderDate';
import { availableLots, IssueLine, mergeIssueLines } from './workshopIssue';

type RouteProps = RouteProp<WSBatchesStackParamList, 'MaterialConsumption'>;

function dataOf<T>(response: { success: boolean; data: T }): T {
  if (!response.success || !response.data) throw new Error('Missing issue data');
  return response.data;
}

async function recipeFor(batch: ProcessingBatch) {
  const product = batch.productTypeId;
  let id = product && batch.selectedBomRecipeIdsByProduct?.[product];
  if (!id && batch.productionPlanId) {
    const plan = dataOf(await productionPlanApiClient.getProductionPlanById(batch.productionPlanId));
    id = plan.selectedBomRecipeIdsByProduct?.[product ?? plan.productTypeId]
      ?? (!product || product === plan.productTypeId ? plan.selectedBomRecipeId : undefined);
  }
  return id ? dataOf(await consumption.getIssueRecipe(id)).items : [];
}

export function MaterialConsumptionScreen() {
  const { t } = useTranslation('workshop');
  const navigation = useNavigation();
  const batchId = String(useRoute<RouteProps>().params.batchId);
  const [batch, setBatch] = useState<ProcessingBatch>();
  const [lines, setLines] = useState<IssueLine[]>([]);
  const [rate, setRate] = useState<number | null>(null);
  const [line, setLine] = useState<IssueLine>();
  const [lots, setLots] = useState<ReturnType<typeof availableLots>>([]);
  const [changingLot, setChangingLot] = useState(false);
  const [selected, setSelected] = useState('');
  const [quantity, setQuantity] = useState('');
  const [state, setState] = useState<'loading' | 'ready' | 'error' | 'sending' | 'failed'>('loading');
  const request = useRef(0);
  const sending = useRef(false);
  const submissionKey = useRef<string | undefined>(undefined);
  const lot = lots.find(item => item.id === selected);
  const value = Number(quantity.replace(',', '.'));
  const invalid = !/^\d+([.,]\d+)?$/.test(quantity) || !Number.isFinite(value) || value <= 0;
  const over = lot && value > lot.available;
  const busy = state === 'sending';

  const load = useCallback(async () => {
    const seq = ++request.current;
    setLine(undefined);
    setState('loading');
    try {
      const current = dataOf(await processingApiClient.getBatchById(batchId));
      // Detail resolves missing materialTypeId via batchId (MaterialConsumptionController:607–616).
      const [items, records, summary] = await Promise.all([
        recipeFor(current), consumption.getConsumptionsByBatch(batchId),
        consumption.getBatchConsumptionSummary(batchId),
      ]);
      if (seq !== request.current) return;
      setBatch(current);
      setLines(mergeIssueLines(items, current.plannedQuantity ?? current.targetQuantity, dataOf(records)));
      setRate(summary.success ? summary.data.overallAchievementRate : null);
      setState('ready');
    } catch {
      if (seq === request.current) setState('error');
    }
  }, [batchId]);

  useEffect(() => {
    load();
    return () => { request.current++; };
  }, [load]);

  async function choose(row: IssueLine) {
    if (line?.materialTypeId !== row.materialTypeId) submissionKey.current = undefined;
    const seq = ++request.current;
    if (!line) setQuantity('');
    setLine(row);
    setChangingLot(false);
    setLots([]);
    setState('loading');
    try {
      // FEFO stops at requiredQuantity. Request the full choice, even for a one-piece issue.
      const result = await materialBatchApiClient.getFefoBatches(row.materialTypeId, Number.MAX_SAFE_INTEGER);
      if (seq !== request.current) return;
      const choices = availableLots(dataOf(result), row, todayIso());
      setLots(choices);
      const nextLot = choices[0]?.id ?? '';
      if (selected && selected !== nextLot) submissionKey.current = undefined;
      setSelected(nextLot);
      setState('ready');
    } catch {
      if (seq === request.current) setState('error');
    }
  }

  const back = () => {
    if (sending.current) return;
    if (line) load();
    else navigation.goBack();
  };

  async function submit() {
    if (sending.current || (state !== 'ready' && state !== 'failed') || !line || !lot || invalid || over) return;
    sending.current = true;
    setState('sending');
    try {
      submissionKey.current ??= uuidv4();
      const result = await processingApiClient.recordMaterialConsumption(batchId, {
        materialBatchId: lot.id, quantity: value,
      }, undefined, submissionKey.current);
      if (!result.success) throw new Error('Issue rejected');
      submissionKey.current = undefined;
      appAlert(t('materialIssue.done'), `${line.materialName} · ${lot.batchNumber} · ${value} ${line.unit}`,
        [{ text: t('common.confirm') }]);
      await load();
    } catch {
      setState('failed');
    } finally {
      sending.current = false;
    }
  }

  const empty = line ? !lots.length : !lines.length;
  return (
    <SafeAreaView style={s.container}>
      <View style={s.header}>
        <IconButton icon="arrow-left" accessibilityLabel={t('materialIssue.back')} disabled={busy} onPress={back} />
        <Text style={s.title}>{t('materialIssue.title')}</Text>
        <IconButton icon="refresh" accessibilityLabel={t('materialIssue.refresh')} disabled={busy || state === 'loading'}
          onPress={() => line && state !== 'failed' ? choose(line) : load()} />
      </View>
      <ScrollView key={line?.materialTypeId ?? 'list'} keyboardShouldPersistTaps="handled" contentContainerStyle={s.body}>
        {batch && <View style={s.banner}>
          <Text style={s.white}>{batch.productType}</Text>
          <Text style={s.white}>{batch.batchNumber}</Text>
          {!line && <Text style={s.white}>{t('materialIssue.rate')} {rate == null ? '—' : rate.toFixed(1) + '%'}</Text>}
        </View>}
        {line && <Text style={s.title}>{line.materialName} · {t('materialIssue.left')} {line.remaining ?? '—'} {line.unit}</Text>}
        {state === 'loading' ? <ActivityIndicator size="large" /> : state === 'error' || empty ? (
          <View style={s.card}>
            <Text>{state === 'error' ? t('materialIssue.error') : line ? t('materialIssue.none') : t('materialIssue.empty')}</Text>
            <Button onPress={() => line ? choose(line) : load()}>{t('common.retry')}</Button>
          </View>
        ) : !line ? lines.map(row => (
          <TouchableRipple key={JSON.stringify([row.materialTypeId, row.unit])} onPress={() => choose(row)} style={s.card}>
            <View style={s.stack}>
              <View style={s.row}>
                <Text style={[s.title, s.grow]}>{row.materialName} ({row.unit})</Text>
                <Text style={s.action}>{t('materialIssue.issue')} ›</Text>
              </View>
              <View style={s.row}>
                {[['plan', row.planned], ['used', row.consumed], ['left', row.remaining]].map(([key, amount]) => (
                  <View key={key} style={s.grow}>
                    <Text style={s.muted}>{t(`materialIssue.${key}`)}</Text>
                    <Text style={s.title}>{amount ?? '—'}</Text>
                  </View>
                ))}
              </View>
            </View>
          </TouchableRipple>
        )) : (
          <>
            <Text style={s.muted}>{t('materialIssue.choose')}</Text>
            {lots.length > 1 && (
              <Button mode="outlined" contentStyle={s.button} disabled={busy}
                onPress={() => setChangingLot(!changingLot)}>
                {changingLot ? t('common.cancel') : t('materialIssue.change')}
              </Button>
            )}
            {(changingLot ? lots : lots.filter(item => item.id === selected)).map(item => (
              <TouchableRipple key={item.id} accessibilityRole="radio" accessibilityState={{ checked: item.id === selected }}
                disabled={busy} onPress={() => { if (item.id !== selected) submissionKey.current = undefined; setSelected(item.id); setChangingLot(false); }}
                style={[s.card, item.id === selected && s.selected]}>
                <View style={s.row}>
                  <Icon source={item.id === selected ? 'radiobox-marked' : 'radiobox-blank'} color="#135a93" size={24} />
                  <View style={s.grow}>
                    <Text style={s.title}>{item.batchNumber}</Text>
                    {item.expireDate && <Text>{t('materialIssue.expiry', { date: item.expireDate })}</Text>}
                    <Text style={s.action}>{t('materialIssue.available', { countText: `${item.available} ${line.unit}` })}</Text>
                  </View>
                </View>
              </TouchableRipple>
            ))}
            {!changingLot && <>
              <TextInput mode="outlined" label={t('materialIssue.quantity')} value={quantity} onChangeText={text => { if (text !== quantity) submissionKey.current = undefined; setQuantity(text); }}
                keyboardType="numeric" style={s.input} right={<TextInput.Affix text={line.unit} />}
                disabled={busy} error={!!quantity && (invalid || !!over)} />
              {over ? <Text style={s.error}>{t('materialIssue.limit', { countText: `${lot.available} ${line.unit}` })}</Text>
                : !!quantity && invalid && <Text style={s.error}>{t('materialIssue.invalid')}</Text>}
              {state === 'failed' ? <>
                <Text style={s.error}>{t('materialIssue.failed')}</Text>
                <Button onPress={submit} disabled={!lot || invalid || !!over}>{t('common.retry')}</Button>
                <Button onPress={load}>{t('materialIssue.refresh')}</Button>
              </> : <Button mode="contained" contentStyle={s.button} onPress={submit} loading={busy}
                disabled={!lot || invalid || !!over || busy}>{t('materialIssue.confirm')}</Button>}
            </>}
          </>
        )}
        {line && <Button disabled={busy} contentStyle={s.button} onPress={back}>{t('common.cancel')}</Button>}
      </ScrollView>
    </SafeAreaView>
  );
}

export default MaterialConsumptionScreen;

const s = StyleSheet.create({
  container: { flex: 1, backgroundColor: '#f3f6fa' },
  header: { flexDirection: 'row', alignItems: 'center', justifyContent: 'space-between', backgroundColor: '#fff' },
  body: { padding: 16, gap: 14 },
  stack: { gap: 14 },
  banner: { backgroundColor: '#204f78', padding: 16, borderRadius: 12, gap: 5 },
  white: { color: '#fff', fontSize: 16 },
  card: { backgroundColor: '#fff', padding: 16, borderRadius: 12, borderWidth: 1, borderColor: '#dce4ed' },
  selected: { borderColor: '#135a93', backgroundColor: '#e8f4ff' },
  title: { fontSize: 18, fontWeight: '600', color: '#172f46' },
  row: { flexDirection: 'row', alignItems: 'center', gap: 12 },
  grow: { flex: 1 },
  action: { color: '#135a93', fontSize: 16, fontWeight: '600' },
  muted: { color: '#526477', fontSize: 15 },
  error: { color: '#a51629', fontSize: 16 },
  input: { fontSize: 24, backgroundColor: '#fff' },
  button: { minHeight: 48 },
});
