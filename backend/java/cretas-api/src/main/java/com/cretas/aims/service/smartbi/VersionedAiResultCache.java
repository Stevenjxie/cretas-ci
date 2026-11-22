package com.cretas.aims.service.smartbi;

import com.cretas.aims.client.PythonAnalysisIdentity;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.function.Supplier;
import java.util.stream.IntStream;

/** Stores completed results by model input version, without a time-based expiry. */
@Slf4j
@Component
public class VersionedAiResultCache {
    private final StringRedisTemplate redis;
    private final ObjectMapper mapper;
    private final Object[] locks = IntStream.range(0, 128).mapToObj(i -> new Object()).toArray();

    public VersionedAiResultCache(ObjectProvider<StringRedisTemplate> redis, ObjectMapper mapper) {
        this.redis = redis.getIfAvailable();
        this.mapper = mapper;
    }

    /** The generator returns null for unsuccessful or incomplete results. */
    public <T> T reuse(String surface, PythonAnalysisIdentity identity, List<?> inputs,
                       TypeReference<T> type, Supplier<T> generate) {
        if (redis == null) {
            return generate.get();
        }
        String key = key(surface, identity, inputs);
        synchronized (locks[Math.floorMod(key.hashCode(), locks.length)]) {
            try {
                String cached = redis.opsForValue().get(key);
                if (cached != null) {
                    return mapper.readValue(cached, type);
                }
            } catch (JsonProcessingException | DataAccessException e) {
                log.warn("AI result cache read failed: surface={}, error={}", surface, e.getClass().getSimpleName());
            }
            T completed = generate.get();
            if (completed != null) {
                try {
                    redis.opsForValue().set(key, mapper.writeValueAsString(completed));
                } catch (JsonProcessingException | DataAccessException e) {
                    log.warn("AI result cache write failed: surface={}, error={}", surface, e.getClass().getSimpleName());
                }
            }
            return completed;
        }
    }

    private String key(String surface, PythonAnalysisIdentity identity, List<?> inputs) {
        try {
            byte[] data = mapper.writeValueAsBytes(List.of(identity.factoryId(), identity.role(), inputs));
            MessageDigest sha256 = MessageDigest.getInstance("SHA-256");
            return "cretas:java:ai-result:v1:" + surface + ":" + identity.factoryId()
                    + ":" + HexFormat.of().formatHex(sha256.digest(data));
        } catch (JsonProcessingException | NoSuchAlgorithmException e) {
            throw new IllegalStateException("Cannot version AI input", e);
        }
    }
}
