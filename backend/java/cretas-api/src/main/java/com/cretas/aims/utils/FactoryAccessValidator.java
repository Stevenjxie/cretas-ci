package com.cretas.aims.utils;

import com.cretas.aims.entity.User;
import com.cretas.aims.exception.AuthenticationException;
import com.cretas.aims.exception.AuthorizationException;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.security.AuthenticatedActor;
import org.springframework.stereotype.Component;

/**
 * 工厂访问权限验证工具类
 *
 * 用于验证用户是否有权访问指定工厂的数据，防止跨工厂数据泄露。
 *
 * @author Cretas Team
 * @version 1.0.0
 * @since 2025-01-09
 */
@Component
public class FactoryAccessValidator {

    private final UserRepository userRepository;

    public FactoryAccessValidator(UserRepository userRepository) {
        this.userRepository = userRepository;
    }

    /**
     * 验证当前用户是否有权访问指定工厂的数据
     *
     * @param factoryId 要访问的工厂ID
     * @param userId 当前用户ID
     * @throws AuthenticationException 如果用户未登录
     * @throws AuthorizationException 如果用户无权访问该工厂
     */
    public void validateAccess(String factoryId, Long userId) {
        if (userId == null) {
            throw new AuthenticationException("用户未登录");
        }

        var actor = AuthenticatedActor.fromCurrentExecution();
        if (actor.filter(AuthenticatedActor::hasFactoryBypass).isPresent()) {
            return;
        }
        // 其余平台角色（如 auditor）没有跨厂权限。平台账号和工厂用户的 ID 属于不同命名空间，
        // 不能拿平台 ID 查 users（ID 碰撞会误放行），直接拒绝。
        if (actor.filter(AuthenticatedActor::isPlatformAdmin).isPresent()) {
            throw new AuthorizationException("无权访问该工厂数据");
        }

        User user = userRepository.findById(userId)
                .orElseThrow(() -> new AuthenticationException("用户不存在"));

        // 验证用户是否属于该工厂
        if (!factoryId.equals(user.getFactoryId())) {
            throw new AuthorizationException("无权访问该工厂数据");
        }
    }

    /**
     * 验证当前用户是否有权访问指定工厂的数据（使用 SecurityUtils 获取用户ID）
     *
     * @param factoryId 要访问的工厂ID
     * @throws AuthenticationException 如果用户未登录
     * @throws AuthorizationException 如果用户无权访问该工厂
     */
    public void validateAccess(String factoryId) {
        Long userId = SecurityUtils.currentUserId();
        validateAccess(factoryId, userId);
    }

}
