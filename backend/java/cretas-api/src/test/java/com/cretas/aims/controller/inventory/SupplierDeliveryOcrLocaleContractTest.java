package com.cretas.aims.controller.inventory;

import com.cretas.aims.entity.inventory.SupplierDeliveryNote;
import com.cretas.aims.i18n.ErrorMessages;
import com.cretas.aims.i18n.RequestLocaleContext;
import com.cretas.aims.repository.inventory.SupplierDeliveryNoteRepository;
import com.cretas.aims.service.inventory.SupplierDeliveryNoteService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageImpl;
import org.springframework.mock.web.MockMultipartFile;

import java.util.Arrays;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class SupplierDeliveryOcrLocaleContractTest {
    private static final String FACTORY = "F006";
    private static final List<String> LANGUAGES = List.of("zh-CN", "en-US", "it-IT");
    private final SupplierDeliveryNoteService service = mock(SupplierDeliveryNoteService.class);
    private final SupplierDeliveryNoteRepository repository = mock(SupplierDeliveryNoteRepository.class);
    private final FactorySupplierDeliveryController controller =
            new FactorySupplierDeliveryController(service, repository, new ObjectMapper());

    @Test
    void keysAndAllNineLegacyMessagesReadInTheCurrentLanguage() {
        var note = seedNote();
        for (String key : List.of("deliveryNote.ocrFailed", "deliveryNote.ocrEmpty", "deliveryNote.ocrUnreadable")) {
            var storedValues = new java.util.ArrayList<String>();
            storedValues.add(key);
            LANGUAGES.forEach(language -> storedValues.add(ErrorMessages.textIn(language, key)));
            for (String stored : storedValues) {
                note.setOcrErrorMessage(stored);
                for (String language : LANGUAGES) {
                    try (var scope = RequestLocaleContext.bind(language)) {
                        assertThat(controller.detail(FACTORY, "note").getData().getOcrErrorMessage())
                                .as("%s in %s", stored, language)
                                .isEqualTo(ErrorMessages.textIn(language, key));
                        assertThat(controller.list(FACTORY, null, 1, 20).getData().getContent().getFirst()
                                .getOcrErrorMessage()).isNull();
                    }
                }
                assertThat(note.getOcrErrorMessage()).isEqualTo(stored);
            }
        }
    }

    @Test
    void uploadUsesTheTranslatedMessageInTheEnvelopeAndDto() {
        var note = seedNote();
        note.setOcrErrorMessage("deliveryNote.ocrFailed");
        when(service.parseAndDraft(eq(FACTORY), eq(7L), any(), eq("image/png"), any(), isNull()))
                .thenReturn(note);
        var photo = new MockMultipartFile("photo", "note.png", "image/png", new byte[] {1});

        try (var scope = RequestLocaleContext.bind("it-IT")) {
            var response = controller.ocrParse(FACTORY, 7L, photo, "2026-11-25", null);
            assertThat(response.getMessage()).isEqualTo(ErrorMessages.text("deliveryNote.ocrFailed"));
            assertThat(response.getData().getOcrErrorMessage()).isEqualTo(response.getMessage());
        }
    }

    @Test
    void legacyOcrProviderAndParserDiagnosticsReadSafelyInEveryLanguage() {
        var note = seedNote();
        note.setOcrConfidence(java.math.BigDecimal.ZERO);
        var legacyMessages = java.util.Map.of(
                "OCR 识别失败: analyzeImage 失败: 无法下载图片", "deliveryNote.ocrFailed",
                "无法从识别结果中提取 JSON, 请手动填写行项", "deliveryNote.ocrUnreadable",
                "解析失败: internal parser diagnostic — 请手动校对行项", "deliveryNote.ocrUnreadable");
        for (var entry : legacyMessages.entrySet()) {
            note.setOcrErrorMessage(entry.getKey());
            for (String language : List.of("zh-CN", "en-US", "it-IT", "zh-CN")) {
                try (var scope = RequestLocaleContext.bind(language)) {
                    var dto = controller.detail(FACTORY, "note").getData();
                    assertThat(dto.getOcrErrorMessage()).isEqualTo(ErrorMessages.text(entry.getValue()));
                    assertThat(dto.getOcrConfidence()).isEqualByComparingTo(java.math.BigDecimal.ZERO);
                    assertThat(dto.getLines()).isEmpty();
                }
            }
            assertThat(note.getOcrErrorMessage()).isEqualTo(entry.getKey());
        }
    }

    @Test
    void unknownLegacyDiagnosticAndNullPassThrough() {
        var note = seedNote();
        try (var scope = RequestLocaleContext.bind("en-US")) {
            for (String stored : Arrays.asList("gold 进价同步失败: test", null)) {
                note.setOcrErrorMessage(stored);
                assertThat(controller.detail(FACTORY, "note").getData().getOcrErrorMessage()).isEqualTo(stored);
            }
        }
    }

    private SupplierDeliveryNote seedNote() {
        var note = new SupplierDeliveryNote();
        when(repository.findByIdAndFactoryId("note", FACTORY)).thenReturn(Optional.of(note));
        when(repository.findByFactoryId(eq(FACTORY), any())).thenReturn(new PageImpl<>(List.of(note)));
        return note;
    }
}
