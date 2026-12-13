package com.cretas.aims.controller;

import com.cretas.aims.dto.common.ApiResponse;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.service.config.aiconfig.FactoryTradeCaliberConfigActivation;
import com.cretas.aims.service.config.aiconfig.FactoryTradeCaliberConfigService;
import com.cretas.aims.service.config.aiconfig.FactoryTradeCaliberConfigStore;
import com.cretas.aims.service.config.aiconfig.TradeCaliberChoice;
import com.fasterxml.jackson.databind.JsonNode;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Conditional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;
import java.util.UUID;

@RestController
@Conditional(FactoryTradeCaliberConfigActivation.class)
@RequestMapping("/api/mobile/{factoryId}/ai-config/trade-calibers")
@RequiredArgsConstructor
public class FactoryTradeCaliberConfigController {
    private final FactoryTradeCaliberConfigService service;

    @GetMapping("/choices")
    public ApiResponse<List<TradeCaliberChoice.Definition>> choices(@PathVariable String factoryId) {
        return ApiResponse.success(service.choices(factoryId));
    }

    @PostMapping("/recognize")
    public ApiResponse<FactoryTradeCaliberConfigService.Recognition> recognize(
            @PathVariable String factoryId, @RequestBody JsonNode body) {
        requireFields(body, "utterance");
        return ApiResponse.success(service.recognize(factoryId, body.get("utterance").textValue()));
    }

    @PostMapping("/preview")
    public ApiResponse<FactoryTradeCaliberConfigService.Preview> preview(
            @PathVariable String factoryId, @RequestBody JsonNode body) {
        requireFields(body, "key", "value", "utterance");
        service.requireIsolatedEntry();
        return ApiResponse.success(service.preview(factoryId, body.get("key").textValue(),
                body.get("value").textValue(), body.get("utterance").textValue()));
    }

    @PostMapping("/confirm")
    public ApiResponse<FactoryTradeCaliberConfigStore.Receipt> confirm(
            @PathVariable String factoryId, @RequestBody JsonNode body) {
        requireFields(body, "confirmationToken");
        return ApiResponse.success(service.confirm(factoryId, body.get("confirmationToken").textValue()));
    }

    @PostMapping("/cancel")
    public ApiResponse<Map<String, Boolean>> cancel(@PathVariable String factoryId, @RequestBody JsonNode body) {
        requireFields(body, "confirmationToken");
        return ApiResponse.success(Map.of("cancelled", service.cancel(factoryId,
                body.get("confirmationToken").textValue())));
    }

    @GetMapping("/receipts/{operationId}")
    public ApiResponse<FactoryTradeCaliberConfigStore.Receipt> receipt(@PathVariable String factoryId,
                                                                       @PathVariable UUID operationId) {
        return ApiResponse.success(service.receipt(factoryId, operationId)
                .orElseThrow(() -> new BusinessException(404, "未找到本厂该操作的回执")));
    }

    @PostMapping("/receipts/{operationId}/undo")
    public ApiResponse<FactoryTradeCaliberConfigService.Preview> undo(
            @PathVariable String factoryId, @PathVariable UUID operationId, @RequestBody JsonNode body) {
        requireFields(body, "utterance");
        return ApiResponse.success(service.previewUndo(factoryId, operationId, body.get("utterance").textValue()));
    }

    private static void requireFields(JsonNode body, String... fields) {
        if (!body.isObject() || body.size() != fields.length) {
            throw new BusinessException(400, "请求字段不符合该配置操作的要求");
        }
        for (String field : fields) {
            if (!body.path(field).isTextual() || body.path(field).textValue().isBlank()) {
                throw new BusinessException(400, "缺少有效的配置请求字段：" + field);
            }
        }
    }
}
