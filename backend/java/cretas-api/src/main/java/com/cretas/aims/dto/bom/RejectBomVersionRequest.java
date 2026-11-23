package com.cretas.aims.dto.bom;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import lombok.Data;

/**
 * Request DTO for rejecting a BomVersion.
 *
 * <p>Issue #712 fix (2026-05-17).
 *
 * @since 2026-05-17
 */
@Data
@Schema(description = "拒绝 BomVersion 请求体")
public class RejectBomVersionRequest {

    @Schema(description = "审批人 user ID (可不传; 审批人以登录身份为准, 传了别人会被拒绝)", example = "1")
    private Long approverId;

    @Schema(description = "拒绝原因", required = true, example = "成本上升超阈值, 需重做")
    @NotBlank(message = "rejectionReason 不能为空")
    private String rejectionReason;
}
