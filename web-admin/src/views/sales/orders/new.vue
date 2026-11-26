<script setup lang="ts">
import OrderQuantityField from '@/views/procurement/orders/OrderQuantityField.vue';
import { confirmPastDelivery, quantityIsValid } from '@/views/procurement/orders/orderEntryValidation';
import { defaultFinishedWarehouse, isGramSalesUnit, salesTaxRateIsValid } from './salesOrderEntryFields';
import { useT } from '@/i18n-pilot/useT';
import { computed, nextTick, onMounted, ref } from 'vue';
import { useRoute, useRouter } from 'vue-router';
import { ElMessage, ElMessageBox } from 'element-plus';
import { pickPrefilled, readReadinessPrefill } from '@/views/factory-readiness/readinessPrefill';
import { get, post } from '@/api/request';
import { useAuthStore } from '@/store/modules/auth';
import { usePermissionStore } from '@/store/modules/permission';
import { useBusinessMode } from '@/composables/useBusinessMode';
import { MATERIAL_SUPPLY_MODE_OPTIONS, SALES_PROCESSING_MODE_OPTIONS, customerMaterialCategoryLabel, suppliedMaterialsValidationError, type MaterialSupplyMode, type SalesProcessingMode } from './salesOrderSupplyContract';
import { isSalesOrderProduct, type SalesProductOption } from './salesOrderProductSearch';
import {
  buildSalesProductPickerOptions,
  productIdsFromCustomerOrders,
  salesProductCategory,
  type SalesProductCategoryFilter,
  type SalesProductInventorySummary,
} from './salesOrderProductPicker';
import type { TableRow } from '@/types/api';
import { canonicalUnitCodeKeepingCount, storageUnitCode } from '@/utils/unitPricing';
import { localizedUnit } from '@/utils/localizedUnit';
import {
  salesPackagingSelectionError,
  salesPackagingOptions,
  initialTaxIncludedUnitPrice,
  packagingSpecIdForUnit,
  productTaxRatePercent,
  salesOrderUnitOptions,
  untaxedUnitPrice,
  type SalesOrderPackagingSpec,
} from './salesOrderNewLineContract';
import { toDateString } from '@/utils/dateFormat';
import { priceSourceLabel, type PriceSource } from '@/api/customerPriceList';
import OrderDeliveryDatePicker from './components/OrderDeliveryDatePicker.vue';
import SalesPackagingSelect from './components/SalesPackagingSelect.vue';
import CanvasDynamicFields from '@/components/canvas/CanvasDynamicFields.vue';
import { canOrderFromQuote, type OrderQuote } from '../quotes/quoteOrderContract';
import { useNativeDemoAdapters } from '@/demo/f006NativeBridge';
import { commerceAdapter, entityFromResponse } from '@/demo/nativeCommerceSteps';
const deliveryDatePicker = ref<InstanceType<typeof OrderDeliveryDatePicker>>();

type Warehouse = TableRow & { id: string; code: string; name: string; type?: string; isActive?: boolean };
type Customer = TableRow & { id: string; name: string };
type Product = SalesProductOption & {
  unit?: string;
  measurementUnit?: string;
  defaultUnit?: string;
  level1Unit?: string;
  boxConversionCoefficient?: number;
  unitPrice?: number;
  taxIncludedUnitPrice?: number;
  taxRate?: number | string;
  packagingSpecs?: SalesOrderPackagingSpec[];
};
type SalesLine = {
  product: Product;
  quantity: number;
  unit: string;
  packagingSpecId?: string;
  taxIncludedUnitPrice: number;
  taxRate: number;
  /** 随含税单价/税点实时反算，提交只发送当前快照。 */
  unitPrice: number;
  sourceWarehouseCode: string;
  /** 带出的建议价 (未税)。CUSTOMER 会自动填入; GLOBAL / LAST_DEAL 仅提示, 点「采用」才填。 */
  priceHint?: { source: PriceSource; price: number; ref: string; applied: boolean } | null;
};
type SuppliedMaterial = { materialTypeId: string; materialName: string; expectedQuantity: number; unit: string; expectedArrivalAt: string; targetWarehouseId: string };

const router = useRouter();
const route = useRoute();
const requestedQuoteId = typeof route.query.quoteId === 'string' ? route.query.quoteId : '';
const orderQuote = ref<OrderQuote | null>(null);
const quoteLoadError = ref('');
const { t } = useT();
const authStore = useAuthStore();
const permissionStore = usePermissionStore();
const { label } = useBusinessMode();
const factoryId = computed(() => authStore.factoryId);
const canWrite = computed(() => permissionStore.canWrite('sales'));
const loading = ref(false);
const loadingCustomers = ref(false);
const loadingProducts = ref(false);
const loadingWarehouses = ref(false);
const loadingMaterials = ref(false);
const loadingInventory = ref(false);
const loadingCustomerHistory = ref(false);
const customers = ref<Customer[]>([]);
const products = ref<Product[]>([]);
const suppliedMaterialOptions = ref<TableRow[]>([]);
const warehouses = ref<Warehouse[]>([]);
const productQuery = ref('');
const productCategoryFilter = ref<SalesProductCategoryFilter>('ALL');
const inventorySummaries = ref<SalesProductInventorySummary[]>([]);
const customerHistoryCounts = ref(new Map<string, number>());
const showProductPicker = ref(false);
const dirty = ref(false);
let customerHistoryRequestId = 0;

const form = ref({
  customerId: '',
  processingMode: 'STANDARD_SALE' as SalesProcessingMode,
  materialSupplyMode: 'FACTORY_SUPPLIED' as MaterialSupplyMode,
  requiredDeliveryDate: '',
  deliveryAddress: '',
  salesperson: '',
  remark: '',
  customFields: {} as TableRow,
  items: [] as SalesLine[],
  suppliedMaterials: [] as SuppliedMaterial[],
});

const allowedWarehouseTypes = new Set(['RAW', 'WORKSHOP', 'WIP', 'LINESIDE', 'LOGISTICS', 'FINISHED']);
const sourceWarehouses = computed(() => warehouses.value.filter((warehouse) =>
  warehouse.isActive !== false && allowedWarehouseTypes.has(String(warehouse.type || '').toUpperCase()),
));
const warehouseGroups = computed(() => [
  { label: '生产相关仓（RAW / WORKSHOP / WIP / LINESIDE）', types: ['RAW', 'WORKSHOP', 'WIP', 'LINESIDE'] },
  { label: '物流仓（LOGISTICS）', types: ['LOGISTICS'] },
  { label: '成品仓（FINISHED）', types: ['FINISHED'] },
].map((group) => ({
  ...group,
  warehouses: sourceWarehouses.value.filter((warehouse) => group.types.includes(String(warehouse.type || '').toUpperCase())),
})).filter((group) => group.warehouses.length > 0));
const filteredProducts = computed(() => buildSalesProductPickerOptions(
  products.value,
  inventorySummaries.value,
  customerHistoryCounts.value,
  productQuery.value,
  productCategoryFilter.value,
));
const selectedProductIds = computed(() => new Set(form.value.items.map((line) => String(line.product.id))));
const selectedCustomer = computed(() => customers.value.find((customer) => String(customer.id) === form.value.customerId));
const requiresSuppliedMaterials = computed(() => form.value.processingMode === 'TOLL_PROCESSING' && form.value.materialSupplyMode === 'CUSTOMER_SUPPLIED');

function unwrap<T>(data: unknown): T[] {
  if (Array.isArray(data)) return data as T[];
  const content = (data as { content?: unknown[] } | null)?.content;
  return Array.isArray(content) ? content as T[] : [];
}

async function loadCustomers(): Promise<void> {
  if (!factoryId.value) return;
  loadingCustomers.value = true;
  try {
    const customerResponse = await get(`/${factoryId.value}/customers`, { params: { page: 1, size: 100 }, _silent: true } as never);
    customers.value = unwrap<Customer>(customerResponse?.data);
  } catch { ElMessage.error('客户选项加载失败，请稍后重试'); }
  finally { loadingCustomers.value = false; }
}

async function loadProducts(): Promise<void> {
  if (!factoryId.value) return;
  loadingProducts.value = true;
  try {
    const productResponse = await get(`/${factoryId.value}/product-types/sellable`, { _silent: true } as never);
    products.value = unwrap<Product>(productResponse?.data).filter(isSalesOrderProduct);
  } catch { ElMessage.error('销售产品加载失败，请稍后重试'); }
  finally { loadingProducts.value = false; }
}

async function loadWarehouses(): Promise<void> {
  if (!factoryId.value) return;
  loadingWarehouses.value = true;
  try {
    const warehouseResponse = await get(`/${factoryId.value}/factory/warehouses`, { _silent: true } as never);
    warehouses.value = unwrap<Warehouse>(warehouseResponse?.data).filter((warehouse) => warehouse.isActive !== false);
  } catch { ElMessage.error('仓库选项加载失败，请稍后重试'); }
  finally { loadingWarehouses.value = false; }
}

async function loadInventorySummary(): Promise<void> {
  if (!factoryId.value) return;
  loadingInventory.value = true;
  try {
    const response = await get(`/${factoryId.value}/sales/product-inventory-summary`, { _silent: true } as never);
    inventorySummaries.value = unwrap<SalesProductInventorySummary>(response?.data);
  } catch { inventorySummaries.value = []; }
  finally { loadingInventory.value = false; }
}

async function loadSuppliedMaterialOptions(): Promise<void> {
  if (!factoryId.value || suppliedMaterialOptions.value.length || loadingMaterials.value) return;
  loadingMaterials.value = true;
  try {
    const response = await get(`/${factoryId.value}/raw-material-types/active`, { _silent: true } as never);
    suppliedMaterialOptions.value = unwrap<TableRow>(response?.data);
  } catch { ElMessage.error('客供物料选项加载失败，请稍后重试'); }
  finally { loadingMaterials.value = false; }
}

async function onCustomerChange(): Promise<void> {
  dirty.value = true;
  const requestId = ++customerHistoryRequestId;
  const customerId = form.value.customerId;
  customerHistoryCounts.value = new Map();
  for (const line of form.value.items) void applyCustomerPrice(line);
  if (!factoryId.value || !customerId) return;
  loadingCustomerHistory.value = true;
  try {
    const response = await get(`/${factoryId.value}/sales/orders/by-customer`, {
      params: { customerId, page: 1, size: 50 },
      _silent: true,
    } as never);
    if (requestId === customerHistoryRequestId && customerId === form.value.customerId) {
      customerHistoryCounts.value = productIdsFromCustomerOrders(unwrap(response?.data));
    }
  } catch {
    if (requestId === customerHistoryRequestId) customerHistoryCounts.value = new Map();
  } finally {
    if (requestId === customerHistoryRequestId) loadingCustomerHistory.value = false;
  }
}

function warehouseLabel(warehouse: Warehouse): string {
  return `${warehouse.name || warehouse.code} (${warehouse.code})`;
}

async function addProduct(product: Product): Promise<void> {
  if (!isSalesOrderProduct(product)) return;
  if (form.value.items.some((line) => String(line.product.id) === String(product.id))) {
    ElMessage.warning('同一订单不能重复添加产品');
    return;
  }
  const requestedFactoryId = factoryId.value;
  try {
    const response = await get<SalesOrderPackagingSpec[]>(`/${requestedFactoryId}/product-types/${product.id}/packaging-specs`);
    if (!response.success || !Array.isArray(response.data)) throw new Error('包装规格响应无效');
    if (factoryId.value !== requestedFactoryId || form.value.items.some(line => String(line.product.id) === String(product.id))) return;
    product = { ...product, packagingSpecs: response.data };
  } catch {
    ElMessage.error('包装规格加载失败，未添加产品，请重试');
    return;
  }
  const unit = salesOrderUnitOptions(product)[0]
    || canonicalUnitCodeKeepingCount(String(product.unit || product.measurementUnit || product.defaultUnit || '份'));
  const taxIncludedPrice = initialTaxIncludedUnitPrice(product);
  const taxRate = productTaxRatePercent(product);
  form.value.items.push({
    product,
    quantity: 1,
    unit,
    taxIncludedUnitPrice: taxIncludedPrice,
    taxRate,
    unitPrice: untaxedUnitPrice(taxIncludedPrice, taxRate),
    sourceWarehouseCode: defaultFinishedWarehouse(sourceWarehouses.value),
    priceHint: null,
  });
  dirty.value = true;
  const added = form.value.items[form.value.items.length - 1];
  if (added) void applyCustomerPrice(added);
}

function setLineUntaxedPrice(line: SalesLine, untaxed: number): void {
  line.taxIncludedUnitPrice = initialTaxIncludedUnitPrice({ unitPrice: untaxed, taxRate: line.taxRate });
  recalculateSalesUnitPrice(line);
}

/**
 * 选了客户+产品后带出价格并标来源 (客户价目表最小闭环):
 * 客户专属价 → 自动填入; 统一价 / 最近成交价 → 只提示, 点「采用」才填 (专属价优先于它们)。
 * 换客户时旧客户的价一律清掉, 不会串到别的客户身上。
 */
async function applyCustomerPrice(line: SalesLine): Promise<void> {
  const customerId = form.value.customerId;
  const productId = String(line.product.id);
  // 上一个客户的专属价若还原样躺在价格框里, 换客户后要退回产品默认价, 不能带到别的客户身上。
  const previous = line.priceHint;
  if (previous?.applied && previous.source === 'CUSTOMER' && Math.abs(line.unitPrice - previous.price) <= 0.01) {
    line.taxIncludedUnitPrice = initialTaxIncludedUnitPrice(line.product);
    recalculateSalesUnitPrice(line);
  }
  line.priceHint = null;
  if (!factoryId.value || !customerId || !productId) return;
  const stale = () => customerId !== form.value.customerId || !form.value.items.includes(line);
  try {
    const lookup = await get<{ found: boolean; price: number | null; source: string | null; priceListName: string | null }>(
      `/${factoryId.value}/price-lists/lookup`,
      { params: { customerId, productTypeId: productId }, _silent: true } as never,
    );
    if (stale()) return;
    if (lookup.success && lookup.data?.found && lookup.data.price != null) {
      const source = lookup.data.source === 'CUSTOMER' ? 'CUSTOMER' : 'GLOBAL';
      const price = Number(lookup.data.price);
      line.priceHint = { source, price, ref: String(lookup.data.priceListName || ''), applied: source === 'CUSTOMER' };
      if (source === 'CUSTOMER') setLineUntaxedPrice(line, price);
      return;
    }
    // 命中了价目但价格被后端按权限隐藏 (found=true, price=null): 不提示, 也不再去查最近成交价。
    if (lookup.success && lookup.data?.found) return;
    const memory = await get<{ unitPrice: number; sourceOrderNumber: string } | null>(
      `/${factoryId.value}/customers/${encodeURIComponent(customerId)}/price-memory`,
      { params: { productTypeId: productId }, _silent: true } as never,
    );
    if (stale()) return;
    if (memory.success && memory.data && memory.data.unitPrice != null) {
      line.priceHint = { source: 'LAST_DEAL', price: Number(memory.data.unitPrice), ref: String(memory.data.sourceOrderNumber || ''), applied: false };
    }
  } catch {
    if (!stale()) line.priceHint = null; // 提示是辅助信息, 失败不挡开单; 后端提交时仍会自动取价
  }
}

function adoptPriceHint(line: SalesLine): void {
  if (!line.priceHint) return;
  setLineUntaxedPrice(line, line.priceHint.price);
  line.priceHint.applied = true;
}

/** 行当前价与带出价一致才标来源, 手改过就标「手填」(与后端落库口径一致, 差 ≤ 0.01)。 */
function priceSourceText(line: SalesLine): string {
  const hint = line.priceHint;
  if (!hint) return '';
  if (Math.abs(line.unitPrice - hint.price) <= 0.01) return `${priceSourceLabel(hint.source)}${hint.ref ? ' · ' + hint.ref : ''}`;
  return hint.applied ? '已改为手填' : '';
}

function recalculateSalesUnitPrice(line: SalesLine): void {
  line.unitPrice = untaxedUnitPrice(line.taxIncludedUnitPrice, line.taxRate);
  dirty.value = true;
}

function removeProduct(index: number): void {
  form.value.items.splice(index, 1);
  dirty.value = true;
}

function addSuppliedMaterial(): void {
  form.value.suppliedMaterials.push({ materialTypeId: '', materialName: '', expectedQuantity: 0, unit: '', expectedArrivalAt: '', targetWarehouseId: '' });
  dirty.value = true;
}

function onSuppliedMaterialChange(row: SuppliedMaterial): void {
  const material = suppliedMaterialOptions.value.find((candidate) => String(candidate.id) === row.materialTypeId);
  row.materialName = String(material?.name || '');
  row.unit = canonicalUnitCodeKeepingCount(String(material?.unit || material?.measurementUnit || ''));
  dirty.value = true;
}

function suppliedMaterialCategory(material: TableRow): string {
  return customerMaterialCategoryLabel(material.mainCategory, material.category);
}

function onProcessingModeChange(): void {
  if (form.value.processingMode === 'STANDARD_SALE' && form.value.materialSupplyMode === 'CUSTOMER_SUPPLIED') {
    form.value.materialSupplyMode = 'FACTORY_SUPPLIED';
    form.value.suppliedMaterials = [];
  }
}

function onMaterialSupplyModeChange(): void {
  if (form.value.materialSupplyMode !== 'CUSTOMER_SUPPLIED') form.value.suppliedMaterials = [];
  else {
    void loadSuppliedMaterialOptions();
    if (!form.value.suppliedMaterials.length) addSuppliedMaterial();
  }
}

function validate(): string | null {
  if (requestedQuoteId && !orderQuote.value) return quoteLoadError.value || '引用报价尚未加载成功，不能保存订单';
  if (!form.value.customerId) return '请选择客户';
  if (!form.value.processingMode || !form.value.materialSupplyMode) return '请选择加工方式和物料供应方式';
  if (!form.value.items.length) return '请至少添加一个成品或半成品';
  const invalidQtyIndex = form.value.items.findIndex(line => !quantityIsValid(line.quantity));
  if (invalidQtyIndex >= 0) return t('validation.order.rowMinimumQuantity', { row: invalidQtyIndex + 1 });
  if (form.value.items.some((line) => !line.unit || line.taxIncludedUnitPrice <= 0)) return '请完善产品数量、单位和含税销售单价';
  if (form.value.items.some((line) => !salesTaxRateIsValid(line.taxRate))) return t('validation.order.salesTaxRange');
  for (const line of form.value.items) {
    const error = salesPackagingSelectionError(line.product, line.unit, line.packagingSpecId);
    if (error) return error;
  }
  if (form.value.items.some((line) => !line.sourceWarehouseCode)) return '请为每个产品选择来源仓库';
  if (form.value.items.some((line) => !sourceWarehouses.value.some((warehouse) => warehouse.code === line.sourceWarehouseCode))) return '来源仓库无效或不属于销售允许的仓库类型';
  const suppliedMaterialError = suppliedMaterialsValidationError({
    processingMode: form.value.processingMode,
    materialSupplyMode: form.value.materialSupplyMode,
    customerStockFulfillmentMode: 'ORDER_DRIVEN',
  }, form.value.suppliedMaterials);
  if (suppliedMaterialError) return suppliedMaterialError;
  if (sourceWarehouses.value.length === 0) return '当前工厂没有可用的 RAW/WORKSHOP/WIP/LINESIDE/LOGISTICS/FINISHED 仓库，请先配置仓库';
  return null;
}

async function focusFirstInvalidSuppliedMaterial(): Promise<void> {
  const index = form.value.suppliedMaterials.findIndex((row) =>
    !row.materialTypeId || row.expectedQuantity <= 0 || !row.unit || !row.expectedArrivalAt || !row.targetWarehouseId,
  );
  if (index < 0) return;
  const row = form.value.suppliedMaterials[index];
  const field = !row.materialTypeId || !row.unit ? 'material'
    : row.expectedQuantity <= 0 ? 'quantity'
      : !row.expectedArrivalAt ? 'arrival' : 'warehouse';
  await nextTick();
  const target = document.querySelector<HTMLElement>(`[data-supplied-row="${index}"] [data-field="${field}"]`);
  target?.scrollIntoView({ behavior: 'smooth', block: 'center' });
  target?.querySelector<HTMLElement>('input')?.focus();
}

function productCategory(product: Product): string {
  return salesProductCategory(product) === 'SEMI_FINISHED' ? '半成品' : '成品';
}

function formatPickerStock(product: Product & { availableQuantity?: number; inventoryUnit?: string }): string {
  const quantity = Number(product.availableQuantity || 0);
  const unit = product.inventoryUnit
    || salesOrderUnitOptions(product)[0]
    || product.unit
    || product.measurementUnit
    || product.defaultUnit
    || '';
  return `${Number(quantity.toFixed(3))} ${localizedUnit(unit) || '单位'}`;
}

async function submit(): Promise<void> {
  if (loading.value) return;
  if (deliveryDatePicker.value?.validate() === false) return;
  const error = validate();
  if (error) { ElMessage.warning(error); await focusFirstInvalidSuppliedMaterial(); return; }
  if (!canWrite.value) { ElMessage.warning('当前账号没有销售订单写权限'); return; }
  loading.value = true;
  try {
    if (!await confirmPastDelivery(form.value.requiredDeliveryDate, ElMessageBox.confirm)) return;
    const response = await post(`/${factoryId.value}/sales/orders`, {
      quoteId: orderQuote.value?.id,
      customerId: form.value.customerId,
      orderDate: toDateString(new Date()),
      requiredDeliveryDate: form.value.requiredDeliveryDate || undefined,
      deliveryAddress: form.value.deliveryAddress || undefined,
      salesperson: form.value.salesperson || undefined,
      remark: form.value.remark || undefined,
      customFields: form.value.customFields,
      processingMode: form.value.processingMode,
      materialSupplyMode: form.value.materialSupplyMode,
      suppliedMaterials: requiresSuppliedMaterials.value ? form.value.suppliedMaterials.map((row) => ({ ...row, unit: storageUnitCode(row.unit), expectedArrivalAt: row.expectedArrivalAt.length === 10 ? `${row.expectedArrivalAt}T00:00:00` : row.expectedArrivalAt })) : [],
      items: form.value.items.map((line) => ({
        productTypeId: String(line.product.id),
        productName: String(line.product.name || line.product.productName || ''),
        quantity: line.quantity,
        unit: storageUnitCode(line.unit),
        unitPrice: line.unitPrice,
        taxRate: line.taxRate,
        specification: line.product.specification || line.product.packageSpec || undefined,
        packagingSpecId: packagingSpecIdForUnit(line.product, line.unit, line.packagingSpecId),
        sourceWarehouseCode: line.sourceWarehouseCode,
      })),
    });
    const orderId = String(response?.data?.id || '');
    dirty.value = false;
    ElMessage.success(`已创建${label('salesOrder')}，请在订单详情中选择一次性全量或分批发运方式`);
    await router.push(orderId ? `/sales/orders/${orderId}` : '/sales/orders');
  } catch {
    // request interceptor surfaces the server reason; values remain in the form for retry.
  } finally {
    loading.value = false;
  }
}

useNativeDemoAdapters('sales-order-new', [
  commerceAdapter('sales-order-create', () => canWrite.value, async ({ state, ui }) => {
    const response = await ui.capture({ method: 'POST', path: '/sales/orders' }, () => ui.click('[data-testid="sales-order-create-submit"]', '原生保存销售草稿'));
    await ui.hold('销售草稿保存后');
    const created = entityFromResponse(response);
    if (!created?.id) throw new Error('原生销售保存响应缺少订单 ID');
    const entity = entityFromResponse(await ui.read(`/sales/orders/${created.id}`));
    if (entity) ui.remember('salesOrder', entity);
    return entity;
  }, async ({ state, context, ui }) => {
    await ui.until(()=>customers.value.some(row=>String(row.id)===String(context.customer.id))&&products.value.some(row=>String(row.id)===String(context.product.id))&&sourceWarehouses.value.some(row=>String(row.code).toUpperCase()==='WH-FG'),'客户、成品与成品仓资料加载');
    await ui.fill('客户', () => { form.value.customerId = String(context.customer.id) });
    form.value.remark = state.runKey;
    form.value.deliveryAddress = '演示·上海连锁餐饮收货中心';
    form.value.requiredDeliveryDate = toDateString(new Date());
    if (!form.value.items.length) {
      const product = products.value.find(item => String(item.id) === String(context.product.id));
      if (product) await addProduct(product);
    }
    const line = form.value.items[0];
    if (line) await ui.fill('成品数量', () => { line.quantity = context.finishedQuantity; line.unitPrice = Number(context.product.unitPrice || 27); line.taxIncludedUnitPrice = line.unitPrice });
    const warehouse = sourceWarehouses.value.find(candidate => String(candidate.code).toUpperCase() === 'WH-FG'
      && String(candidate.type).toUpperCase() === 'FINISHED');
    if (!warehouse) throw new Error('销售原生表单缺少 WH-FG 成品仓选项');
    if (line && warehouse) line.sourceWarehouseCode = warehouse.code;
  }),
])

async function leave(): Promise<void> {
  if (!dirty.value) { await router.push('/sales/orders'); return; }
  try {
    await ElMessageBox.confirm('当前页面有未保存内容，确定离开吗？', '离开建单', { type: 'warning', confirmButtonText: '离开', cancelButtonText: '继续编辑' });
    dirty.value = false;
    await router.push('/sales/orders');
  } catch { /* keep editing */ }
}

async function loadOrderQuote(): Promise<void> {
  if (!requestedQuoteId) return;
  try {
    const response = await get<OrderQuote>(`/${factoryId.value}/quotes/${encodeURIComponent(requestedQuoteId)}`);
    const quote = response.data;
    if (!response.success || !quote || quote.factoryId !== factoryId.value || !canOrderFromQuote(quote, toDateString(new Date())))
      throw new Error('报价尚未批准、已过期或不属于当前工厂');
    const product = products.value.find(p => String(p.id) === quote.productTypeId);
    if (!product || !customers.value.some(c => String(c.id) === quote.customerId)) throw new Error('报价客户或产品当前不可用');
    const unit = canonicalUnitCodeKeepingCount(quote.unit);
    if (!salesOrderUnitOptions(product).includes(unit)) throw new Error('报价单位不属于当前SKU可销售单位，请修订报价');
    await addProduct(product);
    const line = form.value.items.find(i => String(i.product.id) === quote.productTypeId);
    if (!line) throw new Error('报价产品的包装规格未加载成功');
    form.value.customerId = quote.customerId;
    line.unit = unit;
    line.quantity = Math.max(1, Number(quote.minOrderQty) || 0);
    line.taxIncludedUnitPrice = Number(quote.unitPrice);
    recalculateSalesUnitPrice(line);
    orderQuote.value = quote;
  } catch (error) {
    quoteLoadError.value = error instanceof Error ? error.message : '引用报价加载失败，请重试';
    ElMessage.error(quoteLoadError.value);
  }
}

// 建厂就绪页「新建第一张销售订单」: 带入客户和成品; 找不到就明说, 不静默打开空表单。
async function applyReadinessPrefill(): Promise<void> {
  const prefill = readReadinessPrefill(route.query, ['customerId', 'productId']);
  if (!prefill) return;
  const missing: string[] = [];
  const customer = pickPrefilled(customers.value, prefill.customerId);
  if (customer) {
    form.value.customerId = String(customer.id);
    await onCustomerChange();
  } else if (prefill.customerId) missing.push('客户');
  const product = pickPrefilled(products.value, prefill.productId);
  if (product) await addProduct(product);
  else if (prefill.productId) missing.push('成品');
  if (missing.length) ElMessage.warning(`就绪页指定的${missing.join('、')}已不在可选范围，请手动选择`);
}

onMounted(async () => {
  await Promise.all([loadCustomers(), loadProducts()]);
  await loadOrderQuote();
  await applyReadinessPrefill();
  void loadWarehouses();
  void loadInventorySummary();
});
</script>

<template>
  <div class="sales-order-new-page">
    <div class="page-header">
      <div>
        <el-button link @click="leave">返回销售订单</el-button>
        <h2>新建{{ label('salesOrder') }}</h2>
        <p>只选择可销售的成品/半成品；客户自带物料请登记在客供物料区。</p>
      </div>
      <div class="page-actions">
        <el-button @click="leave">取消</el-button>
        <el-button data-testid="sales-order-create-submit" type="primary" :loading="loading" @click="submit">保存草稿</el-button>
      </div>
    </div>

    <el-alert v-if="!sourceWarehouses.length && !loadingWarehouses" type="warning" :closable="false" show-icon title="当前没有合法来源仓库，保存会被阻止。请先配置 RAW / WORKSHOP / WIP / LINESIDE / LOGISTICS / FINISHED 仓库。" />
    <el-alert v-if="orderQuote" type="info" :closable="false" :title="`引用已批准报价 ${orderQuote.quoteNo}：含税 ${orderQuote.unitPrice}/${orderQuote.unit}。客户、产品、单位和含税价必须与报价一致；需要议价请先修订并重新审批。`" />
    <el-alert v-else-if="quoteLoadError" type="error" :closable="false" :title="quoteLoadError" />
    <el-form :model="form" label-width="120px" class="order-form">
      <el-card shadow="never" class="content-card">
        <template #header><span class="section-title">客户与订单信息</span></template>
        <el-row :gutter="20">
          <el-col :xl="8" :md="12" :xs="24"><el-form-item label="客户" required><el-select v-model="form.customerId" v-loading="loadingCustomers" filterable placeholder="请选择客户" style="width:100%" @change="onCustomerChange"><el-option v-for="customer in customers" :key="customer.id" :label="customer.name" :value="String(customer.id)" /></el-select><small v-if="selectedCustomer">{{ selectedCustomer.name }}<span v-if="loadingCustomerHistory"> · 正在读取历史购买偏好</span></small></el-form-item></el-col>
          <el-col :xl="8" :md="12" :xs="24"><el-form-item label="交货日期"><OrderDeliveryDatePicker ref="deliveryDatePicker" v-model="form.requiredDeliveryDate" @change="dirty = true" /></el-form-item></el-col>
          <el-col :xl="8" :md="12" :xs="24"><el-form-item label="业务员"><el-input v-model="form.salesperson" @input="dirty = true" /></el-form-item></el-col>
        </el-row>
        <el-form-item label="交货地址"><el-input v-model="form.deliveryAddress" @input="dirty = true" /></el-form-item>
        <el-form-item label="备注"><el-input v-model="form.remark" type="textarea" :rows="2" @input="dirty = true" /></el-form-item>
        <CanvasDynamicFields v-model="form.customFields" module-code="sales_order" @update:model-value="dirty = true" />
      </el-card>

      <el-card shadow="never" class="content-card">
        <template #header><span class="section-title">加工与物料供应</span></template>
        <el-row :gutter="20">
          <el-col :md="12" :xs="24"><el-form-item label="加工方式" required><el-select v-model="form.processingMode" style="width:100%" @change="onProcessingModeChange"><el-option v-for="option in SALES_PROCESSING_MODE_OPTIONS" :key="option.value" :label="option.label" :value="option.value" /></el-select></el-form-item></el-col>
          <el-col :md="12" :xs="24"><el-form-item label="物料供应方式" required><el-select v-model="form.materialSupplyMode" style="width:100%" @change="onMaterialSupplyModeChange"><el-option v-for="option in MATERIAL_SUPPLY_MODE_OPTIONS" :key="option.value" :label="option.label" :value="option.value" :disabled="option.value === 'CUSTOMER_SUPPLIED' && form.processingMode === 'STANDARD_SALE'" /></el-select></el-form-item></el-col>
        </el-row>
        <div v-if="requiresSuppliedMaterials" class="supplied-materials">
          <el-alert type="info" :closable="false" title="客户自带物料只登记预计到货，不会混入销售产品，也不会在销售侧直接增加库存。" />
          <div v-for="(row, index) in form.suppliedMaterials" :key="index" class="supplied-row" :data-supplied-row="index">
            <label><span>客供物料 <b>*</b></span><el-select data-field="material" v-model="row.materialTypeId" v-loading="loadingMaterials" filterable placeholder="选择客供物料" @change="onSuppliedMaterialChange(row)"><el-option v-for="material in suppliedMaterialOptions" :key="material.id" :label="`${material.name} (${material.code || '无编码'}) · ${suppliedMaterialCategory(material)}`" :value="String(material.id)" /></el-select></label>
            <label><span>预计数量 <b>*</b></span><span class="quantity-field"><el-input-number data-field="quantity" v-model="row.expectedQuantity" :min="0" :precision="3" @change="dirty = true" /><em>{{ localizedUnit(row.unit) || '单位' }}</em></span></label>
            <label><span>预计到货 <b>*</b></span><div data-field="arrival"><el-date-picker v-model="row.expectedArrivalAt" type="datetime" value-format="YYYY-MM-DDTHH:mm:ss" placeholder="预计到货" @change="dirty = true" /></div></label>
            <label><span>目标仓库 <b>*</b></span><el-select data-field="warehouse" v-model="row.targetWarehouseId" placeholder="目标仓库" @change="dirty = true"><el-option v-for="warehouse in warehouses" :key="warehouse.id" :label="warehouseLabel(warehouse)" :value="warehouse.id" /></el-select></label>
            <el-button type="danger" link @click="form.suppliedMaterials.splice(index, 1); dirty = true">移除</el-button>
          </div>
          <el-button link type="primary" @click="addSuppliedMaterial">+ 添加客供物料</el-button>
        </div>
      </el-card>

      <el-card shadow="never" class="content-card">
        <template #header><span class="section-title">销售产品</span></template>
        <el-alert type="success" :closable="false" title="可搜索中文名、产品编码、全拼或拼音首字母；这里只显示真实可销售成品/半成品。" />
        <el-table v-if="form.items.length" :data="form.items" border class="line-table">
          <el-table-column label="产品" min-width="240"><template #default="{ row }"><strong>{{ row.product.name || row.product.productName }}</strong><div class="muted">{{ row.product.code || '无编码' }} · {{ row.product.specification || row.product.packageSpec || '无规格' }}</div></template></el-table-column>
          <el-table-column label="数量" width="150"><template #default="{ row }"><OrderQuantityField v-model="row.quantity" @change="dirty = true" /></template></el-table-column>
          <el-table-column label="单位" width="150"><template #default="{ row }"><el-select v-model="row.unit" placeholder="选择规格单位" @change="row.packagingSpecId = undefined; dirty = true"><el-option v-for="unit in salesOrderUnitOptions(row.product)" :key="unit" :label="localizedUnit(unit)" :value="unit" /></el-select><small v-if="isGramSalesUnit(row.unit)" class="text-warning">{{ t('sales.orderEntry.gramNetContentHint') }}</small></template></el-table-column>
          <el-table-column label="包装规格" min-width="240"><template #default="{ row }"><SalesPackagingSelect v-model="row.packagingSpecId" :options="salesPackagingOptions(row.product, row.unit)" @update:model-value="dirty = true" /></template></el-table-column>
          <el-table-column label="含税单价" width="170"><template #default="{ row }"><el-input-number v-model="row.taxIncludedUnitPrice" :min="0.01" :precision="2" @update:model-value="recalculateSalesUnitPrice(row)" />
            <div v-if="row.priceHint" class="price-source" data-testid="price-source">
              <span v-if="priceSourceText(row)">{{ priceSourceText(row) }}</span>
              <el-button v-if="!row.priceHint.applied && Math.abs(row.unitPrice - row.priceHint.price) > 0.01" link type="primary" @click="adoptPriceHint(row)">采用{{ priceSourceLabel(row.priceHint.source) }}（未税 ¥{{ row.priceHint.price }}）</el-button>
            </div></template></el-table-column>
          <el-table-column label="税点(%)" width="150"><template #default="{ row }"><el-input-number v-model="row.taxRate" :controls="false" @update:model-value="recalculateSalesUnitPrice(row)" /><small>{{ t('validation.order.salesTaxRange') }}</small></template></el-table-column>
          <el-table-column label="来源仓库" min-width="220"><template #default="{ row }"><el-select v-model="row.sourceWarehouseCode" filterable placeholder="请选择合法来源仓库" @change="dirty = true"><el-option-group v-for="group in warehouseGroups" :key="group.label" :label="group.label"><el-option v-for="warehouse in group.warehouses" :key="warehouse.code" :label="warehouseLabel(warehouse)" :value="warehouse.code" /></el-option-group></el-select></template></el-table-column>
          <el-table-column label="操作" width="80"><template #default="{ $index }"><el-button type="danger" link @click="removeProduct($index)">移除</el-button></template></el-table-column>
        </el-table>
        <el-empty v-else description="尚未添加销售产品" />
        <div class="add-product-row"><el-button type="primary" plain :loading="loadingProducts" @click="showProductPicker = true">+ 添加产品</el-button></div>
      </el-card>

    </el-form>

    <el-dialog v-model="showProductPicker" title="选择销售产品" width="900px">
      <div class="picker-toolbar">
        <el-input v-model="productQuery" clearable autofocus placeholder="搜索中文名 / 编码 / 全拼 / 首字母" />
        <el-radio-group v-model="productCategoryFilter">
          <el-radio-button value="ALL">全部</el-radio-button>
          <el-radio-button value="FINISHED_PRODUCT">成品</el-radio-button>
          <el-radio-button value="SEMI_FINISHED">半成品</el-radio-button>
        </el-radio-group>
      </div>
      <el-alert v-if="form.customerId" type="info" :closable="false" title="已优先排列该客户历史采购过的产品；同组内按可用库存从高到低排列，零库存排后。" />
      <div v-loading="loadingProducts || loadingInventory" class="product-picker-list" role="listbox" aria-label="可销售成品和半成品">
        <button v-for="product in filteredProducts" :key="String(product.id)" type="button" class="product-picker-row" :class="{ 'is-selected': selectedProductIds.has(String(product.id)) }" :disabled="selectedProductIds.has(String(product.id))" @click="addProduct(product)">
          <span><strong>{{ product.name || product.productName }}</strong><small>{{ product.code || '无编码' }} · {{ product.specification || product.packageSpec || '无规格' }}</small></span>
          <span class="picker-meta"><el-tag size="small" effect="plain">{{ productCategory(product) }}</el-tag><strong>可用 {{ formatPickerStock(product) }}</strong><small v-if="product.customerHistoryCount">该客户历史购买 {{ product.customerHistoryCount }} 次</small><small v-if="selectedProductIds.has(String(product.id))">已添加</small></span>
        </button>
        <el-empty v-if="!filteredProducts.length" description="没有匹配的可销售成品/半成品" />
      </div>
      <template #footer><el-button type="primary" @click="showProductPicker = false">完成选择（已添加 {{ form.items.length }} 项）</el-button></template>
    </el-dialog>
  </div>
</template>

<style lang="scss" scoped>
.sales-order-new-page { min-height: 100%; padding: 20px; background: #f4f6f9; }
.page-header, .section-header { display: flex; justify-content: space-between; align-items: center; gap: 16px; }
.page-header { margin-bottom: 16px; h2 { margin: 6px 0 4px; color: #1a2332; } p { margin: 0; color: #7a8599; } }
.page-actions { display: flex; gap: 8px; }
.content-card { margin-bottom: 16px; border-radius: 10px; box-shadow: 0 2px 12px rgba(27,101,168,.06); }
.section-title { font-weight: 600; color: #1a2332; }
.muted, small { color: #7a8599; font-size: 12px; }
.price-source { margin-top: 4px; font-size: 12px; color: var(--cs-primary); }
.supplied-row { display: flex; align-items: flex-end; gap: 12px; margin: 12px 0; flex-wrap: wrap; }
.supplied-row label { display: flex; flex-direction: column; gap: 5px; color: #606266; font-size: 13px; }
.supplied-row label > span:first-child b { color: #f56c6c; }
.supplied-row .el-select { width: 220px; }
.quantity-field { display: flex; align-items: center; gap: 6px; }
.quantity-field em { color: #7a8599; font-style: normal; }
.line-table { margin-top: 12px; }
.add-product-row { display: flex; justify-content: center; padding: 16px 0 4px; }
.picker-toolbar { display: grid; grid-template-columns: minmax(280px, 1fr) auto; gap: 12px; margin-bottom: 12px; }
.product-picker-list { max-height: 480px; overflow-y: auto; margin-top: 12px; }
.product-picker-row { width: 100%; display: flex; justify-content: space-between; text-align: left; padding: 12px; border: 0; border-bottom: 1px solid #edf2f7; background: #fff; cursor: pointer; color: #1a2332; }
.product-picker-row:hover, .product-picker-row:focus-visible { background: #f0f7ff; outline: 2px solid #1b65a8; outline-offset: -2px; }
.product-picker-row span:first-child { display: flex; flex-direction: column; gap: 4px; }
.product-picker-row.is-selected { background: #f4f6f9; color: #909399; cursor: not-allowed; }
.picker-meta { min-width: 210px; display: flex; align-items: flex-end; flex-direction: column; gap: 4px; }
@media (max-width: 760px) { .sales-order-new-page { padding: 12px; } .page-header { align-items: flex-start; flex-direction: column; } .page-actions { width: 100%; justify-content: flex-end; } }
</style>
