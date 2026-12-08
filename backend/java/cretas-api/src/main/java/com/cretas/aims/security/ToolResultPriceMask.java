package com.cretas.aims.security;

import com.cretas.aims.config.PriceSensitiveJacksonConfig;
import com.cretas.aims.dto.customer.CustomerDTO;
import com.cretas.aims.dto.equipment.EquipmentDTO;
import com.cretas.aims.dto.material.MaterialBatchDTO;
import com.cretas.aims.dto.supplier.SupplierDTO;
import com.cretas.aims.entity.ProductionBatch;
import com.cretas.aims.entity.ShipmentRecord;
import com.cretas.aims.entity.finance.Voucher;
import com.cretas.aims.entity.finance.VoucherEntry;
import com.cretas.aims.entity.inventory.InternalTransfer;
import com.cretas.aims.entity.inventory.PurchaseOrder;
import com.cretas.aims.entity.inventory.ReturnOrder;
import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.introspect.BeanPropertyDefinition;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.io.StringWriter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.function.Predicate;

/** Projects tool results while their DTO types and the authenticated caller are still available. */
@Slf4j
public final class ToolResultPriceMask {

    private static final TypeReference<Map<String, Object>> MAP = new TypeReference<>() {};
    private static final Map<ObjectMapper, ObjectMapper> TOOL_MAPPERS = new WeakHashMap<>();

    // Raw rows are only interpreted within the tool and slot that own the DTO contract.
    private record ListSlot(String name, Class<?> dto) {}
    private static final Map<String, ListSlot> RESULT_LISTS = Map.of(
            "material_batch_query", new ListSlot("content", MaterialBatchDTO.class),
            "material_batch_wip_query", new ListSlot("batches", MaterialBatchDTO.class),
            "customer_list", new ListSlot("content", CustomerDTO.class),
            "supplier_list", new ListSlot("content", SupplierDTO.class),
            "equipment_list", new ListSlot("content", EquipmentDTO.class),
            "purchase_order_list", new ListSlot("content", PurchaseOrder.class),
            "return_order_list", new ListSlot("content", ReturnOrder.class),
            "transfer_list", new ListSlot("content", InternalTransfer.class),
            "shipment_query", new ListSlot("content", ShipmentRecord.class),
            "shipment_by_customer", new ListSlot("content", ShipmentRecord.class));
    private static final Set<String> LIST_COUNTS = Set.of(
            "total", "totalElements", "totalPages", "currentPage", "size", "page", "hasMore");

    private ToolResultPriceMask() {}

    public static String writeSuccess(ObjectMapper mapper, String tool, Object data,
                                      Predicate<String> visibility) throws IOException {
        ObjectMapper writer = toolMapper(mapper);
        try (var scope = PriceSensitiveContext.scopedToolSerialization(visibility);
             var purchaseScope = "purchase_order_list".equals(tool)
                     ? PriceSensitiveContext.scopedPurchasePriceForTool() : null) {
            Object body = projectKnownMaps(writer, tool, data);
            StringWriter buffer = new StringWriter();
            try (JsonGenerator json = writer.getFactory().createGenerator(buffer)) {
                json.writeStartObject();
                json.writeBooleanField("success", true);
                json.writeFieldName("data");
                writer.writeValue(json, body);
                json.writeEndObject();
            }
            return buffer.toString();
        }
    }

    private static ObjectMapper toolMapper(ObjectMapper mapper) {
        if (mapper.getRegisteredModuleIds().contains(PriceSensitiveJacksonConfig.MODULE_ID)) {
            return mapper;
        }
        // Some tool entry points have their own mapper. Keep its modules and JSON settings,
        // and install the same property writer as Web on a private copy.
        synchronized (TOOL_MAPPERS) {
            return TOOL_MAPPERS.computeIfAbsent(mapper,
                    source -> source.copy().registerModule(PriceSensitiveJacksonConfig.newPriceSensitiveModule()));
        }
    }

    private static Object projectKnownMaps(ObjectMapper mapper, String tool, Object data) {
        if (tool == null) return data;
        ListSlot slot = RESULT_LISTS.get(tool);
        if (slot != null) {
            return projectList(mapper, tool, slot, data);
        }
        if (!(data instanceof Map<?, ?> body)) {
            return data;
        }
        if ("processing_batch_detail".equals(tool) && body.get("costData") instanceof Map<?, ?> object) {
            Map<Object, Object> result = new LinkedHashMap<>(body);
            result.put("costData", projectRow(mapper, object, properties(mapper, ProductionBatch.class), false, false));
            return result;
        }
        // This tool intentionally returns a hand-written projection. Match it by tool and
        // payload position so other uses of debit/credit keep their own meaning.
        if ("voucher_generate".equals(tool) && body.get("data") instanceof Map<?, ?> voucher) {
            Map<Object, Object> result = new LinkedHashMap<>(body);
            Map<Object, Object> projected = projectRow(mapper, voucher, properties(mapper, Voucher.class), false, false);
            if (voucher.get("entries") instanceof Collection<?> entries) {
                var specs = properties(mapper, VoucherEntry.class);
                projected.put("entries", entries.stream()
                        .map(row -> row instanceof Map<?, ?> map ? projectRow(mapper, map, specs, false, false) : row)
                        .toList());
            }
            result.put("data", projected);
            return result;
        }
        return data;
    }

    private static Object projectList(ObjectMapper mapper, String tool, ListSlot slot, Object data) {
        if (data instanceof JsonNode node && node.isObject()) {
            data = mapper.convertValue(node, MAP);
        }
        var properties = properties(mapper, slot.dto());
        boolean hasDynamicScope = PriceSpecOverride.class.isAssignableFrom(slot.dto());
        boolean restricted = properties.values().stream().map(ToolResultPriceMask::priceSpec)
                .anyMatch(spec -> spec != null && hidesUntypedProperty(spec, hasDynamicScope));
        if (data instanceof Map<?, ?> body) {
            LIST_COUNTS.forEach(key -> {
                if (body.get(key) instanceof Number) PriceSensitiveContext.recordVisible(key);
            });
            if (body.containsKey(slot.name())) {
                Map<Object, Object> result = new LinkedHashMap<>(body);
                result.put(slot.name(), projectRows(mapper, tool, slot, body.get(slot.name()),
                        properties, restricted, hasDynamicScope));
                return result;
            }
            if ("shipment_query".equals(tool) && body.get("found") instanceof Boolean found) {
                Map<Object, Object> detail = new LinkedHashMap<>();
                detail.put("found", found);
                if (body.get("message") instanceof String message) detail.put("message", message);
                if (found && body.get("shipment") instanceof Map<?, ?> row) {
                    detail.put("shipment", projectRow(mapper, row, properties, restricted, false));
                }
                return detail;
            }
            // These tools also return a structured name disambiguation or an empty result.
            if (!restricted) return data;
            Map<Object, Object> counts = new LinkedHashMap<>();
            String marker = com.cretas.aims.ai.tool.SameNameMatches.KEY;
            boolean clarification = body.get(marker) instanceof Map<?, ?>;
            Object nestedData = body.get("data");
            boolean emptyResult = nestedData instanceof Collection<?> empty && empty.isEmpty();
            boolean emptyPage = nestedData instanceof Map<?, ?> page
                    && page.get("content") instanceof Collection<?> rows && rows.isEmpty()
                    && page.get("totalElements") instanceof Number total && total.doubleValue() == 0d
                    && page.entrySet().stream().allMatch(entry -> "content".equals(entry.getKey())
                            || entry.getKey() instanceof String key && LIST_COUNTS.contains(key)
                            && (entry.getValue() instanceof Number || entry.getValue() instanceof Boolean));
            if (clarification || emptyResult || emptyPage) {
                if (body.get("archiveLookup") instanceof Boolean flag) counts.put("archiveLookup", flag);
                if (body.get("message") instanceof String message) counts.put("message", message);
                if (emptyResult) counts.put("data", List.of());
                if (emptyPage) counts.put("data", nestedData);
                if (clarification) {
                    counts.put(marker, projectNameMatch((Map<?, ?>) body.get(marker)));
                    if ("material_batch_query".equals(tool) && body.get("data") instanceof Map<?, ?> named) {
                        counts.put("data", copyScalars(named, Set.of("materialName"), Set.of("matchCount", "suggestionCount")));
                    }
                }
            }
            body.forEach((key, value) -> {
                if (key instanceof String name && LIST_COUNTS.contains(name)
                        && (value instanceof Number || value instanceof Boolean)) {
                    counts.put(key, value);
                }
            });
            if (!counts.equals(body)) {
                log.warn("Tool result body type unresolved: tool={}, expected slot={}", tool, slot.name());
            }
            return counts;
        }
        if (restricted && data != null) {
            log.warn("Tool result body type unresolved: tool={}, expected slot={}", tool, slot.name());
            return null;
        }
        return data;
    }

    private static Map<String, Object> projectNameMatch(Map<?, ?> marker) {
        var result = copyScalars(marker, Set.of("kind", "name", "clarification", "suggestionBasis"),
                Set.of("total", "suggestedTotal"));
        for (String key : List.of("listed", "suggested")) {
            if (marker.get(key) instanceof Collection<?> rows) {
                result.put(key, rows.stream().filter(Map.class::isInstance)
                        .map(row -> copyScalars((Map<?, ?>) row, Set.of("id", "name", "distinguishing", "summary"), Set.of("id")))
                        .toList());
            }
        }
        return result;
    }

    private static Map<String, Object> copyScalars(Map<?, ?> source, Set<String> textKeys, Set<String> numericKeys) {
        Map<String, Object> result = new LinkedHashMap<>();
        textKeys.forEach(key -> {
            Object value = source.get(key);
            if (value instanceof String || (value == null && source.containsKey(key))) result.put(key, value);
        });
        numericKeys.forEach(key -> {
            if (source.get(key) instanceof Number number) result.put(key, number);
        });
        return result;
    }

    private static Object projectRows(ObjectMapper mapper, String tool, ListSlot slot, Object value,
                                      Map<String, BeanPropertyDefinition> properties,
                                      boolean restricted, boolean hasDynamicScope) {
        if (!(value instanceof Collection<?> rows)) {
            if (restricted && value != null) {
                log.warn("Tool result shape unresolved: tool={}, slot={}, expected={} list",
                        tool, slot.name(), slot.dto().getSimpleName());
                return null;
            }
            return value;
        }

        boolean unresolved = false;
        var result = new ArrayList<>(rows.size());
        for (Object row : rows) {
            if (row instanceof JsonNode node && node.isObject()) {
                row = mapper.convertValue(node, MAP);
            }
            if (row == null || slot.dto().isInstance(row)) {
                if (row instanceof MaterialBatchDTO) PriceSensitiveContext.recordVisible("currentQuantity");
                result.add(row);
            } else if (row instanceof Map<?, ?> map) {
                unresolved = true;
                if (slot.dto() == MaterialBatchDTO.class && map.get("currentQuantity") instanceof Number) {
                    PriceSensitiveContext.recordVisible("currentQuantity");
                }
                var projected = projectRow(mapper, map, properties, restricted, hasDynamicScope);
                if (slot.dto() == ShipmentRecord.class && map.get("statusDesc") instanceof String status) {
                    projected.put("statusDesc", status);
                }
                result.add(projected);
            } else {
                unresolved = true;
                result.add(restricted ? null : row);
            }
        }
        if (unresolved && restricted) {
            log.warn("Tool result row type unresolved: tool={}, slot={}, expected={}",
                    tool, slot.name(), slot.dto().getSimpleName());
        }
        return result;
    }

    private static Map<Object, Object> projectRow(ObjectMapper mapper, Map<?, ?> row,
                                                  Map<String, BeanPropertyDefinition> properties,
                                                  boolean knownPropertiesOnly, boolean hasDynamicScope) {
        Map<Object, Object> result = new LinkedHashMap<>();
        row.forEach((key, value) -> {
            BeanPropertyDefinition property = properties.get(key);
            if (property != null || !knownPropertiesOnly) {
                String spec = priceSpec(property);
                boolean hidden = spec != null && hidesUntypedProperty(spec, hasDynamicScope);
                result.put(key, hidden ? null : projectNested(mapper, property, value, knownPropertiesOnly));
                if (spec != null && !hidden) PriceSensitiveContext.recordVisible(property.getName());
            }
        });
        return result;
    }

    private static Object projectNested(ObjectMapper mapper, BeanPropertyDefinition property, Object value,
                                        boolean restricted) {
        if (property == null) return value;
        if (value instanceof JsonNode node && node.isContainerNode()) {
            value = mapper.convertValue(node, Object.class);
        }
        JavaType type = property.getPrimaryType();
        if (value instanceof Collection<?> rows) {
            if (type.isCollectionLikeType()) {
                JavaType elementType = type.getContentType();
                return rows.stream().map(row -> projectNestedBean(mapper, elementType, row, restricted)).toList();
            }
            if (restricted && !type.isArrayType()) {
                if (!java.time.temporal.TemporalAccessor.class.isAssignableFrom(type.getRawClass())) return null;
                try {
                    return mapper.convertValue(rows, type);
                } catch (IllegalArgumentException ignored) {
                    return null;
                }
            }
        }
        return projectNestedBean(mapper, type, value, restricted);
    }

    private static Object projectNestedBean(ObjectMapper mapper, JavaType type, Object value, boolean restricted) {
        Class<?> dto = type.getRawClass();
        if (!dto.getName().startsWith("com.cretas.aims.")) {
            return restricted && value instanceof Map<?, ?> ? null : value;
        }
        if (value == null || dto.isInstance(value)) return value;
        var properties = properties(mapper, dto);
        boolean dynamic = PriceSpecOverride.class.isAssignableFrom(dto);
        boolean hideUnknown = restricted || properties.values().stream().map(ToolResultPriceMask::priceSpec)
                .anyMatch(spec -> spec != null && hidesUntypedProperty(spec, dynamic));
        if (value instanceof Map<?, ?> row) return projectRow(mapper, row, properties, hideUnknown, dynamic);
        return hideUnknown ? null : value;
    }

    private static boolean hidesUntypedProperty(String spec, boolean hasDynamicScope) {
        // A flattened row cannot call its bean's PriceSpecOverride.
        return PriceSensitiveContext.shouldHide(spec) || (hasDynamicScope
                && PriceFieldResponseAdvice.PRICE_VIEW_PERMISSION.equals(spec)
                && PriceSensitiveContext.shouldHide(PriceSensitive.PURCHASE));
    }

    private static Map<String, BeanPropertyDefinition> properties(ObjectMapper mapper, Class<?> dto) {
        Map<String, BeanPropertyDefinition> properties = new LinkedHashMap<>();
        for (BeanPropertyDefinition property : mapper.getSerializationConfig()
                .introspect(mapper.constructType(dto)).findProperties()) {
            if (property.couldSerialize()) properties.put(property.getName(), property);
        }
        return properties;
    }

    private static String priceSpec(BeanPropertyDefinition property) {
        if (property == null || property.getPrimaryMember() == null) return null;
        PriceSensitive annotation = property.getPrimaryMember().getAnnotation(PriceSensitive.class);
        return annotation == null ? null : annotation.permission();
    }
}
