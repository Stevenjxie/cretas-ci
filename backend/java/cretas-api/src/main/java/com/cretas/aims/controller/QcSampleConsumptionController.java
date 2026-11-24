package com.cretas.aims.controller;

import com.cretas.aims.annotation.RequireModule;
import com.cretas.aims.annotation.RequirePermission;
import com.cretas.aims.config.RequireRole;
import com.cretas.aims.dto.common.ApiResponse;
import com.cretas.aims.dto.common.PageResponse;
import com.cretas.aims.dto.quality.QcSampleConsumptionDTO.Candidates;
import com.cretas.aims.dto.quality.QcSampleConsumptionDTO.CloseRequest;
import com.cretas.aims.dto.quality.QcSampleConsumptionDTO.ConfirmRequest;
import com.cretas.aims.dto.quality.QcSampleConsumptionDTO.Policy;
import com.cretas.aims.dto.quality.QcSampleConsumptionDTO.RegisterRequest;
import com.cretas.aims.dto.quality.QcSampleConsumptionDTO.View;
import com.cretas.aims.entity.quality.QcSampleConsumption.SampleType;
import com.cretas.aims.entity.quality.QcSampleConsumption.Status;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.service.quality.sample.QcSampleConsumptionService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 消耗性抽样登记 / 扣减 / 冲销。「哪些检验类型消耗」走既有 {@code PUT /settings/production}。 */
@RestController
@RequestMapping("/api/mobile/{factoryId}/quality/sample-consumptions")
@RequireModule("quality_inspection")
@RequiredArgsConstructor
public class QcSampleConsumptionController {

    private final QcSampleConsumptionService service;

    @GetMapping("/policy")
    @RequirePermission({"quality:read_write", "quality:read"})
    @RequireRole({"quality_inspector", "quality_manager", "factory_super_admin"})
    public ApiResponse<Policy> policy(@PathVariable String factoryId, HttpServletRequest request) {
        actor(factoryId, request);
        return ApiResponse.success(new Policy(service.consumingTypes(factoryId)));
    }

    @GetMapping
    @RequirePermission({"quality:read_write", "quality:read"})
    @RequireRole({"quality_inspector", "quality_manager", "factory_super_admin"})
    public ApiResponse<PageResponse<View>> list(@PathVariable String factoryId,
                                                @RequestParam(required = false) SampleType sampleType,
                                                @RequestParam(required = false) Status status,
                                                @RequestParam(required = false) String batchNumber,
                                                @RequestParam(defaultValue = "1") @Min(1) int page,
                                                @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size,
                                                HttpServletRequest request) {
        actor(factoryId, request);
        return ApiResponse.success(service.list(factoryId, sampleType, status, batchNumber, page, size));
    }

    @GetMapping("/candidates")
    @RequirePermission({"quality:read_write", "quality:read"})
    @RequireRole({"quality_inspector", "quality_manager", "factory_super_admin"})
    public ApiResponse<Candidates> candidates(@PathVariable String factoryId, @RequestParam SampleType sampleType,
                                              @RequestParam String sourceRecordId, HttpServletRequest request) {
        actor(factoryId, request);
        return ApiResponse.success(service.candidates(factoryId, sampleType, sourceRecordId));
    }

    @PostMapping
    @RequirePermission({"quality:read_write"})
    @RequireRole({"quality_inspector", "quality_manager", "factory_super_admin"})
    public ApiResponse<View> register(@PathVariable String factoryId, @Valid @RequestBody RegisterRequest body,
                                      HttpServletRequest request) {
        return ApiResponse.success(service.register(factoryId, body, actor(factoryId, request).id()));
    }

    @PostMapping("/{id}/confirm")
    @RequirePermission({"quality:read_write"})
    @RequireRole({"quality_inspector", "quality_manager", "factory_super_admin"})
    public ApiResponse<View> confirm(@PathVariable String factoryId, @PathVariable Long id,
                                     @Valid @RequestBody ConfirmRequest body, HttpServletRequest request) {
        return ApiResponse.success(service.confirm(factoryId, id, body.disposition(), actor(factoryId, request).id()));
    }

    @PostMapping("/{id}/reverse")
    @RequirePermission({"quality:read_write"})
    @RequireRole({"quality_inspector", "quality_manager", "factory_super_admin"})
    public ApiResponse<View> reverse(@PathVariable String factoryId, @PathVariable Long id,
                                     @Valid @RequestBody CloseRequest body, HttpServletRequest request) {
        return ApiResponse.success(service.reverse(factoryId, id, body.reason(), actor(factoryId, request).id()));
    }

    @PostMapping("/{id}/cancel")
    @RequirePermission({"quality:read_write"})
    @RequireRole({"quality_inspector", "quality_manager", "factory_super_admin"})
    public ApiResponse<View> cancel(@PathVariable String factoryId, @PathVariable Long id,
                                    @Valid @RequestBody CloseRequest body, HttpServletRequest request) {
        return ApiResponse.success(service.cancel(factoryId, id, body.reason(), actor(factoryId, request).id()));
    }

    private static AuthenticatedActor actor(String factoryId, HttpServletRequest request) {
        AuthenticatedActor actor = AuthenticatedActor.current(request).orElseThrow(
                () -> new BusinessException(401, "登录已失效，请重新登录"));
        if (actor.type() != AuthenticatedActorType.FACTORY_USER || !factoryId.equals(actor.factoryId())) {
            throw new BusinessException(403, "请使用当前工厂的质检账号处理抽样");
        }
        return actor;
    }
}
