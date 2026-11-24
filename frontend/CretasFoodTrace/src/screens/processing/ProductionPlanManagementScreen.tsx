import React, { useState, useEffect, useCallback, useMemo } from 'react';
import { View, StyleSheet, ScrollView, TouchableOpacity, Platform } from 'react-native';
import { appAlert } from '../../components/ui/AppDialog';
import {
  Text,
  Appbar,
  FAB,
  Card,
  Chip,
  IconButton,
  Portal,
  Modal,
  TextInput,
  Button,
  ActivityIndicator,
  Divider,
  List,
  SegmentedButtons,
  TouchableRipple,
  Dialog,
} from 'react-native-paper';
import DateTimePicker from '@react-native-community/datetimepicker';
import { useNavigation, useRoute, CommonActions, RouteProp } from '@react-navigation/native';
import { NativeStackNavigationProp } from '@react-navigation/native-stack';
import { Picker } from '@react-native-picker/picker';
import { useTranslation } from 'react-i18next';
import * as DocumentPicker from 'expo-document-picker';
import { productionPlanApiClient, ProductionPlan as ApiProductionPlan, StockWithConversion, ProductionPlanMaterialAdvisory } from '../../services/api/productionPlanApiClient';
import { productTypeApiClient } from '../../services/api/productTypeApiClient';
import { customerApiClient } from '../../services/api/customerApiClient';
import { conversionApiClient } from '../../services/api/conversionApiClient';
import { useAuthStore } from '../../store/authStore';
import { ProcessingStackParamList } from '../../types/navigation';
import { ProductTypeSelector } from '../../components/common/ProductTypeSelector';
import { CustomerSelector } from '../../components/common/CustomerSelector';
import { MaterialBatchSelector, SelectedBatch, AvailableBatch } from '../../components/common/MaterialBatchSelector';
import { MaterialBatch } from '../../services/api/materialBatchApiClient';
import { handleError, getErrorMsg } from '../../utils/errorHandler';
import { logger } from '../../utils/logger';
import { formatDate, parseYmdOrToday } from '../../utils/formatters';
import { DEFAULT_LANGUAGE } from '../../i18n/locales';
import { settleAllIndependently } from '../../utils/settleAllIndependently';
import {
  canCreateProductionPlan,
} from '../../utils/productionPlanPermissions';

// 创建ProductionPlanManagement专用logger
const productionPlanLogger = logger.createContextLogger('ProductionPlanManagement');

// Extended ProductionPlan with populated fields from backend
interface ExtendedProductionPlan extends ApiProductionPlan {
  productType?: {
    id: string;
    name: string;
    productCode: string;
  };
  customer?: {
    id: string;
    name: string;
  };
  estimatedMaterialUsage?: number;
  // 未来计划匹配相关字段
  allocatedQuantity?: number;
  isFullyMatched?: boolean;
  matchingProgress?: number;
}

type ProductionPlan = ExtendedProductionPlan;
type NavigationProp = NativeStackNavigationProp<ProcessingStackParamList>;
type ProductionPlanManagementRouteProp = RouteProp<ProcessingStackParamList, 'ProductionPlanManagement'>;

// 计划日期 / 预计完成在这条链上的唯一格式是 YYYY-MM-DD
// (formData 的默认值走 formatDate(new Date()) —— 本地日历日, 后端按 LocalDate 收)。
// 滚轮选完之后必须经过这里再写回 formData, 不要在别处另拼一份。
/** 这一屏有两个日期字段, picker 必须知道当前在选哪一个 */
type PlanDateField = 'plannedDate' | 'expectedCompletionDate';

/**
 * 生产计划管理页面
 */
export default function ProductionPlanManagementScreen() {
  const { t } = useTranslation('processing');
  const showNotice = (title: string, message: string) => {
    appAlert(title, message, [{ text: t('productionPlanMobile.dismiss') }]);
  };
  const navigation = useNavigation<NavigationProp>();
  const route = useRoute<ProductionPlanManagementRouteProp>();
  const { user } = useAuthStore();
  const [plans, setPlans] = useState<ProductionPlan[]>([]);
  const [loading, setLoading] = useState(true);
  const [modalVisible, setModalVisible] = useState(false);
  const [filterStatus, setFilterStatus] = useState('UNFINISHED');

  // 权限控制
  const userType = user?.userType || 'factory';
  // 修复：优先使用 factoryUser.role，然后是 roleCode
  const roleCode = user?.factoryUser?.role || user?.roleCode || 'viewer';

  // 平台管理员只读权限
  const isReadOnly = userType === 'platform';

  // 可以创建生产计划的角色
  const canCreatePlan = canCreateProductionPlan(roleCode, isReadOnly);

  // 调试日志
  productionPlanLogger.debug('Permission check', {
    userType,
    roleCode,
    isReadOnly,
    canCreatePlan,
    factoryUserRole: user?.factoryUser?.role,
  });

  // 下拉选项
  const [productTypes, setProductTypes] = useState<any[]>([]);
  const [customers, setCustomers] = useState<any[]>([]);
  const [availableStock, setAvailableStock] = useState<any[]>([]);

  // 计算明天的日期作为默认预计完成日期
  const getDefaultCompletionDate = () => {
    const tomorrow = new Date();
    tomorrow.setDate(tomorrow.getDate() + 1);
    // 2026-08-26: 原来是 toISOString().split('T')[0] —— 按 UTC 截断, 东八区当天
    // 08:00 之前会把「明天」算成「今天」。默认完成日是**本地日历日**, 必须本地取。
    return formatDate(tomorrow);
  };

  const [formData, setFormData] = useState({
    planType: 'FROM_INVENTORY' as 'FUTURE' | 'FROM_INVENTORY',
    productTypeId: '',
    productTypeName: '',
    productTypeCode: '',
    customerId: '',
    customerName: '',
    inventoryOwnership: 'COMPANY_OWNED' as 'COMPANY_OWNED' | 'CUSTOMER_OWNED',
    plannedQuantity: '',
    plannedDate: formatDate(new Date()), // 今天(本地日历日; ⛔ 不用 toISOString, 它按 UTC 截断)
    expectedCompletionDate: getDefaultCompletionDate(),   // 明天 (默认+1天)
    notes: '',
    // AI建议的新字段
    suggestedProductionLineId: '',
    estimatedWorkers: '',
    assignedSupervisorId: '',
  });

  // ============================================================
  // 日期滚轮 (2026-08-26)
  // 2026-08-26 现场仓管原话:「这个日期改下备, 改成滚轮的, 手写有点费事」
  // ⇒ 两个日期字段都改成点一下弹滚轮, 不再手打。
  // 整屏只挂一个 picker 实例, 靠 datePickerField 知道在选哪一个字段。
  // ============================================================
  const [datePickerField, setDatePickerField] = useState<PlanDateField | null>(null);

  const pickerInitialDate = useMemo(
    () => parseYmdOrToday(datePickerField ? formData[datePickerField] : undefined),
    [datePickerField, formData],
  );

  // ⛔ 写回一律走 formatYmd —— 后端按 YYYY-MM-DD 收, 这里拼错整单都建不了。
  const commitPickedDate = useCallback(
    (date: Date) => {
      if (!datePickerField) return;
      const field = datePickerField;
      setFormData((prev) => ({ ...prev, [field]: formatDate(date) }));
    },
    [datePickerField],
  );

  // 导入loading状态
  const [importLoading, setImportLoading] = useState(false);

  // 批次选择相关状态
  const [materialTypeId, setMaterialTypeId] = useState('');
  const [materialTypeName, setMaterialTypeName] = useState('');
  const [availableBatches, setAvailableBatches] = useState<AvailableBatch[]>([]);
  const [selectedBatches, setSelectedBatches] = useState<SelectedBatch[]>([]);
  const [estimatedUsage, setEstimatedUsage] = useState<number | null>(null);
  const [conversionRate, setConversionRate] = useState<number | null>(null);
  const [wastageRate, setWastageRate] = useState<number | null>(null);

  // 库存加载状态
  const [stockLoading, setStockLoading] = useState(false);
  const [stockError, setStockError] = useState<string | null>(null);

  const [materialAdvisories, setMaterialAdvisories] = useState<Record<string, ProductionPlanMaterialAdvisory>>({});

  useEffect(() => {
    loadPlans();
    if (canCreatePlan) {
      loadOptions();
    }
  }, []);

  useEffect(() => {
    // 当筛选状态变化时重新加载数据
    loadPlans();
  }, [filterStatus]);

  // 当产品类型变化时，加载对应的原料库存
  useEffect(() => {
    if (formData.productTypeId) {
      loadMaterialStock(formData.productTypeId);
    } else {
      // 清空批次相关数据
      setMaterialTypeId('');
      setMaterialTypeName('');
      setAvailableBatches([]);
      setSelectedBatches([]);
      setAvailableStock([]);
    }
  }, [formData.productTypeId]);

  // 当计划产量变化时，计算预估消耗
  useEffect(() => {
    if (formData.productTypeId && formData.plannedQuantity) {
      calculateRealEstimate();
    } else {
      setEstimatedUsage(null);
    }
  }, [formData.productTypeId, formData.plannedQuantity]);

  // 处理从AI对话或其他页面传入的初始值
  useEffect(() => {
    const params = route.params;
    if (params?.mode === 'create' && params?.initialValues) {
      const iv = params.initialValues;
      setFormData(prev => ({
        ...prev,
        productTypeId: iv.productTypeId || prev.productTypeId,
        productTypeName: iv.productTypeName || prev.productTypeName,
        customerId: iv.customerId || prev.customerId,
        customerName: iv.customerName || prev.customerName,
        plannedQuantity: iv.plannedQuantity ? String(iv.plannedQuantity) : prev.plannedQuantity,
        plannedDate: iv.plannedDate || prev.plannedDate,
        expectedCompletionDate: iv.expectedCompletionDate || prev.expectedCompletionDate,
        notes: iv.notes || prev.notes,
        suggestedProductionLineId: iv.suggestedProductionLineId || prev.suggestedProductionLineId,
        estimatedWorkers: iv.estimatedWorkers ? String(iv.estimatedWorkers) : prev.estimatedWorkers,
        assignedSupervisorId: iv.assignedSupervisorId ? String(iv.assignedSupervisorId) : prev.assignedSupervisorId,
      }));
      setModalVisible(true);
      productionPlanLogger.info('Prefilled create form from another screen', { initialValues: iv });
    }
  }, [route.params]);

  const loadPlans = async () => {
    try {
      setLoading(true);
      const response = await productionPlanApiClient.getProductionPlans({
        page: 1,
        size: 100,
        ...(filterStatus !== 'all' && { status: filterStatus }),
      });

      if (response.success && response.data) {
        // 后端返回分页格式: { content: [...], totalElements, ... }
        const pageData = response.data as { content?: ProductionPlan[] };
        const plansData = pageData.content || [];
        const nextPlans = Array.isArray(plansData) ? plansData : [];
        setPlans(nextPlans);
        await loadMaterialAdvisories(nextPlans);
      } else {
        setPlans([]);
        setMaterialAdvisories({});
      }
    } catch (error) {
      productionPlanLogger.error('Failed to load production plans', error, { filterStatus });
      showNotice(t('productionPlanMobile.error'), getErrorMsg(error) || t('productionPlan.messages.loadFailed'));
      setPlans([]);
      setMaterialAdvisories({});
    } finally {
      setLoading(false);
    }
  };

  const loadMaterialAdvisories = async (rows: ProductionPlan[]) => {
    const unfinishedRows = rows.filter((plan) =>
      ['pending', 'in_progress'].includes(plan.status?.toLowerCase() || '')
    );
    if (unfinishedRows.length === 0) {
      setMaterialAdvisories({});
      return;
    }

    const results = await Promise.allSettled(
      unfinishedRows.map(async (plan) => {
        const response = await productionPlanApiClient.getMaterialAdvisory(plan.id);
        if (!response.success || !response.data) {
          throw new Error(response.message || t('productionPlanMobile.materialAdvisoryFailed'));
        }
        return [plan.id, response.data] as const;
      })
    );
    const next: Record<string, ProductionPlanMaterialAdvisory> = {};
    let failed = false;
    results.forEach((result) => {
      if (result.status === 'fulfilled') {
        next[result.value[0]] = result.value[1];
      } else {
        failed = true;
      }
    });
    setMaterialAdvisories(next);
    if (failed) {
      showNotice(t('productionPlanMobile.materialAdvisoryTitle'), t('productionPlanMobile.materialAdvisoryHint'));
    }
  };

  const loadOptions = async () => {
    // 缺陷 (2026-09-05, owner 点名): 三路下拉数据此前用 Promise.all 一起等 ——
    // 任意一路失败(网络错误/后端 500/权限拒绝等, 不假设具体原因)会让
    // 另外两路(产品类型/可用库存)也一并拿不到, 整屏选项空白。换成
    // settleAllIndependently(内部是 Promise.allSettled), 逐路独立处理,
    // 一路失败只影响它自己那个下拉。行为断言见
    // utils/settleAllIndependently.test.ts(那个函数不依赖本屏的重量级原生模块,
    // 能脱离整屏渲染直接单测)。
    const { values, failedKeys } = await settleAllIndependently({
      products: productTypeApiClient.getProductTypes({ isActive: true, limit: 100 }),
      customers: customerApiClient.getCustomers({ isActive: true }),
      stock: productionPlanApiClient.getAvailableStock(),
    });

    // ProductTypes response is { data: ProductType[] }
    if (values.products?.data) {
      const productTypesData = Array.isArray(values.products.data) ? values.products.data : [];
      setProductTypes(productTypesData);
    }

    // Customers response is { data: Customer[] }
    if (values.customers?.data) {
      const customersData = Array.isArray(values.customers.data) ? values.customers.data : [];
      setCustomers(customersData);
    }

    // StockSummary response
    if (values.stock?.success && values.stock.data) {
      const stockData = values.stock.data as { summary?: Array<{ materialTypeName?: string; category?: string; totalQuantity?: number; totalAvailable?: number; batchCount?: number }> };
      if (stockData.summary && Array.isArray(stockData.summary)) {
        const summaryData = stockData.summary.map((item) => ({
          category: item.materialTypeName || item.category,
          available: item.totalQuantity || item.totalAvailable || 0,
          batchCount: item.batchCount || 0,
        }));
        setAvailableStock(summaryData);
      }
    }

    failedKeys.forEach((key) => {
      productionPlanLogger.warn(`Failed to load ${String(key)} options (other options unaffected)`);
    });
  };

  // 加载原料库存（当产品类型变化时）
  const loadMaterialStock = async (productTypeId: string) => {
    setStockLoading(true);
    setStockError(null);
    try {
      productionPlanLogger.debug('Loading raw material stock for product', { productTypeId });

      const stockRes = await productionPlanApiClient.getAvailableStock({ productTypeId });

      if (stockRes.success && stockRes.data) {
        const stockData = stockRes.data as StockWithConversion;
        const { materialType, batches, totalAvailable, conversionRate, wastageRate } = stockData;

        if (materialType) {
          setMaterialTypeId(materialType.id);
          setMaterialTypeName(materialType.name);
          setConversionRate(conversionRate);
          setWastageRate(wastageRate);

          // 转换为AvailableBatch格式
          const formattedBatches = (batches as unknown as Array<Record<string, unknown>>).map((b) => ({
            id: String(b.id ?? ''),
            batchNumber: String(b.batchNumber ?? ''),
            materialType: b.materialType as AvailableBatch['materialType'],
            supplier: b.supplier as AvailableBatch['supplier'],
            remainingQuantity: Number(b.remainingQuantity ?? 0),
            reservedQuantity: Number(b.reservedQuantity ?? 0),
            unitPrice: Number(b.unitPrice ?? 0),
            inboundDate: String(b.inboundDate ?? ''),
            expiryDate: b.expiryDate ? String(b.expiryDate) : undefined,
            qualityGrade: b.qualityGrade ? String(b.qualityGrade) : undefined,
          })) as AvailableBatch[];

          setAvailableBatches(formattedBatches);

          // 更新库存显示
          setAvailableStock([{
            category: materialType.name,
            available: totalAvailable,
            batchCount: batches.length,
          }]);

          productionPlanLogger.info('Loaded raw material stock', {
            materialTypeName: materialType.name,
            batchCount: batches.length,
            totalAvailable,
          });
        } else {
          // 未配置转换率
          setMaterialTypeId('');
          setMaterialTypeName('');
          setAvailableBatches([]);
          setAvailableStock([]);
          // 不再弹Alert，改为在UI中显示状态
          productionPlanLogger.warn('Product conversion rate is missing', { productTypeId });
        }
      }
    } catch (error) {
      productionPlanLogger.error('Failed to load raw material stock', error, { productTypeId });
      setStockError(getErrorMsg(error) || t('productionPlanMobile.stockFailed'));
      setMaterialTypeId('');
      setMaterialTypeName('');
      setAvailableBatches([]);
      setAvailableStock([]);
    } finally {
      setStockLoading(false);
    }
  };

  // 计算真实的预估消耗（使用后端API）
  const calculateRealEstimate = async () => {
    if (!formData.productTypeId || !formData.plannedQuantity) {
      return;
    }

    try {
      const result = await conversionApiClient.estimateMaterialUsage({
        productTypeId: formData.productTypeId,
        plannedQuantity: parseFloat(formData.plannedQuantity),
      });

      const estimateResult = result as { success?: boolean; data?: { plannedQuantity?: number; estimatedUsage?: number; conversionRate?: number; wastageRate?: number } };
      if (estimateResult.success && estimateResult.data) {
        setEstimatedUsage(estimateResult.data.estimatedUsage ?? null);
        setConversionRate(estimateResult.data.conversionRate ?? null);
        setWastageRate(estimateResult.data.wastageRate ?? null);

        productionPlanLogger.info('Estimate calculated', {
          plannedQuantity: estimateResult.data.plannedQuantity,
          conversionRate: `${estimateResult.data.conversionRate}%`,
          wastageRate: `${estimateResult.data.wastageRate}%`,
          estimatedUsage: `${estimateResult.data.estimatedUsage}kg`,
        });
      }
    } catch (error) {
      productionPlanLogger.error('Estimate calculation failed', error, {
        productTypeId: formData.productTypeId,
        plannedQuantity: formData.plannedQuantity,
      });
      // 降级：使用简单估算
      const quantity = parseFloat(formData.plannedQuantity);
      const fallbackRate = 0.57;
      const fallbackWastage = 0.05;
      const estimated = (quantity / fallbackRate) * (1 + fallbackWastage);
      setEstimatedUsage(parseFloat(estimated.toFixed(2)));
    }
  };

  const handleAdd = () => {
    setFormData({
      planType: 'FROM_INVENTORY',
      productTypeId: '',
      productTypeName: '',
      productTypeCode: '',
      customerId: '',
      customerName: '',
      inventoryOwnership: 'COMPANY_OWNED',
      plannedQuantity: '',
      plannedDate: formatDate(new Date()),
      expectedCompletionDate: getDefaultCompletionDate(),
      notes: '',
      suggestedProductionLineId: '',
      estimatedWorkers: '',
      assignedSupervisorId: '',
    });
    // 清空批次选择相关数据
    setMaterialTypeId('');
    setMaterialTypeName('');
    setAvailableBatches([]);
    setSelectedBatches([]);
    setEstimatedUsage(null);
    setConversionRate(null);
    setWastageRate(null);
    setModalVisible(true);
  };

  // Excel导入处理
  const handleImportExcel = async () => {
    try {
      const result = await DocumentPicker.getDocumentAsync({
        type: 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet',
      });

      if (result.canceled || !result.assets || result.assets.length === 0) return;

      const file = result.assets[0];
      if (!file) return;
      const formDataUpload = new FormData();
      // @ts-expect-error - React Native FormData accepts {uri, name, type} objects, not Blob
      formDataUpload.append('file', {
        uri: file.uri,
        type: file.mimeType || 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet',
        name: file.name || 'import.xlsx',
      });

      setImportLoading(true);
      const factoryId = user?.factoryUser?.factoryId || user?.factoryId || '';
      const response = await productionPlanApiClient.importFromExcel(factoryId, formDataUpload);

      if (response.success) {
        const importResult = response.data;
        appAlert(
          t('productionPlanMobile.importDone'),
          t('productionPlanMobile.importTotals', { total: importResult.totalCount, success: importResult.successCount, failure: importResult.failureCount }),
          [{ text: t('productionPlanMobile.confirm'), onPress: () => loadPlans() }]
        );
      } else {
        showNotice(t('productionPlanMobile.importFailed'), response.message || t('productionPlanMobile.invalidFile'));
      }
    } catch (error) {
      productionPlanLogger.error('Excel import failed', error);
      showNotice(t('productionPlanMobile.importFailed'), getErrorMsg(error) || t('productionPlanMobile.invalidFile'));
    } finally {
      setImportLoading(false);
    }
  };

  // AI对话创建生产计划
  const handleAIChatCreate = () => {
    navigation.dispatch(CommonActions.navigate('FAAITab', {
      screen: 'AIChat',
      params: { entityType: 'PRODUCTION_PLAN', initialMessage: t('productionPlanMobile.aiCreatePrompt', { lng: DEFAULT_LANGUAGE }) },
    }));
  };

  const handleSave = async () => {
    const isInventoryProduction = formData.planType === 'FROM_INVENTORY';
    const isCustomerInventory = isInventoryProduction
      && formData.inventoryOwnership === 'CUSTOMER_OWNED';
    if (!formData.productTypeId
      || (!isInventoryProduction && !formData.plannedQuantity)
      || ((!isInventoryProduction || isCustomerInventory) && !formData.customerId)) {
      showNotice(t('productionPlanMobile.hint'), t('productionPlan.validation.requiredFields'));
      return;
    }
    if (formData.plannedQuantity && parseFloat(formData.plannedQuantity) <= 0) {
      showNotice(t('productionPlanMobile.hint'), t('productionPlanMobile.positiveQuantity'));
      return;
    }

    // 验证批次选择（可选验证）
    if (estimatedUsage && selectedBatches.length > 0) {
      const totalSelected = selectedBatches.reduce((sum, b) => sum + b.allocatedQuantity, 0);
      if (totalSelected < estimatedUsage) {
        const shortage = estimatedUsage - totalSelected;
        const confirmed = await new Promise<boolean>(resolve => {
          appAlert(
            t('productionPlanMobile.batchShortage'),
            t('productionPlanMobile.shortageConfirm', { selected: totalSelected.toFixed(1), shortage: shortage.toFixed(1) }),
            [
              { text: t('productionPlanMobile.cancel'), onPress: () => resolve(false), style: 'cancel' },
              { text: t('productionPlanMobile.continueCreate'), onPress: () => resolve(true) },
            ]
          );
        });

        if (!confirmed) return;
      }
    }

    try {
      const response = await productionPlanApiClient.createProductionPlan({
        planType: formData.planType,
        sourceType: isInventoryProduction ? 'SAFETY_STOCK' : 'MANUAL',
        productTypeId: formData.productTypeId,
        customerId: (!isInventoryProduction || isCustomerInventory)
          ? formData.customerId
          : undefined,
        outputOwnership: isCustomerInventory ? 'CUSTOMER_OWNED' : 'COMPANY_OWNED',
        plannedQuantity: formData.plannedQuantity
          ? parseFloat(formData.plannedQuantity)
          : undefined,
        plannedDate: formData.plannedDate,
        expectedCompletionDate: formData.expectedCompletionDate,
        notes: formData.notes || undefined,
        suggestedProductionLineId: formData.suggestedProductionLineId || undefined,
        estimatedWorkers: formData.estimatedWorkers ? parseInt(formData.estimatedWorkers, 10) : undefined,
        assignedSupervisorId: formData.assignedSupervisorId ? parseInt(formData.assignedSupervisorId, 10) : undefined,
      });

      if (response.success) {
        showNotice(t('productionPlanMobile.success'), [t('productionPlanMobile.created'),
          ...(selectedBatches.length > 0 ? [t('productionPlanMobile.reserved', { countValue: selectedBatches.length })] : []),
        ].join('\n'));
        setModalVisible(false);
        loadPlans();
      }
    } catch (error) {
      productionPlanLogger.error('Production plan creation failed', error, {
        productTypeId: formData.productTypeId,
        customerId: formData.customerId,
        plannedQuantity: formData.plannedQuantity,
        selectedBatchCount: selectedBatches.length,
      });
      showNotice(t('productionPlanMobile.error'), getErrorMsg(error) || t('productionPlanMobile.createFailed'));
    }
  };

  const getStatusColor = (status: string) => {
    const s = status?.toLowerCase();
    switch (s) {
      case 'pending': return '#FFA726';
      case 'in_progress': return '#2196F3';
      case 'completed': return '#66BB6A';
      case 'shipped': return '#9C27B0';
      case 'cancelled': return '#EF5350';
      default: return '#999';
    }
  };

  const getStatusText = (status: string) => {
    const s = status?.toLowerCase();
    switch (s) {
      case 'pending': return t('productionPlan.status.pending');
      case 'in_progress': return t('productionPlan.status.inProgress');
      case 'completed': return t('productionPlan.status.completed');
      case 'shipped': return t('productionPlan.status.shipped');
      case 'cancelled': return t('productionPlan.status.cancelled');
      default: return t('productionPlan.status.unknown');
    }
  };

  const getPlanTypeText = (planType?: string) => {
    switch (planType) {
      case 'FUTURE': return t('productionPlan.planType.future');
      case 'FROM_INVENTORY': return t('productionPlan.planType.fromInventory');
      default: return t('productionPlan.planType.fromInventory');
    }
  };

  const getPlanTypeColor = (planType?: string) => {
    switch (planType) {
      case 'FUTURE': return '#9C27B0';
      case 'FROM_INVENTORY': return '#4CAF50';
      default: return '#4CAF50';
    }
  };

  // 后端已经按filterStatus筛选,不需要前端再次筛选
  const filteredPlans = plans;

  return (
    <View style={styles.container}>
      {/* Header */}
      <Appbar.Header>
        <Appbar.BackAction accessibilityLabel={t('productionPlanMobile.back')} onPress={() => navigation.goBack()} />
        <Appbar.Content title={t('productionPlan.title')} />
        {canCreatePlan && (
          <Appbar.Action
            icon="file-upload-outline"
            accessibilityLabel={t('productionPlanMobile.importExcel')}
            onPress={handleImportExcel}
            disabled={importLoading}
          />
        )}
        {canCreatePlan && (
          <Appbar.Action
            icon="robot-outline"
            accessibilityLabel={t('productionPlanMobile.createWithAi')}
            onPress={handleAIChatCreate}
          />
        )}
        <Appbar.Action icon="refresh" accessibilityLabel={t('productionPlanMobile.refresh')} onPress={loadPlans} />
      </Appbar.Header>

      {/* 导入进度提示 */}
      {importLoading && (
        <View style={styles.importBanner}>
          <ActivityIndicator size="small" color="#1976D2" />
          <Text style={styles.importBannerText}>{t('productionPlanMobile.importing')}</Text>
        </View>
      )}

      <ScrollView style={styles.content}>
        <Card style={styles.mobileBoundaryCard}>
          <Card.Content>
            <Text style={styles.mobileBoundaryTitle}>{t('productionPlanMobile.mobileTitle')}</Text>
            <Text style={styles.mobileBoundaryText}>
              {t('productionPlanMobile.mobileHint')}
            </Text>
          </Card.Content>
        </Card>

        {/* Filter */}
        <Card style={styles.filterCard}>
          <Card.Content style={styles.filterContent}>
            <View style={styles.filterOptions} accessibilityRole="radiogroup">
              {[
                { value: 'UNFINISHED', label: t('productionPlanMobile.unfinished') },
                { value: 'all', label: t('productionPlan.filter.all') },
                { value: 'pending', label: t('productionPlan.filter.pending') },
                { value: 'in_progress', label: t('productionPlan.filter.inProgress') },
                { value: 'completed', label: t('productionPlan.filter.completed') },
              ].map(({ value, label }) => {
                const selected = filterStatus === value;
                return (
                  <TouchableRipple
                    key={value}
                    accessibilityRole="radio"
                    accessibilityLabel={label}
                    aria-checked={selected}
                    onPress={() => setFilterStatus(value)}
                    style={[styles.filterOption, selected && styles.selectedFilterOption]}
                    borderless
                  >
                    <Text variant="labelLarge" style={selected && styles.selectedFilterLabel}>{label}</Text>
                  </TouchableRipple>
                );
              })}
            </View>
          </Card.Content>
        </Card>

        {/* Stats */}
        <Card style={styles.statsCard}>
          <Card.Content>
            <View style={styles.statsRow}>
              <View style={styles.statItem}>
                <Text style={styles.statValue}>{plans.length}</Text>
                <Text style={styles.statLabel}>{t('productionPlan.stats.totalPlans')}</Text>
              </View>
              <View style={styles.statItem}>
                <Text style={styles.statValue}>
                  {plans.filter(p => p.status?.toLowerCase() === 'in_progress').length}
                </Text>
                <Text style={styles.statLabel}>{t('productionPlan.stats.inProgress')}</Text>
              </View>
              <View style={styles.statItem}>
                <Text style={styles.statValue}>
                  {plans.filter(p => p.status?.toLowerCase() === 'completed').length}
                </Text>
                <Text style={styles.statLabel}>{t('productionPlan.stats.completed')}</Text>
              </View>
            </View>

          </Card.Content>
        </Card>

        {/* Plans List */}
        {loading ? (
          <View style={styles.loadingContainer}>
            <ActivityIndicator size="large" />
            <Text style={styles.loadingText}>{t('common.loading')}</Text>
          </View>
        ) : filteredPlans.length === 0 ? (
          <Card style={styles.emptyCard}>
            <Card.Content style={styles.emptyContent}>
              <List.Icon icon="clipboard-text-outline" color="#999" />
              <Text style={styles.emptyText}>{t('productionPlan.empty.noPlans')}</Text>
              {/*
                ⚠️ 2026-08-29 逐屏走查：这一句原来**无条件**显示「点击右下角「+」按钮创建」，
                而那个 FAB 是按 `canCreatePlan` 隐藏的 —— 没权限的角色看到的是
                「点击一个不存在的按钮」，而且与上面横幅「创建/调整/结单请使用 PC」直接打架。
                同一屏两句话互相矛盾，还都指不到能做的事。
              */}
              <Text style={styles.emptyHint}>
                {canCreatePlan
                  ? t('productionPlan.empty.hint')
                  : t('productionPlan.empty.hintNoPermission')}
              </Text>
            </Card.Content>
          </Card>
        ) : (
          filteredPlans.map((plan) => {
            const materialAdvisory = materialAdvisories[plan.id];

            return (
            <Card key={plan.id} style={styles.planCard}>
              <Card.Content>
                {/* Header */}
                <View style={styles.planHeader}>
                  <View style={styles.planTitleRow}>
                    <View style={styles.planTitleLeft}>
                      <Text style={styles.planNumber}>{plan.planNumber}</Text>
                      {/* 计划类型标签 */}
                      <Chip
                        mode="flat"
                        compact
                        style={[
                          styles.planTypeChip,
                          { backgroundColor: `${getPlanTypeColor(plan.planType)}15` },
                        ]}
                        textStyle={{ color: getPlanTypeColor(plan.planType), fontSize: 10 }}
                      >
                        {getPlanTypeText(plan.planType)}
                      </Chip>
                    </View>
                    <View style={styles.planTitleRight}>
                      {/* 转换率配置状态 */}
                      <Chip
                        mode="flat"
                        compact
                        icon={plan.conversionRateConfigured ? 'check-circle' : 'alert-circle'}
                        style={[
                          styles.conversionChip,
                          { backgroundColor: plan.conversionRateConfigured ? '#E8F5E920' : '#FFF3E020' },
                        ]}
                        textStyle={{
                          color: plan.conversionRateConfigured ? '#4CAF50' : '#FF9800',
                          fontSize: 11,
                        }}
                      >
                        {plan.conversionRateConfigured
                          ? `${((plan.conversionRate ?? 0) * 100).toFixed(0)}%`
                          : t('productionPlanMobile.unconfigured')}
                      </Chip>
                      {/* 状态标签 */}
                      <Chip
                        mode="flat"
                        compact
                        style={[
                          styles.statusChip,
                          { backgroundColor: `${getStatusColor(plan.status)}20` },
                        ]}
                        textStyle={{ color: getStatusColor(plan.status) }}
                      >
                        {getStatusText(plan.status)}
                      </Chip>
                    </View>
                  </View>
                </View>

                <Divider style={styles.divider} />

                {/* Product & Merchant */}
                <View style={styles.planInfo}>
                  <View style={styles.infoRow}>
                    <List.Icon icon="package-variant" style={styles.icon} />
                    <View style={styles.infoContent}>
                      <Text style={styles.infoLabel}>{t('productionPlanMobile.product')}</Text>
                      <Text style={styles.infoValue}>
                        {plan.productName || plan.productType?.name || plan.productTypeId}
                      </Text>
                    </View>
                  </View>

                  <View style={styles.infoRow}>
                    <List.Icon icon="store" style={styles.icon} />
                    <View style={styles.infoContent}>
                      <Text style={styles.infoLabel}>{t('productionPlanMobile.customer')}</Text>
                      <Text style={styles.infoValue}>
                        {plan.sourceCustomerName || plan.customerName || plan.customer?.name || t('productionPlanMobile.noCustomer')}
                      </Text>
                    </View>
                  </View>

                  <View style={styles.infoRow}>
                    <List.Icon icon="calendar" style={styles.icon} />
                    <View style={styles.infoContent}>
                      <Text style={styles.infoLabel}>{t('productionPlanMobile.createdDate')}</Text>
                      <Text style={styles.infoValue}>
                        {plan.createdAt ? plan.createdAt.split('T')[0] : '-'}
                      </Text>
                    </View>
                  </View>

                  {plan.expectedCompletionDate && (
                    <View style={styles.infoRow}>
                      <List.Icon icon="calendar-check" style={styles.icon} />
                      <View style={styles.infoContent}>
                        <Text style={styles.infoLabel}>{t('productionPlanMobile.expectedEnd')}</Text>
                        <Text style={[styles.infoValue, { color: '#4CAF50' }]}>
                          {plan.expectedCompletionDate}
                        </Text>
                      </View>
                    </View>
                  )}
                </View>

                <Divider style={styles.divider} />

                {/* Quantities */}
                <View style={styles.quantitiesRow}>
                  <View style={styles.quantityItem}>
                    <Text style={styles.quantityLabel}>{t('productionPlanMobile.plannedQuantity')}</Text>
                    <Text style={styles.quantityValue}>
                      {plan.plannedQuantity}kg
                    </Text>
                  </View>

                  {plan.estimatedMaterialUsage && (
                    <View style={styles.quantityItem}>
                      <Text style={styles.quantityLabel}>{t('productionPlanMobile.estimatedMaterial')}</Text>
                      <Text style={styles.quantityValue}>
                        {plan.estimatedMaterialUsage}kg
                      </Text>
                    </View>
                  )}

                  {plan.actualQuantity && (
                    <View style={styles.quantityItem}>
                      <Text style={styles.quantityLabel}>{t('productionPlanMobile.actualQuantity')}</Text>
                      <Text style={[styles.quantityValue, { color: '#4CAF50' }]}>
                        {plan.actualQuantity}kg
                      </Text>
                    </View>
                  )}
                </View>

                {/* 未来计划匹配进度 */}
                {plan.planType === 'FUTURE' && plan.status?.toLowerCase() === 'pending' && (
                  <Card style={styles.matchingProgressCard}>
                    <Card.Content>
                      <View style={styles.matchingProgressHeader}>
                        <List.Icon
                          icon={plan.isFullyMatched ? 'check-circle' : 'clock-outline'}
                          color={plan.isFullyMatched ? '#4CAF50' : '#9C27B0'}
                        />
                        <Text style={[
                          styles.matchingProgressTitle,
                          { color: plan.isFullyMatched ? '#4CAF50' : '#9C27B0' }
                        ]}>
                          {plan.isFullyMatched ? t('productionPlanMobile.materialMatched') : t('productionPlanMobile.awaitingMaterial')}
                        </Text>
                      </View>
                      <View style={styles.matchingProgressBar}>
                        <View
                          style={[
                            styles.matchingProgressFill,
                            { width: `${plan.matchingProgress ?? 0}%` }
                          ]}
                        />
                      </View>
                      <View style={styles.matchingProgressDetails}>
                        <Text style={styles.matchingProgressText}>
                          {t('productionPlanMobile.allocated', { allocated: plan.allocatedQuantity ?? 0, planned: plan.plannedQuantity })}
                        </Text>
                        <Text style={[
                          styles.matchingProgressPercent,
                          { color: plan.isFullyMatched ? '#4CAF50' : '#9C27B0' }
                        ]}>
                          {plan.matchingProgress ?? 0}%
                        </Text>
                      </View>
                    </Card.Content>
                  </Card>
                )}

                {materialAdvisory && (
                  <Card style={[
                    styles.matchingProgressCard,
                    materialAdvisory.hasWarning && styles.materialWarningCard,
                  ]}>
                    <Card.Content>
                      <View style={styles.matchingProgressHeader}>
                        <List.Icon
                          icon={materialAdvisory.hasWarning ? 'alert-circle' : 'check-circle'}
                          color={materialAdvisory.hasWarning ? '#F44336' : '#4CAF50'}
                        />
                        <Text style={[
                          styles.matchingProgressTitle,
                          { color: materialAdvisory.hasWarning ? '#F44336' : '#4CAF50' },
                        ]}>
                          {t(materialAdvisory.hasWarning ? 'productionPlanMobile.materialWarning' : 'productionPlanMobile.materialReference')}
                        </Text>
                      </View>
                      <Text style={styles.batchWarningHint}>
                        {materialAdvisory.message}
                      </Text>
                    </Card.Content>
                  </Card>
                )}

                {!isReadOnly && plan.status?.toLowerCase() === 'completed' && (
                  <Card style={styles.completedGuidanceCard} testID={`plan-completed-guidance-${plan.id}`}>
                    <Card.Content>
                      <Text style={styles.completedGuidanceTitle}>{t('productionPlanMobile.completed')}</Text>
                      <Text style={styles.completedGuidanceText}>
                        {t('productionPlanMobile.dispatchHint')}
                      </Text>
                    </Card.Content>
                  </Card>
                )}

                {/* 平台管理员只读提示 */}
                {isReadOnly && (
                  <Card style={styles.readOnlyCard}>
                    <Card.Content>
                      <Text style={styles.readOnlyText}>
                        {t('productionPlanMobile.adminReadOnly')}
                      </Text>
                    </Card.Content>
                  </Card>
                )}
              </Card.Content>
            </Card>
          );
          })
        )}

        <View style={styles.bottomPadding} />
      </ScrollView>

      {/* Create Modal */}
      <Portal>
        <Modal
          visible={modalVisible}
          onDismiss={() => setModalVisible(false)}
          contentContainerStyle={styles.modalContent}
        >
          <ScrollView>
            <Text style={styles.modalTitle}>{t('productionPlanMobile.create')}</Text>

            {/* 计划类型选择 */}
            <View style={styles.planTypeSection}>
              <Text style={styles.sectionLabel}>{t('productionPlanMobile.type')}</Text>
              <SegmentedButtons
                value={formData.planType}
                onValueChange={(value) =>
                  setFormData({ ...formData, planType: value as 'FUTURE' | 'FROM_INVENTORY' })
                }
                buttons={[
                  {
                    value: 'FROM_INVENTORY',
                    label: t('productionPlanMobile.inventoryBased'),
                    icon: 'package-variant-closed',
                  },
                  {
                    value: 'FUTURE',
                    label: t('productionPlanMobile.future'),
                    icon: 'calendar-clock',
                  },
                ]}
                style={styles.planTypeButtons}
              />
              <Text style={styles.planTypeHint}>
                {formData.planType === 'FROM_INVENTORY'
                  ? t('productionPlanMobile.inventoryBasedHint')
                  : t('productionPlanMobile.futureHint')}
              </Text>
            </View>

            {formData.planType === 'FROM_INVENTORY' && (
              <View style={styles.planTypeSection}>
                <Text style={styles.sectionLabel}>{t('productionPlanMobile.ownership')}</Text>
                <SegmentedButtons
                  value={formData.inventoryOwnership}
                  onValueChange={(value) => setFormData({
                    ...formData,
                    inventoryOwnership: value as 'COMPANY_OWNED' | 'CUSTOMER_OWNED',
                    customerId: value === 'COMPANY_OWNED' ? '' : formData.customerId,
                    customerName: value === 'COMPANY_OWNED' ? '' : formData.customerName,
                  })}
                  buttons={[
                    { value: 'COMPANY_OWNED', label: t('productionPlanMobile.companyOwned'), icon: 'warehouse' },
                    { value: 'CUSTOMER_OWNED', label: t('productionPlanMobile.customerOwned'), icon: 'account-lock' },
                  ]}
                  style={styles.planTypeButtons}
                />
                <Text style={styles.planTypeHint}>
                  {formData.inventoryOwnership === 'CUSTOMER_OWNED'
                    ? t('productionPlanMobile.customerOwnedHint')
                    : t('productionPlanMobile.companyOwnedHint')}
                </Text>
              </View>
            )}

            {/* 产品类型选择 */}
            <ProductTypeSelector
              value={formData.productTypeName}
              onSelect={(id, name, code) => {
                setFormData({
                  ...formData,
                  productTypeId: id,
                  productTypeName: name,
                  productTypeCode: code,
                });
              }}
              label={t('productionPlanMobile.sku')}
              placeholder={t('productionPlanMobile.chooseSku')}
            />

            {/* Planned Quantity */}
            <TextInput
              label={formData.planType === 'FROM_INVENTORY' ? t('productionPlanMobile.optionalQuantity') : t('productionPlanMobile.requiredQuantity')}
              value={formData.plannedQuantity}
              onChangeText={(text) => setFormData({ ...formData, plannedQuantity: text })}
              mode="outlined"
              style={styles.input}
              keyboardType="decimal-pad"
              placeholder={t('productionPlanMobile.quantityExample')}
            />

            {/* Date Fields —— 2026-08-26 改成滚轮选, 不再手打
                (editable={false} + 外层 TouchableOpacity + 内层 pointerEvents="none") */}
            <View style={styles.dateRow}>
              <View style={styles.dateField}>
                <TouchableOpacity
                  onPress={() => setDatePickerField('plannedDate')}
                  accessibilityRole="button"
                  accessibilityLabel={t('productionPlanMobile.chooseDate')}
                  testID="plan-planned-date-picker"
                >
                  <View pointerEvents="none">
                    <TextInput
                      label={t('productionPlanMobile.date')}
                      value={formData.plannedDate}
                      mode="outlined"
                      editable={false}
                      style={styles.dateInput}
                      right={<TextInput.Icon icon="calendar" />}
                    />
                  </View>
                </TouchableOpacity>
              </View>
              <View style={styles.dateField}>
                <TouchableOpacity
                  onPress={() => setDatePickerField('expectedCompletionDate')}
                  accessibilityRole="button"
                  accessibilityLabel={t('productionPlanMobile.chooseEndDate')}
                  testID="plan-expected-completion-date-picker"
                >
                  <View pointerEvents="none">
                    <TextInput
                      label={t('productionPlanMobile.expectedEnd')}
                      value={formData.expectedCompletionDate}
                      mode="outlined"
                      editable={false}
                      style={styles.dateInput}
                      right={<TextInput.Icon icon="calendar-check" />}
                    />
                  </View>
                </TouchableOpacity>
              </View>
            </View>
            <Text style={styles.dateHint}>
              {t('productionPlanMobile.endDateHint')}
            </Text>

            {/* Estimated Material Usage */}
            {estimatedUsage !== null && (
              <Card style={styles.estimateCard}>
                <Card.Content>
                  <View style={styles.estimateRow}>
                    <List.Icon icon="calculator" color="#FF9800" />
                    <View style={styles.estimateContent}>
                      <Text style={styles.estimateLabel}>{t('productionPlanMobile.estimatedUsage')}</Text>
                      <Text style={styles.estimateValue}>
                        {t('productionPlanMobile.approxQuantity', { quantity: estimatedUsage.toFixed(1) })}
                      </Text>
                    </View>
                  </View>
                </Card.Content>
              </Card>
            )}

            {/* Available Stock Display */}
            {availableStock.length > 0 && (
              <Card style={styles.stockCard}>
                <Card.Content>
                  <Text style={styles.stockTitle}>{t('productionPlanMobile.availableStock')}</Text>
                  {availableStock.map((stock, index) => (
                    <View key={index} style={styles.stockRow}>
                      <Text style={styles.stockCategory}>{stock.category}</Text>
                      <Text style={styles.stockValue}>
                        {t('productionPlanMobile.availableBatchCount', { quantity: stock.available, batches: stock.batchCount })}
                      </Text>
                    </View>
                  ))}
                </Card.Content>
              </Card>
            )}

            {/* 公司库存生产不绑定客户；未来计划沿用原有目标客户字段。 */}
            {(formData.planType !== 'FROM_INVENTORY'
              || formData.inventoryOwnership === 'CUSTOMER_OWNED') && (
              <CustomerSelector
                value={formData.customerName}
                onSelect={(id, name) => {
                  setFormData({
                    ...formData,
                    customerId: id,
                    customerName: name,
                  });
                }}
                label={formData.planType === 'FROM_INVENTORY' ? t('productionPlanMobile.ownerCustomer') : t('productionPlanMobile.targetCustomer')}
                placeholder={t('productionPlanMobile.chooseCustomer')}
              />
            )}

            {/* AI建议字段: 生产线 / 预估工人数 / 主管 */}
            <Card style={styles.aiSuggestionCard}>
              <Card.Content>
                <Text style={styles.aiSuggestionTitle}>{t('productionPlanMobile.arrangement')}</Text>

                <TextInput
                  label={t('productionPlanMobile.lineId')}
                  value={formData.suggestedProductionLineId}
                  onChangeText={(text) => setFormData({ ...formData, suggestedProductionLineId: text })}
                  mode="outlined"
                  style={styles.input}
                  placeholder={t('productionPlanMobile.lineExample')}
                />

                <TextInput
                  label={t('productionPlanMobile.headcount')}
                  value={formData.estimatedWorkers}
                  onChangeText={(text) => setFormData({ ...formData, estimatedWorkers: text })}
                  mode="outlined"
                  style={styles.input}
                  keyboardType="number-pad"
                  placeholder={t('productionPlanMobile.headcountExample')}
                />

                <TextInput
                  label={t('productionPlanMobile.supervisorId')}
                  value={formData.assignedSupervisorId}
                  onChangeText={(text) => setFormData({ ...formData, assignedSupervisorId: text })}
                  mode="outlined"
                  style={styles.input}
                  keyboardType="number-pad"
                  placeholder={t('productionPlanMobile.supervisorExample')}
                />
              </Card.Content>
            </Card>

            {/* 原材料批次区域 - 仅基于库存类型显示 */}
            {formData.planType === 'FROM_INVENTORY'
              && formData.inventoryOwnership === 'COMPANY_OWNED' ? (
            <Card style={styles.batchSectionCard}>
              <Card.Content>
                <Text style={styles.batchSectionTitle}>{t('productionPlanMobile.materialBatches')}</Text>

                {/* 状态1: 加载中 */}
                {stockLoading && (
                  <View style={styles.batchStatusRow}>
                    <ActivityIndicator size="small" color="#1976D2" />
                    <Text style={styles.batchStatusText}>{t('productionPlanMobile.loadingStock')}</Text>
                  </View>
                )}

                {/* 状态2: 加载错误 */}
                {!stockLoading && stockError && (
                  <View style={styles.batchStatusRow}>
                    <List.Icon icon="alert-circle" color="#F44336" />
                    <Text style={styles.batchErrorText}>{stockError}</Text>
                  </View>
                )}

                {/* 状态3: 未选择产品 */}
                {!stockLoading && !stockError && !formData.productTypeId && (
                  <View style={styles.batchStatusRow}>
                    <List.Icon icon="information-outline" color="#9E9E9E" />
                    <Text style={styles.batchHintText}>{t('productionPlanMobile.chooseProductFirst')}</Text>
                  </View>
                )}

                {/* 状态4: 未配置转换率 */}
                {!stockLoading && !stockError && formData.productTypeId && !materialTypeId && (
                  <View style={styles.batchWarningContainer}>
                    <View style={styles.batchWarningRow}>
                      <List.Icon icon="alert-circle-outline" color="#FF9800" />
                      <View style={styles.batchWarningTextContainer}>
                        <Text style={styles.batchWarningTitle}>{t('productionPlanMobile.missingConversion')}</Text>
                        <Text style={styles.batchWarningHint}>
                          {t('productionPlanMobile.conversionHint')}
                        </Text>
                      </View>
                    </View>
                    <Button
                      mode="contained"
                      compact
                      onPress={() => {
                        setModalVisible(false);
                        navigation.dispatch(
                          CommonActions.navigate({
                            name: 'Main',
                            params: {
                              screen: 'ManagementTab',
                              params: {
                                screen: 'ConversionRate',
                              },
                            },
                          })
                        );
                      }}
                      style={styles.configButton}
                    >
                      {t('productionPlanMobile.configure')}
                    </Button>
                  </View>
                )}

                {/* 状态5: 无可用库存 */}
                {!stockLoading && !stockError && materialTypeId && availableBatches.length === 0 && (
                  <View style={styles.batchWarningRow}>
                    <List.Icon icon="alert" color="#F44336" />
                    <View>
                      <Text style={styles.batchWarningTitle}>
                        {t('productionPlanMobile.outOfStock', { material: materialTypeName })}
                      </Text>
                      <Text style={styles.batchWarningHint}>
                        {t('productionPlanMobile.receiveFirst', { material: materialTypeName })}
                      </Text>
                    </View>
                  </View>
                )}

                {/* 状态6: 等待输入计划产量 */}
                {!stockLoading && !stockError && materialTypeId && availableBatches.length > 0 && !estimatedUsage && (
                  <View style={styles.batchStatusRow}>
                    <List.Icon icon="calculator-variant-outline" color="#1976D2" />
                    <Text style={styles.batchHintText}>{t('productionPlanMobile.enterQuantity')}</Text>
                  </View>
                )}

                {/* 状态7: 显示批次选择器 */}
                {!stockLoading && !stockError && materialTypeId && availableBatches.length > 0 && estimatedUsage && estimatedUsage > 0 && (
                  <MaterialBatchSelector
                    availableBatches={availableBatches}
                    requiredQuantity={estimatedUsage}
                    selectedBatches={selectedBatches}
                    onSelect={setSelectedBatches}
                    mode="fifo"
                  />
                )}
              </Card.Content>
            </Card>
            ) : formData.planType === 'FROM_INVENTORY' ? (
              <Card style={styles.batchSectionCard}>
                <Card.Content>
                  <Text style={styles.batchSectionTitle}>{t('productionPlanMobile.customerMaterial')}</Text>
                  <Text style={styles.planTypeHint}>
                    {t('productionPlanMobile.customerMaterialHint')}
                  </Text>
                </Card.Content>
              </Card>
            ) : (
              /* 未来计划类型 - 显示自动匹配说明 */
              <Card style={styles.futurePlanInfoCard}>
                <Card.Content>
                  <View style={styles.futurePlanInfoRow}>
                    <List.Icon icon="calendar-clock" color="#9C27B0" />
                    <View style={styles.futurePlanInfoContent}>
                      <Text style={styles.futurePlanInfoTitle}>{t('productionPlanMobile.autoMatchTitle')}</Text>
                      <Text style={styles.futurePlanInfoText}>
                        {t('productionPlanMobile.autoMatchHint')}
                      </Text>
                    </View>
                  </View>
                </Card.Content>
              </Card>
            )}

            {/* Notes */}
            <TextInput
              label={t('productionPlanMobile.notes')}
              value={formData.notes}
              onChangeText={(text) => setFormData({ ...formData, notes: text })}
              mode="outlined"
              style={styles.input}
              multiline
              numberOfLines={3}
              placeholder={t('productionPlanMobile.notesPlaceholder')}
            />

            <View style={styles.modalActions}>
              <Button
                mode="outlined"
                onPress={() => setModalVisible(false)}
                style={styles.modalButton}
              >
                {t('productionPlanMobile.cancel')}
              </Button>
              <Button
                mode="contained"
                onPress={handleSave}
                style={styles.modalButton}
              >
                {t('productionPlanMobile.createButton')}
              </Button>
            </View>
          </ScrollView>
        </Modal>
      </Portal>

      {/* FAB - 只有管理员可以创建 */}
      {canCreatePlan && (
        <FAB
          icon="plus"
          style={styles.fab}
          onPress={handleAdd}
          label={t('productionPlanMobile.create')}
        />
      )}

      {/* 只读模式提示 */}
      {isReadOnly && (
        <Card style={[styles.fab, styles.readOnlyFab]}>
          <Card.Content style={styles.readOnlyFabContent}>
            <Text style={styles.readOnlyFabText}>{t('productionPlanMobile.readOnly')}</Text>
          </Card.Content>
        </Card>
      )}

      {/* 日期滚轮 —— 整屏只有这一个实例, 靠 datePickerField 知道在选哪一个字段。
          用户要的是滚轮, 所以两端都显式 display="spinner"(Android 默认是日历不是滚轮)。
          它挂在创建 Modal 的 Portal 之后 —— Portal 按挂载顺序叠, 所以会盖在表单上面。 */}
      {datePickerField !== null && (Platform.OS === 'ios' ? (
        <Portal>
          <Dialog visible onDismiss={() => setDatePickerField(null)}>
            <Dialog.Title>
              {datePickerField === 'plannedDate' ? t('productionPlanMobile.chooseDate') : t('productionPlanMobile.chooseEndDate')}
            </Dialog.Title>
            <Dialog.Content>
              <DateTimePicker
                value={pickerInitialDate}
                mode="date"
                display="spinner"
                onChange={(_event, date) => {
                  if (date) commitPickedDate(date);
                }}
              />
            </Dialog.Content>
            <Dialog.Actions>
              <Button onPress={() => setDatePickerField(null)}>{t('productionPlanMobile.done')}</Button>
            </Dialog.Actions>
          </Dialog>
        </Portal>
      ) : (
        <DateTimePicker
          value={pickerInitialDate}
          mode="date"
          display="spinner"
          onChange={(event, date) => {
            // Android 是模态: 无论确定还是取消都要收起, 否则下次点不开
            setDatePickerField(null);
            if (event.type === 'set' && date) commitPickedDate(date);
          }}
        />
      ))}
    </View>
  );
}

const styles = StyleSheet.create({
  container: {
    flex: 1,
    backgroundColor: '#f5f5f5',
  },
  content: {
    flex: 1,
  },
  loadingContainer: {
    padding: 40,
    alignItems: 'center',
  },
  loadingText: {
    marginTop: 16,
    color: '#666',
  },
  filterOptions: { flexDirection: 'row', flexWrap: 'wrap', gap: 8 },
  filterContent: { paddingHorizontal: 12 },
  filterOption: {
    alignItems: 'center',
    justifyContent: 'center',
    minHeight: 44,
    minWidth: 44,
    maxWidth: '100%',
    paddingHorizontal: 6,
    borderWidth: 1,
    borderColor: '#79747E',
    borderRadius: 12,
  },
  selectedFilterOption: { backgroundColor: '#E3F2FD', borderColor: '#1976D2' },
  selectedFilterLabel: { color: '#0D47A1' },
  filterCard: {
    margin: 16,
    marginBottom: 8,
  },
  mobileBoundaryCard: {
    marginHorizontal: 16,
    marginTop: 12,
    backgroundColor: '#E3F2FD',
  },
  mobileBoundaryTitle: {
    color: '#0D47A1',
    fontWeight: '700',
    marginBottom: 4,
  },
  mobileBoundaryText: {
    color: '#174A7A',
    lineHeight: 20,
  },
  statsCard: {
    margin: 16,
    marginBottom: 8,
  },
  statsRow: {
    flexDirection: 'row',
    justifyContent: 'space-around',
  },
  statItem: {
    alignItems: 'center',
  },
  statValue: {
    fontSize: 24,
    fontWeight: 'bold',
    color: '#2196F3',
  },
  statLabel: {
    fontSize: 12,
    color: '#666',
    marginTop: 4,
  },
  emptyCard: {
    margin: 16,
  },
  emptyContent: {
    alignItems: 'center',
    padding: 40,
  },
  emptyText: {
    fontSize: 16,
    color: '#999',
    marginTop: 8,
  },
  emptyHint: {
    fontSize: 14,
    color: '#bbb',
    marginTop: 8,
  },
  planCard: {
    margin: 16,
    marginBottom: 8,
  },
  planHeader: {
    marginBottom: 12,
  },
  planTitleRow: {
    flexDirection: 'row',
    justifyContent: 'space-between',
    alignItems: 'flex-start',
  },
  planTitleLeft: {
    flexDirection: 'column',
    gap: 4,
    flex: 1,
  },
  planTitleRight: {
    flexDirection: 'column',
    alignItems: 'flex-end',
    gap: 4,
  },
  planNumber: {
    fontSize: 16,
    fontWeight: 'bold',
  },
  planTypeChip: {
    height: 24,
    alignSelf: 'flex-start',
    flexShrink: 0,
    minWidth: 90,
  },
  conversionChip: {
    height: 26,
    minWidth: 70,
    flexShrink: 0,
  },
  statusChip: {
    height: 28,
    minWidth: 80,
  },
  divider: {
    marginVertical: 12,
  },
  planInfo: {
    marginBottom: 12,
  },
  infoRow: {
    flexDirection: 'row',
    alignItems: 'center',
    marginBottom: 8,
    minHeight: 40,
  },
  icon: {
    margin: 0,
    marginRight: 4,
    width: 32,
  },
  infoContent: {
    flex: 1,
  },
  infoLabel: {
    fontSize: 12,
    color: '#999',
  },
  infoValue: {
    fontSize: 15,
    color: '#333',
    fontWeight: '500',
  },
  quantitiesRow: {
    flexDirection: 'row',
    justifyContent: 'space-around',
    marginBottom: 16,
  },
  quantityItem: {
    alignItems: 'center',
  },
  quantityLabel: {
    fontSize: 12,
    color: '#999',
    marginBottom: 4,
  },
  quantityValue: {
    fontSize: 18,
    fontWeight: 'bold',
    color: '#2196F3',
  },
  actionButton: {
    marginTop: 8,
  },
  completedGuidanceCard: {
    marginTop: 8,
    backgroundColor: '#E8F5E9',
  },
  completedGuidanceTitle: {
    color: '#1B5E20',
    fontWeight: '700',
    marginBottom: 4,
  },
  completedGuidanceText: {
    color: '#2E7D32',
    lineHeight: 20,
  },
  actionRow: {
    flexDirection: 'row',
    gap: 8,
    marginTop: 8,
  },
  smallActionButton: {
    flex: 1,
  },
  fab: {
    position: 'absolute',
    margin: 16,
    right: 0,
    bottom: 0,
  },
  modalContent: {
    backgroundColor: 'white',
    padding: 20,
    margin: 20,
    borderRadius: 8,
    maxHeight: '90%',
  },
  modalTitle: {
    fontSize: 20,
    fontWeight: 'bold',
    marginBottom: 20,
  },
  pickerContainer: {
    marginBottom: 16,
  },
  pickerLabel: {
    fontSize: 14,
    color: '#666',
    marginBottom: 8,
  },
  pickerWrapper: {
    borderWidth: 1,
    borderColor: '#ccc',
    borderRadius: 4,
  },
  picker: {
    height: 50,
  },
  input: {
    marginBottom: 16,
  },
  estimateCard: {
    marginBottom: 16,
    backgroundColor: '#FFF3E0',
  },
  estimateRow: {
    flexDirection: 'row',
    alignItems: 'center',
  },
  estimateContent: {
    flex: 1,
    marginLeft: -8,
  },
  estimateLabel: {
    fontSize: 12,
    color: '#E65100',
  },
  estimateValue: {
    fontSize: 20,
    fontWeight: 'bold',
    color: '#FF9800',
    marginTop: 4,
  },
  stockCard: {
    marginBottom: 16,
    backgroundColor: '#E8F5E9',
  },
  stockTitle: {
    fontSize: 14,
    fontWeight: 'bold',
    marginBottom: 12,
    color: '#2E7D32',
  },
  stockRow: {
    flexDirection: 'row',
    justifyContent: 'space-between',
    marginBottom: 4,
  },
  stockCategory: {
    fontSize: 14,
    color: '#666',
  },
  stockValue: {
    fontSize: 14,
    fontWeight: '600',
    color: '#4CAF50',
  },
  modalActions: {
    flexDirection: 'row',
    justifyContent: 'flex-end',
    gap: 12,
    marginTop: 8,
  },
  modalButton: {
    minWidth: 100,
  },
  bottomPadding: {
    height: 80,
  },
  readOnlyCard: {
    marginTop: 12,
    backgroundColor: '#FFF3E0',
  },
  readOnlyText: {
    fontSize: 13,
    color: '#E65100',
    textAlign: 'center',
  },
  readOnlyFab: {
    backgroundColor: '#FFE0B2',
    borderRadius: 28,
    paddingVertical: 8,
    paddingHorizontal: 16,
  },
  readOnlyFabContent: {
    paddingVertical: 0,
    paddingHorizontal: 0,
  },
  readOnlyFabText: {
    fontSize: 14,
    color: '#E65100',
    fontWeight: 'bold',
  },
  batchSelectorPlaceholder: {
    marginVertical: 12,
    backgroundColor: '#FFF8E1',
    borderLeftWidth: 4,
    borderLeftColor: '#FFA000',
  },
  placeholderContent: {
    flexDirection: 'row',
    alignItems: 'flex-start',
  },
  placeholderText: {
    flex: 1,
    marginLeft: 8,
  },
  placeholderTitle: {
    color: '#E65100',
    fontWeight: '600',
    marginBottom: 4,
  },
  placeholderHint: {
    color: '#F57C00',
    marginTop: 2,
  },
  warningCard: {
    marginVertical: 12,
    backgroundColor: '#FFF3E0',
    borderLeftWidth: 4,
    borderLeftColor: '#FF9800',
  },
  warningContent: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: 12,
  },
  warningTitle: {
    color: '#E65100',
    fontWeight: '600',
    marginBottom: 4,
  },
  warningHint: {
    color: '#F57C00',
  },
  warningTextContainer: {
    flex: 1,
  },
  configButton: {
    backgroundColor: '#FF9800',
  },
  // 批次区域样式
  batchSectionCard: {
    marginVertical: 12,
    backgroundColor: '#FAFAFA',
    borderWidth: 1,
    borderColor: '#E0E0E0',
  },
  batchSectionTitle: {
    fontSize: 16,
    fontWeight: '600',
    color: '#333',
    marginBottom: 12,
  },
  batchStatusRow: {
    flexDirection: 'row',
    alignItems: 'center',
    paddingVertical: 12,
    gap: 8,
  },
  batchStatusText: {
    fontSize: 14,
    color: '#1976D2',
  },
  batchErrorText: {
    fontSize: 14,
    color: '#F44336',
    flex: 1,
  },
  batchHintText: {
    fontSize: 14,
    color: '#757575',
  },
  batchWarningContainer: {
    paddingVertical: 8,
  },
  batchWarningRow: {
    flexDirection: 'row',
    alignItems: 'flex-start',
    gap: 8,
    marginBottom: 8,
  },
  batchWarningTextContainer: {
    flex: 1,
  },
  batchWarningTitle: {
    fontSize: 14,
    fontWeight: '600',
    color: '#E65100',
    marginBottom: 4,
  },
  batchWarningHint: {
    fontSize: 13,
    color: '#F57C00',
  },
  // 计划类型选择样式
  planTypeSection: {
    marginBottom: 20,
    backgroundColor: '#F5F5F5',
    padding: 16,
    borderRadius: 8,
  },
  sectionLabel: {
    fontSize: 14,
    fontWeight: '600',
    color: '#333',
    marginBottom: 12,
  },
  planTypeButtons: {
    marginBottom: 8,
  },
  planTypeHint: {
    fontSize: 12,
    color: '#666',
    textAlign: 'center',
    marginTop: 8,
    fontStyle: 'italic',
  },
  // 日期字段样式
  dateRow: {
    flexDirection: 'row',
    gap: 12,
    marginBottom: 4,
  },
  dateField: {
    flex: 1,
  },
  dateInput: {
    fontSize: 14,
  },
  dateHint: {
    fontSize: 12,
    color: '#888',
    marginBottom: 16,
    paddingHorizontal: 4,
  },
  // 未来计划信息卡片样式
  futurePlanInfoCard: {
    marginVertical: 12,
    backgroundColor: '#F3E5F5',
    borderWidth: 1,
    borderColor: '#CE93D8',
  },
  futurePlanInfoRow: {
    flexDirection: 'row',
    alignItems: 'flex-start',
  },
  futurePlanInfoContent: {
    flex: 1,
    marginLeft: 8,
  },
  futurePlanInfoTitle: {
    fontSize: 14,
    fontWeight: '600',
    color: '#7B1FA2',
    marginBottom: 4,
  },
  futurePlanInfoText: {
    fontSize: 13,
    color: '#9C27B0',
    lineHeight: 18,
  },
  // 导入进度提示条
  importBanner: {
    flexDirection: 'row',
    alignItems: 'center',
    backgroundColor: '#E3F2FD',
    paddingHorizontal: 16,
    paddingVertical: 10,
    gap: 10,
  },
  importBannerText: {
    fontSize: 14,
    color: '#1976D2',
  },
  // AI建议字段卡片
  aiSuggestionCard: {
    marginVertical: 12,
    backgroundColor: '#F3E5F5',
    borderWidth: 1,
    borderColor: '#CE93D8',
  },
  aiSuggestionTitle: {
    fontSize: 14,
    fontWeight: '600',
    color: '#7B1FA2',
    marginBottom: 12,
  },
  // 匹配进度卡片样式
  matchingProgressCard: {
    marginTop: 12,
    backgroundColor: '#F3E5F5',
    borderWidth: 1,
    borderColor: '#CE93D8',
  },
  materialWarningCard: {
    backgroundColor: '#FFEBEE',
    borderColor: '#EF9A9A',
  },
  matchingProgressHeader: {
    flexDirection: 'row',
    alignItems: 'center',
    marginBottom: 8,
  },
  matchingProgressTitle: {
    fontSize: 14,
    fontWeight: '600',
    marginLeft: 4,
  },
  matchingProgressBar: {
    height: 8,
    backgroundColor: '#E1BEE7',
    borderRadius: 4,
    overflow: 'hidden',
    marginBottom: 8,
  },
  matchingProgressFill: {
    height: '100%',
    backgroundColor: '#9C27B0',
    borderRadius: 4,
  },
  matchingProgressDetails: {
    flexDirection: 'row',
    justifyContent: 'space-between',
    alignItems: 'center',
  },
  matchingProgressText: {
    fontSize: 12,
    color: '#666',
  },
  matchingProgressPercent: {
    fontSize: 16,
    fontWeight: 'bold',
  },
});
