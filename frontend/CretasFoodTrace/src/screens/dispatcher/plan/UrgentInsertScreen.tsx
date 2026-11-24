/**
 * 紧急插单屏幕
 *
 * 功能：
 * - 输入紧急订单信息
 * - AI 分析可用时段
 * - 显示影响分析
 * - 确认并创建紧急计划
 *
 * @version 1.0.0
 * @since 2025-12-29
 */

import React, { useState, useCallback, useEffect, useRef } from 'react';
import {
  View,
  Text,
  StyleSheet,
  ScrollView,
  TouchableOpacity,
  RefreshControl,
  TextInput,
  Alert,
  ActivityIndicator,
  Modal,
} from 'react-native';
import { SafeAreaView } from 'react-native-safe-area-context';
import { LinearGradient } from 'expo-linear-gradient';
import { MaterialCommunityIcons } from '@expo/vector-icons';
import { useNavigation, useRoute, RouteProp } from '@react-navigation/native';
import type { TFunction } from 'i18next';
import { DEFAULT_LANGUAGE } from '../../../i18n/locales';
import { useTranslation } from 'react-i18next';
import {
  DISPATCHER_THEME,
  InsertSlot,
  ImpactedPlan,
  ConfirmUrgentInsertRequest,
  UrgentInsertImpactAnalysis,
  UrgentInsertFeasibilityStatus,
  resolveUrgentInsertFeasibility,
} from '../../../types/dispatcher';
import { schedulingApiClient } from '../../../services/api/schedulingApiClient';
import { productTypeApiClient } from '../../../services/api/productTypeApiClient';
import { getErrorMsg } from '../../../utils/errorHandler';
import { getPreviewCapacityUnit } from '../../../utils/capacityUnit';

/** 影响分析的加载状态: 没拿到分析 ≠ 可行 */
type ImpactLoadState = 'idle' | 'loading' | 'loaded' | 'failed';

/** 资源核对三态 + 「分析没取到」在界面上的样子 */
function feasibilityView(
  state: ImpactLoadState,
  status: UrgentInsertFeasibilityStatus,
  impact: UrgentInsertImpactAnalysis | null,
  t: TFunction<'dispatcher'>,
): { color: string; bg: string; icon: 'check-circle' | 'close-circle' | 'help-circle' | 'progress-clock'; title: string; lines: string[] } {
  if (state === 'loading') {
    return { color: '#1890ff', bg: '#e6f7ff', icon: 'progress-clock', title: t('urgentInsertUi.checking'), lines: [] };
  }
  if (state !== 'loaded' || !impact) {
    return {
      color: '#d48806', bg: '#fffbe6', icon: 'help-circle', title: t('urgentInsertUi.notVerified'),
      lines: [t('urgentInsertUi.analysisUnavailable')],
    };
  }
  if (status === 'FEASIBLE') {
    return { color: '#389e0d', bg: '#f6ffed', icon: 'check-circle', title: t('urgentInsertUi.feasible'), lines: [] };
  }
  if (status === 'INFEASIBLE') {
    return {
      color: '#cf1322', bg: '#fff1f0', icon: 'close-circle', title: t('urgentInsertUi.infeasible'),
      lines: impact.infeasibleReason ? [impact.infeasibleReason] : [],
    };
  }
  const reasons = impact.unverifiedReasons && impact.unverifiedReasons.length > 0
    ? impact.unverifiedReasons
    : [t('urgentInsertUi.noVerification')];
  return { color: '#d48806', bg: '#fffbe6', icon: 'help-circle', title: t('urgentInsertUi.notVerified'), lines: reasons };
}

/** 产品类型 */
interface ProductType {
  id: string;
  name: string;
  unit?: string;
}

export default function UrgentInsertScreen() {
  const navigation = useNavigation<any>();
  const { t } = useTranslation('dispatcher');
  const [refreshing, setRefreshing] = useState(false);
  const [loading, setLoading] = useState(false);
  const [analyzing, setAnalyzing] = useState(false);
  const [showConfirm, setShowConfirm] = useState(false);
  const [showImpactModal, setShowImpactModal] = useState(false);

  // 产品类型列表
  const [productTypes, setProductTypes] = useState<ProductType[]>([]);
  const [loadingProducts, setLoadingProducts] = useState(true);

  // 表单状态
  const [productTypeId, setProductTypeId] = useState('');
  const [productTypeName, setProductTypeName] = useState('');
  // 订单数量按产品自带单位算 (Owner 2026-10-28); 产品没设单位就是空, ⛔ 不默认 kg
  const [productUnit, setProductUnit] = useState('');
  const [quantity, setQuantity] = useState('');
  const [deadline, setDeadline] = useState('');
  const [urgencyLevel, setUrgencyLevel] = useState<'normal' | 'urgent' | 'critical'>('urgent');
  const [customerName, setCustomerName] = useState('');
  const [urgentReason, setUrgentReason] = useState('');
  const [notes, setNotes] = useState('');

  // 分析结果
  const [insertSlots, setInsertSlots] = useState<InsertSlot[]>([]);
  const [selectedSlot, setSelectedSlot] = useState<InsertSlot | null>(null);
  const [selectedImpact, setSelectedImpact] = useState<UrgentInsertImpactAnalysis | null>(null);
  const [impactLoadState, setImpactLoadState] = useState<ImpactLoadState>('idle');
  const [hasAnalyzed, setHasAnalyzed] = useState(false);
  const [previewInputKey, setPreviewInputKey] = useState<string | null>(null);
  const inputKey = JSON.stringify([productTypeId, quantity, productUnit, deadline]);
  const latestInputKey = useRef(inputKey);
  latestInputKey.current = inputKey;
  const analysisSequence = useRef(0);
  const capacityUnit = getPreviewCapacityUnit(selectedImpact?.quantityUnit);
  const requestDeadline = deadline.trim().replace(' ', 'T');
  const previewIsCurrent = previewInputKey === inputKey && impactLoadState === 'loaded' && !!selectedImpact?.previewId
    && selectedImpact.slotId === selectedSlot?.id
    && capacityUnit !== null
    && selectedImpact.plannedUnit === productUnit
    && selectedImpact.previewQuantity === Number(quantity);
  const feasibility = resolveUrgentInsertFeasibility(impactLoadState === 'loaded' ? selectedImpact : null);
  const previewRequiresApproval = selectedImpact?.requiresApproval === true
    || selectedImpact?.impactLevel === 'high' || selectedImpact?.impactLevel === 'critical';

  useEffect(() => {
    analysisSequence.current += 1;
    setSelectedSlot(null);
    setSelectedImpact(null);
    setPreviewInputKey(null);
    setImpactLoadState('idle');
    setShowConfirm(false);
    setHasAnalyzed(false);
    setInsertSlots([]);
  }, [inputKey]);

  const [showProductPicker, setShowProductPicker] = useState(false);

  // 加载产品类型
  useEffect(() => {
    loadProductTypes();
  }, []);

  const loadProductTypes = async () => {
    setLoadingProducts(true);
    try {
      const response = await productTypeApiClient.getProductTypes({ page: 1, limit: 50 });
      if (response.data && Array.isArray(response.data)) {
        setProductTypes(response.data.map((pt: { id: string; name: string; unit?: string }) => ({
          id: pt.id,
          name: pt.name,
          unit: pt.unit ?? '',
        })));
      }
    } catch (error) {
      console.error('Failed to load product types:', error);
      // ⛔ 不用备用假产品 (假 ID 会被拿去建计划); 明确报错, 列表留空
      setProductTypes([]);
      Alert.alert(t('common.error'), t('urgentInsertUi.productLoadFailed', { error: getErrorMsg(error) }));
    } finally {
      setLoadingProducts(false);
    }
  };

  const onRefresh = useCallback(async () => {
    setRefreshing(true);
    try {
      await loadProductTypes();
      if (hasAnalyzed) {
        await analyzeSlots();
      }
    } catch (error) {
      console.error('Failed to refresh:', error);
    } finally {
      setRefreshing(false);
    }
  }, [hasAnalyzed]);

  const selectProduct = (product: ProductType) => {
    setProductTypeId(product.id);
    setProductTypeName(product.name);
    setProductUnit(product.unit ?? '');
    setShowProductPicker(false);
  };

  const analyzeSlots = async () => {
    if (!productTypeId || !quantity || !Number.isFinite(Number(quantity)) || Number(quantity) <= 0) {
      Alert.alert(t('common.info'), t('urgentInsert.validation.selectProductAndQuantity'));
      return;
    }
    if (!requestDeadline || !Number.isFinite(Date.parse(requestDeadline))) {
      Alert.alert(t('common.info'), t('urgentInsertUi.validDeadline'));
      return;
    }

    setAnalyzing(true);
    const requestedInput = inputKey;
    try {
      // 调用真实 API 获取可用时段
      const response = await schedulingApiClient.getAvailableSlots(3, undefined, {
        productTypeId, requiredQuantity: Number(quantity), deadline: requestDeadline,
      });
      if (latestInputKey.current !== requestedInput) return;

      if (response.success && response.data) {
        // 后端返回的 recommendScore 是 0-100，需要转换为 0-1
        const slots = response.data.map(slot => ({
          ...slot,
          recommendScore: slot.recommendScore > 1 ? slot.recommendScore / 100 : slot.recommendScore,
          productionLineName: slot.productionLineName ?? t('urgentInsertUi.slotName', { id: slot.id.slice(0, 8) }),
        }));
        setInsertSlots(slots);
        setHasAnalyzed(true);
      } else {
        Alert.alert(t('common.error'), response.message ?? t('urgentInsert.slots.noSlots'));
      }
    } catch (error) {
      console.error('Failed to analyze:', error);
      Alert.alert(t('common.error'), t('common.networkError'));
    } finally {
      setAnalyzing(false);
    }
  };

  const selectSlot = async (slot: InsertSlot) => {
    const sequence = ++analysisSequence.current;
    const requestedInput = inputKey;
    setSelectedSlot(slot);
    // 换时段先清掉上一个时段的分析, 否则会把别的时段的结论显示在这里
    setSelectedImpact(null);
    setPreviewInputKey(null);
    setImpactLoadState('idle');

    // 获取详细影响分析
    if (productTypeId && quantity) {
      setImpactLoadState('loading');
      try {
        const response = await schedulingApiClient.createInsertPreview(slot.id, {
          productTypeId, requiredQuantity: Number(quantity),
          deadline: requestDeadline, preferredProductionLineId: slot.productionLineId,
        });
        if (sequence !== analysisSequence.current || requestedInput !== latestInputKey.current) return;
        if (response.success && response.data) {
          setSelectedImpact(response.data);
          setPreviewInputKey(requestedInput);
          setImpactLoadState('loaded');
        } else {
          setImpactLoadState('failed');
        }
      } catch (error) {
        if (sequence !== analysisSequence.current || requestedInput !== latestInputKey.current) return;
        console.error('Failed to analyze impact:', error);
        setImpactLoadState('failed');
      }
    }
  };

  const confirmInsert = async () => {
    if (!selectedSlot) {
      Alert.alert(t('common.info'), t('urgentInsert.validation.selectSlot'));
      return;
    }

    if (!urgentReason) {
      Alert.alert(t('common.info'), t('urgentInsert.validation.enterReason'));
      return;
    }

    if (!previewIsCurrent) {
      Alert.alert(t('common.info'), t('urgentInsertUi.invalidPreviewSelect'));
      return;
    }

    // 如果影响等级高，显示额外确认
    if (previewRequiresApproval && selectedImpact) {
      Alert.alert(
        t('common.warning'),
        t('urgentInsert.confirm.highImpactWarning', {
          level: selectedImpact.impactLevel
        }),
        [
          { text: t('common.cancel'), style: 'cancel' },
          { text: t('common.confirm'), onPress: () => setShowConfirm(true) },
        ]
      );
    } else {
      setShowConfirm(true);
    }
  };

  const executeInsert = async () => {
    if (!selectedSlot || !previewIsCurrent || !selectedImpact?.previewId || !capacityUnit) {
      Alert.alert(t('common.info'), t('urgentInsertUi.invalidPreviewConfirm'));
      return;
    }

    setLoading(true);
    try {
      const request: ConfirmUrgentInsertRequest = {
        slotId: selectedSlot.id,
        previewId: selectedImpact.previewId,
        quantityUnit: capacityUnit,
        productTypeId,
        plannedQuantity: parseFloat(quantity),
        urgentReason: urgentReason || t(urgencyLevel === 'critical' ? 'urgentInsertUi.criticalOrder' : 'urgentInsertUi.urgentOrder', { lng: DEFAULT_LANGUAGE }),
        priority: urgencyLevel === 'critical' ? 10 : urgencyLevel === 'urgent' ? 8 : 5,
        requestedDeadline: requestDeadline || undefined,
        customerName: customerName || undefined,
        notes: notes || undefined,
        forceInsert: previewRequiresApproval,
      };

      let response;
      if (request.forceInsert) {
        // 高影响使用强制插单 (需要审批)
        response = await schedulingApiClient.forceUrgentInsert(request);
      } else {
        // 正常插单
        response = await schedulingApiClient.confirmUrgentInsert(request);
      }

      if (response.success && response.data) {
        const plan = response.data;
        // 检查是否需要审批（修复：使用 approvalStatus 而非 requiresApproval）
        const needsApproval = plan.approvalStatus === 'PENDING';
        const approvalMessage = typeof selectedImpact.affectedPlanCount === 'number'
          ? t('urgentInsert.confirm.approvalMessage', {
              planNumber: plan.planNumber, level: selectedImpact.impactLevel, count: selectedImpact.affectedPlanCount,
            })
          : t('urgentInsertUi.approvalUnverified', { number: plan.planNumber });

        Alert.alert(
          needsApproval ? t('urgentInsert.confirm.approvalSuccess') : t('urgentInsert.confirm.success'),
          needsApproval
            ? approvalMessage
            : t('urgentInsert.confirm.successMessage', { planNumber: plan.planNumber }),
          [{ text: t('common.confirm'), onPress: () => navigation.goBack() }]
        );
      } else {
        Alert.alert(t('common.error'), response.message ?? t('urgentInsert.confirm.failed'));
      }
    } catch (error) {
      console.error('Failed to insert:', error);
      // 原样显示后端原因 (如「该时段刚刚已被占用…未创建新计划」409 / 时段不存在 404)
      Alert.alert(t('common.error'), getErrorMsg(error) || t('urgentInsert.confirm.failed'));
    } finally {
      setLoading(false);
      setShowConfirm(false);
    }
  };

  const getImpactColor = (level: string) => {
    switch (level) {
      case 'none': return { bg: '#f6ffed', text: '#52c41a', label: t('urgentInsert.slots.impact.none') };
      case 'low': return { bg: '#e6f7ff', text: '#1890ff', label: t('urgentInsert.slots.impact.low') };
      case 'medium': return { bg: '#fff7e6', text: '#fa8c16', label: t('urgentInsert.slots.impact.medium') };
      case 'high': return { bg: '#fff1f0', text: '#ff4d4f', label: t('urgentInsert.slots.impact.high') };
      default: return { bg: '#f5f5f5', text: '#999', label: 'unknown' };
    }
  };

  const renderSlotCard = (slot: InsertSlot) => {
    const impactColor = getImpactColor(slot.impactLevel);
    const isSelected = selectedSlot?.id === slot.id;

    return (
      <TouchableOpacity
        key={slot.id}
        style={[
          styles.slotCard,
          isSelected && styles.slotCardSelected,
        ]}
        onPress={() => selectSlot(slot)}
      >
        <View style={styles.slotHeader}>
          <View style={styles.slotLineInfo}>
            <Text style={styles.slotLineName}>{slot.productionLineName}</Text>
            <Text style={styles.slotTime}>{slot.startTime} - {slot.endTime}</Text>
          </View>
          <View style={[styles.impactBadge, { backgroundColor: impactColor.bg }]}>
            <Text style={[styles.impactBadgeText, { color: impactColor.text }]}>
              {impactColor.label}
            </Text>
          </View>
        </View>

        <View style={styles.slotStats}>
          {/* 不显示时段产能: 那是全厂粗配额×2 小时, 单位不定, 真正的产能结论在下面的资源核对里按产线配置给 */}
          <View style={styles.slotStatItem}>
            <MaterialCommunityIcons name="account-group" size={16} color="#666" />
            <Text style={styles.slotStatText}>
              {t('urgentInsertUi.workerRatio', { available: slot.availableWorkers, required: slot.requiredWorkers })}
            </Text>
          </View>
          <View style={styles.slotStatItem}>
            <MaterialCommunityIcons name="swap-horizontal" size={16} color="#666" />
            <Text style={styles.slotStatText}>{t('urgentInsertUi.switchTime', { minutes: slot.switchCostMinutes })}</Text>
          </View>
        </View>

        {/* AI 推荐分数 */}
        <View style={styles.scoreRow}>
          <View style={styles.scoreBar}>
            <View
              style={[
                styles.scoreBarFill,
                {
                  width: `${slot.recommendScore * 100}%`,
                  backgroundColor: slot.recommendScore > 0.7 ? '#52c41a' : slot.recommendScore > 0.5 ? '#fa8c16' : '#ff4d4f',
                },
              ]}
            />
          </View>
          <Text style={styles.scoreText}>{t('urgentInsertUi.score', { score: Math.round(slot.recommendScore * 100) })}</Text>
        </View>

        {/* 评分分解 (多维度评分) */}
        {slot.scoreBreakdown && (
          <View style={styles.scoreBreakdown}>
            <View style={styles.scoreFactorRow}>
              <View style={styles.scoreFactor}>
                <Text style={styles.scoreFactorLabel}>{t('urgentInsertUi.capacity')}</Text>
                <View style={styles.miniScoreBar}>
                  <View style={[styles.miniScoreBarFill, { width: `${slot.scoreBreakdown.capacityFactor * 100}%` }]} />
                </View>
              </View>
              <View style={styles.scoreFactor}>
                <Text style={styles.scoreFactorLabel}>{t('urgentInsertUi.workers')}</Text>
                <View style={styles.miniScoreBar}>
                  <View style={[styles.miniScoreBarFill, { width: `${slot.scoreBreakdown.workerFactor * 100}%` }]} />
                </View>
              </View>
              <View style={styles.scoreFactor}>
                <Text style={styles.scoreFactorLabel}>{t('urgentInsertUi.deadline')}</Text>
                <View style={styles.miniScoreBar}>
                  <View style={[styles.miniScoreBarFill, { width: `${slot.scoreBreakdown.deadlineFactor * 100}%` }]} />
                </View>
              </View>
            </View>
            <View style={styles.scoreFactorRow}>
              <View style={styles.scoreFactor}>
                <Text style={styles.scoreFactorLabel}>{t('urgentInsertUi.impact')}</Text>
                <View style={styles.miniScoreBar}>
                  <View style={[styles.miniScoreBarFill, { width: `${slot.scoreBreakdown.impactFactor * 100}%`, backgroundColor: '#1890ff' }]} />
                </View>
              </View>
              <View style={styles.scoreFactor}>
                <Text style={styles.scoreFactorLabel}>{t('urgentInsertUi.changeover')}</Text>
                <View style={styles.miniScoreBar}>
                  <View style={[styles.miniScoreBarFill, { width: `${slot.scoreBreakdown.switchCostFactor * 100}%`, backgroundColor: '#722ed1' }]} />
                </View>
              </View>
              <View style={styles.scoreFactor} />
            </View>
          </View>
        )}

        {/* 推荐说明 */}
        {slot.recommendation && (
          <View style={styles.recommendationRow}>
            <MaterialCommunityIcons name="lightbulb-on" size={14} color="#52c41a" />
            <Text style={styles.recommendationText}>{slot.recommendation}</Text>
          </View>
        )}

        {/* 影响的计划 */}
        {slot.impactedPlans && slot.impactedPlans.length > 0 && (
          <View style={styles.impactedPlans}>
            <Text style={styles.impactedPlansTitle}>{t('urgentInsertUi.affectedHeading')}</Text>
            {slot.impactedPlans.map(plan => (
              <View key={plan.planId} style={styles.impactedPlan}>
                <Text style={styles.impactedPlanNumber}>{plan.planNumber}</Text>
                <Text style={styles.impactedPlanDelay}>{t('urgentInsertUi.delay', { minutes: plan.delayMinutes })}</Text>
              </View>
            ))}
          </View>
        )}

        {/* 资源核对结果: 只有后端明确 FEASIBLE 才显示可行, 其余一律「未验证 / 不可行」 */}
        {isSelected && (() => {
          const view = feasibilityView(impactLoadState, feasibility, selectedImpact, t);
          return (
            <View
              style={[styles.feasibilityBox, { backgroundColor: view.bg, borderColor: view.color }]}
              testID="urgent-insert-feasibility"
            >
              <View style={styles.feasibilityHeader}>
                <MaterialCommunityIcons name={view.icon} size={16} color={view.color} />
                <Text style={[styles.feasibilityTitle, { color: view.color }]}>{view.title}</Text>
              </View>
              {view.lines.map((line, idx) => (
                <Text key={`${idx}-${line}`} style={styles.feasibilityLine}>· {line}</Text>
              ))}
            </View>
          );
        })()}

        {/* 查看详细影响分析按钮 */}
        {isSelected && selectedImpact && (
          <TouchableOpacity
            style={styles.viewImpactButton}
            onPress={() => setShowImpactModal(true)}
          >
            <MaterialCommunityIcons name="chart-timeline-variant" size={16} color={DISPATCHER_THEME.primary} />
            <Text style={styles.viewImpactText}>{t('urgentInsertUi.viewImpact')}</Text>
          </TouchableOpacity>
        )}

        {isSelected && (
          <View style={styles.selectedIndicator}>
            <MaterialCommunityIcons name="check-circle" size={24} color={DISPATCHER_THEME.primary} />
          </View>
        )}
      </TouchableOpacity>
    );
  };

  return (
    <SafeAreaView style={styles.container} edges={['top']}>
      {/* Header */}
      <LinearGradient
        colors={[DISPATCHER_THEME.primary, DISPATCHER_THEME.secondary, DISPATCHER_THEME.accent]}
        start={{ x: 0, y: 0 }}
        end={{ x: 1, y: 1 }}
        style={styles.header}
      >
        <TouchableOpacity
          style={styles.backButton}
          accessibilityRole="button"
          accessibilityLabel={t('urgentInsertUi.back')}
          onPress={() => navigation.goBack()}
        >
          <MaterialCommunityIcons name="chevron-left" size={28} color="#fff" />
        </TouchableOpacity>

        <View style={styles.headerContent}>
          <View style={styles.headerIcon}>
            <MaterialCommunityIcons name="lightning-bolt" size={24} color="#fff" />
          </View>
          <Text style={styles.headerTitle}>{t('urgentInsertUi.title')}</Text>
        </View>

        <View style={{ width: 40 }} />
      </LinearGradient>

      <ScrollView
        style={styles.content}
        refreshControl={<RefreshControl refreshing={refreshing} onRefresh={onRefresh} />}
        showsVerticalScrollIndicator={false}
      >
        {/* 订单信息表单 */}
        <View style={styles.card}>
          <View style={styles.cardHeader}>
            <MaterialCommunityIcons name="clipboard-text" size={20} color="#333" />
            <Text style={styles.cardTitle}>{t('urgentInsertUi.order')}</Text>
          </View>

          {/* 产品类型 */}
          <View style={styles.formRow}>
            <Text style={styles.label}>{t('urgentInsertUi.product')} <Text style={styles.required}>*</Text></Text>
            <TouchableOpacity
              style={styles.selectInput}
              onPress={() => setShowProductPicker(true)}
            >
              <Text style={productTypeName ? styles.selectText : styles.selectPlaceholder}>
                {productTypeName || t('urgentInsertUi.chooseProduct')}
              </Text>
              <MaterialCommunityIcons name="chevron-down" size={20} color="#999" />
            </TouchableOpacity>
          </View>

          {/* 数量 */}
          <View style={styles.formRow}>
            <Text style={styles.label}>
              {t('urgentInsertUi.quantity')}{productUnit ? ` (${productUnit})` : ''} <Text style={styles.required}>*</Text>
            </Text>
            <TextInput
              style={styles.textInput}
              value={quantity}
              onChangeText={setQuantity}
              keyboardType="numeric"
              placeholder={t('urgentInsertUi.quantityPlaceholder')}
              placeholderTextColor="#999"
            />
            {productTypeId !== '' && !productUnit && (
              <Text style={styles.unitHint}>
                {t('urgentInsert.fields.missingProductUnit')}
              </Text>
            )}
          </View>

          {/* 交期 */}
          <View style={styles.formRow}>
            <Text style={styles.label}>{t('urgentInsertUi.deadline')} <Text style={styles.required}>*</Text></Text>
            <TextInput
              style={styles.textInput}
              value={deadline}
              onChangeText={setDeadline}
              placeholder={t('urgentInsertUi.deadlineExample')}
              placeholderTextColor="#999"
            />
          </View>

          {/* 紧急程度 */}
          <View style={styles.formRow}>
            <Text style={styles.label}>{t('urgentInsertUi.urgency')}</Text>
            <View style={styles.urgencySelector}>
              {(['normal', 'urgent', 'critical'] as const).map(level => (
                <TouchableOpacity
                  key={level}
                  style={[
                    styles.urgencyOption,
                    urgencyLevel === level && styles.urgencyOptionActive,
                    level === 'critical' && urgencyLevel === level && { backgroundColor: '#ff4d4f' },
                  ]}
                  onPress={() => setUrgencyLevel(level)}
                >
                  <Text
                    style={[
                      styles.urgencyOptionText,
                      urgencyLevel === level && styles.urgencyOptionTextActive,
                    ]}
                  >
                    {level === 'normal' ? t('urgentInsertUi.normal') : level === 'urgent' ? t('urgentInsertUi.urgent') : t('urgentInsertUi.critical')}
                  </Text>
                </TouchableOpacity>
              ))}
            </View>
          </View>

          {/* 客户名称 */}
          <View style={styles.formRow}>
            <Text style={styles.label}>{t('urgentInsertUi.customer')}</Text>
            <TextInput
              style={styles.textInput}
              value={customerName}
              onChangeText={setCustomerName}
              placeholder={t('urgentInsertUi.customerPlaceholder')}
              placeholderTextColor="#999"
            />
          </View>

          {/* 紧急原因 */}
          <View style={styles.formRow}>
            <Text style={styles.label}>{t('urgentInsertUi.reason')} <Text style={styles.required}>*</Text></Text>
            <TextInput
              style={[styles.textInput, styles.textArea]}
              value={urgentReason}
              onChangeText={setUrgentReason}
              placeholder={t('urgentInsertUi.reasonPlaceholder')}
              placeholderTextColor="#999"
              multiline
              numberOfLines={3}
            />
          </View>

          {/* 备注 */}
          <View style={styles.formRow}>
            <Text style={styles.label}>{t('urgentInsertUi.notes')}</Text>
            <TextInput
              style={[styles.textInput, styles.textArea]}
              value={notes}
              onChangeText={setNotes}
              placeholder={t('urgentInsertUi.notesPlaceholder')}
              placeholderTextColor="#999"
              multiline
              numberOfLines={3}
            />
          </View>
        </View>

        {/* 分析按钮 */}
        {!hasAnalyzed && (
          <TouchableOpacity
            accessibilityRole="button"
            accessibilityLabel={t(analyzing ? 'urgentInsertUi.analyzing' : 'urgentInsertUi.analyze')}
            onPress={analyzeSlots}
            disabled={analyzing}
          >
            <LinearGradient
              colors={[DISPATCHER_THEME.primary, DISPATCHER_THEME.secondary]}
              start={{ x: 0, y: 0 }}
              end={{ x: 1, y: 0 }}
              style={styles.analyzeButton}
            >
              {analyzing ? (
                <>
                  <ActivityIndicator color="#fff" size="small" />
                  <Text style={styles.analyzeButtonText}>{t('urgentInsertUi.analyzing')}</Text>
                </>
              ) : (
                <>
                  <MaterialCommunityIcons name="robot" size={20} color="#fff" />
                  <Text style={styles.analyzeButtonText}>{t('urgentInsertUi.analyze')}</Text>
                </>
              )}
            </LinearGradient>
          </TouchableOpacity>
        )}

        {/* 可用时段列表 */}
        {hasAnalyzed && (
          <View style={styles.slotsSection}>
            <View style={styles.slotsHeader}>
              <Text style={styles.slotsTitle}>{t('urgentInsertUi.available')}</Text>
              <TouchableOpacity onPress={analyzeSlots}>
                <Text style={styles.reanalyzeText}>{t('urgentInsertUi.analyzeAgain')}</Text>
              </TouchableOpacity>
            </View>

            {insertSlots.length > 0 ? (
              insertSlots.map(renderSlotCard)
            ) : (
              <View style={styles.noSlots}>
                <MaterialCommunityIcons name="calendar-remove" size={48} color="#ccc" />
                <Text style={styles.noSlotsText}>{t('urgentInsertUi.noSlots')}</Text>
              </View>
            )}
          </View>
        )}

        {/* 确认按钮 */}
        {hasAnalyzed && selectedSlot && (
          <TouchableOpacity accessibilityRole="button" accessibilityLabel={t('urgentInsertUi.confirmInsert')} onPress={confirmInsert}>
            <LinearGradient
              colors={['#52c41a', '#73d13d']}
              start={{ x: 0, y: 0 }}
              end={{ x: 1, y: 0 }}
              style={styles.confirmButton}
            >
              <MaterialCommunityIcons name="check" size={20} color="#fff" />
              <Text style={styles.confirmButtonText}>{t('urgentInsertUi.confirmInsert')}</Text>
            </LinearGradient>
          </TouchableOpacity>
        )}

        <View style={{ height: 40 }} />
      </ScrollView>

      {/* 产品选择器 Modal */}
      <Modal
        visible={showProductPicker}
        transparent
        animationType="slide"
        onRequestClose={() => setShowProductPicker(false)}
      >
        <TouchableOpacity
          style={styles.modalOverlay}
          activeOpacity={1}
          onPress={() => setShowProductPicker(false)}
        >
          <View style={styles.modalContent}>
            <View style={styles.modalHeader}>
              <Text style={styles.modalTitle}>{t('urgentInsertUi.pickProductTitle')}</Text>
              <TouchableOpacity accessibilityRole="button" accessibilityLabel={t('urgentInsertUi.close')} onPress={() => setShowProductPicker(false)}>
                <MaterialCommunityIcons name="close" size={24} color="#666" />
              </TouchableOpacity>
            </View>
            <ScrollView>
              {productTypes.map(product => (
                <TouchableOpacity
                  key={product.id}
                  style={styles.productOption}
                  onPress={() => selectProduct(product)}
                >
                  <Text style={styles.productOptionText}>{product.name}</Text>
                  <Text style={styles.productOptionUnit}>{product.unit}</Text>
                </TouchableOpacity>
              ))}
            </ScrollView>
          </View>
        </TouchableOpacity>
      </Modal>

      {/* 确认对话框 */}
      <Modal
        visible={showConfirm}
        transparent
        animationType="fade"
        onRequestClose={() => setShowConfirm(false)}
      >
        <View style={styles.confirmOverlay}>
          <View style={styles.confirmContent}>
            <MaterialCommunityIcons name="alert-circle" size={48} color="#fa8c16" />
            <Text style={styles.confirmTitle}>{t('urgentInsertUi.confirmTitle')}</Text>
            <Text style={styles.confirmDesc}>
              {t('urgentInsertUi.confirmation', { line: selectedSlot?.productionLineName, affected: selectedImpact?.affectedPlanCount ?? t('urgentInsertUi.unverifiedCount') })}
            </Text>
            {feasibility !== 'FEASIBLE' && (
              <Text style={styles.confirmWarn} testID="urgent-insert-confirm-unverified">
                {feasibility === 'INFEASIBLE'
                  ? t('urgentInsertUi.infeasibleWarning')
                  : t('urgentInsertUi.unverifiedWarning')}
              </Text>
            )}
            <View style={styles.confirmButtons}>
              <TouchableOpacity
                style={styles.confirmCancelBtn}
                onPress={() => setShowConfirm(false)}
              >
                <Text style={styles.confirmCancelText}>{t('urgentInsertUi.cancel')}</Text>
              </TouchableOpacity>
              <TouchableOpacity
                style={styles.confirmOkBtn}
                onPress={executeInsert}
                disabled={loading}
              >
                {loading ? (
                  <ActivityIndicator color="#fff" size="small" />
                ) : (
                  <Text style={styles.confirmOkText}>{t('urgentInsertUi.confirm')}</Text>
                )}
              </TouchableOpacity>
            </View>
          </View>
        </View>
      </Modal>

      {/* 影响分析详情 Modal */}
      <Modal
        visible={showImpactModal}
        transparent
        animationType="slide"
        onRequestClose={() => setShowImpactModal(false)}
      >
        <View style={styles.impactModalOverlay}>
          <View style={styles.impactModalContent}>
            <View style={styles.impactModalHeader}>
              <Text style={styles.impactModalTitle}>{t('urgentInsertUi.impactDetails')}</Text>
              <TouchableOpacity accessibilityRole="button" accessibilityLabel={t('urgentInsertUi.close')} onPress={() => setShowImpactModal(false)}>
                <MaterialCommunityIcons name="close" size={24} color="#666" />
              </TouchableOpacity>
            </View>

            <ScrollView style={styles.impactModalBody}>
              {selectedImpact && (
                <>
                  {/* 影响等级 */}
                  <View style={styles.impactSection}>
                    <Text style={styles.impactSectionTitle}>{t('urgentInsertUi.impactLevel')}</Text>
                    <View style={[
                      styles.impactLevelBadge,
                      { backgroundColor: getImpactColor(selectedImpact.impactLevel).bg }
                    ]}>
                      <Text style={[
                        styles.impactLevelText,
                        { color: getImpactColor(selectedImpact.impactLevel).text }
                      ]}>
                        {getImpactColor(selectedImpact.impactLevel).label}
                      </Text>
                    </View>
                    {selectedImpact.requiresApproval && (
                      <View style={styles.approvalWarning}>
                        <MaterialCommunityIcons name="alert" size={16} color="#fa8c16" />
                        <Text style={styles.approvalWarningText}>
                          {t('urgentInsertUi.approver', { role: t(selectedImpact.approverRole === 'FACTORY_MANAGER' ? 'urgentInsertUi.factoryManager' : 'urgentInsertUi.productionSupervisor') })}
                        </Text>
                      </View>
                    )}
                  </View>

                  {/* 链式影响统计 */}
                  {selectedImpact.chainImpact && (
                    <View style={styles.impactSection}>
                      <Text style={styles.impactSectionTitle}>{t('urgentInsertUi.chainImpact')}</Text>
                      <View style={styles.chainStatsGrid}>
                        <View style={styles.chainStatItem}>
                          <Text style={styles.chainStatValue}>{selectedImpact.chainImpact.directConflicts}</Text>
                          <Text style={styles.chainStatLabel}>{t('urgentInsertUi.directConflict')}</Text>
                        </View>
                        <View style={styles.chainStatItem}>
                          <Text style={styles.chainStatValue}>{selectedImpact.chainImpact.cascadeDelays}</Text>
                          <Text style={styles.chainStatLabel}>{t('urgentInsertUi.cascadeDelays')}</Text>
                        </View>
                        <View style={styles.chainStatItem}>
                          <Text style={styles.chainStatValue}>{selectedImpact.chainImpact.maxDelayMinutes}</Text>
                          <Text style={styles.chainStatLabel}>{t('urgentInsertUi.maxDelay')}</Text>
                        </View>
                        {selectedImpact.chainImpact.criticalCrPlans !== undefined && (
                          <View style={styles.chainStatItem}>
                            <Text style={[styles.chainStatValue, { color: '#ff4d4f' }]}>
                              {selectedImpact.chainImpact.criticalCrPlans}
                            </Text>
                            <Text style={styles.chainStatLabel}>{t('urgentInsertUi.urgentCR')}</Text>
                          </View>
                        )}
                      </View>
                      {selectedImpact.chainImpact.affectsVipCustomer && (
                        <View style={styles.vipWarning}>
                          <MaterialCommunityIcons name="star" size={16} color="#faad14" />
                          <Text style={styles.vipWarningText}>{t('urgentInsertUi.vipWarning')}</Text>
                        </View>
                      )}
                    </View>
                  )}

                  {/* 资源影响 */}
                  {selectedImpact.resourceImpact && (
                    <View style={styles.impactSection}>
                      <Text style={styles.impactSectionTitle}>{t('urgentInsertUi.resources')}</Text>
                      {selectedImpact.resourceImpact.workerOvertime !== undefined && selectedImpact.resourceImpact.workerOvertime > 0 && (
                        <View style={styles.resourceItem}>
                          <MaterialCommunityIcons name="account-clock" size={16} color="#fa8c16" />
                          <Text style={styles.resourceItemText}>
                            {t('urgentInsertUi.overtime', { minutes: selectedImpact.resourceImpact.workerOvertime })}
                          </Text>
                        </View>
                      )}
                      {selectedImpact.resourceImpact.equipmentConflicts && selectedImpact.resourceImpact.equipmentConflicts.length > 0 && (
                        <View style={styles.resourceItem}>
                          <MaterialCommunityIcons name="cog-off" size={16} color="#ff4d4f" />
                          <Text style={styles.resourceItemText}>
                            {t('urgentInsertUi.equipmentConflict', { equipment: selectedImpact.resourceImpact.equipmentConflicts.join(', ') })}
                          </Text>
                        </View>
                      )}
                      {selectedImpact.resourceImpact.materialShortage && (
                        <View style={styles.resourceItem}>
                          <MaterialCommunityIcons name="package-variant-closed" size={16} color="#ff4d4f" />
                          <Text style={styles.resourceItemText}>{t('urgentInsertUi.materialsShort')}</Text>
                        </View>
                      )}
                    </View>
                  )}

                  {/* 受影响计划列表 */}
                  {selectedImpact.affectedPlans && selectedImpact.affectedPlans.length > 0 && (
                    <View style={styles.impactSection}>
                      <Text style={styles.impactSectionTitle}>
                        {t('urgentInsertUi.affectedCount', { total: selectedImpact.affectedPlans.length })}
                      </Text>
                      {selectedImpact.affectedPlans.map((plan, index) => (
                        <View key={plan.planId || index} style={styles.affectedPlanCard}>
                          <View style={styles.affectedPlanHeader}>
                            <Text style={styles.affectedPlanNumber}>{plan.planNumber}</Text>
                            {plan.isVip && (
                              <View style={styles.vipBadge}>
                                <MaterialCommunityIcons name="star" size={12} color="#faad14" />
                              </View>
                            )}
                          </View>
                          <Text style={styles.affectedPlanProduct}>{plan.productName}</Text>
                          <View style={styles.affectedPlanTime}>
                            <Text style={styles.affectedPlanTimeLabel}>{t('urgentInsertUi.originalEnd')}</Text>
                            <Text style={styles.affectedPlanTimeValue}>{plan.originalEndTime}</Text>
                          </View>
                          <View style={styles.affectedPlanTime}>
                            <Text style={styles.affectedPlanTimeLabel}>{t('urgentInsertUi.expectedDelay')}</Text>
                            <Text style={[styles.affectedPlanTimeValue, { color: '#ff4d4f' }]}>
                              {t('urgentInsertUi.minutes', { minutes: plan.delayMinutes })}
                            </Text>
                          </View>
                          {plan.crValue !== undefined && (
                            <View style={styles.affectedPlanCr}>
                              <Text style={styles.affectedPlanCrLabel}>{t('urgentInsertUi.cr')}</Text>
                              <Text style={[
                                styles.affectedPlanCrValue,
                                { color: plan.crValue < 0.5 ? '#ff4d4f' : '#52c41a' }
                              ]}>
                                {Number(plan.crValue ?? 0).toFixed(2)}
                              </Text>
                            </View>
                          )}
                        </View>
                      ))}
                    </View>
                  )}

                  {/* AI 建议 */}
                  {selectedImpact.recommendation && (
                    <View style={styles.impactSection}>
                      <Text style={styles.impactSectionTitle}>{t('urgentInsertUi.recommendation')}</Text>
                      <View style={styles.recommendationCard}>
                        <MaterialCommunityIcons name="robot" size={20} color={DISPATCHER_THEME.primary} />
                        <Text style={styles.recommendationCardText}>{selectedImpact.recommendation}</Text>
                      </View>
                    </View>
                  )}
                </>
              )}
            </ScrollView>

            <TouchableOpacity
              style={styles.impactModalCloseBtn}
              onPress={() => setShowImpactModal(false)}
            >
              <Text style={styles.impactModalCloseBtnText}>{t('urgentInsertUi.close')}</Text>
            </TouchableOpacity>
          </View>
        </View>
      </Modal>
    </SafeAreaView>
  );
}

const styles = StyleSheet.create({
  container: {
    flex: 1,
    backgroundColor: '#f5f5f5',
  },
  header: {
    flexDirection: 'row',
    alignItems: 'center',
    justifyContent: 'space-between',
    paddingVertical: 12,
    paddingHorizontal: 16,
  },
  backButton: {
    padding: 4,
  },
  headerContent: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: 8,
  },
  headerIcon: {
    width: 36,
    height: 36,
    borderRadius: 18,
    backgroundColor: 'rgba(255,255,255,0.2)',
    alignItems: 'center',
    justifyContent: 'center',
  },
  headerTitle: {
    fontSize: 18,
    fontWeight: '600',
    color: '#fff',
  },
  content: {
    flex: 1,
    padding: 16,
  },
  card: {
    backgroundColor: '#fff',
    borderRadius: 12,
    padding: 16,
    marginBottom: 16,
    shadowColor: '#000',
    shadowOffset: { width: 0, height: 2 },
    shadowOpacity: 0.1,
    shadowRadius: 8,
    elevation: 3,
  },
  cardHeader: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: 8,
    marginBottom: 16,
  },
  cardTitle: {
    fontSize: 16,
    fontWeight: '500',
    color: '#333',
  },
  formRow: {
    marginBottom: 16,
  },
  label: {
    fontSize: 14,
    color: '#666',
    marginBottom: 8,
  },
  required: {
    color: '#ff4d4f',
  },
  unitHint: {
    marginTop: 6,
    fontSize: 12,
    color: '#d48806',
  },
  selectInput: {
    flexDirection: 'row',
    alignItems: 'center',
    justifyContent: 'space-between',
    borderWidth: 1,
    borderColor: '#e0e0e0',
    borderRadius: 8,
    paddingHorizontal: 12,
    paddingVertical: 12,
    backgroundColor: '#fff',
  },
  selectText: {
    fontSize: 14,
    color: '#333',
  },
  selectPlaceholder: {
    fontSize: 14,
    color: '#999',
  },
  textInput: {
    borderWidth: 1,
    borderColor: '#e0e0e0',
    borderRadius: 8,
    paddingHorizontal: 12,
    paddingVertical: 12,
    fontSize: 14,
    color: '#333',
    backgroundColor: '#fff',
  },
  textArea: {
    height: 80,
    textAlignVertical: 'top',
  },
  urgencySelector: {
    flexDirection: 'row',
    gap: 8,
  },
  urgencyOption: {
    flex: 1,
    paddingVertical: 10,
    borderRadius: 8,
    backgroundColor: '#f5f5f5',
    alignItems: 'center',
  },
  urgencyOptionActive: {
    backgroundColor: DISPATCHER_THEME.primary,
  },
  urgencyOptionText: {
    fontSize: 14,
    color: '#666',
  },
  urgencyOptionTextActive: {
    color: '#fff',
    fontWeight: '500',
  },
  analyzeButton: {
    flexDirection: 'row',
    alignItems: 'center',
    justifyContent: 'center',
    padding: 14,
    borderRadius: 8,
    gap: 8,
  },
  analyzeButtonText: {
    fontSize: 16,
    fontWeight: '500',
    color: '#fff',
  },
  slotsSection: {
    marginTop: 8,
  },
  slotsHeader: {
    flexDirection: 'row',
    justifyContent: 'space-between',
    alignItems: 'center',
    marginBottom: 12,
  },
  slotsTitle: {
    fontSize: 16,
    fontWeight: '500',
    color: '#333',
  },
  reanalyzeText: {
    fontSize: 14,
    color: DISPATCHER_THEME.primary,
  },
  slotCard: {
    backgroundColor: '#fff',
    borderRadius: 12,
    padding: 16,
    marginBottom: 12,
    borderWidth: 2,
    borderColor: 'transparent',
    shadowColor: '#000',
    shadowOffset: { width: 0, height: 2 },
    shadowOpacity: 0.1,
    shadowRadius: 8,
    elevation: 3,
  },
  slotCardSelected: {
    borderColor: DISPATCHER_THEME.primary,
    backgroundColor: '#f9f5ff',
  },
  slotHeader: {
    flexDirection: 'row',
    justifyContent: 'space-between',
    alignItems: 'flex-start',
    marginBottom: 12,
  },
  slotLineInfo: {
    flex: 1,
  },
  slotLineName: {
    fontSize: 16,
    fontWeight: '500',
    color: '#333',
  },
  slotTime: {
    fontSize: 14,
    color: '#666',
    marginTop: 2,
  },
  impactBadge: {
    paddingHorizontal: 8,
    paddingVertical: 4,
    borderRadius: 4,
  },
  impactBadgeText: {
    fontSize: 12,
    fontWeight: '500',
  },
  slotStats: {
    flexDirection: 'row',
    flexWrap: 'wrap',
    gap: 12,
    marginBottom: 12,
  },
  slotStatItem: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: 4,
  },
  slotStatText: {
    fontSize: 12,
    color: '#666',
  },
  scoreRow: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: 8,
    marginBottom: 8,
  },
  scoreBar: {
    flex: 1,
    height: 6,
    backgroundColor: '#f0f0f0',
    borderRadius: 3,
    overflow: 'hidden',
  },
  scoreBarFill: {
    height: '100%',
    borderRadius: 3,
  },
  scoreText: {
    fontSize: 12,
    color: '#666',
    width: 70,
    textAlign: 'right',
  },
  scoreBreakdown: {
    backgroundColor: '#fafafa',
    borderRadius: 6,
    padding: 8,
    marginBottom: 8,
  },
  scoreFactorRow: {
    flexDirection: 'row',
    justifyContent: 'space-between',
    marginBottom: 4,
  },
  scoreFactor: {
    flex: 1,
    marginHorizontal: 4,
  },
  scoreFactorLabel: {
    fontSize: 10,
    color: '#999',
    marginBottom: 2,
  },
  miniScoreBar: {
    height: 4,
    backgroundColor: '#e8e8e8',
    borderRadius: 2,
    overflow: 'hidden',
  },
  miniScoreBarFill: {
    height: '100%',
    backgroundColor: '#52c41a',
    borderRadius: 2,
  },
  recommendationRow: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: 4,
    marginBottom: 8,
  },
  recommendationText: {
    fontSize: 12,
    color: '#52c41a',
    flex: 1,
  },
  impactedPlans: {
    backgroundColor: '#fff7e6',
    borderRadius: 6,
    padding: 8,
    marginTop: 8,
  },
  impactedPlansTitle: {
    fontSize: 12,
    color: '#fa8c16',
    marginBottom: 4,
  },
  impactedPlan: {
    flexDirection: 'row',
    justifyContent: 'space-between',
    paddingVertical: 2,
  },
  impactedPlanNumber: {
    fontSize: 12,
    color: '#666',
  },
  impactedPlanDelay: {
    fontSize: 12,
    color: '#ff4d4f',
  },
  selectedIndicator: {
    position: 'absolute',
    top: 12,
    right: 12,
  },
  noSlots: {
    alignItems: 'center',
    paddingVertical: 40,
  },
  noSlotsText: {
    fontSize: 14,
    color: '#999',
    marginTop: 12,
  },
  confirmButton: {
    flexDirection: 'row',
    alignItems: 'center',
    justifyContent: 'center',
    padding: 14,
    borderRadius: 8,
    gap: 8,
    marginTop: 8,
  },
  confirmButtonText: {
    fontSize: 16,
    fontWeight: '500',
    color: '#fff',
  },
  modalOverlay: {
    flex: 1,
    backgroundColor: 'rgba(0,0,0,0.5)',
    justifyContent: 'flex-end',
  },
  modalContent: {
    backgroundColor: '#fff',
    borderTopLeftRadius: 16,
    borderTopRightRadius: 16,
    maxHeight: '60%',
  },
  modalHeader: {
    flexDirection: 'row',
    justifyContent: 'space-between',
    alignItems: 'center',
    padding: 16,
    borderBottomWidth: 1,
    borderBottomColor: '#e8e8e8',
  },
  modalTitle: {
    fontSize: 16,
    fontWeight: '500',
    color: '#333',
  },
  productOption: {
    flexDirection: 'row',
    justifyContent: 'space-between',
    alignItems: 'center',
    padding: 16,
    borderBottomWidth: 1,
    borderBottomColor: '#f0f0f0',
  },
  productOptionText: {
    fontSize: 16,
    color: '#333',
  },
  productOptionUnit: {
    fontSize: 14,
    color: '#999',
  },
  confirmOverlay: {
    flex: 1,
    backgroundColor: 'rgba(0,0,0,0.5)',
    justifyContent: 'center',
    alignItems: 'center',
    padding: 32,
  },
  confirmContent: {
    backgroundColor: '#fff',
    borderRadius: 12,
    padding: 24,
    alignItems: 'center',
    width: '100%',
  },
  confirmTitle: {
    fontSize: 18,
    fontWeight: '600',
    color: '#333',
    marginTop: 12,
    marginBottom: 8,
  },
  confirmWarn: {
    fontSize: 13,
    color: '#d48806',
    textAlign: 'center',
    marginTop: 8,
    lineHeight: 18,
  },
  feasibilityBox: {
    marginTop: 10,
    padding: 10,
    borderRadius: 8,
    borderWidth: 1,
  },
  feasibilityHeader: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: 6,
  },
  feasibilityTitle: {
    fontSize: 14,
    fontWeight: '600',
  },
  feasibilityLine: {
    fontSize: 12,
    color: '#595959',
    marginTop: 4,
    lineHeight: 17,
  },
  confirmDesc: {
    fontSize: 14,
    color: '#666',
    textAlign: 'center',
    lineHeight: 20,
    marginBottom: 20,
  },
  confirmButtons: {
    flexDirection: 'row',
    gap: 12,
    width: '100%',
  },
  confirmCancelBtn: {
    flex: 1,
    padding: 12,
    borderRadius: 8,
    backgroundColor: '#f0f0f0',
    alignItems: 'center',
  },
  confirmCancelText: {
    fontSize: 14,
    color: '#666',
  },
  confirmOkBtn: {
    flex: 1,
    padding: 12,
    borderRadius: 8,
    backgroundColor: DISPATCHER_THEME.primary,
    alignItems: 'center',
  },
  confirmOkText: {
    fontSize: 14,
    fontWeight: '500',
    color: '#fff',
  },
  // View Impact Button styles
  viewImpactButton: {
    flexDirection: 'row',
    alignItems: 'center',
    justifyContent: 'center',
    gap: 4,
    paddingVertical: 8,
    marginTop: 8,
    borderTopWidth: 1,
    borderTopColor: '#f0f0f0',
  },
  viewImpactText: {
    fontSize: 13,
    color: DISPATCHER_THEME.primary,
  },
  // Impact Modal styles
  impactModalOverlay: {
    flex: 1,
    backgroundColor: 'rgba(0,0,0,0.5)',
    justifyContent: 'flex-end',
  },
  impactModalContent: {
    backgroundColor: '#fff',
    borderTopLeftRadius: 20,
    borderTopRightRadius: 20,
    maxHeight: '85%',
  },
  impactModalHeader: {
    flexDirection: 'row',
    justifyContent: 'space-between',
    alignItems: 'center',
    padding: 16,
    borderBottomWidth: 1,
    borderBottomColor: '#e8e8e8',
  },
  impactModalTitle: {
    fontSize: 18,
    fontWeight: '600',
    color: '#333',
  },
  impactModalBody: {
    padding: 16,
  },
  impactSection: {
    marginBottom: 20,
  },
  impactSectionTitle: {
    fontSize: 14,
    fontWeight: '500',
    color: '#333',
    marginBottom: 8,
  },
  impactLevelBadge: {
    alignSelf: 'flex-start',
    paddingHorizontal: 12,
    paddingVertical: 6,
    borderRadius: 4,
    marginBottom: 8,
  },
  impactLevelText: {
    fontSize: 14,
    fontWeight: '500',
  },
  approvalWarning: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: 6,
    backgroundColor: '#fff7e6',
    padding: 8,
    borderRadius: 6,
  },
  approvalWarningText: {
    fontSize: 13,
    color: '#fa8c16',
  },
  chainStatsGrid: {
    flexDirection: 'row',
    flexWrap: 'wrap',
    gap: 12,
  },
  chainStatItem: {
    width: '45%',
    backgroundColor: '#fafafa',
    padding: 12,
    borderRadius: 8,
    alignItems: 'center',
  },
  chainStatValue: {
    fontSize: 24,
    fontWeight: '600',
    color: '#333',
  },
  chainStatLabel: {
    fontSize: 12,
    color: '#999',
    marginTop: 4,
  },
  vipWarning: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: 6,
    backgroundColor: '#fffbe6',
    padding: 8,
    borderRadius: 6,
    marginTop: 12,
  },
  vipWarningText: {
    fontSize: 13,
    color: '#ad8b00',
  },
  resourceItem: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: 8,
    paddingVertical: 8,
    borderBottomWidth: 1,
    borderBottomColor: '#f0f0f0',
  },
  resourceItemText: {
    fontSize: 14,
    color: '#666',
    flex: 1,
  },
  affectedPlanCard: {
    backgroundColor: '#fafafa',
    borderRadius: 8,
    padding: 12,
    marginBottom: 8,
  },
  affectedPlanHeader: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: 8,
    marginBottom: 4,
  },
  affectedPlanNumber: {
    fontSize: 14,
    fontWeight: '500',
    color: '#333',
  },
  vipBadge: {
    backgroundColor: '#fffbe6',
    padding: 2,
    borderRadius: 4,
  },
  affectedPlanProduct: {
    fontSize: 13,
    color: '#666',
    marginBottom: 8,
  },
  affectedPlanTime: {
    flexDirection: 'row',
    justifyContent: 'space-between',
    marginBottom: 4,
  },
  affectedPlanTimeLabel: {
    fontSize: 12,
    color: '#999',
  },
  affectedPlanTimeValue: {
    fontSize: 12,
    color: '#666',
  },
  affectedPlanCr: {
    flexDirection: 'row',
    justifyContent: 'space-between',
    marginTop: 4,
    paddingTop: 4,
    borderTopWidth: 1,
    borderTopColor: '#e8e8e8',
  },
  affectedPlanCrLabel: {
    fontSize: 12,
    color: '#999',
  },
  affectedPlanCrValue: {
    fontSize: 12,
    fontWeight: '500',
  },
  recommendationCard: {
    flexDirection: 'row',
    alignItems: 'flex-start',
    gap: 8,
    backgroundColor: '#f9f5ff',
    padding: 12,
    borderRadius: 8,
    borderLeftWidth: 3,
    borderLeftColor: DISPATCHER_THEME.primary,
  },
  recommendationCardText: {
    fontSize: 13,
    color: '#333',
    flex: 1,
    lineHeight: 20,
  },
  impactModalCloseBtn: {
    margin: 16,
    padding: 14,
    borderRadius: 8,
    backgroundColor: '#f0f0f0',
    alignItems: 'center',
  },
  impactModalCloseBtnText: {
    fontSize: 16,
    color: '#666',
    fontWeight: '500',
  },
});
