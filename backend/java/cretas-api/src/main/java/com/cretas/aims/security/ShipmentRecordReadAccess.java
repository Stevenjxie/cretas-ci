package com.cretas.aims.security;

import java.util.Set;

/** Shared any-of permission rule for shipment-record reads. */
public final class ShipmentRecordReadAccess {
    public static final String SALES_WRITE = "sales:read_write";
    public static final String SALES_READ = "sales:read";
    public static final String WAREHOUSE_WRITE = "warehouse:read_write";
    public static final String WAREHOUSE_READ = "warehouse:read";
    public static final Set<String> PERMISSIONS = Set.of(SALES_WRITE, SALES_READ, WAREHOUSE_WRITE, WAREHOUSE_READ);

    private ShipmentRecordReadAccess() {}
}
