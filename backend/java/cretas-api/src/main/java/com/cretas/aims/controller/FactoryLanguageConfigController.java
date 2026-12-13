package com.cretas.aims.controller;

import com.cretas.aims.annotation.RequirePermission;
import com.cretas.aims.dto.common.ApiResponse;
import com.cretas.aims.service.config.aiconfig.FactoryLanguageConfigActivation;
import com.cretas.aims.service.config.aiconfig.FactoryLanguageConfigService;
import com.cretas.aims.service.config.aiconfig.FactoryLanguageConfigStore;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Conditional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

import static com.cretas.aims.service.config.aiconfig.FactoryLanguageConfigService.PERMISSION;
import static com.cretas.aims.service.config.aiconfig.FactoryLanguageConfigText.BAD_FIELDS;
import static org.springframework.http.MediaType.APPLICATION_JSON_VALUE;

@RestController
@Conditional(FactoryLanguageConfigActivation.class)
@RequirePermission(PERMISSION)
@RequestMapping("/api/mobile/{factoryId}/ai-config/language")
@RequiredArgsConstructor
public class FactoryLanguageConfigController {
    private final FactoryLanguageConfigService service;
    private final ObjectMapper mapper;

    @GetMapping("/choices")
    public ApiResponse<FactoryLanguageConfigService.Choices> choices(@PathVariable String factoryId) {
        var result = service.choices(factoryId);
        return ApiResponse.success(result.message(), result);
    }

    @PostMapping(path = "/recognize", consumes = APPLICATION_JSON_VALUE)
    public ApiResponse<FactoryLanguageConfigService.Recognition> recognize(
            @PathVariable String factoryId, @RequestBody String request) {
        var body = readFields(request, "utterance");
        var result = service.recognize(factoryId, body.get("utterance").textValue());
        return ApiResponse.success(result.message(), result);
    }

    @PostMapping(path = "/preview", consumes = APPLICATION_JSON_VALUE)
    public ApiResponse<FactoryLanguageConfigService.Preview> preview(
            @PathVariable String factoryId, @RequestBody String request) {
        var body = readFields(request, "targetLanguage", "utterance");
        service.requireIsolatedEntry();
        var result = service.preview(factoryId, body.get("targetLanguage").textValue(),
                body.get("utterance").textValue());
        return ApiResponse.success(result.plan().display().message(), result);
    }

    @PostMapping(path = "/confirm", consumes = APPLICATION_JSON_VALUE)
    public ApiResponse<FactoryLanguageConfigStore.Receipt> confirm(
            @PathVariable String factoryId, @RequestBody String request) {
        var body = readFields(request, "confirmationToken");
        var result = service.confirm(factoryId, body.get("confirmationToken").textValue());
        return ApiResponse.success(result.message(), result);
    }

    @PostMapping(path = "/cancel", consumes = APPLICATION_JSON_VALUE)
    public ApiResponse<FactoryLanguageConfigService.Cancellation> cancel(
            @PathVariable String factoryId, @RequestBody String request) {
        var body = readFields(request, "confirmationToken");
        var result = service.cancel(factoryId, body.get("confirmationToken").textValue());
        return ApiResponse.success(result.message(), result);
    }

    @GetMapping("/receipts/{operationId}")
    public ApiResponse<FactoryLanguageConfigStore.Receipt> receipt(
            @PathVariable String factoryId, @PathVariable UUID operationId) {
        var result = service.receipt(factoryId, operationId);
        return ApiResponse.success(result.message(), result);
    }

    @PostMapping(path = "/receipts/{operationId}/undo", consumes = APPLICATION_JSON_VALUE)
    public ApiResponse<FactoryLanguageConfigService.Preview> undo(
            @PathVariable String factoryId, @PathVariable UUID operationId, @RequestBody String request) {
        var body = readFields(request, "utterance");
        var result = service.previewUndo(factoryId, operationId, body.get("utterance").textValue());
        return ApiResponse.success(result.plan().display().message(), result);
    }

    private JsonNode readFields(String request, String... fields) {
        JsonNode body;
        try {
            body = mapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY).readTree(request);
        } catch (JsonProcessingException invalidJson) {
            throw BAD_FIELDS.error(400, "INVALID_CONFIG_REQUEST");
        }
        if (body == null || !body.isObject() || body.size() != fields.length) {
            throw BAD_FIELDS.error(400, "INVALID_CONFIG_REQUEST");
        }
        for (String field : fields) {
            if (!body.path(field).isTextual() || body.path(field).textValue().isBlank()) {
                throw BAD_FIELDS.error(400, "INVALID_CONFIG_REQUEST");
            }
        }
        return body;
    }
}
