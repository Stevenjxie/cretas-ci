package com.cretas.aims.controller;

import com.cretas.aims.dto.ai.IntentExecuteResponse;
import com.cretas.aims.dto.common.ApiResponse;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.service.config.aiconfig.FactoryConfigAssistantPilot;
import com.cretas.aims.service.config.aiconfig.FactoryConfigAssistantPreview;
import com.cretas.aims.service.config.aiconfig.FactoryLanguageConfigService;
import com.cretas.aims.service.config.aiconfig.FactoryShortageConfigService;
import com.cretas.aims.service.config.aiconfig.FactoryTradeCaliberConfigService;

import lombok.RequiredArgsConstructor;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

@RestController
@Profile({"pg-prod & !test", "prod & !test"})
@RequestMapping("/api/mobile/{factoryId}/ai-config/assistant")
@RequiredArgsConstructor
public class FactoryConfigAssistantController {
    private final ObjectProvider<FactoryConfigAssistantPilot> pilots;
    private final FactoryConfigAssistantPreview assistant;
    private final FactoryShortageConfigService shortage;
    private final FactoryTradeCaliberConfigService trade;
    private final FactoryLanguageConfigService language;

    @GetMapping("/capability")
    public ApiResponse<Capability> capability(@PathVariable String factoryId) {
        var actor = AuthenticatedActor.fromCurrentRequest()
                .filter(candidate -> candidate.type() == AuthenticatedActorType.FACTORY_USER
                        && factoryId.equals(candidate.factoryId()))
                .orElseThrow(() -> new BusinessException(403, "仅限访问本厂 AI 配置助手"));
        var pilot = pilots.getIfAvailable();
        return ApiResponse.success(new Capability(pilot != null && pilot.enabled(actor.factoryId())));
    }

    @PostMapping("/{contract}/confirm")
    public ApiResponse<Readback> confirm(@PathVariable String factoryId, @PathVariable String contract,
            @RequestHeader("X-Cretas-Confirmation-Token") String token) {
        assistant.requireAccess(factoryId);
        Readback response = switch (contract) {
            case "shortage" -> {
                var receipt = shortage.confirm(factoryId, token);
                yield new Readback(receipt.operationId(), "缺料开工拦截", receipt.current().enabled(), receipt.undoOf());
            }
            case "trade-calibers" -> {
                var receipt = trade.confirm(factoryId, token);
                yield new Readback(receipt.operationId(), receipt.setting().label(),
                        receipt.current().value().value(), receipt.undoOf());
            }
            case "language" -> {
                var receipt = language.confirm(factoryId, token);
                yield new Readback(receipt.operationId(), "工厂默认语言", receipt.current().language(), receipt.undoOf());
            }
            default -> throw unknown();
        };
        return ApiResponse.success("已读回本厂当前设置", response);
    }

    @PostMapping("/{contract}/cancel")
    public ApiResponse<Cancellation> cancel(@PathVariable String factoryId, @PathVariable String contract,
            @RequestHeader("X-Cretas-Confirmation-Token") String token) {
        assistant.requireAccess(factoryId);
        boolean cancelled = switch (contract) {
            case "shortage" -> shortage.cancel(factoryId, token);
            case "trade-calibers" -> trade.cancel(factoryId, token);
            case "language" -> language.cancel(factoryId, token).cancelled();
            default -> throw unknown();
        };
        return ApiResponse.success(new Cancellation(cancelled));
    }

    @PostMapping("/{contract}/receipts/{operationId}/undo")
    public ApiResponse<IntentExecuteResponse> undo(@PathVariable String factoryId, @PathVariable String contract,
            @PathVariable UUID operationId) {
        assistant.requireAccess(factoryId);
        String utterance = "撤销配置操作 " + operationId;
        var result = switch (contract) {
            case "shortage" -> FactoryConfigAssistantPreview.shortage(shortage.previewUndo(factoryId, operationId, utterance));
            case "trade-calibers" -> FactoryConfigAssistantPreview.trade(trade.previewUndo(factoryId, operationId, utterance));
            case "language" -> FactoryConfigAssistantPreview.language(language.previewUndo(factoryId, operationId, utterance));
            default -> throw unknown();
        };
        return ApiResponse.success(result.getMessage(), result);
    }

    private static BusinessException unknown() {
        return new BusinessException(404, "未找到此工厂配置合同");
    }

    public record Capability(boolean enabled) {}
    public record Cancellation(boolean cancelled) {}
    public record Readback(String operationId, String label, Object current, String undoOf) {}
}
