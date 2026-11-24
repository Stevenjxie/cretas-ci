/**
 * Warehouse 入库 Stack 导航器
 * 包含: 入库列表、入库详情、新建入库、质检、上架、扫码作业
 */

import { useTranslation } from 'react-i18next';
import React from "react";
import { createNativeStackNavigator } from "@react-navigation/native-stack";
import { WHInboundStackParamList } from "../../types/navigation";

// 导入入库相关页面组件
import WHInboundListScreen from "../../screens/warehouse/inbound/WHInboundListScreen";
import WHInboundDetailScreen from "../../screens/warehouse/inbound/WHInboundDetailScreen";
import WHInspectScreen from "../../screens/warehouse/inbound/WHInspectScreen";
import WHPutawayScreen from "../../screens/warehouse/inbound/WHPutawayScreen";
import WHReceiptCreateScreen from "../../screens/warehouse/inbound/WHReceiptCreateScreen";
import WHPurchaseReceiveListScreen from "../../screens/warehouse/inbound/WHPurchaseReceiveListScreen";
import WHUnorderedInboundReceiveScreen from "../../screens/warehouse/inbound/WHUnorderedInboundReceiveScreen";
import WHScanOperationScreen from "../../screens/warehouse/shared/WHScanOperationScreen";
import WHTransitLedgerScreen from "../../screens/warehouse/inventory/WHTransitLedgerScreen";
import SupplierDeliveryListScreen from "../../screens/inventory/supplier-delivery/SupplierDeliveryListScreen";
import SupplierDeliveryCreateScreen from "../../screens/inventory/supplier-delivery/SupplierDeliveryCreateScreen";
import SupplierDeliveryDetailScreen from "../../screens/inventory/supplier-delivery/SupplierDeliveryDetailScreen";
import PriceAnomalyApprovalScreen from "../../screens/inventory/supplier-delivery/PriceAnomalyApprovalScreen";
import { screenErrorBoundary } from '../../components/common/ScreenErrorBoundary';

const Stack = createNativeStackNavigator<WHInboundStackParamList>();

export function WHInboundStackNavigator() {
  const { t } = useTranslation('home');
  return (
    <Stack.Navigator screenLayout={screenErrorBoundary}
      screenOptions={{
        headerShown: false,
      }}
    >
      {/* 入库列表 */}
      <Stack.Screen name="WHInboundList" component={WHInboundListScreen} />

      {/* 生产结单后的成品实收属于现场入库动作。库存 Tab 收敛隐藏时仍须可达。 */}
      <Stack.Screen
        name="WHTransitLedger"
        component={WHTransitLedgerScreen}
        options={{ title: t('navigation.finishedInbound') }}
      />

      {/* 入库详情 */}
      <Stack.Screen
        name="WHInboundDetail"
        component={WHInboundDetailScreen}
        options={{ title: t('navigation.inboundDetail') }}
      />

      {/* 「新建入库」已删: 它调停用的 POST /material-batches(409), 而且**没有任何地方
          跳它**。仓储侧的正规入库是 WHPurchaseReceiveList / WHUnorderedInboundReceive。 */}

      {/* 质检 */}
      <Stack.Screen
        name="WHInspect"
        component={WHInspectScreen}
        options={{ title: t('navigation.inspection') }}
      />

      {/* 上架 */}
      <Stack.Screen
        name="WHPutaway"
        component={WHPutawayScreen}
        options={{ title: t('navigation.putaway') }}
      />

      {/* 扫码作业 */}
      <Stack.Screen
        name="WHScanOperation"
        component={WHScanOperationScreen}
        options={{ title: t('navigation.scanWork') }}
      />

      {/* W-ABA-1 Day 5: PDF 扫码 → 2-字段收货页 */}
      <Stack.Screen
        name="WHReceiptCreate"
        component={WHReceiptCreateScreen}
        options={{ title: t('navigation.scanInbound') }}
      />

      {/* SP6 Tier1 #25: 无扫码直接选单收货列表 */}
      <Stack.Screen
        name="WHPurchaseReceiveList"
        component={WHPurchaseReceiveListScreen}
        options={{ title: t('navigation.pendingReceipts') }}
      />

      <Stack.Screen
        name="WHUnorderedInboundReceive"
        component={WHUnorderedInboundReceiveScreen}
        options={{ title: t('navigation.unplannedInbound') }}
      />
      <Stack.Screen name="SupplierDeliveryList" component={SupplierDeliveryListScreen} />
      <Stack.Screen name="SupplierDeliveryCreate" component={SupplierDeliveryCreateScreen} />
      <Stack.Screen name="SupplierDeliveryDetail" component={SupplierDeliveryDetailScreen} />
      <Stack.Screen name="PriceAnomalyApproval" component={PriceAnomalyApprovalScreen} />
    </Stack.Navigator>
  );
}

export default WHInboundStackNavigator;
