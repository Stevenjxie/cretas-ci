package com.cretas.aims.controller;

import com.cretas.aims.annotation.ProcessSecretGuard;
import com.cretas.aims.annotation.RequireModule;
import com.cretas.aims.annotation.RequirePermission;
import com.cretas.aims.config.RequireRole;
import com.cretas.aims.dto.common.ApiResponse;
import com.cretas.aims.dto.quality.ProcessCheckResponse;
import com.cretas.aims.entity.enums.ProcessingStageType;
import com.cretas.aims.entity.processsecret.ProcessSecretAction;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.service.quality.ProcessCheckService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDate;

@RestController
@RequestMapping("/api/mobile/{factoryId}/quality/process-checks")
@RequireModule("quality_inspection")
@RequiredArgsConstructor
public class ProcessCheckController {
    private final ProcessCheckService processCheckService;

    @GetMapping
    @RequirePermission({"quality:read_write", "quality:read"})
    @RequireRole({"quality_inspector", "quality_manager", "factory_super_admin"})
    // 工艺保密: 点名单个保密产品时无权即 403; 不点名时由服务层排除无权的保密产品
    @ProcessSecretGuard(action = ProcessSecretAction.VIEW_FULL,
            from = ProcessSecretGuard.Source.PRODUCT_PARAM, name = "productTypeId")
    public ApiResponse<ProcessCheckResponse> list(
            @PathVariable String factoryId,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate dateFrom,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate dateTo,
            @RequestParam(required = false) ProcessingStageType type,
            @RequestParam(required = false) String productTypeId,
            @RequestParam(required = false) String batchNumber,
            @RequestParam(defaultValue = "1") @Min(1) int page,
            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size,
            HttpServletRequest request) {
        AuthenticatedActor actor = AuthenticatedActor.current(request).orElseThrow(
                () -> new ResponseStatusException(HttpStatus.UNAUTHORIZED, "登录已失效，请重新登录"));
        if (actor.type() != AuthenticatedActorType.FACTORY_USER || !factoryId.equals(actor.factoryId())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "请使用当前工厂的质检账号查看过程抽检记录");
        }
        return ApiResponse.success(processCheckService.list(factoryId, dateFrom, dateTo, type,
                productTypeId, batchNumber, page, size));
    }
}
