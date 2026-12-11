package com.cretas.aims.controller.demo;

import com.cretas.aims.dto.common.ApiResponse;
import com.cretas.aims.entity.User;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.ActorIdentityGuard;
import com.cretas.aims.service.demo.DemoSandboxGatewayService;
import com.cretas.aims.service.demo.DemoSandboxNodeGuardConfiguration.DemoSandboxNodeGuard;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/** Internal authenticated identity endpoint for sandbox prepare hooks. */
@RestController
@RequiredArgsConstructor
@RequestMapping("/api/mobile/{factoryId}/demo-sandbox-node")
@Tag(name = "Demo Sandbox Node")
public class DemoSandboxNodeController {

    private final UserRepository userRepository;
    private final ObjectProvider<DemoSandboxNodeGuard> nodeGuard;

    @GetMapping("/identity")
    @Operation(summary = "读取演示沙盒节点身份")
    public ApiResponse<Map<String, Object>> identity(
            @PathVariable String factoryId) {
        DemoSandboxNodeGuard guard = nodeGuard.getIfAvailable();
        if (guard == null) {
            throw new BusinessException(503, "演示沙盒节点未启用")
                    .withCode("DEMO_SANDBOX_NODE_DISABLED");
        }
        currentActor(factoryId, guard);
        return ApiResponse.success(guard.identity());
    }

    private void currentActor(String factoryId, DemoSandboxNodeGuard guard) {
        if (!guard.ownsFactory(factoryId)) throw DemoSandboxGatewayService.factoryRequired();
        try {
            AuthenticatedActor authenticated = AuthenticatedActor.fromCurrentRequest()
                    .orElseThrow(() -> new BusinessException(401, "未授权 — 缺少登录身份"));
            if (authenticated.isPlatformAdmin() || !factoryId.equals(authenticated.factoryId())) {
                throw DemoSandboxGatewayService.factoryRequired();
            }
            User actor = ActorIdentityGuard.resolveFactoryUser(userRepository, authenticated.id(), authenticated)
                    .orElseThrow(() -> new BusinessException(401, "未授权 — 用户不存在"));
            if (!DemoSandboxGatewayService.REQUIRED_ROLE.equals(actor.getRoleCode())) {
                throw new BusinessException(403, "演示沙盒节点仅限工厂超级管理员")
                        .withCode("DEMO_SANDBOX_ROLE_REQUIRED");
            }
            if (!guard.ownsActor(actor)) {
                throw new BusinessException(403, "演示沙盒节点仅限已配置的演示账号")
                        .withCode("DEMO_SANDBOX_ACTOR_REQUIRED");
            }
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            throw new BusinessException(401, "未授权 — JWT 解析失败", e)
                    .withCode("DEMO_SANDBOX_AUTH_REQUIRED");
        }
    }
}
