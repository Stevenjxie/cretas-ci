package com.cretas.aims.controller.demo;

import com.cretas.aims.dto.common.ApiResponse;
import com.cretas.aims.entity.User;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.ActorIdentityGuard;
import com.cretas.aims.service.demo.DemoSandboxGatewayService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Map;
import java.util.Optional;

/** Authenticated gateway for isolated, resettable demo sandboxes. */
@RestController
@RequiredArgsConstructor
@RequestMapping("/api/mobile/{factoryId}/demo-sandbox")
@Tag(name = "Demo Sandbox")
public class DemoSandboxController {

    private final DemoSandboxGatewayService gateway;
    private final UserRepository userRepository;

    @GetMapping("/capability")
    public ApiResponse<Map<String, Boolean>> capability(
            @PathVariable String factoryId) {
        User actor = authenticatedFactoryActor(factoryId);
        boolean canRecover = gateway.canRecover(actor);
        return ApiResponse.success(Map.of(
                "canStart", gateway.canStart(actor),
                "canRecover", canRecover,
                "hasActiveSession", canRecover && gateway.activeSession(actor).isPresent()));
    }

    @PostMapping("/sessions")
    @Operation(summary = "创建 F006 演示沙盒会话")
    public ApiResponse<Map<String, Object>> create(
            @PathVariable String factoryId) {
        return ApiResponse.success(gateway.create(currentActor(factoryId)));
    }

    @GetMapping("/sessions/{sessionId}")
    @Operation(summary = "查询 F006 演示沙盒会话")
    public ApiResponse<Map<String, Object>> get(
            @PathVariable String factoryId,
            @PathVariable String sessionId) {
        return ApiResponse.success(gateway.get(currentFactoryActor(factoryId), sessionId));
    }

    @DeleteMapping("/sessions/{sessionId}")
    @Operation(summary = "结束并清理 F006 演示沙盒会话")
    public ApiResponse<Map<String, Object>> end(
            @PathVariable String factoryId,
            @PathVariable String sessionId) {
        return ApiResponse.success(gateway.end(currentFactoryActor(factoryId), sessionId));
    }

    @GetMapping("/active-session")
    @Operation(summary = "恢复当前 F006 演示沙盒会话")
    public ApiResponse<Map<String, Object>> activeSession(
            @PathVariable String factoryId) {
        Optional<Map<String, Object>> active = gateway.activeSession(currentFactoryActor(factoryId));
        return ApiResponse.success(active.orElse(null));
    }

    /**
     * Proxy preserves the manager's raw status and body.  No redirect or
     * authentication cookie is ever copied across this boundary.
     */
    @RequestMapping("/sessions/{sessionId}/proxy/**")
    @Operation(summary = "代理 F006 演示沙盒 API")
    public ResponseEntity<byte[]> proxy(
            @PathVariable String factoryId,
            @PathVariable String sessionId,
            HttpServletRequest request) {
        User actor = currentFactoryActor(factoryId);
        String rawTargetPath = rawTargetPath(request);
        byte[] body = readBody(request);
        DemoSandboxGatewayService.ProxyResult result = gateway.proxy(
                actor,
                sessionId,
                rawTargetPath,
                request.getQueryString(),
                request.getMethod(),
                request.getHeader("Idempotency-Key"),
                request.getContentType(),
                body);
        ResponseEntity.BodyBuilder response = ResponseEntity.status(result.status());
        if (result.contentType() != null && !result.contentType().isBlank()) {
            try {
                response.contentType(MediaType.parseMediaType(result.contentType()));
            } catch (IllegalArgumentException ignored) {
                response.contentType(MediaType.APPLICATION_OCTET_STREAM);
            }
        }
        return response.body(result.body());
    }

    private User currentActor(String factoryId) {
        User actor = currentFactoryActor(factoryId);
        if (!DemoSandboxGatewayService.REQUIRED_ROLE.equals(actor.getRoleCode())) {
            throw new BusinessException(403, "演示沙盒仅限工厂超级管理员")
                    .withCode("DEMO_SANDBOX_ROLE_REQUIRED");
        }
        return actor;
    }

    private User currentFactoryActor(String factoryId) {
        gateway.assertFactoryAllowed(factoryId);
        return authenticatedFactoryActor(factoryId);
    }

    private User authenticatedFactoryActor(String factoryId) {
        try {
            AuthenticatedActor authenticated = AuthenticatedActor.fromCurrentRequest()
                    .orElseThrow(() -> new BusinessException(401, "未授权 — 缺少登录身份"));
            if (authenticated.isPlatformAdmin() || !factoryId.equals(authenticated.factoryId())) {
                throw DemoSandboxGatewayService.factoryRequired();
            }
            return ActorIdentityGuard.resolveFactoryUser(userRepository, authenticated.id(), authenticated)
                    .orElseThrow(() -> new BusinessException(401, "未授权 — 用户不存在"));
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            throw new BusinessException(401, "未授权 — JWT 解析失败", e)
                    .withCode("DEMO_SANDBOX_AUTH_REQUIRED");
        }
    }

    private String rawTargetPath(HttpServletRequest request) {
        String uri = request.getRequestURI();
        String marker = "/proxy";
        int markerIndex = uri == null ? -1 : uri.indexOf(marker);
        if (markerIndex < 0) {
            throw new BusinessException(400, "演示沙盒缺少代理目标路径")
                    .withCode("DEMO_SANDBOX_TARGET_PATH_INVALID");
        }
        return uri.substring(markerIndex + marker.length());
    }

    private byte[] readBody(HttpServletRequest request) {
        try {
            if (request.getContentLengthLong() > DemoSandboxGatewayService.MAX_REQUEST_BODY_BYTES) {
                throw new BusinessException(413, "演示沙盒请求体不能超过 16 MiB")
                        .withCode("DEMO_SANDBOX_REQUEST_TOO_LARGE");
            }
            ByteArrayOutputStream output = new ByteArrayOutputStream(
                    Math.max(0, Math.min(request.getContentLength(), 8192)));
            byte[] buffer = new byte[8192];
            int total = 0;
            int read;
            while ((read = request.getInputStream().read(buffer)) != -1) {
                total += read;
                if (total > DemoSandboxGatewayService.MAX_REQUEST_BODY_BYTES) {
                    throw new BusinessException(413, "演示沙盒请求体不能超过 16 MiB")
                            .withCode("DEMO_SANDBOX_REQUEST_TOO_LARGE");
                }
                output.write(buffer, 0, read);
            }
            return output.toByteArray();
        } catch (BusinessException e) {
            throw e;
        } catch (IOException e) {
            throw new BusinessException(400, "读取演示沙盒请求体失败", e)
                    .withCode("DEMO_SANDBOX_REQUEST_BODY_INVALID");
        }
    }
}
