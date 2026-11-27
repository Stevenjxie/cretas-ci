package com.cretas.aims.service.yield.costview;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.UUID;

@Component
public class CostLaborImportToken {
    static final Duration VALIDITY = Duration.ofMinutes(15);
    private static final String PURPOSE = "cretas-cost-labor-import-v1";
    private final ObjectMapper json;
    private final SecretKey key;

    record Change(int line, String planId, String updatedAt, BigDecimal before, BigDecimal after) {}
    record Payload(String factoryId, Long actorId, String fileHash, List<Change> changes) {}
    record Verified(String id, Payload payload) {}

    public CostLaborImportToken(ObjectMapper json, @Value("${cretas.jwt.secret:}") String applicationSecret) {
        this.json = json;
        if (applicationSecret.isBlank() || applicationSecret.contains("CHANGE_ME_NOT_FOR_PRODUCTION")
                || applicationSecret.equals("your-jwt-secret-key-here-please-change-in-production")) {
            this.key = null;
            return;
        }
        try {
            var mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(applicationSecret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            this.key = Keys.hmacShaKeyFor(mac.doFinal(PURPOSE.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Unable to derive labor import signing key", e);
        }
    }

    String issue(Payload payload, Instant expiresAt) {
        requireSigningKey();
        try {
            return Jwts.builder().setId(UUID.randomUUID().toString()).setAudience(PURPOSE)
                    .setExpiration(Date.from(expiresAt)).claim("preview", json.writeValueAsString(payload))
                    .signWith(key).compact();
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Unable to encode labor import preview", e);
        }
    }

    Verified verify(String token, String factoryId, Long actorId) {
        requireSigningKey();
        if (token == null || token.isBlank() || token.length() > 100_000) {
            throw CostLaborImportService.error(400, "token");
        }
        try {
            var claims = Jwts.parserBuilder().setSigningKey(key).requireAudience(PURPOSE).build()
                    .parseClaimsJws(token).getBody();
            var payload = json.readValue(claims.get("preview", String.class), Payload.class);
            if (!factoryId.equals(payload.factoryId()) || !actorId.equals(payload.actorId())) {
                throw CostLaborImportService.error(403, "tokenOwner");
            }
            return new Verified(claims.getId(), payload);
        } catch (JwtException | IllegalArgumentException | JsonProcessingException e) {
            throw CostLaborImportService.error(400, "token");
        }
    }

    private void requireSigningKey() {
        if (key == null) throw CostLaborImportService.error(503, "signingUnavailable");
    }
}
