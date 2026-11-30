package com.cretas.aims.service.mobile.impl;

import com.cretas.aims.dto.MobileDTO;
import com.cretas.aims.entity.User;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.exception.ResourceNotFoundException;
import com.cretas.aims.repository.SessionRepository;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.security.FactoryRoleAssignment;
import com.cretas.aims.service.TempTokenService;
import com.cretas.aims.service.mobile.MobilePasswordService;
import com.cretas.aims.utils.JwtUtil;
import com.github.benmanes.caffeine.cache.Caffeine;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.security.SecureRandom;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 移动端密码管理服务实现
 *
 * @author Cretas Team
 * @since 2026-03-28
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MobilePasswordServiceImpl implements MobilePasswordService {

    @Autowired
    private JdbcTemplate organizationJdbc;

    private final UserRepository userRepository;
    private final SessionRepository sessionRepository;
    private final PasswordEncoder passwordEncoder;
    private final TempTokenService tempTokenService;
    private final JwtUtil jwtUtil;

    private static final String PASSWORD_RESET = "password_reset";
    private static final Set<String> VERIFICATION_TYPES = Set.of(PASSWORD_RESET, "phone_verify", "login_verify");
    private static final int MAX_ATTEMPTS = 3;

    private final SecureRandom random = new SecureRandom();

    // 验证码存储（实际应使用Redis）。key = 类型 + 手机号, 一种用途的验证码不能拿去验另一种用途。
    private final Map<String, VerificationCodeData> verificationCodes = Caffeine.newBuilder()
            .expireAfterWrite(Duration.ofMinutes(5))
            .maximumSize(10_000)
            .<String, VerificationCodeData>build()
            .asMap();

    /**
     * 验证码数据结构。target 为空表示这个手机号定位不到唯一的在用账号: 照样存一条走完全相同的流程,
     * 让未注册手机号与已注册手机号的响应一致, 但它永远验证不通过。
     */
    private static class VerificationCodeData {
        final String code;
        final LocalDateTime createdAt;
        final LocalDateTime expiresAt;
        final ResetTarget target;
        int retryCount;

        VerificationCodeData(String code, LocalDateTime createdAt, LocalDateTime expiresAt, ResetTarget target) {
            this.code = code;
            this.createdAt = createdAt;
            this.expiresAt = expiresAt;
            this.target = target;
        }
    }

    private record ResetTarget(String factoryId, Long userId, String credentialFingerprint) {}

    private static String codeKey(String verificationType, String phoneNumber) {
        return verificationType + "|" + phoneNumber;
    }

    /** 一个手机号可能在多个工厂各有账号; 未指明工厂又不唯一时不猜, 当作定位不到。 */
    private Optional<User> resolveTarget(String phoneNumber, String factoryId) {
        List<User> candidates = userRepository.findAllByPhone(phoneNumber).stream()
                .filter(user -> Boolean.TRUE.equals(user.getIsActive()) && user.getFactoryId() != null)
                .filter(user -> !StringUtils.hasText(factoryId) || factoryId.equals(user.getFactoryId()))
                .toList();
        return candidates.size() == 1 ? Optional.of(candidates.get(0)) : Optional.empty();
    }

    @Override
    @Transactional
    public void changePassword(Long userId, String oldPassword, String newPassword) {
        // 查询用户
        User user = userRepository.findById(userId)
                .orElseThrow(() -> new ResourceNotFoundException("用户不存在"));

        // 验证旧密码
        if (!passwordEncoder.matches(oldPassword, user.getPasswordHash())) {
            throw new BusinessException(401, "原密码错误")
                    .withHint("请输入正确的当前密码").withHintTarget("oldPassword");
        }

        // User uses dirty-field updates, so this write leaves concurrent role and status changes intact.
        user.setPasswordHash(passwordEncoder.encode(newPassword));
        userRepository.save(user);

        // 撤销所有会话
        sessionRepository.revokeAllUserSessions(userId.longValue());
    }

    @Override
    @Transactional
    public void resetPassword(String factoryId, String username, String newPassword) {
        FactoryRoleAssignment.lockUserAdministration(organizationJdbc, factoryId);
        User user = userRepository.findByFactoryIdAndUsername(factoryId, username)
                .orElseThrow(() -> new ResourceNotFoundException("用户不存在"));
        userRepository.refreshForAdministration(user);
        if (user.getDeletedAt() != null || !factoryId.equals(user.getFactoryId())) {
            throw new ResourceNotFoundException("用户不存在");
        }
        var actor = FactoryRoleAssignment.currentActor(userRepository);
        if (actor != null && actor.type() == AuthenticatedActorType.FACTORY_USER
                && !"factory_super_admin".equals(actor.role()) && !"hr_admin".equals(actor.role())) {
            throw new BusinessException(403, "无权重置密码，需要管理员权限").withSeverity("error");
        }
        FactoryRoleAssignment.requireManage(actor, user);

        // 更新密码
        user.setPasswordHash(passwordEncoder.encode(newPassword));
        userRepository.save(user);

        // 撤销所有会话
        sessionRepository.revokeAllUserSessions(user.getId().longValue());
    }

    @Override
    @Transactional
    public MobileDTO.SendVerificationCodeResponse sendVerificationCode(MobileDTO.SendVerificationCodeRequest request) {
        String phoneNumber = request.getPhoneNumber();
        String verificationType = request.getVerificationType();
        if (!VERIFICATION_TYPES.contains(verificationType)) {
            throw new BusinessException(400, "不支持的验证码类型").withHintTarget("verificationType");
        }

        log.info("发送验证码: type={}", verificationType);

        // 检查是否在冷却期（60秒内只能发送一次）
        String cacheKey = codeKey(verificationType, phoneNumber);
        VerificationCodeData existingData = verificationCodes.get(cacheKey);
        if (existingData != null && existingData.createdAt.plusSeconds(60).isAfter(LocalDateTime.now())) {
            long retryAfter = 60 - Duration.between(existingData.createdAt, LocalDateTime.now()).getSeconds();
            return MobileDTO.SendVerificationCodeResponse.builder()
                    .success(false)
                    .message("发送过于频繁，请稍后再试")
                    .expiresIn(null)
                    .retryAfter((int) retryAfter)
                    .sentAt(existingData.createdAt)
                    .build();
        }

        // 生成6位数字验证码
        String code = String.format("%06d", random.nextInt(1_000_000));
        LocalDateTime now = LocalDateTime.now();
        ResetTarget target = resolveTarget(phoneNumber, request.getFactoryId())
                .map(user -> new ResetTarget(user.getFactoryId(), user.getId(),
                        jwtUtil.credentialFingerprint(user.getPasswordHash())))
                .orElse(null);
        verificationCodes.put(cacheKey, new VerificationCodeData(code, now, now.plusMinutes(5), target));

        // TODO: 接入短信后在这里发送。⛔ 验证码不写日志: 能看日志的人不等于手机号的主人。

        return MobileDTO.SendVerificationCodeResponse.builder()
                .success(true)
                .message("如该手机号已绑定账号，验证码将发送至该手机")
                .expiresIn(300) // 5分钟
                .retryAfter(60) // 60秒后可重试
                .sentAt(now)
                .build();
    }

    @Override
    @Transactional
    public MobileDTO.VerifyResetCodeResponse verifyResetCode(MobileDTO.VerifyResetCodeRequest request) {
        String phoneNumber = request.getPhoneNumber();
        String inputCode = request.getVerificationCode();

        log.info("验证重置码请求");

        // 检查验证码是否存在
        String cacheKey = codeKey(PASSWORD_RESET, phoneNumber);
        VerificationCodeData codeData = verificationCodes.get(cacheKey);

        if (codeData == null) {
            throw new BusinessException(409, "验证码不存在或已过期")
                    .withHint("请重新发送验证码").withHintTarget("verificationCode");
        }

        // 检查是否过期
        if (LocalDateTime.now().isAfter(codeData.expiresAt)) {
            verificationCodes.remove(cacheKey);
            throw new BusinessException(409, "验证码已过期")
                    .withHint("请重新发送验证码").withHintTarget("verificationCode");
        }

        synchronized (codeData) {
            // 验证码错误次数限制（最多3次）。达到上限的记录留到过期, 继续占着 60 秒发送冷却。
            if (codeData.retryCount >= MAX_ATTEMPTS) {
                throw new BusinessException(429, "验证码错误次数过多")
                        .withHint("请重新发送新验证码").withHintTarget("verificationCode");
            }

            // 验证码校验; 没有绑定账号的验证码永远不通过
            if (codeData.target == null || !codeData.code.equals(inputCode)) {
                codeData.retryCount++;
                throw new BusinessException(401, "验证码错误")
                        .withHint("请检查验证码后重试").withHintTarget("verificationCode");
            }

            // 验证码单次使用
            if (!verificationCodes.remove(cacheKey, codeData)) {
                throw new BusinessException(409, "验证码不存在或已过期")
                        .withHint("请重新发送验证码").withHintTarget("verificationCode");
            }
        }

        // 验证成功，生成重置令牌（30分钟有效），绑定到发送验证码时定位到的那一个账号
        ResetTarget target = codeData.target;
        String resetToken = tempTokenService.issue(TempTokenService.Grant.passwordReset(
                phoneNumber, target.factoryId(), target.userId(), target.credentialFingerprint()), 30);
        LocalDateTime now = LocalDateTime.now();

        log.info("验证码验证成功");

        return MobileDTO.VerifyResetCodeResponse.builder()
                .success(true)
                .message("验证成功")
                .resetToken(resetToken)
                .expiresIn(1800) // 30分钟
                .verifiedAt(now)
                .build();
    }

    @Override
    @Transactional
    public MobileDTO.ForgotPasswordResponse forgotPassword(MobileDTO.ForgotPasswordRequest request) {
        String phoneNumber = request.getPhoneNumber();
        String resetToken = request.getResetToken();
        String newPassword = request.getNewPassword();

        log.info("忘记密码-重置密码请求");

        // 令牌必须是找回密码用途且属于这个手机号; 只消费一次
        TempTokenService.Grant grant = tempTokenService.peek(resetToken, TempTokenService.Purpose.PASSWORD_RESET)
                .filter(candidate -> candidate.phoneNumber().equals(phoneNumber))
                .flatMap(candidate -> tempTokenService.consume(resetToken, TempTokenService.Purpose.PASSWORD_RESET))
                .orElseThrow(MobilePasswordServiceImpl::invalidResetToken);

        // 只改令牌绑定的账号，并在写入时重新验证密码、手机号和账号状态。
        User user = userRepository.findByIdAndFactoryId(grant.userId(), grant.factoryId())
                .filter(candidate -> Boolean.TRUE.equals(candidate.getIsActive())
                        && phoneNumber.equals(candidate.getPhone()))
                .orElseThrow(MobilePasswordServiceImpl::invalidResetToken);

        String expectedHash = user.getPasswordHash();
        if (!jwtUtil.matchesCredentialFingerprint(grant.credentialFingerprint(), expectedHash)) {
            throw invalidResetToken();
        }
        String newHash = passwordEncoder.encode(newPassword);
        LocalDateTime now = LocalDateTime.now();
        if (userRepository.updatePasswordAfterRecovery(grant.userId(), grant.factoryId(), phoneNumber,
                expectedHash, newHash, now) != 1) {
            throw invalidResetToken();
        }
        sessionRepository.revokeAllUserSessions(user.getId());
        log.info("密码已重置: userId={}", user.getId());

        return MobileDTO.ForgotPasswordResponse.builder()
                .success(true)
                .message("密码重置成功")
                .resetAt(now)
                .build();
    }

    private static BusinessException invalidResetToken() {
        return new BusinessException(401, "重置令牌无效或已过期")
                .withHint("请重新发起密码重置流程").withHintTarget("resetToken");
    }
}
