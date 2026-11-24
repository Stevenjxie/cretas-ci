/**
 * Factory Admin 管理 Stack 导航器
 * 包含: 管理中心、员工管理、设备管理、各类基础数据管理
 */

import { useTranslation } from 'react-i18next';
import React from "react";
import { createNativeStackNavigator } from "@react-navigation/native-stack";
import { FAManagementStackParamList } from "../../types/navigation";

// 导入页面组件
import FAManagementScreen from "../../screens/factory-admin/management/FAManagementScreen";

// 复用现有管理页面
import UserManagementScreen from "../../screens/management/UserManagementScreen";
import DepartmentManagementScreen from "../../screens/management/DepartmentManagementScreen";
import ProductTypeManagementScreen from "../../screens/management/ProductTypeManagementScreen";
import MaterialTypeManagementScreen from "../../screens/management/MaterialTypeManagementScreen";
import SupplierManagementScreen from "../../screens/management/SupplierManagementScreen";
import CustomerManagementScreen from "../../screens/management/CustomerManagementScreen";
import ShipmentManagementScreen from "../../screens/management/ShipmentManagementScreen";
import DisposalRecordManagementScreen from "../../screens/management/DisposalRecordManagementScreen";
import SchemaConfigScreen from "../../screens/factory-admin/config/SchemaConfigScreen";
import { FormTemplateListScreen } from "../../screens/factory-admin/config/FormTemplateListScreen";
import { FormTemplateDetailScreen } from "../../screens/factory-admin/config/FormTemplateDetailScreen";
import { PageEditorScreen } from "../../screens/factory-admin/pageeditor/PageEditorScreen";
import RuleConfigurationScreen from "../../screens/management/RuleConfigurationScreen";
import AIBusinessInitScreen from "../../screens/factory-admin/config/AIBusinessInitScreen";
import EncodingRuleConfigScreen from "../../screens/factory-admin/config/EncodingRuleConfigScreen";
import { CodeRuleDetailScreen } from "../../screens/factory-admin/config/CodeRuleDetailScreen";
import { FAIntentViewScreen } from "../../screens/factory-admin/management/FAIntentViewScreen";
import { IntentConfigDetailScreen } from "../../screens/factory-admin/management/IntentConfigDetailScreen";

// IoT 电子秤设备管理

// ISAPI 海康威视摄像头设备管理
// IsapiDeviceDiscoveryScreen removed - now using UnifiedDeviceDiscoveryScreen

// 智能设备添加

// 统一设备管理中心

// 标签自动识别监控

// 设备智能分析

// 统一多品牌设备发现
import { UnifiedDeviceDiscoveryScreen } from "../../screens/factory-admin/camera/UnifiedDeviceDiscoveryScreen";

// NFC 标签管理

// 工序制生产页面

// 进销存管理
import PurchaseOrderListScreen from "../../screens/factory-admin/inventory/PurchaseOrderListScreen";
import PurchaseOrderCreateScreen from "../../screens/factory-admin/inventory/PurchaseOrderCreateScreen";
import PurchaseOrderDetailScreen from "../../screens/factory-admin/inventory/PurchaseOrderDetailScreen";
import SalesOrderListScreen from "../../screens/factory-admin/inventory/SalesOrderListScreen";
import SalesOrderDetailScreen from "../../screens/factory-admin/inventory/SalesOrderDetailScreen";
import SalesOrderShortageReviewScreen from "../../screens/factory-admin/inventory/SalesOrderShortageReviewScreen";
import FinishedGoodsListScreen from "../../screens/factory-admin/inventory/FinishedGoodsListScreen";
import TransferListScreen from "../../screens/factory-admin/inventory/TransferListScreen";
import TransferDetailScreen from "../../screens/factory-admin/inventory/TransferDetailScreen";
import ArApOverviewScreen from "../../screens/factory-admin/inventory/ArApOverviewScreen";
import PaymentRecordScreen from "../../screens/factory-admin/finance/PaymentRecordScreen";
import CashierPaymentListScreen from "../../screens/factory-admin/finance/CashierPaymentListScreen";
import PurchaseExceptionListScreen from "../../screens/factory-admin/inventory/PurchaseExceptionListScreen";
import RdRequestCreateScreen from "../../screens/factory-admin/rd/RdRequestCreateScreen";
import PriceListScreen from "../../screens/factory-admin/inventory/PriceListScreen";
import ReturnOrderListScreen from "../../screens/factory-admin/inventory/ReturnOrderListScreen";
import ReturnOrderDetailScreen from "../../screens/factory-admin/inventory/ReturnOrderDetailScreen";
import SupplierDeliveryListScreen from "../../screens/inventory/supplier-delivery/SupplierDeliveryListScreen";
import SupplierDeliveryCreateScreen from "../../screens/inventory/supplier-delivery/SupplierDeliveryCreateScreen";
import SupplierDeliveryDetailScreen from "../../screens/inventory/supplier-delivery/SupplierDeliveryDetailScreen";
import PriceAnomalyApprovalScreen from "../../screens/inventory/supplier-delivery/PriceAnomalyApprovalScreen";

// 餐饮模块页面
// Track D2 — 工序管理 (M-WP-1) + 产品工序配置 (M-WP-2)
import WorkProcessListScreen from "../../screens/factory/workprocess/WorkProcessListScreen";
import WorkProcessCreateScreen from "../../screens/factory/workprocess/WorkProcessCreateScreen";
import ProductWorkProcessConfigScreen from "../../screens/factory/workprocess/ProductWorkProcessConfigScreen";
import { screenErrorBoundary } from '../../components/common/ScreenErrorBoundary';

const Stack = createNativeStackNavigator<FAManagementStackParamList>();

export function FAManagementStackNavigator() {
  const { t } = useTranslation('home');

  return (
    <Stack.Navigator screenLayout={screenErrorBoundary}
      screenOptions={{
        headerShown: false,
      }}
    >
      {/* 管理中心主页 */}
      <Stack.Screen name="FAManagement" component={FAManagementScreen} />

      {/* 员工管理 (复用现有) */}
      <Stack.Screen
        name="EmployeeList"
        component={UserManagementScreen}
        options={{ title: t('navigation.employees') }}
      />

      {/* 员工详情 - 临时使用员工列表 */}
      <Stack.Screen
        name="EmployeeDetail"
        component={UserManagementScreen}
        options={{ title: t('navigation.employeeDetail') }}
      />

      {/* 🔴 2026-08-27: 这里原来是一整块 `{!isRestaurantMode && (…)}`，33 条注册，
          注释写着「工厂专属路由 - 餐饮版不注册，防止路由泄露」。

          它**一次都没渲染过** —— 本 navigator 的唯一挂载路径是
            AppNavigator:92  isRestaurant(user) ? <FactoryAdminNavigator /> : <BossNavigator />
          进到这棵子树里 isRestaurant(user) 已被钉成 true，所以 !isRestaurantMode 恒为假。

          删掉的依据（逐个对过生产数据与 web 端入口，不是凭感觉）：
            · 设备台账 2 屏      —— web-admin /equipment/list 已有（factory_equipment 8 行）
            · IoT/摄像头/发现/配网/秤/NFC/标签识别 13 屏
                                 —— iot_devices / isapi_devices / dahua_devices /
                                    label_recognition_* / device_registrations **生产全 0 行**，
                                    web 端也没有 ⇒ 功能从没启用过
            · 质检项配置 2 屏    —— web-admin /quality/standards 已有（4 项 / 1 绑定）
            · 报工审批 1 屏      —— web-admin /production/approval 已有，且
                                    legacyWorkReportingRatchet 写明「第 5 步整屏删掉」

          ⛔ 屏文件本身保留：将来真启用 IoT 时代码还在。
          ⛔ 不要把这块加回来 —— 加回来它照样不渲染（条件恒假），只是又藏起 1.4 万行。
          守它的闸：__tests__/gates/navigatorMountContextReachability.test.ts */}

      {/* 产品类型管理 (复用现有) */}
      <Stack.Screen
        name="ProductTypeManagement"
        component={ProductTypeManagementScreen}
        options={{ title: t('navigation.productTypes') }}
      />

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

      {/* 原材料类型管理 (复用现有) */}
      <Stack.Screen
        name="MaterialTypeManagement"
        component={MaterialTypeManagementScreen}
        options={{ title: t('navigation.materialTypes') }}
      />

      {/* 部门管理 (复用现有) */}
      <Stack.Screen
        name="DepartmentManagement"
        component={DepartmentManagementScreen}
        options={{ title: t('navigation.departments') }}
      />

      {/* 供应商管理 (复用现有) */}
      <Stack.Screen
        name="SupplierManagement"
        component={SupplierManagementScreen}
        options={{ title: t('navigation.supplierManagement') }}
      />

      {/* 客户管理 (复用现有) */}
      <Stack.Screen
        name="CustomerManagement"
        component={CustomerManagementScreen}
        options={{ title: t('navigation.customerManagement') }}
      />

      {/* 出货管理 (复用现有) */}
      <Stack.Screen
        name="ShipmentManagement"
        component={ShipmentManagementScreen}
        options={{ title: t('navigation.shipmentManagement') }}
      />

      {/* 报废记录管理 (复用现有) */}
      <Stack.Screen
        name="DisposalRecordManagement"
        component={DisposalRecordManagementScreen}
        options={{ title: t('navigation.scrapRecords') }}
      />

      {/* Schema 配置 (AI 创建字段) */}
      <Stack.Screen
        name="SchemaConfig"
        component={SchemaConfigScreen}
        options={{ title: t('navigation.formConfiguration') }}
      />

      {/* 低代码页面编辑器 (Track A C-CANVAS-PAGE) */}
      <Stack.Screen
        name="PageEditor"
        component={PageEditorScreen}
        options={{ title: t('navigation.pageEditor'), headerShown: true }}
      />

      {/* 表单模版管理 */}
      <Stack.Screen
        name="FormTemplateList"
        component={FormTemplateListScreen}
        options={{ title: t('navigation.formTemplates') }}
      />
      <Stack.Screen
        name="FormTemplateDetail"
        component={FormTemplateDetailScreen}
        options={{ title: t('navigation.templateDetail') }}
      />

      {/* 规则配置 (Drools 规则 + 状态机) */}
      <Stack.Screen
        name="RuleConfiguration"
        component={RuleConfigurationScreen}
        options={{ title: t('navigation.rules') }}
      />

      {/* AI 智能初始化业务数据 (P1.5) */}
      <Stack.Screen
        name="AIBusinessInit"
        component={AIBusinessInitScreen}
        options={{ title: t('navigation.aiInitialization') }}
      />

      {/* 编码规则配置 */}
      <Stack.Screen
        name="EncodingRuleConfig"
        component={EncodingRuleConfigScreen}
        options={{ title: t('navigation.codingRules') }}
      />

      {/* 编码规则详情/编辑 */}
      <Stack.Screen
        name="CodeRuleDetail"
        component={CodeRuleDetailScreen}
        options={{ title: t('navigation.codingRuleDetail') }}
      />

      {/* 意图配置查看 (只读) */}
      <Stack.Screen
        name="IntentView"
        component={FAIntentViewScreen}
        options={{ title: t('navigation.intentConfiguration') }}
      />

      {/* 意图配置详情 (编辑) */}
      <Stack.Screen
        name="IntentConfigDetail"
        component={IntentConfigDetailScreen}
        options={{ title: t('navigation.intentDetail') }}
      />

      {/* 进销存管理 (工厂版 + 餐饮版通用) */}
      <Stack.Screen
        name="PurchaseOrderList"
        component={PurchaseOrderListScreen}
        options={{ title: t('navigation.purchaseOrders') }}
      />
      <Stack.Screen
        name="PurchaseOrderCreate"
        component={PurchaseOrderCreateScreen}
        options={{ title: t('navigation.newPurchaseOrder') }}
      />
      <Stack.Screen
        name="PurchaseOrderDetail"
        component={PurchaseOrderDetailScreen}
        options={{ title: t('navigation.purchaseOrderDetail') }}
      />
      <Stack.Screen
        name="SalesOrderList"
        component={SalesOrderListScreen}
        options={{ title: t('navigation.salesOrders') }}
      />
      <Stack.Screen
        name="SalesOrderDetail"
        component={SalesOrderDetailScreen}
        options={{ title: t('navigation.salesOrderDetail') }}
      />
      <Stack.Screen
        name="SalesOrderShortageReview"
        component={SalesOrderShortageReviewScreen}
        options={{ title: t('navigation.salesOrderShortages') }}
      />
      <Stack.Screen
        name="FinishedGoodsList"
        component={FinishedGoodsListScreen}
        options={{ title: t('navigation.finishedInventory') }}
      />
      <Stack.Screen
        name="TransferList"
        component={TransferListScreen}
        options={{ title: t('navigation.transferManagement') }}
      />
      <Stack.Screen
        name="TransferDetail"
        component={TransferDetailScreen}
        options={{ title: t('navigation.transferDetail') }}
      />
      <Stack.Screen
        name="ArApOverview"
        component={ArApOverviewScreen}
        options={{ title: t('navigation.receivablesPayables') }}
      />
      <Stack.Screen
        name="PaymentRecord"
        component={PaymentRecordScreen}
        options={{ title: t('navigation.recordReceipt') }}
      />
      {/* SP6 出纳付款屏 (Tier1 #36) */}
      <Stack.Screen
        name="CashierPaymentList"
        component={CashierPaymentListScreen}
        options={{ title: t('navigation.cashierPayment') }}
      />
      {/* SP6 采购异常决策屏 (Tier1 #36) */}
      <Stack.Screen
        name="PurchaseExceptionList"
        component={PurchaseExceptionListScreen}
        options={{ title: t('navigation.purchaseExceptions') }}
      />
      <Stack.Screen
        name="RdRequestCreate"
        component={RdRequestCreateScreen}
        options={{ title: t('navigation.newRdRequest') }}
      />
      <Stack.Screen
        name="PriceList"
        component={PriceListScreen}
        options={{ title: t('navigation.priceList') }}
      />
      <Stack.Screen
        name="ReturnOrderList"
        component={ReturnOrderListScreen}
        options={{ title: t('navigation.returnManagement') }}
      />
      <Stack.Screen
        name="ReturnOrderDetail"
        component={ReturnOrderDetailScreen}
        options={{ title: t('navigation.returnDetail') }}
      />
      <Stack.Screen name="SupplierDeliveryList" component={SupplierDeliveryListScreen} />
      <Stack.Screen name="SupplierDeliveryCreate" component={SupplierDeliveryCreateScreen} />
      <Stack.Screen name="SupplierDeliveryDetail" component={SupplierDeliveryDetailScreen} />
      <Stack.Screen name="PriceAnomalyApproval" component={PriceAnomalyApprovalScreen} />

      {/* 餐饮模块：只为餐饮租户注册，避免工厂角色误入餐饮业务链 */}
    </Stack.Navigator>
  );
}

export default FAManagementStackNavigator;
