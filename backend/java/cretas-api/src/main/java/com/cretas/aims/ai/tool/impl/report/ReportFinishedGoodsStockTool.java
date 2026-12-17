package com.cretas.aims.ai.tool.impl.report;

import com.cretas.aims.ai.tool.AbstractBusinessTool;
import com.cretas.aims.ai.tool.OperationalCostVisibility;
import com.cretas.aims.ai.tool.PersonalViewGrants;
import com.cretas.aims.ai.tool.ToolRbacGuard;
import com.cretas.aims.entity.Customer;
import com.cretas.aims.entity.enums.InventoryOwnership;
import com.cretas.aims.entity.inventory.FinishedGoodsBatch;
import com.cretas.aims.entity.inventory.FinishedGoodsBatch.Status;
import com.cretas.aims.i18n.InterfaceMessages;
import com.cretas.aims.repository.CustomerRepository;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.security.BusinessRowScope;
import com.cretas.aims.security.PriceMaskResolver;
import com.cretas.aims.service.inventory.SalesService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.*;

@Component
public class ReportFinishedGoodsStockTool extends AbstractBusinessTool {
    @Autowired private SalesService sales;
    @Autowired private ToolRbacGuard guard;
    @Autowired private PriceMaskResolver prices;
    @Autowired private CustomerRepository customers;
    @Autowired private BusinessRowScope scope;
    @Autowired private PersonalViewGrants grants;

    @Override public String getToolName() { return "report_finished_goods_stock"; }
    @Override public String getDescription() {
        return "查询当前成品库存的批次、货权、可用数量与待检或冻结数量。";
    }
    @Override public AccessMode getAccessMode() { return AccessMode.READ; }
    @Override public Set<String> getRequiredPermissions() {
        return Set.of("sales:read_write", "sales:read", "inventory:read", "quality:read", "quality:read_write");
    }
    @Override public Map<String, Object> getParametersSchema() {
        return Map.of("type", "object", "properties", Map.of(), "additionalProperties", false);
    }
    @Override protected List<String> getRequiredParameters() { return List.of(); }
    @Override protected boolean rejectUnknownReadFilters() { return true; }

    private record Product(String id, String unit) {}
    private static final int LOT_LIMIT = 50;
    private static final Set<String> HELD = Set.of(Status.PENDING_INSPECTION, Status.FROZEN, Status.DEFECTIVE);

    private static final class Totals {
        BigDecimal available = BigDecimal.ZERO;
        BigDecimal held = BigDecimal.ZERO;
        int availableCount;
        int heldCount;
        void add(String status, BigDecimal quantity) {
            if (HELD.contains(status)) {
                held = held.add(quantity);
                heldCount++;
            } else if (Status.AVAILABLE.equals(status)) {
                available = available.add(quantity);
                availableCount++;
            }
        }
        Map<String, Object> values() {
            return Map.of("availableQuantity", available, "availableBatchCount", availableCount,
                    "heldQuantity", held, "heldBatchCount", heldCount);
        }
    }

    private static final class Summary {
        final String name;
        final Totals total = new Totals();
        final Map<String, Totals> byOwnership = new LinkedHashMap<>();
        Summary(String name) { this.name = name; }
        void add(FinishedGoodsBatch batch, BigDecimal quantity) {
            total.add(batch.getStatus(), quantity);
            String key = Objects.toString(batch.getOwnership(), "UNKNOWN");
            byOwnership.computeIfAbsent(key, k -> new Totals()).add(batch.getStatus(), quantity);
        }
        Map<String, Object> render(Product product, StringJoiner text) {
            var data = new LinkedHashMap<>(total.values());
            data.put("productTypeId", product.id());
            data.put("productName", name);
            data.put("unit", product.unit());
            var split = new LinkedHashMap<String, Object>();
            byOwnership.forEach((key, value) -> split.put(key, value.values()));
            data.put("byOwnership", split);
            text.add(InterfaceMessages.text("finishedStock.product", Objects.toString(name, product.id()),
                    total.available.stripTrailingZeros().toPlainString(), product.unit(), total.availableCount,
                    total.held.stripTrailingZeros().toPlainString(), total.heldCount));
            if (total.available.signum() == 0 && total.held.signum() > 0) {
                String hint = InterfaceMessages.text("finishedStock.release");
                data.put("nextStep", hint);
                text.add(hint);
            }
            return data;
        }
    }

    @Override
    protected Map<String, Object> doExecute(String factoryId, Map<String, Object> params, Map<String, Object> context) {
        var actor = guard.subjectOf(context).orElseThrow(SecurityException::new);
        if (actor.type() != AuthenticatedActorType.FACTORY_USER || !factoryId.equals(actor.factoryId())
                || !guard.hasAnyPermission(context, getRequiredPermissions().toArray(String[]::new))) {
            throw new SecurityException("NO_PERMISSION");
        }
        boolean mask = prices.shouldMaskToolPrice(actor);
        boolean maskCost = prices.shouldMaskOperationalCost()
                || !replyShowsPriceSpec(context, com.cretas.aims.security.PriceSensitive.PURCHASE);
        var products = new LinkedHashMap<Product, Summary>();
        var lots = new ArrayList<Map<String, Object>>();
        int lotsCount = 0;
        var owners = new HashMap<String, Optional<Customer>>();
        int page = 1;
        while (true) {
            var result = sales.getFinishedGoodsBatches(factoryId, page, 200);
            for (var batch : result.getContent()) {
                var product = new Product(batch.getProductTypeId(), batch.getUnit());
                BigDecimal quantity = Status.REVERSED.equals(batch.getStatus())
                        ? BigDecimal.ZERO : batch.getAvailableQuantity();
                products.computeIfAbsent(product, k -> new Summary(batch.getProductName())).add(batch, quantity);
                if (quantity.signum() == 0) continue;
                // SalesService orders by createdAt DESC, id DESC. Count every page, project only the newest lots.
                if (++lotsCount > LOT_LIMIT) continue;
                var lot = new LinkedHashMap<String, Object>();
                lot.put("productTypeId", product.id());
                lot.put("productName", batch.getProductName());
                lot.put("batchNumber", batch.getBatchNumber());
                lot.put("status", batch.getStatus());
                lot.put("availableQuantity", quantity);
                lot.put("negative", quantity.signum() < 0);
                lot.put("zero", quantity.signum() == 0);
                lot.put("unit", product.unit());
                lot.put("ownership", batch.getOwnership());
                if (batch.getOwnership() == InventoryOwnership.CUSTOMER_OWNED && batch.getOwnerCustomerId() != null) {
                    owners.computeIfAbsent(batch.getOwnerCustomerId(), id -> visibleOwner(factoryId, id, context))
                            .ifPresent(owner -> {
                                lot.put("ownerCustomerId", owner.getId());
                                lot.put("ownerCustomerName", owner.getName());
                            });
                }
                lot.put("warehouseId", batch.getWarehouseId());
                lot.put("storageLocation", batch.getStorageLocation());
                lot.put("productionDate", Objects.toString(batch.getProductionDate(), null));
                lot.put("expireDate", Objects.toString(batch.getExpireDate(), null));
                lot.put("unitPrice", mask ? null : batch.getUnitPrice());
                lot.put("unitCost", maskCost ? null : batch.getUnitCost());
                lots.add(lot);
            }
            if (page++ >= result.getTotalPages()) break;
        }
        var text = new StringJoiner("\n");
        text.add(InterfaceMessages.text(products.isEmpty() ? "finishedStock.empty" : "finishedStock.title"));
        var summaries = new ArrayList<Map<String, Object>>();
        products.forEach((product, summary) -> summaries.add(summary.render(product, text)));
        if (maskCost && lotsCount > 0) text.add(OperationalCostVisibility.notice());
        if (lotsCount > LOT_LIMIT) {
            text.add(InterfaceMessages.text("finishedStock.truncated", LOT_LIMIT, lotsCount));
            return Map.of("message", text.toString(), "products", summaries, "lots", lots,
                    "lotsTruncated", true, "lotsCount", lotsCount);
        }
        return Map.of("message", text.toString(), "products", summaries, "lots", lots);
    }

    private Optional<Customer> visibleOwner(String factory, String id, Map<String, Object> context) {
        if (!guard.hasAnyPermission(context, "sales:read", "sales:read_write", "finance:read", "finance:read_write")) {
            return Optional.empty();
        }
        var access = scope.recordAccessForExecution(factory, getUserId(context), getUserRole(context));
        var creators = PersonalViewGrants.customerNameOwners(grants, access == null ? List.of() : access.creatorIds(), context);
        return customers.findByIdAndFactoryId(id, factory)
                .filter(customer -> BusinessRowScope.isCustomerVisible(factory, customer, creators));
    }
}
