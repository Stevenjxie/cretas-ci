package com.cretas.aims.service.impl;

import com.cretas.aims.service.TempTokenService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Service;

import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 临时令牌服务 - 内存实现（无需Redis）
 *
 * 当Redis不可用时自动启用此实现
 *
 * @author Cretas Team
 * @version 1.0.0
 * @since 2025-01-09
 */
@Service
@Primary
public class InMemoryTempTokenServiceImpl implements TempTokenService {
    private static final Logger log = LoggerFactory.getLogger(InMemoryTempTokenServiceImpl.class);

    // 存储: token -> TokenData
    private final Map<String, TokenData> tokenStore = new ConcurrentHashMap<>();
    private final SecureRandom random = new SecureRandom();

    // 清理过期token的调度器
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();

    private record TokenData(Grant grant, long expiryTime) {
        boolean isExpired() {
            return System.currentTimeMillis() > expiryTime;
        }
    }

    public InMemoryTempTokenServiceImpl() {
        log.info("使用内存临时令牌服务 (Redis不可用)");

        // 每分钟清理一次过期token
        scheduler.scheduleAtFixedRate(this::cleanExpiredTokens, 1, 1, TimeUnit.MINUTES);
    }

    @Override
    public String issue(Grant grant, int durationMinutes) {
        byte[] secret = new byte[32];
        random.nextBytes(secret);
        String token = "temp_" + HexFormat.of().formatHex(secret);
        tokenStore.put(token, new TokenData(grant,
                System.currentTimeMillis() + TimeUnit.MINUTES.toMillis(durationMinutes)));
        log.info("生成临时令牌: purpose={}, duration={}min", grant.purpose(), durationMinutes);
        return token;
    }

    @Override
    public Optional<Grant> peek(String tempToken, Purpose purpose) {
        return usable(tempToken, purpose).map(TokenData::grant);
    }

    @Override
    public Optional<Grant> consume(String tempToken, Purpose purpose) {
        return usable(tempToken, purpose)
                .filter(data -> tokenStore.remove(tempToken, data))
                .map(TokenData::grant);
    }

    private Optional<TokenData> usable(String tempToken, Purpose purpose) {
        if (tempToken == null || tempToken.isEmpty()) {
            return Optional.empty();
        }
        TokenData data = tokenStore.get(tempToken);
        if (data == null) {
            return Optional.empty();
        }
        if (data.isExpired()) {
            tokenStore.remove(tempToken, data);
            return Optional.empty();
        }
        if (data.grant().purpose() != purpose) {
            log.warn("临时令牌用途不符: issuedFor={}, usedFor={}", data.grant().purpose(), purpose);
            return Optional.empty();
        }
        return Optional.of(data);
    }

    /**
     * 清理过期的token
     */
    private void cleanExpiredTokens() {
        int cleaned = 0;

        for (Map.Entry<String, TokenData> entry : tokenStore.entrySet()) {
            if (entry.getValue().isExpired()) {
                tokenStore.remove(entry.getKey());
                cleaned++;
            }
        }

        if (cleaned > 0) {
            log.debug("清理了 {} 个过期的临时令牌", cleaned);
        }
    }
}
