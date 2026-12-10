package com.cretas.aims.service.inventory.impl;

import com.cretas.aims.service.canvas.impl.ThresholdResolverServiceImpl;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Import;

@TestConfiguration(proxyBeanMethods = false)
@Import({InventoryLedgerServiceImpl.class, WarehouseLedgerStockPolicy.class, ThresholdResolverServiceImpl.class})
public class WarehouseLedgerTestConfiguration {
}
