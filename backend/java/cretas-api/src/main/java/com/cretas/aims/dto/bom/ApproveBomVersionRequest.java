package com.cretas.aims.dto.bom;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

/**
 * Request DTO for approving a BomVersion.
 *
 * <p>Issue #712 fix (2026-05-17).
 *
 * @since 2026-05-17
 */
@Data
@Schema(description = "审批 BomVersion 请求体")
public class ApproveBomVersionRequest {

    @Schema(description = "审批人 user ID (可不传; 审批人以登录身份为准, 传了别人会被拒绝)", example = "1")
    private Long approverId;
}
