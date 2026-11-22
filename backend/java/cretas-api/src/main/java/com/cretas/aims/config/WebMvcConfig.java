package com.cretas.aims.config;

import com.cretas.aims.i18n.RequestLocaleInterceptor;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import com.cretas.aims.security.DataScopeRouteInterceptor;
import com.cretas.aims.security.ProcessSecretGuardInterceptor;

/**
 * Spring MVC配置
 * 注册Interceptor和其他Web相关配置
 *
 * @author Cretas Team
 * @version 2.0.0
 * @since 2025-11-20
 */
@Configuration
public class WebMvcConfig implements WebMvcConfigurer {

    private final JwtAuthInterceptor jwtAuthInterceptor;

    private final RequestLocaleInterceptor requestLocaleInterceptor;
    private final DemoReadOnlyInterceptor demoReadOnlyInterceptor;
    private final PermissionInterceptor permissionInterceptor;
    private final RequireRoleInterceptor requireRoleInterceptor;
    private final ModuleEnabledInterceptor moduleEnabledInterceptor;
    private final DataScopeRouteInterceptor dataScopeRouteInterceptor;
    private final ProcessSecretGuardInterceptor processSecretGuardInterceptor;
    private final com.cretas.aims.audit.PlatformDataAccessLogInterceptor platformDataAccessLogInterceptor;


    // 构造器注入 - Spring 确保依赖已就绪
    public WebMvcConfig(JwtAuthInterceptor jwtAuthInterceptor,
                        DemoReadOnlyInterceptor demoReadOnlyInterceptor,
                        PermissionInterceptor permissionInterceptor,
                        RequireRoleInterceptor requireRoleInterceptor,
                        ModuleEnabledInterceptor moduleEnabledInterceptor,
                        DataScopeRouteInterceptor dataScopeRouteInterceptor,
                        ProcessSecretGuardInterceptor processSecretGuardInterceptor,
                        com.cretas.aims.audit.PlatformDataAccessLogInterceptor platformDataAccessLogInterceptor,
                        RequestLocaleInterceptor requestLocaleInterceptor) {
        this.jwtAuthInterceptor = jwtAuthInterceptor;
        this.demoReadOnlyInterceptor = demoReadOnlyInterceptor;
        this.permissionInterceptor = permissionInterceptor;
        this.requireRoleInterceptor = requireRoleInterceptor;
        this.moduleEnabledInterceptor = moduleEnabledInterceptor;
        this.dataScopeRouteInterceptor = dataScopeRouteInterceptor;
        this.processSecretGuardInterceptor = processSecretGuardInterceptor;
        this.platformDataAccessLogInterceptor = platformDataAccessLogInterceptor;
        this.requestLocaleInterceptor = requestLocaleInterceptor;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        // Swagger/OpenAPI 白名单路径
        String[] swaggerWhitelist = {
                "/swagger-ui/**",
                "/swagger-ui.html",
                "/v3/api-docs/**",
                "/swagger-resources/**",
                "/webjars/**"
        };

        // PR #872 (#860 follow-up): 匿名分享链接必须从 JWT / Permission / RequireRole / Module
        //   拦截器全部排除, 否则匿名访问会被 401.
        //   security model: token 本身 = 32 char base62 ~ 190 bit entropy 即唯一凭证.
        //   ⛔ 只列真实的匿名路由, 不要放宽成 /api/mobile/public/**: 那样 public 会被当成
        //   /api/mobile/{factoryId}/** 的工厂 ID, 全部工厂路由都匿名可达, 注解守卫也一起失效.
        String[] publicWhitelist = {
                "/api/mobile/public/share/*"
        };

        // 1. JWT认证拦截器 - 验证Token，设置用户信息
        // /api/internal/** 走 X-Internal-Key 校验分支 (JwtAuthInterceptor:155)，同样由此拦截器处理
        // Issue #718 (2026-05-17): 加 /api/camera/** 和 /api/ai/** — 之前这些 path 完全没 JWT 校验
        //   (CameraController/ComplexityTrainingController @PreAuthorize 是 NO-OP because
        //    Spring Security disabled). 前端无 caller, 加 JWT 不破坏现有调用方.
        registry.addInterceptor(jwtAuthInterceptor)
                .addPathPatterns("/api/mobile/**", "/api/platform/**", "/api/admin/**",
                                 "/api/internal/**", "/api/camera/**", "/api/ai/**")
                .excludePathPatterns(swaggerWhitelist)  // 排除Swagger
                .excludePathPatterns(publicWhitelist)   // 排除公开分享端点 (#872)
                .order(1);  // 最高优先级

        // 2. 演示租户只读锁 - 对 demo 工厂拦截写操作 (放行查询/AI POST). 在 JWT 之后 (factoryId 已知).
        registry.addInterceptor(demoReadOnlyInterceptor)
                .addPathPatterns("/api/mobile/**", "/api/platform/**", "/api/admin/**",
                                 "/api/camera/**", "/api/ai/**")
                .excludePathPatterns(swaggerWhitelist)
                .excludePathPatterns(publicWhitelist)
                .order(2);  // 在JWT之后, 权限检查之前

        // 3. 权限检查拦截器 - 检查 @RequirePermission 注解
        registry.addInterceptor(permissionInterceptor)
                .addPathPatterns("/api/mobile/**", "/api/platform/**", "/api/admin/**",
                                 "/api/camera/**", "/api/ai/**")
                .excludePathPatterns(swaggerWhitelist)  // 排除Swagger
                .excludePathPatterns(publicWhitelist)   // 排除公开分享端点 (#872)
                .order(3);  // 在JWT之后执行

        // 4. Round 5 Fix SEC-1: @RequireRole 拦截器 - 检查方法级角色限制
        // Spring Security 在 application.properties 中被禁用，@PreAuthorize 失效，改用自定义注解。
        registry.addInterceptor(requireRoleInterceptor)
                .addPathPatterns("/api/mobile/**", "/api/platform/**", "/api/admin/**",
                                 "/api/camera/**", "/api/ai/**")
                .excludePathPatterns(swaggerWhitelist)
                .excludePathPatterns(publicWhitelist)   // 排除公开分享端点 (#872)
                .order(4);

        // 5. Apr 24 Phase 8: @RequireModule 拦截器 - 检查 Canvas 工厂模块是否启用
        // 必须在 Spring @Valid 验证之前运行 (aspect 顺序太晚),确保餐饮租户等
        // disable 了某模块后, URL 直访被 400 "模块 xxx 未启用" 而非 "字段不能为空".
        registry.addInterceptor(moduleEnabledInterceptor)
                .addPathPatterns("/api/mobile/**")
                .excludePathPatterns(swaggerWhitelist)
                .excludePathPatterns(publicWhitelist)   // 排除公开分享端点 (#872)
                .order(5);

        registry.addInterceptor(dataScopeRouteInterceptor)
                .addPathPatterns("/api/mobile/**")
                .excludePathPatterns(swaggerWhitelist)
                .excludePathPatterns(publicWhitelist)
                .order(6);

        // 7. 工艺保密: @ProcessSecretGuard 接口按产品保密策略判定 (无策略的产品不受影响)
        registry.addInterceptor(processSecretGuardInterceptor)
                .addPathPatterns("/api/mobile/**")
                .excludePathPatterns(swaggerWhitelist)
                .excludePathPatterns(publicWhitelist)
                .order(7);

        // Platform staff → factory data access record (reads included). Same order as JWT and
        // registered after it: the stable sort puts it directly behind JWT, ahead of every guard,
        // so its afterCompletion also sees later 403s. See PlatformDataAccessLogInterceptor.
        registry.addInterceptor(platformDataAccessLogInterceptor)
                .addPathPatterns("/api/mobile/**", "/api/platform/**", "/api/admin/**",
                                 "/api/camera/**", "/api/ai/**")
                .excludePathPatterns(swaggerWhitelist)
                .excludePathPatterns(publicWhitelist)
                .order(1);

        registry.addInterceptor(requestLocaleInterceptor)
                .addPathPatterns("/api/**")
                .order(1); // JWT and the access audit are registered first at the same order.

        WebMvcConfigurer.super.addInterceptors(registry);
    }
}
