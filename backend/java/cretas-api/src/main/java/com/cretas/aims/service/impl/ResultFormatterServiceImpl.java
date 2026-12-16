package com.cretas.aims.service.impl;

import com.cretas.aims.ai.tool.impl.production.ProductionDemandQueryTool;
import com.cretas.aims.dto.ai.IntentExecuteResponse;
import com.cretas.aims.entity.enums.MaterialBatchStatus;
import com.cretas.aims.service.ResultFormatterService;
import com.cretas.aims.service.finance.StatementAmountAccess;
import com.cretas.aims.service.finance.VoucherReportScope;
import com.cretas.aims.i18n.AiOutputLanguage;
import com.cretas.aims.i18n.OutputMessages;
import com.cretas.aims.i18n.RequestLocaleContext;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.text.DecimalFormat;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;

/**
 * 结果格式化服务实现
 * 根据意图类型将 resultData 转换为自然语言文本
 *
 * @author Cretas Team
 * @version 2.0.0 (v6 enhanced)
 * @since 2026-01-18
 */
@Slf4j
@Service
public class ResultFormatterServiceImpl implements ResultFormatterService {

    private static final DateTimeFormatter DATE_FORMATTER = DateTimeFormatter.ofPattern("MM月dd日");
    private static final DateTimeFormatter DATETIME_FORMATTER = DateTimeFormatter.ofPattern("MM月dd日 HH:mm");
    private static final DecimalFormat AMOUNT_FORMATTER = new DecimalFormat("#,##0.00");
    private static final DecimalFormat QUANTITY_FORMATTER = new DecimalFormat("#,##0.##");

    /** 价格 / 财务可见性的唯一判定 (与 HTTP 响应层同一个)。没装配时不从数据渲染 (fail closed)。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.cretas.aims.security.PriceFieldResponseAdvice priceView;

    @org.springframework.beans.factory.annotation.Autowired
    private StatementAmountAccess statementAmountAccess;
    private static final java.util.Set<String> STATEMENT_INTENTS = java.util.Set.of(
            "INCOME_STATEMENT_QUERY", "BALANCE_SHEET_QUERY", "CASHFLOW_STATEMENT_QUERY");

    @Override
    public IntentExecuteResponse formatAndSet(IntentExecuteResponse response, Long viewerUserId) {
        if (response == null) {
            return null;
        }
        if (response.getResultData() != null && STATEMENT_INTENTS.contains(String.valueOf(response.getIntentCode())))
            return formatStatementReply(response, viewerUserId);
        IntentExecuteResponse view = response;
        if (response.getResultData() != null) {
            if (priceView == null) {
                log.warn("ResultFormatter: 价格可见性组件未装配, 不从结果数据渲染文字 (fail closed)");
                return response;
            }
            view = IntentExecuteResponse.builder()
                    .intentCode(response.getIntentCode())
                    .intentCategory(response.getIntentCategory())
                    .status(response.getStatus())
                    .message(response.getMessage())
                    .resultData(priceView.maskedViewFor(response.getResultData(), viewerUserId))
                    .build();
        }
        // showsSpec(SALES) gates shipment unitPrice and totalAmount in text, even when the caller view retains them.
        boolean showShipmentPrices = "SHIPMENT".equals(view.getIntentCategory()) && priceView != null
                && priceView.showsSpec(viewerUserId, com.cretas.aims.security.PriceSensitive.SALES);
        String formatted = format(view, showShipmentPrices);
        if (formatted != null && !formatted.isEmpty()) {
            // 只读执行写明的默认 / 被替换的口径 (metadata.readNotices) 不能被重新格式化冲掉 (Steve 2026-11-12 口径)
            response.setFormattedText(com.cretas.aims.ai.tool.ReadReplyNotices.prefix(formatted,
                    com.cretas.aims.ai.tool.ReadReplyNotices.texts(response.getMetadata())));
            // A paging notice before the placeholder defeats the generic message fallback.
            if ("SHIPMENT_QUERY".equals(view.getIntentCode()) && view.getResultData() instanceof Map<?, ?> data
                    && (data.get("content") instanceof List<?> rows && !rows.isEmpty()
                        || Boolean.TRUE.equals(data.get("found")) && data.get("shipment") instanceof Map<?, ?>)) {
                response.setMessage(response.getFormattedText());
            }
        }
        return response;
    }

    /** 去掉「时间没用上」标记后照常格式化, 供在前面加提示用。 */
    private String formatIgnoringTimeNotice(IntentExecuteResponse response, boolean showShipmentPrices) {
        Map<String, Object> data = new java.util.LinkedHashMap<>();
        ((Map<?, ?>) response.getResultData()).forEach((k, v) -> data.put(String.valueOf(k), v));
        data.remove(com.cretas.aims.ai.tool.TimeRangeFilter.NOT_APPLIED);
        // Skill 包了一层 ({toolName: result, _toolCount: 1}): 标记在里面, 那一层也要去掉, 否则会再进一次前缀分支
        Object inner = com.cretas.aims.ai.tool.TimeRangeFilter.toolResultOf(response.getResultData());
        if (inner != response.getResultData() && inner instanceof Map<?, ?> innerMap) {
            for (Map.Entry<String, Object> e : data.entrySet()) {
                if (e.getValue() == innerMap) {
                    Map<String, Object> stripped = new java.util.LinkedHashMap<>();
                    innerMap.forEach((k, v) -> stripped.put(String.valueOf(k), v));
                    stripped.remove(com.cretas.aims.ai.tool.TimeRangeFilter.NOT_APPLIED);
                    e.setValue(stripped);
                }
            }
        }
        return format(IntentExecuteResponse.builder()
                .intentCode(response.getIntentCode())
                .intentCategory(response.getIntentCategory())
                .status(response.getStatus())
                .message(response.getMessage())
                .resultData(data)
                .build(), showShipmentPrices);
    }

    @Override
    public String format(IntentExecuteResponse response) {
        return format(response, false);
    }

    private String format(IntentExecuteResponse response, boolean showShipmentPrices) {
        // 点名原料的当前剩余合计: 不管下面走哪个模板 (0 条 / 列表 / 时间提示 / 通用) 都在最后补一行
        return withCurrentRemaining(response, formatReply(response, showShipmentPrices));
    }

    private String formatReply(IntentExecuteResponse response, boolean showShipmentPrices) {
        if (response == null || response.getResultData() == null) {
            return response != null ? response.getMessage() : null;
        }

        String intentCode = response.getIntentCode();
        String intentCategory = response.getIntentCategory();
        Object resultData = response.getResultData();
        if ("MATERIAL_BATCH_QUERY".equals(intentCode) && response.getStatus() != null
                && !"SUCCESS".equals(response.getStatus())) {
            return response.getMessage();
        }

        try {
            if ("MATERIAL_BATCH_QUERY".equals(intentCode) && "SUCCESS".equals(response.getStatus())) {
                Map<String, Object> batchData = asMap(com.cretas.aims.ai.tool.TimeRangeFilter.toolResultOf(resultData));
                Map<String, Object> conditions = batchData == null ? null : asMap(batchData.get("queryConditions"));
                String name = conditions == null ? null : getString(conditions, "materialName");
                if (batchData != null && batchData.get("totalElements") instanceof Number total
                        && total.longValue() == 0 && name != null && !name.isBlank()) {
                    StringBuilder detail = new StringBuilder("没有找到名为 ").append(name);
                    Map<String, Object> appliedStatus = asMap(batchData.get("appliedStatusFilter"));
                    if (conditions.get("status") != null) {
                        Object label = appliedStatus == null ? conditions.get("status") : appliedStatus.get("label");
                        detail.append("、状态为 ").append(label);
                    }
                    if (conditions.get("batchNumber") != null) detail.append("、批次号为 ").append(conditions.get("batchNumber"));
                    if (conditions.get("startDate") != null) detail.append("、入库日期不早于 ").append(conditions.get("startDate"));
                    if (conditions.get("endDate") != null) detail.append("、入库日期不晚于 ").append(conditions.get("endDate"));
                    if (conditions.get("materialTypeId") != null) detail.append("、类型 ID 为 ").append(conditions.get("materialTypeId"));
                    return detail.append(" 的原料批次（0 条）").toString();
                }
            }
            // B476: 黑湖来源工厂的生产类回答由 Python 按同一口径生成 (或明确的读数失败), 原样返回, 不再套本系统模板
            String blacklake = com.cretas.aims.ai.tool.BlacklakeSourceAnswer.reply(resultData);
            if (blacklake != null) {
                return blacklake;
            }
            // 按状态筛过却一条都没有: 点名筛选条件, 不走各意图「当前暂无 XX 记录」的模板 (那读起来像整个库是空的)
            String emptyFiltered = com.cretas.aims.ai.tool.StatusFilter.emptyFilteredReply(resultData);
            if (emptyFiltered != null) {
                return emptyFiltered;
            }
            // 口径规则 8: 名字命中多个 (或 0 个) 时列出全部并标区分字段, 不走各意图模板 (模板会把列表吞成「查询成功」)
            String sameName = com.cretas.aims.ai.tool.SameNameMatches.reply(resultData);
            if (sameName != null) {
                return sameName;
            }
            // 用户说了时间, 这个工具却不能按时间筛: 回复开头说出来, 再给不限时间的结果 (⛔ 不静默当成按时间查过)
            String timeNotice = com.cretas.aims.ai.tool.TimeRangeFilter.notAppliedNotice(resultData);
            if (timeNotice != null) {
                String rest = formatIgnoringTimeNotice(response, showShipmentPrices);
                return rest == null ? timeNotice : timeNotice + "\n" + rest;
            }
            // The bound scheduling Skill already rendered the approved tool result. Preserve
            // that reply through final formatting so the generic placeholder cannot trigger summarization.
            String schedule = ProductionDemandQueryTool.validatedSkillReply(response).orElse(null);
            if (schedule != null) {
                return schedule;
            }
            String shortageOverview = formatShortageOverview(resultData);
            if (shortageOverview != null) {
                return shortageOverview;
            }
            if ("PURCHASE_ORDER_LIST".equals(intentCode) || "PURCHASE_ORDER_PERIOD_SUMMARY".equals(intentCode)) {
                String purchase = formatPurchaseOrders(intentCode, resultData);
                if (purchase != null) return purchase;
            }
            // 根据意图分类选择格式化器
            String formatted = switch (intentCategory) {
                case "SHIPMENT" -> formatShipmentResult(intentCode, resultData, showShipmentPrices);
                case "MATERIAL" -> formatMaterialResult(intentCode, resultData);
                case "QUALITY" -> formatQualityResult(intentCode, resultData);
                case "PRODUCTION" -> formatProductionResult(intentCode, resultData);
                case "REPORT", "ANALYSIS" -> formatReportResult(intentCode, resultData);
                case "HR" -> formatHRResult(intentCode, resultData);
                case "CRM" -> formatCRMResult(intentCode, resultData);
                case "ALERT" -> formatAlertResult(intentCode, resultData);
                case "EQUIPMENT" -> formatEquipmentResult(intentCode, resultData);
                case "FOOD_KNOWLEDGE" -> formatFoodKnowledgeResult(resultData, response.getMessage());
                default -> formatGenericResult(resultData);
            };

            // If specific formatter returned non-null, prefer it (even if short — empty-state messages are valid)
            if (formatted != null) {
                // Only upgrade to handler message if it's significantly longer and formatted is very short
                String handlerMsg = response.getMessage();
                if (formatted.length() < 15 && handlerMsg != null && handlerMsg.length() >= 30) {
                    return handlerMsg;
                }
                return formatted;
            }

            // Formatter returned null — try handler message, then generic
            String handlerMsg = response.getMessage();
            if (handlerMsg != null && handlerMsg.length() >= 20) {
                return handlerMsg;
            }
            String generic = formatGenericResult(resultData);
            if (generic != null) return generic;
            return handlerMsg;
        } catch (Exception e) {
            log.warn("格式化结果失败: intentCode={}, error={}", intentCode, e.getMessage());
            return response.getMessage();
        }
    }

    private String formatPurchaseOrders(String intentCode, Object resultData) {
        Map<String, Object> data = asMap(com.cretas.aims.ai.tool.TimeRangeFilter.toolResultOf(resultData));
        if (data == null || !(data.get("totalElements") instanceof Number total)) return null;

        StringBuilder reply = new StringBuilder();
        String period = com.cretas.aims.ai.tool.TimeRangeFilter.appliedLabel(data);
        if (period != null) reply.append("下单日期 ").append(period).append("，");
        reply.append("采购订单共 ").append(total.longValue()).append(" 单");
        if ("PURCHASE_ORDER_PERIOD_SUMMARY".equals(intentCode)) {
            Map<String, Object> amount = asMap(data.get("orderAmount"));
            if (amount != null && amount.get("totalAmount") instanceof Number value) {
                reply.append("，下单金额（未税）¥").append(AMOUNT_FORMATTER.format(value));
            } else {
                reply.append("，当前权限无法查看下单金额");
            }
            return reply.append("。台账口径包含草稿和已取消的订单。").toString();
        }

        List<Map<String, Object>> orders = getList(data, "content");
        if (orders == null) return reply.append("。").toString();
        for (Map<String, Object> order : orders) {
            String status = getString(order, "status");
            String statusLabel = status == null ? "未记录状态"
                    : java.util.Arrays.stream(com.cretas.aims.entity.enums.PurchaseOrderStatus.values())
                    .filter(value -> value.name().equals(status)).findFirst()
                    .map(com.cretas.aims.entity.enums.PurchaseOrderStatus::getDisplayName).orElse(status);
            String supplier = getString(order, "supplierName");
            if (supplier == null || supplier.isBlank()) supplier = getString(order, "supplierId");
            reply.append("\n- ").append(getString(order, "orderNumber"))
                    .append("｜").append(supplier == null || supplier.isBlank() ? "未记录供应商" : supplier)
                    .append("｜").append(getString(order, "orderDate"))
                    .append("｜").append(statusLabel);
            if (order.get("totalAmount") instanceof Number amount) {
                reply.append("｜下单金额（未税）¥").append(AMOUNT_FORMATTER.format(amount));
            }
        }
        return reply.toString();
    }

    // ==================== 食品知识库 格式化 ====================

    private String formatFoodKnowledgeResult(Object resultData, String handlerMessage) {
        // 食品知识库回复: resultData 含 answer/citations，message 含完整答案
        // 直接使用 message (handler 已构建好格式化答案)，避免 generic formatter 只输出元数据
        if (handlerMessage != null && handlerMessage.length() >= 20) {
            return handlerMessage;
        }
        // fallback: 从 resultData.answer 提取
        Map<String, Object> data = asMap(resultData);
        if (data != null) {
            String answer = getString(data, "answer");
            if (answer != null && answer.length() >= 20) {
                return answer;
            }
        }
        return handlerMessage;
    }

    // ==================== 出货/发货 格式化 ====================

    private String formatShipmentResult(String intentCode, Object resultData, boolean showPrices) {
        Map<String, Object> data = asMap(resultData);
        if (data == null) return null;

        return switch (intentCode) {
            case "SHIPMENT_QUERY", "SHIPMENT_BY_DATE", "SHIPMENT_BY_CUSTOMER" -> formatShipmentList(data, showPrices);
            case "SHIPMENT_CREATE" -> formatShipmentCreated(data);
            case "SHIPMENT_STATS" -> formatShipmentStats(data);
            case "TRACE_BATCH", "TRACE_FULL" -> formatTraceResult(data);
            default -> formatGenericList(data);
        };
    }

    private String formatShipmentList(Map<String, Object> data, boolean showPrices) {
        if (Boolean.FALSE.equals(data.get("found"))) {
            String message = getString(data, "message");
            return message == null || message.isBlank() ? "未找到该出货单。" : message;
        }
        StringBuilder sb = new StringBuilder();

        List<Map<String, Object>> content = getList(data, "content");
        Map<String, Object> shipment = asMap(data.get("shipment"));
        if (Boolean.TRUE.equals(data.get("found")) && shipment != null) content = List.of(shipment);
        Integer total = getInteger(data, "totalElements");
        Integer currentPage = getInteger(data, "currentPage");
        if (currentPage == null) currentPage = getInteger(data, "page");
        Integer totalPages = getInteger(data, "totalPages");

        if (content == null || content.isEmpty()) {
            return "当前暂无出货记录。可在出货管理模块创建新的出货单。";
        }

        sb.append(String.format("查询到 %d 条出货记录", total != null ? total : content.size()));
        if (totalPages != null && totalPages > 1) {
            sb.append(String.format("（第 %d/%d 页）", (currentPage != null ? currentPage + 1 : 1), totalPages));
        }
        sb.append("：\n\n");

        int count = 0;
        BigDecimal totalAmount = BigDecimal.ZERO;
        int pricedRows = 0;
        for (Map<String, Object> item : content) {
            String shipmentNumber = getString(item, "shipmentNumber");
            String productName = getString(item, "productName");
            BigDecimal quantity = getBigDecimal(item, "quantity");
            String unit = getString(item, "unit");
            String status = translateStatus(getString(item, "status"));
            LocalDate shipmentDate = getLocalDate(item, "shipmentDate");
            BigDecimal unitPrice = showPrices ? getBigDecimal(item, "unitPrice") : null;
            BigDecimal amount = showPrices ? getBigDecimal(item, "totalAmount") : null;

            sb.append(String.format("%d. %s | %s %s%s | %s",
                    ++count,
                    shipmentNumber != null ? shipmentNumber : "无单号",
                    productName != null ? productName : "未知产品",
                    quantity != null ? QUANTITY_FORMATTER.format(quantity) : "?",
                    unit != null ? unit : "",
                    status));

            if (shipmentDate != null) {
                sb.append(" | ").append(shipmentDate.format(DATE_FORMATTER));
            }
            if (unitPrice != null) sb.append(String.format(java.util.Locale.ROOT, " | 单价 ¥%,.2f", unitPrice));
            if (amount != null) {
                sb.append(String.format(java.util.Locale.ROOT, " | 金额 ¥%,.2f", amount));
                totalAmount = totalAmount.add(amount);
                pricedRows++;
            }
            sb.append("\n");
        }

        if (pricedRows > 1 && pricedRows == content.size()) {
            sb.append(String.format(java.util.Locale.ROOT, "\n本页合计金额：¥%,.2f", totalAmount));
        }

        return sb.toString();
    }

    private String formatShipmentCreated(Map<String, Object> data) {
        String shipmentNumber = getString(data, "shipmentNumber");
        String status = translateStatus(getString(data, "status"));
        return String.format("出货单创建成功！单号：%s，状态：%s", shipmentNumber, status);
    }

    private String formatShipmentStats(Map<String, Object> data) {
        if (Boolean.TRUE.equals(data.get("needMoreInfo"))) return getString(data, "message");
        if (data.get("stats") instanceof Map && data.get("summary") instanceof String summary && !summary.isBlank()) {
            return summary;
        }
        StringBuilder sb = new StringBuilder("出货统计：\n");

        Integer totalCount = getInteger(data, "totalCount");
        BigDecimal totalAmount = getBigDecimal(data, "totalAmount");
        BigDecimal totalQuantity = getBigDecimal(data, "totalQuantity");

        if (totalCount != null) sb.append(String.format("• 总出货单数：%d 单\n", totalCount));
        if (totalQuantity != null) sb.append(String.format("• 总出货数量：%s\n", QUANTITY_FORMATTER.format(totalQuantity)));
        if (totalAmount != null) sb.append(String.format("• 总金额：¥%s", AMOUNT_FORMATTER.format(totalAmount)));

        // 空数据兜底：避免返回仅 "出货统计：\n"
        if (totalCount == null && totalAmount == null && totalQuantity == null) {
            sb.append("当前查询周期内暂无出货记录。可在出货管理模块查看历史出货数据。");
        }

        return sb.toString();
    }

    private String formatTraceResult(Map<String, Object> data) {
        // 按销售单追溯 / 查不到：工具已经写好分段文字，原样给用户，不再退回只剩「批次号」的壳
        String message = getString(data, "message");
        if (message != null && !message.isBlank()
                && (data.containsKey("salesOrderNo") || Boolean.FALSE.equals(data.get("found")))) {
            return message;
        }
        StringBuilder sb = new StringBuilder("溯源信息：\n");
        String batchNumber = getString(data, "batchNumber");
        if (batchNumber != null) {
            sb.append(String.format("批次号：%s\n", batchNumber));
        }
        String materialName = getString(data, "materialName");
        if (materialName != null) sb.append(String.format("物料名称：%s\n", materialName));
        String status = getString(data, "status");
        if (status != null) sb.append(String.format("状态：%s\n", translateStatus(status)));
        Map<String, Object> traceInfo = asMap(data.get("traceInfo"));
        if (traceInfo != null) {
            Integer materialCount = getInteger(traceInfo, "materialCount");
            if (materialCount != null) {
                sb.append(materialCount == 0 ? "没有关联的原料批次记录。\n"
                        : "关联原料记录：" + materialCount + " 条\n");
            }
            Integer shipmentCount = getInteger(traceInfo, "shipmentCount");
            if (shipmentCount != null) {
                sb.append(shipmentCount == 0 ? "没有关联的出货记录。\n"
                        : "出货记录：" + shipmentCount + " 条\n");
            }
        }
        // 空数据兜底
        if (batchNumber == null && materialName == null) {
            sb.append("请提供批次号或物料名称以查询溯源信息。示例：「溯源 BAT-20250101-001」");
        }
        return sb.toString();
    }

    // ==================== 原料/库存 格式化 ====================

    private String formatMaterialResult(String intentCode, Object resultData) {
        Map<String, Object> data = asMap(resultData);
        if (data == null) return null;

        return switch (intentCode) {
            case "MATERIAL_BATCH_QUERY", "MATERIAL_STOCK_QUERY" -> formatMaterialList(data);
            case "MATERIAL_BATCH_CREATE" -> formatMaterialCreated(data);
            case "MATERIAL_LOW_STOCK_ALERT" -> formatLowStockAlert(data);
            case "PROCESSING_BATCH_LIST" -> formatProcessingBatchList(data);
            case "PROCESSING_BATCH_DETAIL" -> formatProcessingBatchDetail(data);
            case "MATERIAL_EXPIRING_ALERT" -> formatExpiringAlert(data);
            default -> formatGenericList(data);
        };
    }

    private String formatMaterialList(Map<String, Object> data) {
        StringBuilder sb = new StringBuilder();

        List<Map<String, Object>> content = getList(data, "content");
        Integer total = getInteger(data, "totalElements");

        if (content == null || content.isEmpty()) {
            if (total != null && total > 0) {
                return "当前页没有原料批次，符合条件的批次共 " + total + " 条。";
            }
            return "当前暂无原料批次记录。可通过「入库」录入新原料。";
        }

        sb.append(String.format("查询到 %d 条原料记录：\n\n", total != null ? total : content.size()));

        int count = 0;
        for (Map<String, Object> item : content) {
            if (count >= 5) {
                sb.append(String.format("\n... 还有 %d 条记录", content.size() - 5));
                break;
            }

            String batchNumber = getString(item, "batchNumber");
            String materialName = getString(item, "materialName");
            BigDecimal quantity = getBigDecimal(item, "currentQuantity");
            if (quantity == null) quantity = getBigDecimal(item, "remainingQuantity");
            if (quantity == null && !item.containsKey("currentQuantity")) quantity = getBigDecimal(item, "quantity");
            boolean receiptOnly = quantity == null;
            if (receiptOnly) quantity = getBigDecimal(item, "receiptQuantity");
            String unit = getString(item, "quantityUnit");
            if (unit == null || unit.isBlank()) unit = getString(item, "unit");
            String status = formatMaterialStatus(getString(item, "status"));
            String quantityText = quantity != null
                    ? (receiptOnly ? "入库数量 " : "账面数量 ") + QUANTITY_FORMATTER.format(quantity) + (unit != null ? unit : "")
                    : "数量未提供";

            sb.append(String.format("%d. %s | %s | %s | %s\n",
                    ++count,
                    batchNumber != null ? batchNumber : "无批号",
                    materialName != null ? materialName : "未知原料",
                    quantityText,
                    status));
        }

        return sb.toString();
    }

    /**
     * STOCK-REMAINING-TOTAL-1215: 点名原料的「当前剩余合计（不限入库日期）」一行; 工具没给 = null。
     * 批次列表按入库日期窗口筛过时, 这一行说明它不受窗口限制。
     */
    private String withCurrentRemaining(IntentExecuteResponse response, String reply) {
        if (reply == null || response == null || !"MATERIAL_BATCH_QUERY".equals(response.getIntentCode())
                || !"SUCCESS".equals(response.getStatus()) || reply.contains(CURRENT_REMAINING_LABEL)) {
            return reply;
        }
        String line = currentRemainingLine(asMap(com.cretas.aims.ai.tool.TimeRangeFilter.toolResultOf(response.getResultData())));
        return line == null ? reply : reply.stripTrailing() + "\n\n" + line;
    }

    private static final String CURRENT_REMAINING_LABEL = "当前剩余合计（不限入库日期";

    private String currentRemainingLine(Map<String, Object> data) {
        Map<String, Object> remaining = data == null ? null
                : asMap(data.get(com.cretas.aims.ai.tool.impl.material.MaterialBatchQueryTool.CURRENT_REMAINING));
        if (remaining == null) return null;
        Map<String, Object> conditions = asMap(data.get("queryConditions"));
        boolean usableOnly = Boolean.TRUE.equals(remaining.get("usableOnly"));
        String label = usableOnly ? CURRENT_REMAINING_LABEL + "，只算可用批次）："
                : conditions != null && conditions.get("status") != null
                ? CURRENT_REMAINING_LABEL + "，状态同上）：" : CURRENT_REMAINING_LABEL + "）：";
        if (!Boolean.TRUE.equals(remaining.get("complete"))) {
            return label + "暂时算不出，有批次没有账面数量或批次太多。";
        }
        long batches = remaining.get("batchCount") instanceof Number n ? n.longValue() : 0;
        List<Map<String, Object>> totals = getList(remaining, "byUnit");
        List<Map<String, Object>> excluded = getList(remaining, "excluded");
        StringBuilder line = new StringBuilder(label);
        if (batches == 0 || totals == null || totals.isEmpty()) {
            line.append(usableOnly ? "0（没有可用批次）" : "0（没有任何批次）");
        } else {
            line.append(quantitiesByUnit(totals)).append("（共 ").append(batches).append(" 批）");
        }
        if (!usableOnly) return line.toString();
        // 没说状态: 合计只算可用; 其它状态有量的逐类单列, 不并入合计也不藏
        line.append("。已过期、质检中、已用完等其他状态不计入");
        if (excluded != null && !excluded.isEmpty()) {
            line.append("；另有");
            for (int i = 0; i < excluded.size(); i++) {
                if (i > 0) line.append("，");
                line.append(getString(excluded.get(i), "label")).append(" ")
                        .append(quantitiesByUnit(getList(excluded.get(i), "byUnit")));
            }
        }
        return line.append("。").toString();
    }

    /** 「32kg、4箱」; 没有单位的量不写成光秃秃的数, 标「单位未知」。 */
    private String quantitiesByUnit(List<Map<String, Object>> totals) {
        StringBuilder text = new StringBuilder();
        for (int i = 0; totals != null && i < totals.size(); i++) {
            BigDecimal quantity = getBigDecimal(totals.get(i), "quantity");
            String unit = getString(totals.get(i), "unit");
            String amount = quantity == null ? "?" : QUANTITY_FORMATTER.format(quantity);
            if (i > 0) text.append("、");
            text.append(unit == null || unit.isBlank() ? "单位未知 " + amount : amount + unit);
        }
        return text.toString();
    }

    private String formatMaterialStatus(String status) {
        if (status == null) return "未知";
        try {
            return MaterialBatchStatus.valueOf(status.toUpperCase(java.util.Locale.ROOT)).getDisplayName();
        } catch (IllegalArgumentException e) {
            return translateStatus(status);
        }
    }

    private String formatMaterialCreated(Map<String, Object> data) {
        String batchNumber = getString(data, "batchNumber");
        return String.format("原料批次创建成功！批次号：%s", batchNumber);
    }

    private String formatLowStockAlert(Map<String, Object> data) {
        // 工具当前返回 warnings / safetyStock，也兼容旧数据的 alerts / minStock。
        List<Map<String, Object>> alerts = getList(data, "warnings");
        if (alerts == null) alerts = getList(data, "alerts");
        StringBuilder sb = new StringBuilder();
        if (alerts == null || alerts.isEmpty()) {
            String message = getString(data, "message");
            sb.append(message == null || message.isBlank() ? "未收到完整的低库存评估，无法判断库存是否充足。" : message);
        } else {
            sb.append(String.format("有 %d 种原料低于安全库存：\n\n", alerts.size()));
            for (Map<String, Object> alert : alerts) {
                BigDecimal currentStock = getBigDecimal(alert, "currentStock");
                BigDecimal safety = getBigDecimal(alert, "safetyStock");
                if (safety == null) safety = getBigDecimal(alert, "minStock");
                String unit = getString(alert, "unit") == null ? "" : getString(alert, "unit");
                sb.append(String.format("• %s：当前 %s%s，安全库存 %s%s\n",
                        getString(alert, "materialName"),
                        currentStock != null ? QUANTITY_FORMATTER.format(currentStock) : "?", unit,
                        safety != null ? QUANTITY_FORMATTER.format(safety) : "?", unit));
            }
            String thresholdNotice = getString(data, "thresholdNotice");
            if (thresholdNotice != null) sb.append("\n").append(thresholdNotice);
            if (data.get("stockSource") instanceof String source) sb.append("\n").append(source);
        }
        if (data.get("expiringBatches") instanceof List<?>) {
            List<Map<String, Object>> expiring = getList(data, "expiringBatches");
            Integer days = getInteger(data, "expiringWarningDays");
            sb.append("\n");
            if (expiring == null || expiring.isEmpty()) {
                sb.append(String.format("未来 %d 天内没有即将过期的原料批次。", days == null ? 7 : days));
            } else {
                sb.append(String.format("未来 %d 天内将过期的原料批次（%d 个）：\n\n", days == null ? 7 : days, expiring.size()));
                for (Map<String, Object> batch : expiring) {
                    BigDecimal qty = getBigDecimal(batch, "currentQuantity");
                    sb.append(String.format("• %s（批次 %s）：剩 %s%s，%s 到期（还有 %s 天）\n",
                            getString(batch, "materialName"), getString(batch, "batchNumber"),
                            qty != null ? QUANTITY_FORMATTER.format(qty) : "?",
                            getString(batch, "unit") == null ? "" : getString(batch, "unit"),
                            getString(batch, "expireDate"), getInteger(batch, "remainingDays")));
                }
            }
        }
        return sb.toString();
    }

    private String formatProcessingBatchList(Map<String, Object> data) {
        List<Map<String, Object>> content = getList(data, "content");
        if (content == null) content = getList(data, "batches");
        Integer total = getInteger(data, "totalElements");
        if (total == null) total = getInteger(data, "total");

        if (content == null || content.isEmpty()) {
            return "暂无生产批次记录。可在生产管理模块创建新的生产批次。";
        }

        int totalCount = total != null ? total : content.size();
        StringBuilder sb = new StringBuilder(String.format("查询到 %d 个生产批次：\n\n", totalCount));

        int count = 0;
        for (Map<String, Object> item : content) {
            if (count >= 5) {
                sb.append(String.format("\n... 等共 %d 个批次", totalCount));
                break;
            }
            String batchNumber = getString(item, "batchNumber");
            if (batchNumber == null) batchNumber = getString(item, "batchNo");
            String statusStr = translateStatus(getString(item, "status"));
            String productName = getString(item, "productName");
            if (productName == null) productName = getString(item, "materialName");
            BigDecimal qty = getBigDecimal(item, "currentQuantity");
            if (qty == null) qty = getBigDecimal(item, "quantity");

            sb.append(String.format("%d. %s", ++count, batchNumber != null ? batchNumber : "无批号"));
            if (productName != null) sb.append(" | ").append(productName);
            if (qty != null) sb.append(" | ").append(QUANTITY_FORMATTER.format(qty));
            sb.append(" | ").append(statusStr).append("\n");
        }

        return sb.toString();
    }

    private String formatProcessingBatchDetail(Map<String, Object> data) {
        String batchNumber = getString(data, "batchNumber");
        String statusStr = translateStatus(getString(data, "status"));
        String productName = getString(data, "productName");
        BigDecimal qty = getBigDecimal(data, "currentQuantity");

        StringBuilder sb = new StringBuilder("批次详情：\n");
        if (batchNumber != null) sb.append("• 批次号: ").append(batchNumber).append("\n");
        if (productName != null) sb.append("• 产品: ").append(productName).append("\n");
        if (qty != null) sb.append("• 数量: ").append(QUANTITY_FORMATTER.format(qty)).append("\n");
        sb.append("• 状态: ").append(statusStr);
        return sb.toString();
    }

    private String formatExpiringAlert(Map<String, Object> data) {
        String expiring = formatExpiringAlertBody(data);
        if (data.get("lowStockWarnings") instanceof List<?>) {
            Map<String, Object> low = new java.util.LinkedHashMap<>();
            low.put("warnings", data.get("lowStockWarnings"));
            low.put("message", data.get("lowStockMessage"));
            low.put("thresholdNotice", data.get("thresholdNotice"));
            return formatLowStockAlert(low) + "\n" + expiring;
        }
        return expiring;
    }

    private String formatExpiringAlertBody(Map<String, Object> data) {
        List<Map<String, Object>> batches = getList(data, "batches");
        if (batches == null) batches = getList(data, "content");
        if (batches == null || batches.isEmpty()) {
            String message = getString(data, "message");
            return message == null ? "没有即将过期的原材料批次。" : message;
        }

        String range = com.cretas.aims.ai.tool.TimeRangeFilter.appliedLabel(data);
        StringBuilder sb = new StringBuilder();
        if (range != null) sb.append("到期日范围：").append(range).append("\n");
        sb.append(String.format("发现 %d 批即将过期原料：\n\n", batches.size()));
        int count = 0;
        for (Map<String, Object> batch : batches) {
            if (count >= 5) {
                sb.append("... 等共 ").append(batches.size()).append(" 批");
                break;
            }
            String name = getString(batch, "materialName");
            String expDate = getString(batch, "expireDate");
            if (expDate == null) expDate = getString(batch, "expirationDate");
            BigDecimal qty = getBigDecimal(batch, "currentQuantity");
            if (qty == null) qty = getBigDecimal(batch, "quantity");
            sb.append(String.format("• %s：%s%s，过期日期 %s\n",
                    name != null ? name : "未知",
                    qty != null ? QUANTITY_FORMATTER.format(qty) : "?",
                    getString(batch, "unit") != null ? getString(batch, "unit") : "",
                    expDate != null ? expDate : "未知"));
            count++;
        }
        return sb.toString();
    }

    // ==================== 质量 格式化 ====================

    private String formatQualityResult(String intentCode, Object resultData) {
        Map<String, Object> data = asMap(resultData);
        if (data == null) return null;

        return switch (intentCode) {
            case "QUALITY_CHECK_QUERY" -> formatQualityCheckList(data);
            case "QUALITY_STATS" -> formatQualityStats(data);
            default -> formatGenericList(data);
        };
    }

    private String formatQualityCheckList(Map<String, Object> data) {
        StringBuilder sb = new StringBuilder();

        List<Map<String, Object>> content = getList(data, "content");
        Integer total = getInteger(data, "totalElements");
        String message = getString(data, "message");

        if (message != null) {
            // The query tool owns the row presentation (batch, type, result and status).
            // Appending a second partial list drops those fields and repeats records.
            return message;
        } else if (content == null || content.isEmpty()) {
            if (total != null && total > 0) return String.format("另有 %d 条未列出，请加条件缩小或到质检管理页查看", total);
            return "当前暂无质检记录。可在质检管理模块创建新的质检任务。";
        } else {
            sb.append(String.format("查询到 %d 条质检记录：\n\n", total != null ? total : content.size()));
        }

        if (content != null) {
            int count = 0;
            for (Map<String, Object> item : content) {
                String result = translateQualityResult(getString(item, "result"));
                String grade = getString(item, "qualityGrade");
                Double passRate = getDouble(item, "passRate");
                LocalDate inspectionDate = getLocalDate(item, "inspectionDate");

                sb.append(String.format("%d. %s", ++count, result));
                if (grade != null) sb.append(String.format(" | 等级 %s", grade));
                if (passRate != null) sb.append(String.format(" | 合格率 %.1f%%", passRate));
                if (inspectionDate != null) sb.append(String.format(" | %s", inspectionDate.format(DATE_FORMATTER)));
                sb.append("\n");
            }
            if (total != null && total > count) sb.append(String.format("另有 %d 条未列出，请加条件缩小或到质检管理页查看", total - count));
        }

        return sb.toString();
    }

    private String formatQualityStats(Map<String, Object> data) {
        Double avgPassRate = getDouble(data, "avgPassRate");
        Integer totalChecks = getInteger(data, "totalChecks");
        Integer passCount = getInteger(data, "passCount");
        Integer failCount = getInteger(data, "failCount");

        if (totalChecks == null && passCount == null && failCount == null && avgPassRate == null) {
            return "当前暂无质检统计数据。请先完成质检任务后查看统计。";
        }

        StringBuilder sb = new StringBuilder("质量统计：\n\n");
        if (totalChecks != null) sb.append(String.format("• 总检验次数：%d 次\n", totalChecks));
        if (passCount != null) sb.append(String.format("• 合格批次：%d 批\n", passCount));
        if (failCount != null) sb.append(String.format("• 不合格批次：%d 批\n", failCount));
        if (avgPassRate != null) sb.append(String.format("• 平均合格率：%.1f%%", avgPassRate));

        return sb.toString();
    }

    // ==================== 生产 格式化 ====================

    private String formatProductionResult(String intentCode, Object resultData) {
        Map<String, Object> data = asMap(resultData);
        if (data == null) return null;

        return switch (intentCode) {
            case "PRODUCTION_STATUS_QUERY" -> formatProductionStatus(data);
            case "PRODUCTION_PLAN_CREATE", "PRODUCTION_PLAN_CREATE_FULL" -> formatProductionPlanCreated(data);
            default -> formatGenericList(data);
        };
    }

    private String formatProductionPlanCreated(Map<String, Object> data) {
        StringBuilder sb = new StringBuilder("生产计划已创建\n\n");
        String planNumber = getString(data, "planNumber");
        String productName = getString(data, "productName");
        Object quantity = data.get("plannedQuantity");
        if (quantity == null) quantity = data.get("quantity");
        String status = getString(data, "status");
        Object plannedDate = data.get("plannedDate");
        if (plannedDate == null) plannedDate = data.get("startDate");

        if (planNumber != null) sb.append("计划编号：").append(planNumber).append("\n");
        if (productName != null) sb.append("产品：").append(productName).append("\n");
        if (quantity != null) sb.append("计划产量：").append(quantity).append("\n");
        if (plannedDate != null) sb.append("计划日期：").append(plannedDate).append("\n");
        if (status != null) sb.append("状态：").append(translateStatus(status)).append("\n");

        sb.append("\n可以在「生产管理」中查看和管理此计划。");
        return sb.toString();
    }

    private String formatProductionStatus(Map<String, Object> data) {
        List<Map<String, Object>> content = getList(data, "content");
        String message = getString(data, "message");
        Integer total = getInteger(data, "totalElements");

        if (message != null && !message.isEmpty()) return message;

        if (content == null || content.isEmpty()) {
            if (total != null && total > 0) return String.format("另有 %d 条未列出，请加条件缩小或到生产管理页查看", total);
            return "今日暂无生产记录。可通过「创建批次」开始新的生产任务。";
        }

        StringBuilder sb = new StringBuilder(String.format("今日生产状态（共 %d 条记录）：\n\n", total != null ? total : content.size()));
        int count = 0;
        for (Map<String, Object> item : content) {
            String name = getString(item, "productName");
            String status = getString(item, "status");
            sb.append(String.format("%d. %s | %s\n", ++count,
                    name != null ? name : "未知产品",
                    status != null ? status : "未知状态"));
        }
        if (total != null && total > count) sb.append(String.format("另有 %d 条未列出，请加条件缩小或到生产管理页查看", total - count));
        return sb.toString();
    }

    // ==================== 报表 格式化 ====================

    private String formatReportResult(String intentCode, Object resultData) {
        Map<String, Object> topLevel = asMap(resultData);
        if (topLevel == null) return null;

        // Report intents nest metrics under a "data" sub-key:
        // resultData = { reportType, period, data: { totalOutput, ... }, startDate, endDate }
        Map<String, Object> data = asMap(topLevel.get("data"));
        if (data == null) data = topLevel; // Fallback to top-level if no nested "data"

        String period = getString(topLevel, "period");
        String startDate = getString(topLevel, "startDate");
        String endDate = getString(topLevel, "endDate");
        String periodLabel = buildPeriodLabel(period, startDate, endDate);

        return switch (intentCode) {
            case "REPORT_INVENTORY" -> formatInventoryReport(data, periodLabel);
            case "REPORT_PRODUCTION" -> formatProductionReport(data,
                    startDate != null && endDate != null ? startDate + " ~ " + endDate : periodLabel);
            case "REPORT_FINANCE" -> formatFinanceReport(data, periodLabel);
            case "REPORT_QUALITY" -> formatQualityReport(data, periodLabel);
            case "REPORT_EFFICIENCY" -> formatEfficiencyReport(data, periodLabel);
            case "REPORT_KPI" -> formatKPIReport(data);
            case "REPORT_DASHBOARD_OVERVIEW" -> formatDashboardReport(data);
            case "REPORT_ANOMALY" -> formatAnomalyReport(data);
            case "REPORT_TRENDS" -> formatTrendsReport(topLevel);
            case "COST_QUERY", "COST_TREND_ANALYSIS" -> formatCostQueryResult(topLevel);
            case "SCHEDULING_LIST" -> formatSchedulingListResult(data);
            case "PRODUCTION_STATUS_QUERY" -> formatProductionStatus(data);
            case "INCOME_STATEMENT_QUERY" -> formatIncomeStatement(data);
            case "BALANCE_SHEET_QUERY" -> formatBalanceSheet(data);
            case "CASHFLOW_STATEMENT_QUERY" -> formatCashflowStatement(data);
            default -> formatReportDefault(topLevel, data);
        };
    }

    private IntentExecuteResponse formatStatementReply(IntentExecuteResponse response, Long viewer) {
        Object visible = priceView == null ? response.getResultData()
                : priceView.maskedViewFor(response.getResultData(), viewer);
        Map<String, Object> envelope = asMap(visible);
        Map<String, Object> data = envelope == null ? Map.of() : asMap(envelope.get("data"));
        if (data == null) data = envelope;
        String code = response.getIntentCode();
        String factory = getString(data, "factoryId");
        String text;
        if (priceView != null && statementAmountAccess != null && viewer != null && factory != null
                && statementAmountAccess.canView(factory, viewer) && !Boolean.TRUE.equals(data.get("amountsHidden"))) {
            text = com.cretas.aims.ai.tool.ReadReplyNotices.prefix(format(IntentExecuteResponse.builder()
                            .intentCode(code).intentCategory("ANALYSIS").resultData(visible).build()),
                    com.cretas.aims.ai.tool.ReadReplyNotices.texts(response.getMetadata()));
        } else {
            Map<String, Object> safe = new java.util.LinkedHashMap<>(data);
            safe.keySet().retainAll(List.of("factoryId", "year", "month", "startYear", "startMonth", "endYear", "endMonth",
                    "periodStatus", "scopeApplied", "scopeLabel", "scopeNote", "actionHint"));
            safe.put("amountsHidden", true);
            if ("INCOME_STATEMENT_QUERY".equals(code)) safe.put("marginHidden", true);
            text = formatReportResult(code, safe);
            response.setResultData(Map.of("message", text, "data", safe));
        }
        response.setMessage(text);
        response.setFormattedText(text);
        return response;
    }

    /**
     * 报表类意图没有专用格式化器时: 工具自己写好的那句话 (message) 优先, 它按权限决定了金额写不写;
     * 没有 message 才退回只含中文标签指标的通用拼接。⛔ 不把 data 里的字段名 (owingCustomerCount 等) 打给用户。
     */
    private String formatReportDefault(Map<String, Object> topLevel, Map<String, Object> data) {
        String message = getString(topLevel, "message");
        if (message != null && !message.isBlank() && message.trim().length() >= 10) {
            return message.trim();
        }
        return formatReportGeneric(data);
    }

    // Sprint 12: finance 3-statement formatters — emit ≥80-char business-content message
    // instead of generic key/value dump (was "startYear: 2026 | startMonth: 5 ...").
    private String formatIncomeStatement(Map<String, Object> d) {
        if (d == null) return null;
        if (!Boolean.TRUE.equals(d.get("amountsHidden"))) {
            if (Boolean.TRUE.equals(d.get("comparisonNeedsMonths"))) return "请提供要比较的两个不同月份（目标月、基准月）。";
            if (d.get("comparisonText") instanceof String text) return text;
        }
        BigDecimal revenue = getBigDecimal(d, "totalRevenue");
        BigDecimal cost = getBigDecimal(d, "totalCost");
        BigDecimal grossProfit = getBigDecimal(d, "grossProfit");
        BigDecimal operatingProfit = getBigDecimal(d, "operatingProfit");
        BigDecimal netProfit = getBigDecimal(d, "netProfit");
        BigDecimal grossMargin = getBigDecimal(d, "grossMarginPercent");
        String period = formatStatementPeriod(d);
        StringBuilder sb = new StringBuilder();
        if (revenue != null) sb.append("营业收入 ¥").append(AMOUNT_FORMATTER.format(revenue)).append(" / ");
        if (cost != null) sb.append("营业成本 ¥").append(AMOUNT_FORMATTER.format(cost)).append(" / ");
        if (grossProfit != null) sb.append("毛利 ¥").append(AMOUNT_FORMATTER.format(grossProfit)).append(" / ");
        if (operatingProfit != null) sb.append("营业利润 ¥").append(AMOUNT_FORMATTER.format(operatingProfit)).append(" / ");
        if (netProfit != null) sb.append("净利润 ¥").append(AMOUNT_FORMATTER.format(netProfit));
        BigDecimal netMargin = getBigDecimal(d, "netMarginPercent");
        if (!sb.isEmpty() && grossMargin != null) sb.append(" / 毛利率 ").append(grossMargin).append("%");
        if (!sb.isEmpty() && netMargin != null) sb.append(" / 净利率 ").append(netMargin).append("%");
        return statementText(d, period, "利润表", sb, revenue, cost, grossProfit, operatingProfit, netProfit);
    }

    private String formatBalanceSheet(Map<String, Object> d) {
        if (d == null) return null;
        Integer year = getInteger(d, "year");
        Integer month = getInteger(d, "month");
        BigDecimal totalAssets = getBigDecimal(d, "totalAssets");
        BigDecimal totalLiabilities = getBigDecimal(d, "totalLiabilities");
        BigDecimal totalEquity = getBigDecimal(d, "totalEquity");
        BigDecimal currentAssets = getBigDecimal(d, "currentAssets");
        BigDecimal accountsPayable = getBigDecimal(d, "accountsPayable");
        String period = (year != null && month != null)
                ? String.format("%d-%02d", year, month) : "本期";
        StringBuilder sb = new StringBuilder();
        if (totalAssets != null) sb.append("总资产 ¥").append(AMOUNT_FORMATTER.format(totalAssets)).append(" / ");
        if (totalLiabilities != null) sb.append("总负债 ¥").append(AMOUNT_FORMATTER.format(totalLiabilities)).append(" / ");
        if (totalEquity != null) sb.append("所有者权益 ¥").append(AMOUNT_FORMATTER.format(totalEquity));
        if (currentAssets != null) sb.append(" / 流动资产 ¥").append(AMOUNT_FORMATTER.format(currentAssets));
        if (accountsPayable != null) sb.append(" / 应付账款 ¥").append(AMOUNT_FORMATTER.format(accountsPayable));
        return statementText(d, period, "资产负债表", sb, totalAssets, totalLiabilities, totalEquity, currentAssets, accountsPayable);
    }

    private String formatCashflowStatement(Map<String, Object> d) {
        if (d == null) return null;
        BigDecimal operatingInflow = getBigDecimal(d, "operatingInflow");
        BigDecimal operatingOutflow = getBigDecimal(d, "operatingOutflow");
        BigDecimal investingInflow = getBigDecimal(d, "investingInflow");
        BigDecimal financingInflow = getBigDecimal(d, "financingInflow");
        BigDecimal netCashFlow = getBigDecimal(d, d.containsKey("netIncreaseInCash") ? "netIncreaseInCash" : "netCashFlow");
        String period = formatStatementPeriod(d);
        StringBuilder sb = new StringBuilder();
        if (operatingInflow != null) sb.append("经营流入 ¥").append(AMOUNT_FORMATTER.format(operatingInflow)).append(" / ");
        if (operatingOutflow != null) sb.append("经营流出 ¥").append(AMOUNT_FORMATTER.format(operatingOutflow)).append(" / ");
        if (investingInflow != null) sb.append("投资流入 ¥").append(AMOUNT_FORMATTER.format(investingInflow)).append(" / ");
        if (financingInflow != null) sb.append("筹资流入 ¥").append(AMOUNT_FORMATTER.format(financingInflow)).append(" / ");
        BigDecimal operatingNet = getBigDecimal(d, "operatingNetCashFlow");
        BigDecimal investingNet = getBigDecimal(d, "investingNetCashFlow");
        BigDecimal financingNet = getBigDecimal(d, "financingNetCashFlow");
        if (operatingNet != null) sb.append("经营净额 ¥").append(AMOUNT_FORMATTER.format(operatingNet)).append(" / ");
        if (investingNet != null) sb.append("投资净额 ¥").append(AMOUNT_FORMATTER.format(investingNet)).append(" / ");
        if (financingNet != null) sb.append("筹资净额 ¥").append(AMOUNT_FORMATTER.format(financingNet)).append(" / ");
        if (netCashFlow != null) sb.append("现金净增加 ¥").append(AMOUNT_FORMATTER.format(netCashFlow));
        return statementText(d, period, "现金流量表", sb, operatingInflow, operatingOutflow,
                investingInflow, financingInflow, operatingNet, investingNet, financingNet, netCashFlow);
    }

    private String formatStatementPeriod(Map<String, Object> data) {
        Integer year = getInteger(data, "startYear"), month = getInteger(data, "startMonth");
        if (year == null || month == null) return "本期";
        Integer endYear = getInteger(data, "endYear"), endMonth = getInteger(data, "endMonth");
        String start = String.format("%d-%02d", year, month);
        return endYear != null && endMonth != null && !(year.equals(endYear) && month.equals(endMonth))
                ? start + String.format(" 至 %d-%02d", endYear, endMonth) : start;
    }

    private String statementText(Map<String, Object> data, String period, String name, StringBuilder items, BigDecimal... amounts) {
        boolean restricted = Boolean.TRUE.equals(data.get("scopeApplied"));
        if (Boolean.TRUE.equals(data.get("noPostedData")) && java.util.Arrays.stream(amounts)
                .noneMatch(amount -> amount != null && amount.signum() != 0)) {
            return restricted ? VoucherReportScope.emptyInScopeMessage(period, name) : period + " 暂无" + name + "数据。";
        }
        boolean amountsHidden = Boolean.TRUE.equals(data.get("amountsHidden"));
        if (amountsHidden || items.isEmpty()) {
            String language = RequestLocaleContext.currentLanguage();
            if (!AiOutputLanguage.foreign(language)) {
                return period + " " + name + (amountsHidden ? "：按当前账号权限不显示金额。" : "：没有可显示的金额。");
            }
            String key = switch (name) {
                case "利润表" -> "income";
                case "资产负债表" -> "balance";
                default -> "cashFlow";
            };
            String range = "本期".equals(period) ? "" : period.replace(" 至 ", " – ") + " ";
            return OutputMessages.render("ai-output", language, amountsHidden ? "statement.hidden" : "statement.empty", range,
                    OutputMessages.render("ai-output", language, "statement." + key));
        }
        String text = period + (restricted ? " 当前账号的数据范围内 " : " ") + name + "： "
                + items.toString().replaceAll("^( / )+|( / )+$", "").replace(" /  / ", " / ");
        if (Boolean.FALSE.equals(data.get("balanceCheck"))) text += "。借贷不平衡。";
        if ("OPEN".equals(data.get("periodStatus"))) text += "。期间未结账，数据可能不准。";
        if ("MISSING_COST_DATA".equals(data.get("grossMarginStatus"))) text += restricted
                ? "。缺少已过账成本，无法计算利润和毛利率。范围外是否有成本凭证不在本次统计内。" : "。缺少已过账成本，无法计算利润和毛利率。";
        return text;
    }

    static String buildPeriodLabel(String period, String startDate, String endDate) {
        // 2026-11-17 F006「上个月毛利率多少？」: 工具拿到的是显式日期 10-01~10-31, period 却是默认的 month,
        // 标题写成「本月 (10-01 ~ 10-31)」。「本月 / 本周 …」只在窗口截到今天时成立; 窗口在今天之前结束 = 过去的一段, 只写日期。
        if (startDate != null && endDate != null && endsBeforeToday(endDate)) {
            String start = startDate.length() >= 10 ? startDate.substring(0, 10) : startDate;
            String end = endDate.length() >= 10 ? endDate.substring(0, 10) : endDate;
            return start + " ~ " + end;
        }
        if (period == null) return "";
        String periodName = switch (period) {
            case "today" -> "今日";
            case "week" -> "本周";
            case "month" -> "本月";
            case "quarter" -> "本季度";
            case "year" -> "本年";
            default -> period;
        };
        if (startDate != null && endDate != null) {
            String start = startDate.length() >= 10 ? startDate.substring(5) : startDate;
            String end = endDate.length() >= 10 ? endDate.substring(5) : endDate;
            return periodName + " (" + start + " ~ " + end + ")";
        }
        return periodName;
    }

    private static boolean endsBeforeToday(String endDate) {
        try {
            String day = endDate.length() >= 10 ? endDate.substring(0, 10) : endDate;
            return java.time.LocalDate.parse(day).isBefore(java.time.LocalDate.now());
        } catch (RuntimeException e) {
            return false;
        }
    }

    private String formatInventoryReport(Map<String, Object> data, String periodLabel) {
        StringBuilder sb = new StringBuilder(com.cretas.aims.i18n.ChatReadMessages.text("inventory.rawMaterialScope"));
        if (!periodLabel.isEmpty()) sb.append(" (").append(periodLabel).append(")");
        sb.append("\n");
        boolean hasMetrics = false;

        BigDecimal totalValue = getBigDecimal(data, "totalValue");
        if (totalValue != null) {
            sb.append("库存总价值: ¥").append(AMOUNT_FORMATTER.format(totalValue));
            hasMetrics = true;
        }

        Object typeDist = data.get("typeDistribution");
        if (typeDist instanceof Map) {
            Map<?, ?> distMap = (Map<?, ?>) typeDist;
            if (hasMetrics) sb.append(" | ");
            sb.append("材料种类: ").append(distMap.size()).append("种");
            hasMetrics = true;
        }

        Object lowStockObj = data.get("lowStockItems");
        if (lowStockObj instanceof List) {
            List<?> lowStockList = (List<?>) lowStockObj;
            if (!lowStockList.isEmpty()) {
                sb.append("\n低库存预警: ").append(lowStockList.size()).append("项");
                hasMetrics = true;
            }
        } else {
            Integer lowStock = getInteger(data, "lowStockItems");
            if (lowStock != null && lowStock > 0) {
                sb.append("\n低库存预警: ").append(lowStock).append("项");
                hasMetrics = true;
            }
        }

        Integer expiring = getInteger(data, "expiringBatches");
        Integer expired = getInteger(data, "expiredBatches");
        if ((expiring != null && expiring > 0) || (expired != null && expired > 0)) {
            sb.append("\n");
            if (expiring != null && expiring > 0) sb.append("即将过期: ").append(expiring).append("批");
            if (expired != null && expired > 0) {
                if (expiring != null && expiring > 0) sb.append(" | ");
                sb.append("已过期: ").append(expired).append("批");
            }
            hasMetrics = true;
        }

        Integer totalBatches = getInteger(data, "totalBatches");
        if (totalBatches != null) {
            sb.append("\n原料批次总数: ").append(totalBatches);
            hasMetrics = true;
        }

        if (!hasMetrics) return null;
        // Sprint 12: ensure ≥80-char actionable output. When the report is terse
        // (e.g. zero-value period like "本月入库总量" with no inbound), append入库/库存
        // guidance so the user gets a useful next-step instead of a 43-char stub.
        if (sb.length() < 80) {
            sb.append("。提示: 如需查看本月入库明细/入库总量, 可进入库存管理模块按时段筛选;"
                    + " 当前库存价值或种类为 0 时, 请确认入库单已审核且原料批次已正确登记。");
        }
        return sb.toString();
    }

    @SuppressWarnings("unchecked")
    private String formatProductionReport(Map<String, Object> data, String periodLabel) {
        StringBuilder sb = new StringBuilder("生产报表");
        if (!periodLabel.isEmpty()) sb.append(" (").append(periodLabel).append(")");
        sb.append("\n");
        boolean hasMetrics = false;

        BigDecimal totalOutput = getBigDecimal(data, "totalOutput");
        if (totalOutput != null) {
            sb.append("总产量: ").append(QUANTITY_FORMATTER.format(totalOutput)).append(" kg");
            hasMetrics = true;
        }

        Object dailyObj = data.get("dailyOutput");
        if (dailyObj instanceof List) {
            List<Map<String, Object>> daily = (List<Map<String, Object>>) dailyObj;
            if (!daily.isEmpty()) {
                double maxOutput = 0, minOutput = Double.MAX_VALUE;
                String maxDate = null;
                for (Map<String, Object> d : daily) {
                    Double output = getDouble(d, "output");
                    if (output != null) {
                        if (output > maxOutput) { maxOutput = output; maxDate = getString(d, "date"); }
                        if (output < minOutput) minOutput = output;
                    }
                }
                if (maxOutput > 0 && maxDate != null) {
                    sb.append("\n最高产量: ").append(QUANTITY_FORMATTER.format(maxOutput))
                      .append(" kg (").append(maxDate.length() >= 10 ? maxDate.substring(5) : maxDate).append(")");
                }
                hasMetrics = true;
            }
        }

        Integer totalBatches = getInteger(data, "totalBatches");
        Integer completedBatches = getInteger(data, "completedBatches");
        if (totalBatches != null) {
            sb.append("\n批次: ").append(totalBatches);
            if (completedBatches != null) sb.append(" | 已完成: ").append(completedBatches);
            hasMetrics = true;
        }

        Double avgEfficiency = getDouble(data, "averageEfficiency");
        if (avgEfficiency == null) avgEfficiency = getDouble(data, "avgEfficiency");
        if (avgEfficiency != null) {
            sb.append("\n平均效率: ").append(String.format("%.1f%%", avgEfficiency));
            hasMetrics = true;
        }

        if (!hasMetrics) {
            sb.append("暂无生产数据");
            return sb.toString();
        }
        return sb.toString();
    }

    private String formatFinanceReport(Map<String, Object> data, String periodLabel) {
        StringBuilder sb = new StringBuilder("财务报告");
        if (!periodLabel.isEmpty()) sb.append(" (").append(periodLabel).append(")");
        sb.append("\n");
        boolean hasMetrics = false;

        BigDecimal totalRevenue = getBigDecimal(data, "totalRevenue");
        BigDecimal totalProfit = getBigDecimal(data, "totalProfit");
        Double profitMargin = getDouble(data, "profitMargin");
        BigDecimal materialCost = getBigDecimal(data, "materialCost");
        BigDecimal laborCost = getBigDecimal(data, "laborCost");
        BigDecimal equipmentCost = getBigDecimal(data, "equipmentCost");
        BigDecimal otherCost = getBigDecimal(data, "otherCost");

        if (totalRevenue != null) {
            sb.append("总收入: ¥").append(AMOUNT_FORMATTER.format(totalRevenue));
            hasMetrics = true;
        }
        if (totalProfit != null) {
            if (hasMetrics) sb.append(" | ");
            sb.append("净利润: ¥").append(AMOUNT_FORMATTER.format(totalProfit));
            hasMetrics = true;
        }
        if (profitMargin != null) {
            sb.append(" | 利润率: ").append(String.format("%.2f%%", profitMargin));
            hasMetrics = true;
        }
        if (materialCost != null || laborCost != null || equipmentCost != null) {
            sb.append("\n成本构成:");
            if (materialCost != null) sb.append(" 材料¥").append(AMOUNT_FORMATTER.format(materialCost));
            if (laborCost != null) sb.append(" | 人工¥").append(AMOUNT_FORMATTER.format(laborCost));
            if (equipmentCost != null) sb.append(" | 设备¥").append(AMOUNT_FORMATTER.format(equipmentCost));
            if (otherCost != null) sb.append(" | 其他¥").append(AMOUNT_FORMATTER.format(otherCost));
            hasMetrics = true;
        }

        if (!hasMetrics) return null;
        return sb.toString();
    }

    private String formatQualityReport(Map<String, Object> data, String periodLabel) {
        StringBuilder sb = new StringBuilder("质检报告");
        if (!periodLabel.isEmpty()) sb.append(" (").append(periodLabel).append(")");
        sb.append("\n");
        boolean hasMetrics = false;

        Double totalProduction = getDouble(data, "totalProduction");
        Double qualifiedProduction = getDouble(data, "qualifiedProduction");
        Double qualityRate = getDouble(data, "qualityRate");
        Double firstPassRate = getDouble(data, "firstPassRate");
        Double reworkRate = getDouble(data, "reworkRate");

        if (totalProduction != null) {
            sb.append("总检测量: ").append(QUANTITY_FORMATTER.format(totalProduction)).append(" kg");
            hasMetrics = true;
        }
        if (qualifiedProduction != null) {
            sb.append(" | 合格: ").append(QUANTITY_FORMATTER.format(qualifiedProduction)).append(" kg");
            hasMetrics = true;
        }
        if (firstPassRate != null) {
            sb.append("\n一次通过率: ").append(String.format("%.1f%%", firstPassRate));
            hasMetrics = true;
        }
        if (reworkRate != null) {
            sb.append(" | 返工率: ").append(String.format("%.1f%%", reworkRate));
            hasMetrics = true;
        }
        if (qualityRate != null) {
            sb.append(" | 综合合格率: ").append(String.format("%.1f%%", qualityRate));
            hasMetrics = true;
        }

        if (!hasMetrics) return null;
        return sb.toString();
    }

    private String formatEfficiencyReport(Map<String, Object> data, String periodLabel) {
        StringBuilder sb = new StringBuilder("效率分析报告");
        if (!periodLabel.isEmpty()) sb.append(" (").append(periodLabel).append(")");
        sb.append("\n");
        boolean hasMetrics = false;

        BigDecimal totalOutput = getBigDecimal(data, "totalOutput");
        Double oee = getDouble(data, "equipmentOEE");
        Double avgEff = getDouble(data, "averageEfficiency");

        if (totalOutput != null) {
            sb.append("总产量: ").append(QUANTITY_FORMATTER.format(totalOutput)).append(" kg");
            hasMetrics = true;
        }
        if (oee != null) {
            if (hasMetrics) sb.append(" | ");
            sb.append("设备综合效率(OEE): ").append(String.format("%.1f%%", oee));
            hasMetrics = true;
        }
        if (avgEff != null) {
            if (hasMetrics) sb.append(" | ");
            sb.append("平均效率: ").append(String.format("%.1f%%", avgEff));
            hasMetrics = true;
        }

        if (!hasMetrics) return null;
        return sb.toString();
    }

    private String formatKPIReport(Map<String, Object> data) {
        StringBuilder sb = new StringBuilder("KPI指标报告\n");
        boolean hasMetrics = false;

        Double prodEff = getDouble(data, "productionEfficiency");
        Double qualityRate = getDouble(data, "qualityRate");
        Double deliveryOnTime = getDouble(data, "deliveryOnTime");
        Double oee = getDouble(data, "equipmentOEE");
        Double maintenance = getDouble(data, "maintenanceCompliance");
        Double laborProd = getDouble(data, "laborProductivity");

        if (prodEff != null) { sb.append("生产效率: ").append(String.format("%.1f%%", prodEff)); hasMetrics = true; }
        if (qualityRate != null) { sb.append(" | 质量合格率: ").append(String.format("%.1f%%", qualityRate)); hasMetrics = true; }
        if (deliveryOnTime != null) { sb.append(" | 准时交付: ").append(String.format("%.1f%%", deliveryOnTime)); hasMetrics = true; }
        if (oee != null) { sb.append("\n设备OEE: ").append(String.format("%.1f%%", oee)); hasMetrics = true; }
        if (maintenance != null) { sb.append(" | 维护达标率: ").append(String.format("%.1f%%", maintenance)); hasMetrics = true; }
        if (laborProd != null) { sb.append("\n人员生产力: ").append(String.format("%.1f%%", laborProd)); hasMetrics = true; }

        if (!hasMetrics) return null;
        return sb.toString();
    }

    @SuppressWarnings("unchecked")
    private String formatDashboardReport(Map<String, Object> data) {
        if (data.get("snapshotMessage") instanceof String message) return message;
        StringBuilder sb = new StringBuilder("仪表盘总览\n");
        boolean hasMetrics = false;

        Object summaryObj = data.get("summary");
        if (summaryObj instanceof Map) {
            Map<String, Object> summary = (Map<String, Object>) summaryObj;
            Integer totalBatches = getInteger(summary, "totalBatches");
            Integer activeBatches = getInteger(summary, "activeBatches");
            if (totalBatches != null) {
                sb.append("生产批次: ").append(totalBatches);
                if (activeBatches != null) sb.append(" | 进行中: ").append(activeBatches);
                sb.append("\n");
                hasMetrics = true;
            }
        }
        Object todayObj = data.get("todayStats");
        if (todayObj instanceof Map) {
            Map<String, Object> today = (Map<String, Object>) todayObj;
            BigDecimal output = getBigDecimal(today, "todayOutputKg");
            if (output != null) {
                sb.append("今日产量: ").append(QUANTITY_FORMATTER.format(output)).append(" kg");
                hasMetrics = true;
            }
        }

        if (!hasMetrics) return null;
        return sb.toString();
    }

    @SuppressWarnings("unchecked")
    private String formatAnomalyReport(Map<String, Object> data) {
        Integer totalAnomalies = getInteger(data, "totalAnomalies");
        if (totalAnomalies == null) return null;

        StringBuilder sb = new StringBuilder("异常检测报告\n");
        if (totalAnomalies == 0) {
            sb.append("未发现异常，生产运行正常");
        } else {
            sb.append("发现 ").append(totalAnomalies).append(" 项异常");
            Object anomaliesObj = data.get("anomalies");
            if (anomaliesObj instanceof List) {
                sb.append(":\n");
                List<Map<String, Object>> anomalies = (List<Map<String, Object>>) anomaliesObj;
                for (Map<String, Object> anomaly : anomalies) {
                    String level = getString(anomaly, "level");
                    String title = getString(anomaly, "title");
                    String icon = "CRITICAL".equals(level) ? "[严重]" : "WARNING".equals(level) ? "[警告]" : "[提醒]";
                    sb.append(icon).append(" ").append(title != null ? title : "未知异常").append("\n");
                }
            }
        }
        return sb.toString();
    }

    @SuppressWarnings("unchecked")
    private String formatTrendsReport(Map<String, Object> data) {
        String report = formatTrendMetrics(data);
        return data.get("message") instanceof String notice ? report + "\n" + notice : report;
    }

    private String formatTrendMetrics(Map<String, Object> data) {
        Map<String, Object> comparison = asMap(data.get("comparison"));
        if (comparison != null) {
            Map<String, Object> base = asMap(comparison.get("period1"));
            Map<String, Object> current = asMap(comparison.get("period2"));
            Map<String, Object> changes = asMap(comparison.get("comparison"));
            if (base != null && current != null && changes != null) {
                String label = getString(comparison, "comparisonLabel");
                StringBuilder text = new StringBuilder("趋势分析报告\n");
                text.append("本期：").append(comparison.get("currentPeriodStart")).append(" 至 ").append(comparison.get("currentPeriodEnd")).append("\n");
                text.append("上期：").append(comparison.get("basePeriodStart")).append(" 至 ").append(comparison.get("basePeriodEnd")).append("\n");
                appendTrendComparison(text, "产量", "output", base, current, changes, label);
                if (base.containsKey("cost") || current.containsKey("cost")) {
                    appendTrendComparison(text, "成本", "cost", base, current, changes, label);
                }
                String basis = getString(comparison, "dataBasis");
                if (basis != null) text.append("数据出处：").append(basis);
                return text.toString();
            }
        }
        String seriesMetric = getString(data, "metric");
        Map<String, Object> nested = asMap(data.get("data"));
        if (nested != null) data = nested;
        Object production = data.get("productionTrend");
        if (production instanceof List<?> rows && (seriesMetric == null
                || "PRODUCTION".equalsIgnoreCase(seriesMetric) || "ALL".equalsIgnoreCase(seriesMetric))) {
            if (rows.isEmpty()) return "产量日序列\n所选时间范围暂无数据。";
            StringBuilder text = new StringBuilder("产量日序列\n");
            Map<String, Object> first = asMap(rows.get(0));
            Map<String, Object> last = asMap(rows.get(rows.size() - 1));
            if (first != null && last != null) {
                text.append("起止日期：").append(first.get("date")).append(" 至 ").append(last.get("date"))
                        .append("（含首尾，共 ").append(rows.size()).append(" 个日数据点）\n");
            }
            // 每日拆行，手机正文无需横向滚动；不把完整日序列缩成条数摘要。
            for (Object row : rows) {
                Map<String, Object> point = asMap(row);
                if (point == null) continue;
                text.append("\n").append(point.get("date")).append("\n产量：")
                        .append(trendNumber(point.containsKey("output") ? point.get("output") : point.get("value")))
                        .append("\n");
            }
            text.append("\n数据出处：生产批次，按批次创建日期汇总每日实际产量。");
            return text.toString();
        }
        Object trendDataObj = data.get("trendData");
        if (trendDataObj instanceof List) {
            List<Map<String, Object>> trendData = (List<Map<String, Object>>) trendDataObj;
            if (!trendData.isEmpty()) {
                StringBuilder sb = new StringBuilder("趋势分析\n");
                sb.append("数据点: ").append(trendData.size()).append("个");
                BigDecimal first = getBigDecimal(trendData.get(0), "value");
                BigDecimal last = getBigDecimal(trendData.get(trendData.size() - 1), "value");
                if (first != null && last != null) {
                    sb.append(" | 起始: ").append(QUANTITY_FORMATTER.format(first));
                    sb.append(" | 最新: ").append(QUANTITY_FORMATTER.format(last));
                }
                return sb.toString();
            }
        }
        // Fallback: summarize whatever data keys are present
        return formatDataSummary("趋势分析报告", data);
    }

    private void appendTrendComparison(StringBuilder text, String name, String key,
            Map<String, Object> base, Map<String, Object> current, Map<String, Object> changes, String label) {
        text.append(name).append("：本期 ").append(trendNumber(current.get(key)))
                .append("，上期 ").append(trendNumber(base.get(key))).append("；");
        Object rate = changes.get(key + "ChangeRate");
        if (rate != null) text.append(label).append("变化率 ").append(trendNumber(rate)).append("%");
        else text.append(changes.get(key + "ChangeMessage"));
        text.append("\n");
    }

    private String trendNumber(Object value) {
        return value == null ? "暂无数据" : QUANTITY_FORMATTER.format(new BigDecimal(value.toString()));
    }

    private String formatCostQueryResult(Map<String, Object> data) {
        StringBuilder sb = new StringBuilder("成本分析报告");
        String period = getString(data, "period");
        if (period != null) sb.append(" (").append(period).append(")");
        sb.append("\n");

        String dimension = getString(data, "dimension");
        if (dimension != null) {
            String dimLabel = switch (dimension) {
                case "overall" -> "综合分析";
                case "trend" -> "趋势分析";
                case "material" -> "材料成本";
                case "labor" -> "人工成本";
                case "equipment" -> "设备成本";
                default -> dimension;
            };
            sb.append("分析维度: ").append(dimLabel).append("\n");
        }

        Object analysis = data.get("analysis");
        if (analysis != null) {
            String text = String.valueOf(analysis).trim();
            String[] lines = text.split("\n");
            int addedLines = 0;
            for (String line : lines) {
                String trimmed = line.trim();
                if (trimmed.isEmpty() || trimmed.startsWith("#") || trimmed.startsWith("---")) continue;
                trimmed = trimmed.replaceAll("\\*\\*", "");
                if (trimmed.length() > 2) {
                    sb.append(trimmed.length() > 80 ? trimmed.substring(0, 80) + "..." : trimmed).append("\n");
                    if (++addedLines >= 3) break;
                }
            }
        }
        return sb.length() > 20 ? sb.toString() : null;
    }

    private String formatSchedulingListResult(Map<String, Object> data) {
        StringBuilder sb = new StringBuilder("排班计划");
        String startDate = getString(data, "startDate");
        String endDate = getString(data, "endDate");
        if (startDate != null && endDate != null) {
            sb.append(" (").append(startDate).append(" ~ ").append(endDate).append(")");
        } else if (getString(data, "period") != null) {
            sb.append(" (").append(getString(data, "period")).append(")");
        }
        sb.append("\n");

        Integer total = getInteger(data, "totalElements");
        if (total == null) total = getInteger(data, "total");
        if (total != null) sb.append("共 ").append(total).append(" 个排班计划\n");

        List<Map<String, Object>> content = getList(data, "content");
        if (content == null) content = getList(data, "plans");
        if (content != null && !content.isEmpty()) {
            int shown = 0;
            for (Map<String, Object> plan : content) {
                if (shown >= 5) break;
                String name = getString(plan, "planName");
                String date = getString(plan, "planDate");
                String status = getString(plan, "status");
                sb.append(String.format("%d. %s | %s | %s\n", ++shown,
                        name != null ? name : "-",
                        date != null ? date : "-",
                        status != null ? status : "-"));
            }
            if (content.size() > 5) sb.append("... 还有 ").append(content.size() - 5).append(" 个");
        } else {
            sb.append("当前时间段暂无排班计划。可通过「安排排班」创建新的排班计划。");
        }
        return sb.toString();
    }

    /**
     * Generic report formatter: tries to extract any numeric metrics from the data map.
     * Returns null if no meaningful data found, allowing the handler's message to pass through.
     */
    private String formatReportGeneric(Map<String, Object> data) {
        StringBuilder sb = new StringBuilder();
        int metricCount = 0;
        for (Map.Entry<String, Object> entry : data.entrySet()) {
            Object val = entry.getValue();
            if (val instanceof Number && metricCount < 6) {
                double dval = ((Number) val).doubleValue();
                if (dval != 0.0) {
                    String label = humanizeKey(entry.getKey());
                    // 不认识的字段名 (驼峰英文) 不给用户看: 宁可少一项也不外露内部字段名
                    if (label.equals(entry.getKey())) continue;
                    if (metricCount > 0) sb.append(" | ");
                    sb.append(label).append(": ").append(QUANTITY_FORMATTER.format(dval));
                    metricCount++;
                }
            }
        }
        if (metricCount > 0) {
            return sb.toString();
        }
        return null;
    }

    // ==================== HR 格式化 ====================

    private String formatHRResult(String intentCode, Object resultData) {
        Map<String, Object> data = asMap(resultData);
        if (data == null) return null;

        return switch (intentCode) {
            case "ATTENDANCE_TODAY", "ATTENDANCE_QUERY", "ATTENDANCE_STATS" -> formatAttendanceResult(data);
            case "WORKER_QUERY" -> formatWorkerList(data);
            default -> formatGenericList(data);
        };
    }

    private String formatAttendanceResult(Map<String, Object> data) {
        StringBuilder sb = new StringBuilder();

        // ATTENDANCE_STATS nests data under "metrics"; ATTENDANCE_TODAY uses top-level
        Map<String, Object> metrics = asMap(data.get("metrics"));
        Map<String, Object> src = metrics != null ? metrics : data;

        Integer total = getInteger(src, "totalWorkers");
        Integer present = getInteger(src, "presentCount");
        Integer absent = getInteger(src, "absentCount");
        Integer late = getInteger(src, "lateCount");
        Double attendanceRate = getDouble(src, "attendanceRate");
        Integer workingDays = getInteger(src, "workingDays");
        Integer earlyLeave = getInteger(src, "earlyLeaveCount");
        String message = getString(data, "message");
        String startDate = getString(data, "startDate");
        String endDate = getString(data, "endDate");

        if (startDate != null && endDate != null) {
            sb.append("考勤统计 (").append(startDate).append(" ~ ").append(endDate).append(")\n\n");
        } else if (message != null) {
            sb.append(message).append("\n\n");
        } else {
            sb.append("今日出勤情况：\n\n");
        }

        if (total != null) sb.append(String.format("• 应到人数：%d 人\n", total));
        if (present != null) sb.append(String.format("• 实到人数：%d 人\n", present));
        if (absent != null && absent > 0) sb.append(String.format("• 缺勤人数：%d 人\n", absent));
        if (late != null && late > 0) sb.append(String.format("• 迟到人数：%d 人\n", late));
        if (earlyLeave != null && earlyLeave > 0) sb.append(String.format("• 早退人数：%d 人\n", earlyLeave));
        if (workingDays != null) sb.append(String.format("• 工作日数：%d 天\n", workingDays));
        if (attendanceRate != null) sb.append(String.format("• 出勤率：%.1f%%", attendanceRate));

        return sb.toString();
    }

    private String formatWorkerList(Map<String, Object> data) {
        List<Map<String, Object>> content = getList(data, "content");
        Integer total = getInteger(data, "totalElements");
        if (total == null) total = getInteger(data, "total");
        if (content == null || content.isEmpty()) {
            if (total != null && total > 0) return String.format("另有 %d 位未列出，请加条件缩小或到员工管理页查看", total);
            return "暂无匹配的员工信息。请核实查询条件后重试。";
        }

        StringBuilder sb = new StringBuilder(String.format("查询到 %d 名员工：\n\n", total != null ? total : content.size()));
        int count = 0;
        for (Map<String, Object> worker : content) {
            String name = getString(worker, "name");
            String position = getString(worker, "position");
            String department = getString(worker, "department");
            sb.append(String.format("%d. %s | %s | %s\n", ++count,
                    name != null ? name : "未知",
                    position != null ? position : "-",
                    department != null ? department : "-"));
        }
        if (total != null && total > count) sb.append(String.format("另有 %d 位未列出，请加条件缩小或到员工管理页查看", total - count));
        return sb.toString();
    }

    // ==================== CRM 格式化 ====================

    private String formatCRMResult(String intentCode, Object resultData) {
        Map<String, Object> data = asMap(resultData);
        if (data == null) return null;

        return switch (intentCode) {
            case "CUSTOMER_LIST", "CUSTOMER_ACTIVE", "CUSTOMER_QUERY", "CUSTOMER_SEARCH" -> formatCustomerList(data, intentCode);
            case "ORDER_LIST", "ORDER_STATS" -> formatOrderList(data);
            case "SUPPLIER_LIST" -> formatSupplierList(data);
            case "SUPPLIER_RANKING" -> formatSupplierRanking(data);
            case "CUSTOMER_STATS" -> formatCustomerStats(data);
            case "SALES_STATS", "SALES_RANKING", "PRODUCT_SALES_RANKING" -> formatSalesStats(data);
            case "CUSTOMER_PURCHASE_HISTORY" -> formatCustomerPurchaseHistory(data);
            default -> formatGenericList(data);
        };
    }

    // Sprint 12: CUSTOMER_PURCHASE_HISTORY fell to bare 37-char generic
    // ("查询完成 / purchaseHistory: 0条 / count: 0"). Emit ≥80-char + 客户 domain keyword.
    private String formatCustomerPurchaseHistory(Map<String, Object> data) {
        List<Map<String, Object>> history = getList(data, "purchaseHistory");
        if (history == null) history = getList(data, "content");
        int count = history != null ? history.size() : 0;
        Integer total = getInteger(data, "count");
        if (total != null) count = total;
        if (count == 0) {
            return "该客户当前没有可查询的历史购买/通话记录。建议: 1. 确认客户名称或编号是否准确;"
                    + " 2. 检查所选时间范围内是否有成交或沟通记录; 3. 在客户详情页补录跟进与订单信息后再查询。";
        }
        StringBuilder sb = new StringBuilder(String.format("该客户近期共 %d 条购买/跟进记录: ", count));
        int preview = Math.min(3, history.size());
        for (int i = 0; i < preview; i++) {
            Map<String, Object> h = history.get(i);
            if (i > 0) sb.append(" / ");
            Object date = h.getOrDefault("date", h.getOrDefault("orderDate", "-"));
            Object amt = h.getOrDefault("amount", h.getOrDefault("totalAmount", null));
            sb.append(String.format("%d. %s", i + 1, date));
            if (amt != null) sb.append(" ¥").append(amt);
        }
        sb.append("。建议结合历史记录安排下一步客户跟进与回访。");
        return sb.toString();
    }

    private String formatCustomerList(Map<String, Object> data, String intentCode) {
        List<Map<String, Object>> content = getList(data, "content");
        // CRM handler uses "customers" key instead of "content"
        if (content == null) content = getList(data, "customers");
        Integer total = getInteger(data, "totalElements");
        if (total == null) total = getInteger(data, "total");

        if (content == null || content.isEmpty()) {
            String keyword = getString(data, "keyword");
            if (keyword != null && !keyword.isBlank()) {
                return String.format("没有找到与「%s」匹配的客户。", keyword);
            }
            if (total != null && total > 0) {
                return String.format("客户列表（共 %d 位客户）\n另有 %d 位未列出，请加条件缩小或到客户管理页查看", total, total);
            }
            if ("CUSTOMER_SEARCH".equals(intentCode) || total == null) return "没有找到匹配的客户。";
            return "客户列表查询完成，暂无客户数据。请先在客户管理中添加客户信息。";
        }

        StringBuilder sb = new StringBuilder();
        sb.append(String.format("客户列表（共 %d 位客户）\n\n", total != null ? total : content.size()));

        int count = 0;
        for (Map<String, Object> customer : content) {
            String name = getString(customer, "name");
            String contact = getString(customer, "contactPerson");
            String phone = getString(customer, "phone");
            sb.append(String.format("%d. %s", ++count, name != null ? name : "未知客户"));
            if (contact != null && !contact.isBlank()) sb.append(String.format(" | 联系人：%s", contact));
            if (phone != null && !phone.isBlank()) sb.append(String.format(" | %s", phone));
            sb.append("\n");
        }
        if (total != null && total > count) {
            sb.append(String.format("另有 %d 位未列出，请加条件缩小或到客户管理页查看", total - count));
        }
        return sb.toString();
    }

    /** 全厂缺料总览 (shortage_analyze 不指定订单): 订单号 + 缺的物料与数量; 没有缺口 / 有分析失败的订单都明说。 */
    private String formatShortageOverview(Object resultData) {
        Map<String, Object> data = asMap(com.cretas.aims.ai.tool.TimeRangeFilter.toolResultOf(resultData));
        if (data == null || !(data.get("orderShortages") instanceof List<?>)) {
            return null;
        }
        List<Map<String, Object>> rows = getList(data, "orderShortages");
        Integer checked = getInteger(data, "checkedOrderCount");
        Integer open = getInteger(data, "openOrderCount");
        Integer failed = getInteger(data, "failedOrderCount");
        StringBuilder sb = new StringBuilder();
        if (rows == null || rows.isEmpty()) {
            sb.append(String.format("已检查 %d 个在途销售订单（共 %d 个），没有发现原料缺口。", checked == null ? 0 : checked, open == null ? 0 : open));
        } else {
            sb.append(String.format("在途销售订单里有 %d 个存在原料缺口：\n", rows.size()));
            for (Map<String, Object> row : rows) {
                sb.append("\n").append(getString(row, "orderNumber"));
                if (getString(row, "customerName") != null) sb.append("（").append(getString(row, "customerName")).append("）");
                if (getString(row, "requiredDeliveryDate") != null) sb.append("，交期 ").append(getString(row, "requiredDeliveryDate"));
                sb.append("，缺：");
                List<Map<String, Object>> materials = getList(row, "shortages");
                List<String> parts = new java.util.ArrayList<>();
                if (materials != null) {
                    for (Map<String, Object> m : materials) {
                        BigDecimal q = getBigDecimal(m, "shortfallQuantity");
                        parts.add(getString(m, "materialName") + " " + (q == null ? "?" : QUANTITY_FORMATTER.format(q))
                                + (getString(m, "unit") == null ? "" : getString(m, "unit")));
                    }
                }
                sb.append(String.join("、", parts));
            }
        }
        if (checked != null && open != null && open > checked) {
            sb.append(String.format("\n\n在途订单共 %d 个，这里按交期最近的先查了 %d 个。", open, checked));
        }
        if (failed != null && failed > 0) {
            sb.append(String.format("\n\n另有 %d 个订单分析失败，没有计入上面的结果。", failed));
        }
        return sb.toString();
    }

    private String formatOrderList(Map<String, Object> data) {
        String windowNotice = getString(data, "windowNotice");
        String body = formatOrderListBody(data);
        return windowNotice == null || body == null ? body : windowNotice + "\n\n" + body;
    }

    /**
     * 按客户汇总。有销售金额权限 (rankBy=SALES_AMOUNT, 行里带 customerSalesAmount) ⇒ 按金额排并给金额;
     * 否则按订单数排, 标明没有销售金额权限, 整段不出现任何金额。没汇总完整个窗口时明说汇总了多少单。
     */
    private String formatCustomerSummary(Map<String, Object> data, List<Map<String, Object>> summary) {
        boolean amounts = com.cretas.aims.ai.tool.impl.crm.OrderListTool.RANK_BY_AMOUNT.equals(getString(data, "rankBy"))
                && summary.stream().allMatch(row -> getBigDecimal(row,
                        com.cretas.aims.ai.tool.impl.crm.OrderListTool.CUSTOMER_AMOUNT) != null);
        int orderTotal = 0;
        BigDecimal amountTotal = BigDecimal.ZERO;
        StringBuilder sb = new StringBuilder();
        sb.append(amounts ? "按客户汇总（按销售金额从高到低）：\n\n| 客户 | 订单数 | 金额 |\n| --- | ---: | ---: |\n"
                : "按订单数排名（无销售金额权限）：\n\n| 客户 | 订单数 |\n| --- | ---: |\n");
        for (Map<String, Object> row : summary) {
            Integer count = getInteger(row, "orderCount");
            orderTotal += count == null ? 0 : count;
            sb.append("| ").append(getString(row, "customerName")).append(" | ").append(count);
            if (amounts) {
                BigDecimal amount = getBigDecimal(row, com.cretas.aims.ai.tool.impl.crm.OrderListTool.CUSTOMER_AMOUNT);
                amountTotal = amountTotal.add(amount);
                sb.append(" | ¥").append(AMOUNT_FORMATTER.format(amount));
            }
            sb.append(" |\n");
        }
        sb.append(String.format("\n共 %d 位客户、%d 单", summary.size(), orderTotal));
        if (amounts) sb.append(String.format("，合计 ¥%s", AMOUNT_FORMATTER.format(amountTotal)));
        sb.append("。");
        if (Boolean.TRUE.equals(data.get("summaryTruncated"))) {
            Object all = data.get("total");
            sb.append(String.format("订单太多，这里只汇总了最近的 %d 单%s，排名可能不完整。", orderTotal,
                    all instanceof Number n ? "（这段时间共 " + n.longValue() + " 单）" : ""));
        }
        Map<String, Object> top = summary.get(0);
        if (amounts) {
            sb.append(String.format("\n买得最多的是 %s（¥%s，%s 单）。", getString(top, "customerName"),
                    AMOUNT_FORMATTER.format(getBigDecimal(top, com.cretas.aims.ai.tool.impl.crm.OrderListTool.CUSTOMER_AMOUNT)),
                    getInteger(top, "orderCount")));
        } else {
            sb.append(String.format("\n下单最多的是 %s（%s 单）。", getString(top, "customerName"), getInteger(top, "orderCount")));
        }
        return sb.toString();
    }

    private String formatOrderListBody(Map<String, Object> data) {
        List<Map<String, Object>> summary = getList(data, "customerSummary");
        if (summary != null && !summary.isEmpty()) {
            return formatCustomerSummary(data, summary);
        }
        List<Map<String, Object>> content = getList(data, "content");
        if (content == null) content = getList(data, "orders");
        Integer total = getInteger(data, "totalElements");
        if (total == null) total = getInteger(data, "total");

        if (content == null || content.isEmpty()) {
            return "当前暂无订单数据。可通过「创建订单」新建销售订单。";
        }

        int totalCount = total != null ? total : content.size();
        StringBuilder sb = new StringBuilder(String.format("订单列表（共 %d 个订单）\n\n", totalCount));
        int count = 0;
        for (Map<String, Object> order : content) {
            if (count >= 5) {
                sb.append(String.format("\n... 等共 %d 个订单", totalCount));
                break;
            }
            String orderNo = getString(order, "orderNumber");
            if (orderNo == null) orderNo = getString(order, "orderNo");
            String statusStr = translateStatus(getString(order, "status"));
            String customerName = getString(order, "customerName");
            BigDecimal amount = getBigDecimal(order, "totalAmount");

            sb.append(String.format("%d. %s", ++count, orderNo != null ? orderNo : "无订单号"));
            if (customerName != null) sb.append(" | ").append(customerName);
            if (amount != null) sb.append(" | ¥").append(AMOUNT_FORMATTER.format(amount));
            sb.append(" | ").append(statusStr).append("\n");
        }
        return sb.toString();
    }

    private String formatSupplierList(Map<String, Object> data) {
        List<Map<String, Object>> content = getList(data, "content");
        if (content == null) content = getList(data, "suppliers");
        Integer total = getInteger(data, "totalElements");
        if (total == null) total = getInteger(data, "total");

        if (content == null || content.isEmpty()) {
            if (total != null && total > 0) return String.format("另有 %d 个未列出，请加条件缩小或到供应商管理页查看", total);
            return "供应商列表查询完成，暂无供应商数据。请先在供应商管理中添加供应商信息。";
        }

        int totalCount = total != null ? total : content.size();
        StringBuilder sb = new StringBuilder(String.format("供应商列表（共 %d 个供应商）\n\n", totalCount));
        int count = 0;
        for (Map<String, Object> supplier : content) {
            String name = getString(supplier, "name");
            if (name == null) name = getString(supplier, "supplierName");
            String contact = getString(supplier, "contactPerson");
            String level = getString(supplier, "level");

            sb.append(String.format("%d. %s", ++count, name != null ? name : "未知"));
            if (level != null) sb.append(" [").append(level).append("]");
            if (contact != null) sb.append(" | 联系人：").append(contact);
            sb.append("\n");
        }
        if (total != null && total > count) sb.append(String.format("另有 %d 个未列出，请加条件缩小或到供应商管理页查看", total - count));
        return sb.toString();
    }

    private String formatSupplierRanking(Map<String, Object> data) {
        List<Map<String, Object>> ranking = getList(data, "ranking");
        if (ranking == null || ranking.isEmpty()) {
            // Sprint 12: ≥80-char empty-state with diagnostic suggestions.
            return "供应商排名查询完成 — 当前没有可排名的供应商数据。诊断建议: 1. 检查本月是否已录入供应商订单信息;"
                    + " 2. 确认供应商基础资料是否齐全; 3. 联系采购部门复核供应商档案完整性。";
        }

        StringBuilder sb = new StringBuilder();
        sb.append(String.format("供应商排名 (TOP %d) — 本期评分排序: ", ranking.size()));
        int idx = 0;
        for (Map<String, Object> item : ranking) {
            if (idx >= 10) break;
            // Sprint 12: SupplierRankingTool nests supplier info under "supplier" key, not flat.
            String name = getString(item, "name");
            if (name == null) {
                Map<String, Object> sup = asMap(item.get("supplier"));
                if (sup != null) {
                    name = getString(sup, "name");
                    if (name == null) name = getString(sup, "supplierName");
                    if (name == null) name = getString(sup, "companyName");
                }
            }
            Integer totalOrders = getInteger(item, "totalOrders");
            BigDecimal totalAmount = getBigDecimal(item, "totalAmount");
            Integer rating = getInteger(item, "rating");
            if (rating == null) {
                Map<String, Object> sup = asMap(item.get("supplier"));
                if (sup != null) rating = getInteger(sup, "rating");
            }

            if (idx > 0) sb.append(" / ");
            sb.append(String.format("%d. %s", ++idx, name != null ? name : "未命名供应商"));
            if (totalAmount != null) sb.append(" 金额¥").append(AMOUNT_FORMATTER.format(totalAmount));
            if (totalOrders != null) sb.append(" 订单").append(totalOrders).append("单");
            if (rating != null) sb.append(" 评分").append(rating);
        }
        if (idx > 0) {
            sb.append(". 建议: 优先与高评分供应商续签长期合作, 跟进低评分供应商改进表现。");
        }
        return sb.toString();
    }

    private String formatCustomerStats(Map<String, Object> data) {
        Integer totalCustomers = getInteger(data, "totalCustomers");
        Integer activeCustomers = getInteger(data, "activeCustomers");
        Double totalSales = getDouble(data, "totalSales");
        String message = getString(data, "message");

        if (message != null && !message.isEmpty()) return message;

        if (totalCustomers == null && activeCustomers == null && totalSales == null) {
            return "当前暂无客户统计数据。请先在客户管理中录入客户信息。";
        }

        StringBuilder sb = new StringBuilder("客户统计：\n\n");
        if (totalCustomers != null) sb.append(String.format("• 客户总数：%d 位\n", totalCustomers));
        if (activeCustomers != null) sb.append(String.format("• 活跃客户：%d 位\n", activeCustomers));
        if (totalSales != null) sb.append(String.format("• 累计销售额：¥%s\n", AMOUNT_FORMATTER.format(totalSales)));
        return sb.toString();
    }

    private String formatSalesStats(Map<String, Object> data) {
        Double totalAmount = getDouble(data, "totalAmount");
        Integer orderCount = getInteger(data, "orderCount");
        String message = getString(data, "message");

        if (message != null && !message.isEmpty()) return message;

        if (totalAmount == null && orderCount == null) {
            List<Map<String, Object>> content = getList(data, "content");
            if (content == null || content.isEmpty()) {
                return "当前暂无销售统计数据。可在销售管理模块录入订单后查看统计分析。";
            }
            return formatGenericList(data);
        }

        StringBuilder sb = new StringBuilder("销售统计：\n\n");
        if (totalAmount != null) sb.append(String.format("• 销售总额：¥%s\n", AMOUNT_FORMATTER.format(totalAmount)));
        if (orderCount != null) sb.append(String.format("• 订单数量：%d 单\n", orderCount));
        return sb.toString();
    }

    // ==================== 告警 格式化 ====================

    @SuppressWarnings("unchecked")
    private String formatAlertResult(String intentCode, Object resultData) {
        Map<String, Object> data = asMap(resultData);
        if (data == null) return null;

        return switch (intentCode) {
            case "ALERT_STATS" -> formatAlertStats(data);
            default -> formatAlertList(data);
        };
    }

    private String formatAlertStats(Map<String, Object> data) {
        Map<String, Object> stats = asMap(data.get("statistics"));
        if (stats != null) data = stats;

        Integer total = getInteger(data, "total");
        if (total == null) return null;

        Integer critical = getInteger(data, "critical");
        Integer warning = getInteger(data, "warning");
        Integer resolved = getInteger(data, "resolved");
        int pending = total - (resolved != null ? resolved : 0);

        StringBuilder sb = new StringBuilder("告警统计\n");
        sb.append("总计: ").append(total);
        if (resolved != null) sb.append(" | 已处理: ").append(resolved);
        sb.append(" | 待处理: ").append(pending);

        if (critical != null && critical > 0) {
            sb.append("\n紧急告警: ").append(critical).append("条");
        }
        if (warning != null && warning > 0) {
            sb.append(" | 警告: ").append(warning).append("条");
        }

        if (total > 0 && resolved != null) {
            double resolveRate = (double) resolved / total * 100;
            sb.append("\n处理率: ").append(String.format("%.0f%%", resolveRate));
        }

        return sb.toString();
    }

    private String formatAlertList(Map<String, Object> data) {
        List<Map<String, Object>> alerts = getList(data, "content");
        if (alerts == null) alerts = getList(data, "alerts");
        if (alerts == null) alerts = getList(data, "activeAlerts");

        Integer listTotal = getInteger(data, "total");
        if (listTotal == null) listTotal = getInteger(data, "totalElements");
        if (listTotal == null && data.containsKey("activeAlerts")) listTotal = getInteger(data, "totalActive");
        if (alerts == null || alerts.isEmpty()) {
            if (listTotal != null && listTotal > 0) {
                return String.format("另有 %d 条未列出，请加条件缩小或到告警页面查看", listTotal);
            }
            return "告警检查完成：当前没有未处理的告警，所有设备运行正常。";
        }

        StringBuilder sb = new StringBuilder(String.format("发现 %d 条告警：\n\n", listTotal != null ? listTotal : alerts.size()));
        int count = 0;
        for (Map<String, Object> alert : alerts) {
            String type = getString(alert, "alertType");
            String message = getString(alert, "message");
            String level = getString(alert, "level");
            sb.append(String.format("%d. [%s] %s", ++count,
                    level != null ? level : "INFO",
                    message != null ? message : type));
            sb.append("\n");
        }
        if (listTotal != null && listTotal > count) sb.append(String.format("另有 %d 条未列出，请加条件缩小或到告警页面查看", listTotal - count));
        return sb.toString();
    }

    // ==================== 设备 格式化 ====================

    private String formatEquipmentResult(String intentCode, Object resultData) {
        Map<String, Object> data = asMap(resultData);
        if (data == null) return null;

        return switch (intentCode) {
            case "EQUIPMENT_STATUS_QUERY", "EQUIPMENT_STATS" -> formatEquipmentStats(data);
            case "EQUIPMENT_LIST" -> formatEquipmentList(data);
            case "EQUIPMENT_ALERT_LIST", "EQUIPMENT_ALERT_STATS" -> formatAlertList(data);
            default -> formatEquipmentStats(data);
        };
    }

    private String formatEquipmentStats(Map<String, Object> data) {
        // Handler nests data under "statistics" and "healthAssessment" sub-keys
        Map<String, Object> stats = asMap(data.get("statistics"));
        Map<String, Object> health = asMap(data.get("healthAssessment"));
        Map<String, Object> statusDist = stats != null ? asMap(stats.get("statusDistribution")) : null;

        Integer totalCount = getInteger(data, "totalCount");
        if (totalCount == null && stats != null) totalCount = getInteger(stats, "totalEquipment");
        if (totalCount == null && health != null) totalCount = getInteger(health, "totalEquipment");

        Integer runningCount = getInteger(data, "runningCount");
        if (runningCount == null && statusDist != null) runningCount = getInteger(statusDist, "running");

        Integer idleCount = statusDist != null ? getInteger(statusDist, "idle") : null;

        Integer maintenanceCount = getInteger(data, "maintenanceCount");
        if (maintenanceCount == null && statusDist != null) maintenanceCount = getInteger(statusDist, "maintenance");
        if (maintenanceCount == null && health != null) maintenanceCount = getInteger(health, "maintenanceCount");

        Integer faultCount = getInteger(data, "faultCount");
        String availabilityRate = health != null ? getString(health, "availabilityRate") : null;
        Double utilizationRate = getDouble(data, "utilizationRate");

        if (totalCount == null && runningCount == null && utilizationRate == null && availabilityRate == null) {
            return null;
        }

        StringBuilder sb = new StringBuilder();
        sb.append("设备运行统计：\n\n");
        if (totalCount != null) sb.append(String.format("• 设备总数：%d 台\n", totalCount));
        if (runningCount != null) sb.append(String.format("• 运行中：%d 台\n", runningCount));
        if (idleCount != null) sb.append(String.format("• 空闲：%d 台\n", idleCount));
        if (maintenanceCount != null && maintenanceCount > 0) sb.append(String.format("• 维护中：%d 台\n", maintenanceCount));
        if (faultCount != null && faultCount > 0) sb.append(String.format("• 故障：%d 台\n", faultCount));
        if (utilizationRate != null) sb.append(String.format("• 利用率：%.1f%%\n", utilizationRate));
        if (availabilityRate != null) sb.append(String.format("• 可用率：%s", availabilityRate));

        return sb.toString();
    }

    private String formatEquipmentList(Map<String, Object> data) {
        List<Map<String, Object>> equipment = getList(data, "content");
        if (equipment == null) equipment = getList(data, "equipment");

        if (equipment == null || equipment.isEmpty()) {
            return "暂无匹配的设备信息。请核实设备名称或编号后重试。";
        }

        StringBuilder sb = new StringBuilder(String.format("查询到 %d 台设备：\n\n", equipment.size()));
        int count = 0;
        for (Map<String, Object> eq : equipment) {
            if (count >= 5) break;
            String name = getString(eq, "name");
            if (name == null) name = getString(eq, "equipmentName");
            String status = getString(eq, "status");
            String code = getString(eq, "equipmentCode");
            sb.append(String.format("%d. %s", ++count, name != null ? name : "未知设备"));
            if (code != null) sb.append(String.format(" (%s)", code));
            if (status != null) sb.append(String.format(" [%s]", translateEquipmentStatus(status)));
            sb.append("\n");
        }
        if (equipment.size() > 5) {
            sb.append("... 还有 ").append(equipment.size() - 5).append(" 台");
        }
        return sb.toString();
    }

    private String translateEquipmentStatus(String status) {
        if (status == null) return "未知";
        return switch (status.toLowerCase()) {
            case "running", "active" -> "运行中";
            case "idle", "inactive" -> "空闲";
            case "maintenance" -> "维护中";
            case "fault" -> "故障";
            case "offline", "scrapped" -> "离线";
            default -> status;
        };
    }

    // ==================== 通用格式化 ====================

    private String formatGenericResult(Object resultData) {
        Map<String, Object> data = asMap(resultData);
        if (data == null) return null;
        return formatGenericList(data);
    }

    private String formatGenericList(Map<String, Object> data) {
        List<Map<String, Object>> content = getList(data, "content");
        Integer total = getInteger(data, "totalElements");
        String message = getString(data, "message");

        if (message != null && message.length() >= 20) {
            return message;
        }

        if (content != null && !content.isEmpty()) {
            int count = total != null ? total : content.size();
            // 列出前几条摘要避免过短
            StringBuilder sb = new StringBuilder(String.format("查询到 %d 条记录：\n", count));
            int shown = 0;
            for (Map<String, Object> item : content) {
                if (shown >= 3) break;
                String name = getString(item, "name");
                if (name == null) name = getString(item, "title");
                if (name == null) name = getString(item, "deviceName");
                if (name == null) name = getString(item, "batchNumber");
                if (name != null) {
                    sb.append("• ").append(name).append("\n");
                    shown++;
                }
            }
            if (shown == 0) {
                sb.append("可在对应管理模块查看详细信息。");
            }
            return sb.toString().trim();
        }

        // 2026-10-06: 工具结果的两种常见形状 —— 信封 {message, data:{tasks:[…], total}} 和平铺
        // {message, tasks:[…], total} —— 都带「行列表」, 但没有 content。此前一律掉进下面的
        // formatDataSummary: 信封得到「包含 2 项数据指标」, 平铺得到「tasks: 16条」(英文键漏给用户),
        // 16 个工序任务一条都没列出来 (prod 实测: 「今天我的工序任务」)。
        String rowListText = formatRowList(data);
        if (rowListText != null) {
            return rowListText;
        }

        // 信封里没有行列表: 工具自己说的那句话比「包含 N 项数据指标」这种占位模板诚实。
        Map<String, Object> envelopeInner = envelopeInner(data);
        String toolMessage = envelopeMessage(data);
        if (envelopeInner != null && toolMessage != null) {
            return appendLabelledNumbers(new StringBuilder(toolMessage), envelopeInner).toString().trim();
        }

        // Summarize available data keys to avoid generic "暂无数据"
        return formatDataSummary("查询完成", data);
    }

    // ==================== 行列表 (信封 / 平铺) ====================

    /** 文本里最多列几行; 手机气泡里再多就是一面墙。 */
    private static final int ROW_LIST_MAX_ROWS = 8;

    /** 找行列表时优先认的键 (其余键里的 List<Map> 按行数取最大的)。 */
    private static final List<String> ROW_LIST_KEYS = List.of(
            "content", "items", "tasks", "records", "rows", "list", "batches", "results", "data");

    /** 信封里允许出现的外层键: 只有这些键时才把 data 当作内层载荷拆开。 */
    private static final java.util.Set<String> ENVELOPE_KEYS = java.util.Set.of(
            "message", "data", "success", "status", "code");

    /** 总数键 (按序取第一个数字)。 */
    private static final List<String> TOTAL_KEYS = List.of("total", "totalElements", "totalCount", "count");

    /** 行标题候选字段 (人认得的名字, 按序取第一个非空)。 */
    private static final List<String> ROW_TITLE_KEYS = List.of(
            "processName", "name", "title", "materialName", "productName", "productTypeName",
            "customerName", "supplierName", "equipmentName", "deviceName", "workerName",
            "employeeName", "fullName", "itemName", "batchNumber");

    private static final java.util.regex.Pattern UUID_PATTERN = java.util.regex.Pattern.compile(
            "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$");


    /**
     * 信封: 外层只有 {message, data, success, status, code} 且 data 是 Map。
     * 是信封返回内层载荷, 否则 null。
     */
    @SuppressWarnings("unchecked")
    private Map<String, Object> envelopeInner(Map<String, Object> data) {
        if (data == null || !(data.get("data") instanceof Map)) {
            return null;
        }
        for (String key : data.keySet()) {
            if (key != null && !key.startsWith("_") && !ENVELOPE_KEYS.contains(key)) {
                return null;
            }
        }
        return (Map<String, Object>) data.get("data");
    }

    /** 信封上工具自己的那句话 (外层 message 优先, 其次内层 message); 没有返回 null。 */
    private String envelopeMessage(Map<String, Object> data) {
        Map<String, Object> inner = envelopeInner(data);
        if (inner == null) {
            return null;
        }
        String outer = getString(data, "message");
        if (outer != null && !outer.isBlank()) {
            return outer.trim();
        }
        String in = getString(inner, "message");
        return in != null && !in.isBlank() ? in.trim() : null;
    }

    /**
     * 把「行列表」渲染成可读文本: 工具那句话 + 前几行 + 「共 N 条」。
     * 没有行列表 (或列表里不是 Map) 返回 null, 由调用方走原有路径。
     *
     * <p>只用结果里<b>已有</b>的字段, 不编。字段没有的行段直接省略, 不补「未知」。
     */
    private String formatRowList(Map<String, Object> data) {
        Map<String, Object> payload = envelopeInner(data);
        if (payload == null) {
            payload = data;
        }
        List<Map<String, Object>> rows = findRowList(payload);
        if (rows == null) {
            return null;
        }
        String header = envelopeMessage(data);
        if (header == null) {
            String own = getString(data, "message");
            header = own != null && !own.isBlank() ? own.trim() : "查询完成";
        }
        Integer declaredTotal = null;
        for (String key : TOTAL_KEYS) {
            declaredTotal = getInteger(payload, key);
            if (declaredTotal != null) break;
        }
        int total = declaredTotal != null ? declaredTotal : rows.size();

        StringBuilder sb = new StringBuilder(header);
        int shown = 0;
        for (Map<String, Object> row : rows) {
            if (shown >= ROW_LIST_MAX_ROWS) break;
            String line = describeRow(row);
            if (line == null) continue;
            sb.append("\n").append(++shown).append(". ").append(line);
        }
        sb.append("\n共 ").append(total).append(" 条");
        if (shown > 0 && total > shown) {
            sb.append("，以上是前 ").append(shown).append(" 条");
        }
        sb.append("。");
        return appendLabelledNumbers(sb, payload).toString().trim();
    }

    /** 在 payload 里找「行列表」: 先按常用键, 再取行数最多的 List&lt;Map&gt;; 没有返回 null。 */
    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> findRowList(Map<String, Object> payload) {
        if (payload == null) return null;
        for (String key : ROW_LIST_KEYS) {
            List<Map<String, Object>> candidate = rowListOrNull(payload.get(key));
            if (candidate != null) return candidate;
        }
        List<Map<String, Object>> best = null;
        for (Map.Entry<String, Object> e : payload.entrySet()) {
            if (e.getKey() == null || e.getKey().startsWith("_")) continue;
            List<Map<String, Object>> candidate = rowListOrNull(e.getValue());
            if (candidate != null && (best == null || candidate.size() > best.size())) {
                best = candidate;
            }
        }
        return best;
    }

    /** 元素是 Map 的 List (空列表也算 —— 「共 0 条」是有意义的答案); 其它返回 null。 */
    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> rowListOrNull(Object value) {
        if (!(value instanceof List<?> list)) return null;
        for (Object element : list) {
            if (!(element instanceof Map)) return null;
        }
        return (List<Map<String, Object>>) list;
    }

    /**
     * 一行的人话: 「标题 · 产品 · 批次号 · 状态」。每段都来自行里已有的字段;
     * 内部编号 (UUID)、枚举码一律不显示。一段都凑不出返回 null。
     */
    private String describeRow(Map<String, Object> row) {
        List<String> parts = new java.util.ArrayList<>();
        String title = null;
        String titleKey = null;
        for (String key : ROW_TITLE_KEYS) {
            String v = displayableText(row.get(key));
            if (v != null) {
                title = v;
                titleKey = key;
                break;
            }
        }
        if (title != null) parts.add(title);
        String product = displayableText(row.get("productName"));
        if (product == null) product = displayableText(row.get("productTypeName"));
        if (product != null && !"productName".equals(titleKey) && !"productTypeName".equals(titleKey)) {
            parts.add(product);
        }
        String batch = displayableText(row.get("batchNumber"));
        if (batch != null && !"batchNumber".equals(titleKey)) parts.add(batch);
        String status = rowStatusLabel(row);
        if (status != null) parts.add(status);
        return parts.isEmpty() ? null : String.join(" · ", parts);
    }

    /** 可以直接给人看的文本: 非空标量, 不是 UUID (批次号 / 产品名即便全大写也照常显示, 枚举码只在状态那一段拦)。 */
    private String displayableText(Object value) {
        if (value == null || value instanceof Map || value instanceof List) return null;
        String text = value.toString().trim();
        if (text.isEmpty() || UUID_PATTERN.matcher(text).matches()) {
            return null;
        }
        return text;
    }

    /**
     * 行状态的中文名。顺序: 行自带的中文展示字段 → 工序任务状态 (行里有 processName) →
     * 通用状态表。翻不出中文就<b>不显示</b>, 绝不回退成英文码。
     */
    private String rowStatusLabel(Map<String, Object> row) {
        for (String key : List.of("statusDisplayName", "statusDisplay", "statusLabel", "statusName")) {
            String label = displayableText(row.get(key));
            if (label != null) return label;
        }
        Object raw = row.get("status");
        if (raw == null) return null;
        String code = raw.toString().trim();
        if (code.isEmpty()) return null;
        if (row.get("processName") != null) {
            String workProcess = com.cretas.aims.entity.workprocess.WorkProcessTask.Status.displayNameOf(code);
            if (workProcess != null) return workProcess;
        }
        String translated = translateStatus(code);
        if (translated.equals(code)) {
            // 状态表没认出来: 本来就是中文就原样给, 否则是英文码 —— 不显示。
            return code.codePoints().anyMatch(cp -> cp >= 0x4E00 && cp <= 0x9FFF) ? code : null;
        }
        return translated;
    }

    /** 只追加有中文名的数字指标 (humanizeKey 认识的键), 最多 5 条; 英文键不外泄。 */
    private StringBuilder appendLabelledNumbers(StringBuilder sb, Map<String, Object> payload) {
        int count = 0;
        for (Map.Entry<String, Object> entry : payload.entrySet()) {
            if (count >= 5) break;
            String key = entry.getKey();
            if (key == null || key.startsWith("_") || !(entry.getValue() instanceof Number)) continue;
            String label = humanizeKey(key);
            if (label.equals(key)) continue;
            sb.append("\n- ").append(label).append(": ")
              .append(QUANTITY_FORMATTER.format(((Number) entry.getValue()).doubleValue()));
            count++;
        }
        return sb;
    }

    /**
     * 从 data Map 的键值生成摘要文本，避免通用 "暂无数据" 回复
     *
     * 2026-05-22 hotfix (Steve P0 finance Workdesk): 过滤 `_*` 前缀的 internal metadata keys
     * (_toolCount / _executionOrder / _reasoning 等). 之前这些被当业务字段 dump 给用户看,
     * 出现 "查询完成 - _toolCount: 5" 这种垃圾输出. Per fool-proof-design.md — 不让 internal
     * metadata leak 到用户 UI.
     */
    private String formatDataSummary(String prefix, Map<String, Object> data) {
        if (data == null || data.isEmpty()) return prefix + "，当前暂无相关数据记录。";

        StringBuilder sb = new StringBuilder(prefix).append("\n");
        int numericCount = 0;
        int listCount = 0;
        boolean anyShown = false;
        for (Map.Entry<String, Object> entry : data.entrySet()) {
            // Skip internal metadata (_toolCount, _executionOrder, _reasoning, ...)
            if (entry.getKey() != null && entry.getKey().startsWith("_")) continue;
            Object val = entry.getValue();
            if (val instanceof Number && numericCount < 5) {
                sb.append("- ").append(humanizeKey(entry.getKey())).append(": ")
                  .append(QUANTITY_FORMATTER.format(((Number) val).doubleValue())).append("\n");
                numericCount++;
                anyShown = true;
            } else if (val instanceof List && listCount < 2) {
                sb.append("- ").append(humanizeKey(entry.getKey())).append(": ")
                  .append(((List<?>) val).size()).append("条\n");
                listCount++;
                anyShown = true;
            }
        }
        if (!anyShown) {
            // 全部是 _* metadata OR 嵌套 Map 结构 (典型: Skill orchestration 返多 Tool 结果)
            // 用 business key count 而不是 raw map size, 避免 "包含 8 项" 实际 6 项是 _* metadata
            long businessKeyCount = data.keySet().stream()
                    .filter(k -> k != null && !k.startsWith("_"))
                    .count();
            if (businessKeyCount > 0) {
                sb.append("包含 ").append(businessKeyCount).append(" 项数据指标 — 详情请查看下方数据卡片或对应报表模块。");
            } else {
                sb.append("执行完成 — 详情请查看下方数据卡片。");
            }
        }
        return sb.toString().trim();
    }

    private String humanizeKey(String key) {
        return switch (key) {
            case "totalOutput" -> "总产量";
            case "totalOrders" -> "总订单数";
            case "totalRevenue" -> "总收入";
            case "totalCost" -> "总成本";
            case "passRate" -> "合格率(%)";
            case "defectRate" -> "不良率(%)";
            case "utilizationRate" -> "利用率(%)";
            case "activeCount" -> "活跃数量";
            case "pendingCount" -> "待处理数量";
            case "owingCustomerCount" -> "欠款客户数";
            case "totalAmount" -> "合计金额";
            case "totalCount" -> "总数";
            case "highRiskAmount" -> "60天以上高风险金额";
            case "highRiskCount" -> "60天以上高风险客户数";
            case "productCount" -> "产品数";
            case "revenue" -> "销售额";
            case "costedRevenue" -> "已回填成本的销售额";
            case "cost" -> "成本";
            case "grossProfit" -> "毛利";
            case "marginRate" -> "毛利率(%)";
            case "costCoverage" -> "成本覆盖率(%)";
            // 趋势分析兜底摘要 (ProcessingServiceImpl 趋势分析的 5 条序列 + 周期天数): 原先直接露英文字段名 (BP 问题 47)
            case "period" -> "统计周期(天)";
            case "productionTrend" -> "产量趋势数据点";
            case "qualityTrend" -> "质量趋势数据点";
            case "costTrend" -> "成本趋势数据点";
            case "materialTrend" -> "原料趋势数据点";
            case "equipmentTrend" -> "设备趋势数据点";
            default -> key;
        };
    }

    // ==================== 工具方法 ====================

    @SuppressWarnings("unchecked")
    private Map<String, Object> asMap(Object obj) {
        if (obj instanceof Map) {
            return (Map<String, Object>) obj;
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> getList(Map<String, Object> map, String key) {
        Object value = map.get(key);
        if (value instanceof List) {
            return (List<Map<String, Object>>) value;
        }
        return null;
    }

    private String getString(Map<String, Object> map, String key) {
        Object value = map.get(key);
        return value != null ? value.toString() : null;
    }

    private Integer getInteger(Map<String, Object> map, String key) {
        Object value = map.get(key);
        if (value instanceof Number) {
            return ((Number) value).intValue();
        }
        return null;
    }

    private Double getDouble(Map<String, Object> map, String key) {
        Object value = map.get(key);
        if (value instanceof Number) {
            return ((Number) value).doubleValue();
        }
        return null;
    }

    private BigDecimal getBigDecimal(Map<String, Object> map, String key) {
        Object value = map.get(key);
        if (value instanceof BigDecimal) {
            return (BigDecimal) value;
        } else if (value instanceof Number) {
            return BigDecimal.valueOf(((Number) value).doubleValue());
        }
        return null;
    }

    private LocalDate getLocalDate(Map<String, Object> map, String key) {
        Object value = map.get(key);
        if (value instanceof LocalDate) {
            return (LocalDate) value;
        } else if (value instanceof LocalDateTime) {
            return ((LocalDateTime) value).toLocalDate();
        } else if (value instanceof String) {
            try {
                return LocalDate.parse((String) value);
            } catch (Exception e) {
                return null;
            }
        }
        return null;
    }

    private String translateStatus(String status) {
        if (status == null) return "未知";
        return switch (status.toLowerCase()) {
            case "pending" -> "待处理";
            case "in_progress" -> "进行中";
            case "skipped" -> "已跳过";
            case "planned", "planning" -> "计划中";
            case "producing" -> "生产中";
            case "paused" -> "已暂停";
            case "shipped" -> "已发货";
            case "delivered" -> "已送达";
            case "completed" -> "已完成";
            case "cancelled" -> "已取消";
            case "in_stock" -> "在库";
            case "consumed" -> "已消耗";
            case "expired" -> "已过期";
            default -> orderStatusDisplayName(status);
        };
    }

    /** 销售订单 / 采购订单状态枚举的中文名 (复用枚举自带的 displayName); 认不出原样返回。 */
    private static String orderStatusDisplayName(String status) {
        String code = status.trim().toUpperCase();
        try {
            return com.cretas.aims.entity.enums.SalesOrderStatus.valueOf(code).getDisplayName();
        } catch (IllegalArgumentException ignored) {
            // 不是销售订单状态, 继续试采购订单
        }
        try {
            return com.cretas.aims.entity.enums.PurchaseOrderStatus.valueOf(code).getDisplayName();
        } catch (IllegalArgumentException ignored) {
            return status;
        }
    }

    private String translateQualityResult(String result) {
        if (result == null) return "未检验";
        return switch (result.toLowerCase()) {
            case "pass", "passed" -> "合格";
            case "fail", "failed" -> "不合格";
            case "pending" -> "待检验";
            default -> result;
        };
    }
}
