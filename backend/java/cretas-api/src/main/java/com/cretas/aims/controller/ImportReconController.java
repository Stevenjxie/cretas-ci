package com.cretas.aims.controller;

import com.cretas.aims.annotation.RequirePermission;
import com.cretas.aims.dto.common.ApiResponse;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.security.BusinessRowScope;
import com.cretas.aims.service.importrecon.ImportReconStore;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;

@RestController
@RequiredArgsConstructor
@RequestMapping("/api/mobile/{factoryId}/import-recon")
public class ImportReconController {
    private final ImportReconStore store;
    private final BusinessRowScope rowScope;

    @RequirePermission({"production:read", "production:read_write", "quality:read", "quality:read_write",
            "finance:read", "finance:read_write"})
    @GetMapping("/summary")
    public ApiResponse<ImportReconStore.Summary> summary(
            @PathVariable String factoryId,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(required = false) String productCode,
            HttpServletRequest request) {
        ShortageCaseActionController.actor(request, factoryId);
        if (BusinessRowScope.recordCreators(rowScope, factoryId) != null) {
            throw new BusinessException(403, "查看来源对账需要全厂数据范围");
        }
        return ApiResponse.success("获取成功", store.summary(factoryId, from, to, productCode));
    }
}
