package com.cretas.aims.enums;

import com.cretas.aims.i18n.ErrorMessages;

/**
 * 统一错误码枚举
 *
 * 用于错误信息脱敏，确保敏感信息不暴露给用户。
 * 错误码格式：分类前缀 + 三位数字
 * - SYS: 系统级错误 (500-599)
 * - AUTH: 认证授权错误 (401, 403)
 * - BIZ: 业务逻辑错误 (400-499)
 * - DATA: 数据相关错误 (400-499)
 * - AI: AI服务相关错误 (500-599)
 *
 * @author Cretas Team
 * @version 1.0.0
 * @since 2026-01-23
 */
public enum ErrorCode {

    // ==================== 系统级错误 (SYS_xxx) ====================

    /** 系统内部错误 - 通用 */
    SYSTEM_ERROR("SYS_001", 500),

    /** 服务不可用 */
    SERVICE_UNAVAILABLE("SYS_002", 503),

    /** 服务超时 */
    SERVICE_TIMEOUT("SYS_003", 504),

    /** 配置错误 */
    CONFIG_ERROR("SYS_004", 500),

    /** 外部服务调用失败 */
    EXTERNAL_SERVICE_ERROR("SYS_005", 502),

    // ==================== 认证授权错误 (AUTH_xxx) ====================

    /** 未认证 */
    UNAUTHORIZED("AUTH_001", 401),

    /** Token无效或过期 */
    TOKEN_INVALID("AUTH_002", 401),

    /** 权限不足 */
    FORBIDDEN("AUTH_003", 403),

    /** 账号被禁用 */
    ACCOUNT_DISABLED("AUTH_004", 403),

    // ==================== 业务逻辑错误 (BIZ_xxx) ====================

    /** 参数验证失败 */
    PARAM_INVALID("BIZ_001", 400),

    /** 参数缺失 */
    PARAM_MISSING("BIZ_002", 400),

    /** 参数格式错误 */
    PARAM_FORMAT_ERROR("BIZ_003", 400),

    /** 业务规则违反 */
    BUSINESS_RULE_VIOLATION("BIZ_004", 400),

    /** 资源不存在 */
    RESOURCE_NOT_FOUND("BIZ_005", 404),

    /** 资源已存在（重复） */
    RESOURCE_ALREADY_EXISTS("BIZ_006", 409),

    /** 状态冲突 */
    STATE_CONFLICT("BIZ_007", 409),

    /** 并发冲突（乐观锁） */
    CONCURRENT_CONFLICT("BIZ_008", 409),

    /** 操作频率限制 */
    RATE_LIMITED("BIZ_009", 429),

    // ==================== 数据相关错误 (DATA_xxx) ====================

    /** 数据库连接错误 */
    DATABASE_ERROR("DATA_001", 500),

    /** 数据完整性错误 */
    DATA_INTEGRITY_ERROR("DATA_002", 500),

    /** 数据查询错误 */
    DATA_QUERY_ERROR("DATA_003", 500),

    /** 数据写入错误 */
    DATA_WRITE_ERROR("DATA_004", 500),

    // ==================== AI服务错误 (AI_xxx) ====================

    /** AI服务不可用 */
    AI_SERVICE_UNAVAILABLE("AI_001", 503),

    /** AI服务超时 */
    AI_SERVICE_TIMEOUT("AI_002", 504),

    /** AI处理失败 */
    AI_PROCESSING_ERROR("AI_003", 500),

    /** 意图识别失败 */
    AI_INTENT_ERROR("AI_004", 500),

    /** 工具执行失败 */
    AI_TOOL_ERROR("AI_005", 500);

    private final String code;
    private final int httpStatus;

    ErrorCode(String code, int httpStatus) {
        this.code = code;
        this.httpStatus = httpStatus;
    }

    public String getCode() {
        return code;
    }

    public int getHttpStatus() {
        return httpStatus;
    }

    /** User-facing text in the current request language (zh-CN when none is bound); catalog key {@code code.<code>}. */
    public String getUserMessage() {
        return ErrorMessages.text("code." + code);
    }

    public String getUserMessage(String language) {
        return ErrorMessages.textIn(language, "code." + code);
    }

    /**
     * 根据 code 查找 ErrorCode
     */
    public static ErrorCode fromCode(String code) {
        for (ErrorCode ec : values()) {
            if (ec.code.equals(code)) {
                return ec;
            }
        }
        return SYSTEM_ERROR;
    }
}
