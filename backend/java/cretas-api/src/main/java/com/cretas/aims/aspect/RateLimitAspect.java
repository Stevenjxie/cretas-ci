package com.cretas.aims.aspect;

import com.cretas.aims.annotation.RateLimit;
import com.cretas.aims.annotation.RateLimit.LimitType;
import com.cretas.aims.exception.RateLimitExceededException;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.aspectj.lang.reflect.MethodSignature;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.Normalizer;
import java.time.Duration;
import java.util.Arrays;
import java.util.Collections;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * 限流切面
 *
 * 基于 Caffeine 缓存实现固定窗口限流（无 Redis 依赖）。
 *
 * 工作原理:
 * 1. 按 {@link RateLimit#period()} 分桶创建 Caffeine Cache（每个 period 值对应一个 Cache 实例）
 * 2. Cache key = "{dimension}:{class.method}:{identifier}"
 * 3. Cache value = AtomicInteger 计数器
 * 4. Caffeine expireAfterWrite 自动清理过期窗口
 *
 * 线程安全: AtomicInteger.incrementAndGet() 保证原子递增。
 *
 * @author Cretas Team
 * @version 1.0.0
 * @since 2026-03-28
 */
@Slf4j
@Aspect
@Component
public class RateLimitAspect {

    private static final Pattern IPV4 = Pattern.compile("(0|[1-9][0-9]{0,2})(\\.(0|[1-9][0-9]{0,2})){3}");
    private static final Pattern IPV6 = Pattern.compile("[0-9a-fA-F:.]{2,45}");
    private static final Pattern ACCOUNT_WHITESPACE = Pattern.compile("\\s+", Pattern.UNICODE_CHARACTER_CLASS);
    private final Set<String> trustedProxies;

    public RateLimitAspect(@Value("${cretas.rate-limit.trusted-proxies:}") String configuredProxies) {
        trustedProxies = Arrays.stream(configuredProxies.split(","))
                .map(String::trim)
                .filter(ip -> !ip.isEmpty())
                .map(ip -> {
                    String address = canonicalIp(ip);
                    if (address == null) {
                        throw new IllegalArgumentException("cretas.rate-limit.trusted-proxies must contain IP literals");
                    }
                    return address;
                })
                .collect(Collectors.toUnmodifiableSet());
    }

    /**
     * 按 period 值缓存 Caffeine 实例，避免重复创建。
     * Key = period (秒), Value = Caffeine cache instance。
     */
    private final ConcurrentHashMap<Integer, Cache<String, AtomicInteger>> cacheMap = new ConcurrentHashMap<>();

    @Around("@annotation(rateLimit)")
    public Object around(ProceedingJoinPoint point, RateLimit rateLimit) throws Throwable {
        var method = ((MethodSignature) point.getSignature()).getMethod();
        String endpoint = method.getDeclaringClass().getSimpleName() + "." + method.getName();
        Cache<String, AtomicInteger> cache = getCache(rateLimit.period());
        String identifier = switch (rateLimit.limitType()) {
            case IP -> getClientIp();
            case USER -> getUserId();
            case GLOBAL -> "";
        };
        enforceLimit(cache, endpoint, rateLimit.limitType().name(), identifier, rateLimit.count(), rateLimit.message());

        if (rateLimit.accountCount() > 0) {
            String username = Arrays.stream(point.getArgs())
                    .filter(RateLimit.AccountIdentifier.class::isInstance)
                    .map(RateLimit.AccountIdentifier.class::cast)
                    .findFirst()
                    .orElseThrow(() -> new IllegalStateException("An account rate limit requires an account identifier"))
                    .getUsername();
            enforceLimit(cache, endpoint, "ACCOUNT", accountKey(username), rateLimit.accountCount(), rateLimit.message());
        }
        return point.proceed();
    }

    private void enforceLimit(Cache<String, AtomicInteger> cache, String endpoint, String dimension,
                              String identifier, int limit, String message) {
        String key = dimension + ":" + endpoint + ":" + identifier;
        int currentCount = cache.get(key, ignored -> new AtomicInteger()).incrementAndGet();
        if (currentCount > limit) {
            log.warn("限流触发: endpoint={}, dimension={}, count={}/{}", endpoint, dimension, currentCount, limit);
            throw new RateLimitExceededException(message);
        }
        log.debug("限流计数: endpoint={}, dimension={}, count={}/{}", endpoint, dimension, currentCount, limit);
    }

    private static String accountKey(String username) {
        String normalized = ACCOUNT_WHITESPACE.matcher(Normalizer.normalize(username, Normalizer.Form.NFKC))
                .replaceAll(" ").strip().toLowerCase(Locale.ROOT);
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(normalized.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA-256 unavailable", error);
        }
    }

    /**
     * 获取或创建指定 period 的 Caffeine Cache。
     */
    private Cache<String, AtomicInteger> getCache(int periodSeconds) {
        return cacheMap.computeIfAbsent(periodSeconds, p ->
                Caffeine.newBuilder()
                        .expireAfterWrite(Duration.ofSeconds(p))
                        .maximumSize(10_000)
                        .build());
    }

    private String getClientIp() {
        HttpServletRequest request = getRequest();
        if (request == null) {
            return "unknown";
        }

        String remote = request.getRemoteAddr();
        String peer = remote == null ? null : canonicalIp(remote);
        if (trustedProxies.isEmpty() || peer == null) {
            return remote == null ? "unknown" : remote;
        }
        if (!trustedProxies.contains(peer)) {
            return peer;
        }

        // Nginx appends its socket peer. Only traverse the part vouched for by configured proxies.
        for (String line : Collections.list(request.getHeaders("X-Forwarded-For")).reversed()) {
            String[] hops = line.split(",", -1);
            for (int i = hops.length - 1; i >= 0; i--) {
                String address = canonicalIp(hops[i].trim());
                if (address == null) {
                    return peer;
                }
                if (!trustedProxies.contains(address)) {
                    return address;
                }
            }
        }
        return peer;
    }

    private static String canonicalIp(String address) {
        if (IPV4.matcher(address).matches()) {
            return Arrays.stream(address.split("\\.")).allMatch(part -> Integer.parseInt(part) <= 255)
                    ? address : null;
        }
        if (address.indexOf(':') >= 0 && IPV6.matcher(address).matches()) {
            try {
                return InetAddress.getByName(address).getHostAddress();
            } catch (UnknownHostException ignored) {
                return null; // Only numeric literals can establish a trusted hop.
            }
        }
        return null;
    }

    /**
     * 获取当前已认证用户 ID（由 JwtAuthInterceptor 设置到 request attribute）。
     *
     * 如果无法获取 userId（未登录、token 无效等），回退到 IP 限流。
     */
    private String getUserId() {
        HttpServletRequest request = getRequest();
        if (request != null) {
            Object userId = request.getAttribute("userId");
            if (userId != null) {
                return userId.toString();
            }
        }
        // Fallback to IP if userId not available
        log.debug("userId 不可用，回退到 IP 限流");
        return "ip:" + getClientIp();
    }

    private HttpServletRequest getRequest() {
        ServletRequestAttributes attrs =
                (ServletRequestAttributes) RequestContextHolder.getRequestAttributes();
        return attrs != null ? attrs.getRequest() : null;
    }
}
