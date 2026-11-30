package com.cretas.aims.service;

import java.util.Objects;
import java.util.Optional;

/**
 * 临时令牌服务接口
 *
 * <p>令牌签发时就绑定用途和目标 (注册: 手机号+工厂; 找回密码: 手机号+工厂+账号+密码指纹), 有过期、单次使用。
 * 换一个用途去读或消费同一个令牌, 一律当作不存在, 且不影响它原来的用途。
 *
 * @author Cretas Team
 * @version 2.0.0
 * @since 2025-01-09
 */
public interface TempTokenService {

    enum Purpose { REGISTRATION, PASSWORD_RESET }

    /** 令牌的授权内容; 用下面两个工厂方法构造, 紧凑构造器保证每种用途该绑定的都绑定了。 */
    record Grant(Purpose purpose, String phoneNumber, String factoryId, Long userId, String credentialFingerprint) {
        public Grant {
            Objects.requireNonNull(purpose, "purpose");
            Objects.requireNonNull(phoneNumber, "phoneNumber");
            Objects.requireNonNull(factoryId, "factoryId");
            if (purpose == Purpose.PASSWORD_RESET) {
                if (userId == null || credentialFingerprint == null || credentialFingerprint.isBlank()) {
                    throw new IllegalArgumentException("Password recovery requires an account and credential fingerprint");
                }
            } else if (userId != null || credentialFingerprint != null) {
                throw new IllegalArgumentException("Only password recovery is bound to existing credentials");
            }
        }

        public static Grant registration(String phoneNumber, String factoryId) {
            return new Grant(Purpose.REGISTRATION, phoneNumber, factoryId, null, null);
        }

        public static Grant passwordReset(String phoneNumber, String factoryId, Long userId,
                                          String credentialFingerprint) {
            return new Grant(Purpose.PASSWORD_RESET, phoneNumber, factoryId, userId, credentialFingerprint);
        }
    }

    /** 签发令牌。 */
    String issue(Grant grant, int durationMinutes);

    /** 读取但不消费; 不存在 / 过期 / 用途不符都返回空。 */
    Optional<Grant> peek(String tempToken, Purpose purpose);

    /** 原子消费: 同一令牌只有一次能拿到授权; 用途不符返回空且不消费。 */
    Optional<Grant> consume(String tempToken, Purpose purpose);
}
