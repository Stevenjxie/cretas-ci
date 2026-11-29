package com.cretas.aims.utils;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.ExpiredJwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.MalformedJwtException;
import io.jsonwebtoken.SignatureAlgorithm;
import io.jsonwebtoken.UnsupportedJwtException;
import io.jsonwebtoken.security.Keys;
import io.jsonwebtoken.security.SignatureException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.SecretKey;
import javax.crypto.Mac;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Date;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;

/**
 * JWT工具类
 *
 * @author Cretas Team
 * @version 1.0.0
 * @since 2025-01-09
 */
@Slf4j
@Component
public class JwtUtil {

    private static final String REFRESH_TYPE = "refresh";
    private static final String CREDENTIAL_CLAIM = "cred";

    @Value("${cretas.jwt.secret:your-jwt-secret-key-here-please-change-in-production}")
    private String secret;

    @Value("${cretas.jwt.expiration:86400000}")
    private Long expiration; // 默认24小时

    @Value("${cretas.jwt.refresh-expiration:2592000000}")
    private Long refreshExpiration; // 默认30天

    /**
     * 生成密钥
     */
    private SecretKey getSigningKey() {
        byte[] keyBytes = secret.getBytes(StandardCharsets.UTF_8);
        // 确保密钥长度至少为256位（32字节）
        if (keyBytes.length < 32) {
            byte[] newKeyBytes = new byte[32];
            System.arraycopy(keyBytes, 0, newKeyBytes, 0, keyBytes.length);
            keyBytes = newKeyBytes;
        }
        return Keys.hmacShaKeyFor(keyBytes);
    }

    /** Old releases cannot validate these credentials as unrestricted platform JWTs. */
    private SecretKey getFactoryViewSigningKey() {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(getSigningKey());
            return Keys.hmacShaKeyFor(mac.doFinal("cretas-platform-factory-view-v1".getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.GeneralSecurityException error) {
            throw new IllegalStateException("Unable to derive platform factory-view key", error);
        }
    }

    private Claims parseVerifiedClaims(String token) {
        try {
            Claims claims = Jwts.parserBuilder().setSigningKey(getSigningKey()).build().parseClaimsJws(token).getBody();
            if (hasViewMarker(claims)) throw new SignatureException("Factory view requires its dedicated signing key");
            return claims;
        } catch (SignatureException ordinarySignatureMismatch) {
            Claims claims = Jwts.parserBuilder().setSigningKey(getFactoryViewSigningKey()).build().parseClaimsJws(token).getBody();
            if (!Boolean.TRUE.equals(claims.get("platformFactoryView"))) throw new SignatureException("Missing factory-view marker");
            return claims;
        }
    }

    private static boolean hasViewMarker(Map<String, ?> claims) {
        return claims.containsKey("platformFactoryView") || claims.containsKey("viewFactoryId") || claims.containsKey("viewReadOnly");
    }

    /**
     * 生成Token（包含角色信息）
     */
    public String generateToken(Long userId, String factoryId, String username, String role) {
        Map<String, Object> claims = new HashMap<>();
        claims.put("userId", userId);
        claims.put("factoryId", factoryId);
        claims.put("username", username);
        claims.put("role", role);
        return createToken(claims, username);
    }

    /** Factory access token bound to the password it was issued under; see {@link #isCredentialStale}. */
    public String generateToken(Long userId, String factoryId, String username, String role, String passwordHash) {
        Map<String, Object> claims = new HashMap<>();
        claims.put("userId", userId);
        claims.put("factoryId", factoryId);
        claims.put("username", username);
        claims.put("role", role);
        claims.put(CREDENTIAL_CLAIM, credentialFingerprint(passwordHash));
        return createToken(claims, username);
    }

    /**
     * 生成Token（兼容旧版本，不包含角色）
     */
    public String generateToken(Long userId, String factoryId, String username) {
        Map<String, Object> claims = new HashMap<>();
        claims.put("userId", userId);
        claims.put("factoryId", factoryId);
        claims.put("username", username);
        return createToken(claims, username);
    }

    /**
     * 创建Token
     */
    /** Explicit platform namespace for new platform-only features; factory token issuance is unchanged. */
    public String generatePlatformToken(Long id, String username, String role) {
        Map<String, Object> claims = new HashMap<>();
        claims.put("userId", id);
        claims.put("factoryId", "PLATFORM");
        claims.put("username", username);
        claims.put("role", role);
        claims.put("actorType", "PLATFORM_ADMIN");
        return createToken(claims, username);
    }

    /** Short-lived platform identity scoped to a read-only factory view. */
    public String generatePlatformFactoryViewToken(Long id, String username, String role, String factoryId) {
        Map<String, Object> claims = new HashMap<>();
        claims.put("userId", id);
        claims.put("factoryId", "PLATFORM");
        claims.put("username", username);
        claims.put("role", role);
        claims.put("actorType", "PLATFORM_ADMIN");
        claims.put("platformFactoryView", true);
        claims.put("viewFactoryId", factoryId);
        claims.put("viewReadOnly", true);
        return createToken(claims, username, 900_000L);
    }

    public boolean isExplicitPlatformToken(String token) {
        Claims claims = getClaimsFromToken(token);
        return claims != null && "PLATFORM_ADMIN".equals(claims.get("actorType", String.class))
                && "PLATFORM".equals(claims.get("factoryId", String.class));
    }

    /** Bind a bounded access JWT to a revocable Web session; the hash is not a credential. */
    public String bindWebSession(String accessToken, String sessionHash) {
        if (sessionHash == null || !sessionHash.matches("[a-f0-9]{64}")) throw new IllegalArgumentException("Invalid session hash");
        Claims source = getClaimsFromToken(accessToken);
        if (source == null) throw new IllegalArgumentException("Invalid access token");
        Map<String, Object> claims = new HashMap<>(source);
        claims.remove("exp"); claims.remove("iat"); claims.remove("jti");
        claims.put("webSessionHash", sessionHash);
        return createToken(claims, source.getSubject());
    }

    /** Transport hint only: an expired signed Web JWT still needs a separately verified session cookie. */
    public boolean hasWebSessionMarker(String token) {
        if (token == null || token.isBlank()) return false;
        try {
            return Jwts.parserBuilder().setSigningKey(getSigningKey()).build()
                    .parseClaimsJws(token).getBody().containsKey("webSessionHash");
        } catch (ExpiredJwtException expired) {
            return expired.getClaims().containsKey("webSessionHash");
        } catch (io.jsonwebtoken.JwtException | IllegalArgumentException invalid) {
            return false;
        }
    }

    public String getWebSessionHash(String token) {
        Claims claims = getClaimsFromToken(token);
        if (claims == null || !claims.containsKey("webSessionHash")) return null;
        Object value = claims.get("webSessionHash");
        return value instanceof String hash ? hash : "";
    }

    private String createToken(Map<String, Object> claims, String subject) {
        return createToken(claims, subject, expiration);
    }

    private String createToken(Map<String, Object> claims, String subject, long ttlMillis) {
        Date now = new Date();
        Date expiryDate = new Date(now.getTime() + ttlMillis);
        return Jwts.builder()
                .setClaims(claims)
                .setId(UUID.randomUUID().toString())
                .setSubject(subject)
                .setIssuedAt(now)
                .setExpiration(expiryDate)
                .signWith(hasViewMarker(claims) ? getFactoryViewSigningKey() : getSigningKey(), SignatureAlgorithm.HS256)
                .compact();
    }

    public boolean isPlatformFactoryViewToken(String token) {
        Claims claims = getClaimsFromToken(token);
        if (claims == null) return false;
        try {
            Date issued = claims.getIssuedAt();
            Date expires = claims.getExpiration();
            Object target = claims.get("viewFactoryId");
            Object role = claims.get("role");
            Long actorId = getUserIdFromToken(token);
            return Boolean.TRUE.equals(claims.get("platformFactoryView"))
                    && Boolean.TRUE.equals(claims.get("viewReadOnly"))
                    && "PLATFORM".equals(claims.get("factoryId"))
                    && "PLATFORM_ADMIN".equals(claims.get("actorType"))
                    && ("super_admin".equals(role) || "platform_admin".equals(role))
                    && actorId != null && actorId > 0
                    && target instanceof String factory && factory.matches("[A-Za-z0-9][A-Za-z0-9_.:-]{0,63}")
                    && issued != null && expires != null
                    && expires.after(issued) && expires.getTime() - issued.getTime() <= 900_000L
                    && issued.getTime() <= System.currentTimeMillis() + 30_000L;
        } catch (RuntimeException invalidClaims) {
            return false;
        }
    }

    /** Detects a signed view marker, including incomplete or malformed marker combinations. */
    public boolean hasPlatformFactoryViewMarker(String token) {
        Claims claims = getClaimsFromToken(token);
        return claims != null && (claims.containsKey("platformFactoryView")
                || claims.containsKey("viewFactoryId")
                || claims.containsKey("viewReadOnly"));
    }

    public String getViewFactoryIdFromToken(String token) {
        Claims claims = getClaimsFromToken(token);
        return claims == null ? null : claims.get("viewFactoryId", String.class);
    }

    /**
     * 验证Token
     */
    public boolean validateToken(String token) {
        // Short-circuit null/empty before jjwt throws IllegalArgumentException.
        // Hitting an unauthenticated endpoint with no Authorization header is
        // routine — logging this as ERROR ("JWT String argument cannot be null
        // or empty") was just noise.
        if (token == null || token.isEmpty()) {
            log.debug("Token 为空 (预期, 客户端未携带 Authorization)");
            return false;
        }
        try {
            parseVerifiedClaims(token);
            return true;
        } catch (ExpiredJwtException e) {
            // Expected — access tokens expire after 24h, refresh after 7d.
            // Client should refresh or re-login. Not a server bug.
            log.debug("Token 已过期 (预期): {}", e.getMessage());
            return false;
        } catch (MalformedJwtException | UnsupportedJwtException | SignatureException e) {
            // Client sent a token that's not JWT / wrong format / forged signature.
            // Still "client problem", not server — WARN so it's searchable if
            // someone suspects abuse, but not ERROR-level pager noise.
            log.warn("Token 格式/签名无效: {}", e.getMessage());
            return false;
        } catch (IllegalArgumentException e) {
            // jjwt throws this for null/empty token after we've already
            // short-circuited, OR for oddly-formed strings that aren't caught
            // by MalformedJwtException. Still a client-side problem.
            log.debug("Token 参数非法: {}", e.getMessage());
            return false;
        } catch (Exception e) {
            // Anything else is unexpected — keep ERROR so real bugs surface.
            log.error("Token验证失败 (未预期异常): {}", e.getMessage());
            return false;
        }
    }

    /**
     * 从Token中获取Claims
     */
    private Claims getClaimsFromToken(String token) {
        if (token == null || token.isEmpty()) {
            log.debug("Token 为空, 无 Claims 可解析");
            return null;
        }
        try {
            return parseVerifiedClaims(token);
        } catch (ExpiredJwtException e) {
            log.debug("Token 已过期, 无法解析 Claims (预期): {}", e.getMessage());
            return null;
        } catch (MalformedJwtException | UnsupportedJwtException | SignatureException e) {
            log.warn("Token 格式/签名无效, 无法解析 Claims: {}", e.getMessage());
            return null;
        } catch (IllegalArgumentException e) {
            log.debug("Token 参数非法, 无法解析 Claims: {}", e.getMessage());
            return null;
        } catch (Exception e) {
            log.error("解析Token失败 (未预期异常): {}", e.getMessage());
            return null;
        }
    }

    /**
     * 从Token中获取用户ID
     */
    public Long getUserIdFromToken(String token) {
        Claims claims = getClaimsFromToken(token);
        if (claims != null) {
            Object userId = claims.get("userId");
            if (userId != null) {
                // 兼容字符串和整数两种格式
                if (userId instanceof Long) {
                    return (Long) userId;
                } else if (userId instanceof Integer) {
                    return ((Integer) userId).longValue();
                } else if (userId instanceof String) {
                    // 移除 "platform_" 前缀（如果存在）
                    String userIdStr = (String) userId;
                    if (userIdStr.startsWith("platform_")) {
                        userIdStr = userIdStr.substring(9); // 移除 "platform_" 前缀
                    }
                    try {
                        return Long.parseLong(userIdStr);
                    } catch (NumberFormatException e) {
                        log.error("无法将userId字符串转换为整数: {}", userIdStr);
                        return null;
                    }
                } else if (userId instanceof Number) {
                    return ((Number) userId).longValue();
                }
            }
        }
        return null;
    }

    /**
     * 从Token中获取工厂ID
     */
    public String getFactoryIdFromToken(String token) {
        Claims claims = getClaimsFromToken(token);
        if (claims != null) {
            return claims.get("factoryId", String.class);
        }
        return null;
    }

    /**
     * 从Token中获取用户名
     */
    public String getUsernameFromToken(String token) {
        Claims claims = getClaimsFromToken(token);
        if (claims != null) {
            return claims.getSubject();
        }
        return null;
    }

    /**
     * 从Token中获取过期时间
     *
     * @return 过期时间，解析失败返回null
     */
    public Date getExpirationDateFromToken(String token) {
        Claims claims = getClaimsFromToken(token);
        if (claims != null) {
            return claims.getExpiration();
        }
        return null;
    }

    /**
     * 获取令牌的唯一会话标识。
     */
    public String getTokenId(String token) {
        Claims claims = getClaimsFromToken(token);
        return claims != null ? claims.getId() : null;
    }

    /**
     * 检查Token是否过期
     */
    public boolean isTokenExpired(String token) {
        try {
            Claims claims = getClaimsFromToken(token);
            if (claims != null) {
                Date expiration = claims.getExpiration();
                return expiration.before(new Date());
            }
            return true;
        } catch (Exception e) {
            return true;
        }
    }

    /**
     * 生成简单Token（只包含用户ID和角色）
     * 用于移动端等简化场景
     */
    public String generateToken(String userId, String role) {
        Map<String, Object> claims = new HashMap<>();
        claims.put("userId", userId);
        claims.put("role", role);
        return createToken(claims, userId);
    }

    /**
     * 生成简单Token（只包含用户ID，兼容旧版本）
     * 用于移动端等简化场景
     */
    public String generateToken(String userId) {
        Map<String, Object> claims = new HashMap<>();
        claims.put("userId", userId);
        return createToken(claims, userId);
    }

    /**
     * 生成刷新Token
     */
    public String generateRefreshToken(String userId) {
        Map<String, Object> claims = new HashMap<>();
        claims.put("userId", userId);
        claims.put("type", "refresh");
        Date now = new Date();
        Date expiryDate = new Date(now.getTime() + refreshExpiration);
        return Jwts.builder()
                .setClaims(claims)
                .setId(UUID.randomUUID().toString())
                .setSubject(userId)
                .setIssuedAt(now)
                .setExpiration(expiryDate)
                .signWith(getSigningKey(), SignatureAlgorithm.HS256)
                .compact();
    }

    /** Refresh token bound to the password it was issued under; a password change ends it. */
    public String generateRefreshToken(String userId, String passwordHash) {
        Map<String, Object> claims = new HashMap<>();
        claims.put("userId", userId);
        claims.put("type", REFRESH_TYPE);
        claims.put(CREDENTIAL_CLAIM, credentialFingerprint(passwordHash));
        return createToken(claims, userId, refreshExpiration);
    }

    /** Only a token issued as a refresh token may be exchanged for a new access token. */
    public boolean isRefreshToken(String token) {
        Claims claims = getClaimsFromToken(token);
        return claims != null && REFRESH_TYPE.equals(claims.get("type"));
    }

    /**
     * Access tokens: true when the token was issued under a password that is no longer current.
     * Tokens without the claim (Web-session-bound tokens, which are revalidated against their session on
     * every request, and access tokens issued before this claim existed, at most 24h old) are not stale.
     */
    public boolean isCredentialStale(String token, String currentPasswordHash) {
        Claims claims = getClaimsFromToken(token);
        return claims != null && claims.containsKey(CREDENTIAL_CLAIM)
                && !matchesCredential(claims, currentPasswordHash);
    }

    /** Refresh tokens: the binding is mandatory, a long-lived token that cannot prove it is refused. */
    public boolean isBoundToCredential(String token, String currentPasswordHash) {
        Claims claims = getClaimsFromToken(token);
        return claims != null && matchesCredential(claims, currentPasswordHash);
    }

    private boolean matchesCredential(Claims claims, String currentPasswordHash) {
        return claims.get(CREDENTIAL_CLAIM) instanceof String bound
                && matchesCredentialFingerprint(bound, currentPasswordHash);
    }

    public boolean matchesCredentialFingerprint(String bound, String currentPasswordHash) {
        return bound != null && MessageDigest.isEqual(
                bound.getBytes(StandardCharsets.US_ASCII),
                credentialFingerprint(currentPasswordHash).getBytes(StandardCharsets.US_ASCII));
    }

    /** Keyed digest of the stored hash: changes with every password write, reveals nothing about the hash. */
    public String credentialFingerprint(String passwordHash) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(getSigningKey());
            byte[] digest = mac.doFinal(("cretas-credential-v1:" + (passwordHash == null ? "" : passwordHash))
                    .getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest, 0, 16);
        } catch (java.security.GeneralSecurityException error) {
            throw new IllegalStateException("Unable to derive credential fingerprint", error);
        }
    }

    /**
     * 从Token中获取用户ID（字符串格式）
     * 兼容方法，用于移动端
     */
    public String getUserIdFromTokenAsString(String token) {
        Claims claims = getClaimsFromToken(token);
        if (claims != null) {
            Object userId = claims.get("userId");
            return userId != null ? userId.toString() : null;
        }
        return null;
    }

    /**
     * 从Token中获取角色
     */
    public String getRoleFromToken(String token) {
        Claims claims = getClaimsFromToken(token);
        if (claims != null) {
            return claims.get("role", String.class);
        }
        return null;
    }
}
