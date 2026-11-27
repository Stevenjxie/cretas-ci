package com.cretas.aims.service.demo;

import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.beans.factory.support.BeanDefinitionRegistry;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/** Startup fence for the separately persisted sandbox runtime node. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "cretas.demo-sandbox.node.enabled", havingValue = "true")
public class DemoSandboxNodeGuardConfiguration {

    private static final String SCHEDULED_PROCESSOR =
            "org.springframework.context.annotation.internalScheduledAnnotationProcessor";

    @Bean
    DemoSandboxNodeGuard demoSandboxNodeGuard(
            @Value("${spring.datasource.url:}") String databaseUrl,
            @Value("${spring.data.redis.host:${spring.redis.host:}}") String redisHost,
            @Value("${spring.data.redis.port:${spring.redis.port:0}}") int redisPort,
            @Value("${cretas.jwt.secret:}") String actualJwtSecret,
            @Value("${cretas.demo.sandbox.production-jwt-sha256:}") String productionJwtFingerprint,
            @Value("${cretas.demo-sandbox.node.factory-id:F006}") String factoryId,
            @Value("${cretas.demo-sandbox.node.actor-id:1309}") long actorId,
            @Value("${cretas.demo-sandbox.node.actor-username:f006_admin}") String actorUsername,
            @Value("${cretas.demo-sandbox.node.slot:f006}") String slot,
            JdbcTemplate jdbcTemplate) {
        return new DemoSandboxNodeGuard(databaseUrl, redisHost, redisPort,
                actualJwtSecret, productionJwtFingerprint, jdbcTemplate, factoryId, actorId, actorUsername, slot);
    }

    /** Remove the global scheduler processor before scheduled beans can register. */
    @Bean
    static BeanFactoryPostProcessor disableSandboxScheduling() {
        return beanFactory -> {
            if (beanFactory instanceof BeanDefinitionRegistry registry
                    && registry.containsBeanDefinition(SCHEDULED_PROCESSOR)) {
                registry.removeBeanDefinition(SCHEDULED_PROCESSOR);
            }
        };
    }

    public static final class DemoSandboxNodeGuard {
        private final String databaseUrl;
        private final String redisHost;
        private final int redisPort;
        private final String databaseFingerprint;
        private final String factoryId;
        private final long actorId;
        private final String actorUsername;
        private final String slot;

        DemoSandboxNodeGuard(String databaseUrl,
                             String redisHost,
                             int redisPort,
                             String actualJwtSecret,
                             String productionJwtFingerprint) {
            this(databaseUrl, redisHost, redisPort, actualJwtSecret, productionJwtFingerprint, null);
        }

        DemoSandboxNodeGuard(String databaseUrl,
                             String redisHost,
                             int redisPort,
                             String actualJwtSecret,
                             String productionJwtFingerprint,
                             JdbcTemplate jdbcTemplate) {
            this(databaseUrl, redisHost, redisPort, actualJwtSecret, productionJwtFingerprint, jdbcTemplate,
                    "F006", 1309L, "f006_admin", "f006");
        }

        DemoSandboxNodeGuard(String databaseUrl, String redisHost, int redisPort,
                             String actualJwtSecret, String productionJwtFingerprint, JdbcTemplate jdbcTemplate,
                             String factoryId, long actorId, String actorUsername, String slot) {
            if (!factoryId.matches("[A-Z][A-Z0-9_]{0,31}") || actorId <= 0 || actorUsername.isBlank()
                    || !slot.matches("[a-z0-9][a-z0-9-]{0,31}")) {
                throw new IllegalStateException("Invalid sandbox node factory or slot identity");
            }
            this.factoryId = factoryId;
            this.actorId = actorId;
            this.actorUsername = actorUsername;
            this.slot = slot;
            if (!allowedDatabaseUrl(databaseUrl)) {
                throw new IllegalStateException("Sandbox database identity does not match its isolated factory");
            }
            if (!allowedRedis(redisHost, redisPort)) {
                throw new IllegalStateException("Sandbox Redis identity does not match its isolated factory");
            }
            if (actualJwtSecret == null || actualJwtSecret.isBlank()
                    || actualJwtSecret.length() < 64
                    || actualJwtSecret.contains("CHANGE_ME_NOT_FOR_PRODUCTION")
                    || productionJwtFingerprint == null
                    || !productionJwtFingerprint.matches("[0-9a-fA-F]{64}")
                    || sha256(actualJwtSecret).equalsIgnoreCase(productionJwtFingerprint)) {
                throw new IllegalStateException("Sandbox JWT secret must be separately configured");
            }
            this.databaseUrl = sanitizeDatabaseUrl(databaseUrl);
            this.redisHost = redisHost;
            this.redisPort = redisPort;
            this.databaseFingerprint = sha256(this.databaseUrl);
            verifyTenantRows(jdbcTemplate);
        }

        public Map<String, Object> identity() {
            Map<String, Object> identity = new LinkedHashMap<>();
            identity.put("mode", factoryId + "_DEMO_SANDBOX");
            identity.put("factoryId", factoryId);
            identity.put("slot", slot);
            identity.put("databaseUrl", databaseUrl);
            identity.put("databaseFingerprint", databaseFingerprint);
            identity.put("redisHost", redisHost);
            identity.put("redisPort", redisPort);
            identity.put("scheduling", "DISABLED");
            return identity;
        }

        public boolean ownsFactory(String value) {
            return factoryId.equals(value);
        }

        public boolean ownsActor(com.cretas.aims.entity.User actor) {
            return actor.getId() != null && actor.getId() == actorId && actorUsername.equals(actor.getUsername());
        }

        private boolean allowedDatabaseUrl(String value) {
            String hosts = "F006".equals(factoryId) ? "(?:postgres:5432|127\\.0\\.0\\.1:55432|localhost:55432)" : "postgres:5432";
            String database = Pattern.quote(factoryId.toLowerCase(Locale.ROOT) + "_demo_sandbox");
            return value != null && value.matches(
                    "jdbc:postgresql://" + hosts + "/" + database + "(?:[?].*)?");
        }

        private boolean allowedRedis(String host, int port) {
            return ("redis".equalsIgnoreCase(host) && port == 6379)
                    || ("F006".equals(factoryId) && ("127.0.0.1".equals(host) || "localhost".equalsIgnoreCase(host)) && port == 6387);
        }

        private void verifyTenantRows(JdbcTemplate jdbcTemplate) {
            if (jdbcTemplate == null) return;
            Long foreignRows = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM users WHERE factory_id IS NULL OR factory_id <> ?",
                    Long.class, factoryId);
            if (foreignRows != null && foreignRows > 0) {
                throw new IllegalStateException("Sandbox users table contains foreign tenants: " + foreignRows);
            }
        }

        private static String sanitizeDatabaseUrl(String value) {
            return value.replaceFirst("[?].*$", "")
                    .replaceAll("//[^/@]+:[^/@]+@", "//");
        }

        private static String sha256(String value) {
            try {
                byte[] digest = MessageDigest.getInstance("SHA-256")
                        .digest(value.getBytes(StandardCharsets.UTF_8));
                StringBuilder hex = new StringBuilder(digest.length * 2);
                for (byte item : digest) hex.append(String.format("%02x", item));
                return hex.toString();
            } catch (NoSuchAlgorithmException e) {
                throw new IllegalStateException("SHA-256 unavailable", e);
            }
        }
    }
}
