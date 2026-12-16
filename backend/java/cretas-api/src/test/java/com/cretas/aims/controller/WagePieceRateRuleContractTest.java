package com.cretas.aims.controller;

import com.cretas.aims.entity.PieceRateRule;
import com.cretas.aims.exception.GlobalExceptionHandler;
import com.cretas.aims.i18n.RequestLocaleContext;
import com.cretas.aims.repository.PieceRateRuleRepository;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.Optional;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class WagePieceRateRuleContractTest {
    @ParameterizedTest
    @CsvSource({
            "zh-CN,找不到这条计件规则。,请刷新计件规则列表，重新选择规则。",
            "en-US,Piece-rate rule not found.,Refresh the list and select a piece-rate rule again.",
            "it-IT,Regola di retribuzione a cottimo non trovata.,Aggiorna l’elenco e seleziona di nuovo una regola."
    })
    void unavailableRulesHaveTheSameLocalizedResponse(String language, String message, String hint) throws Exception {
        var repository = mock(PieceRateRuleRepository.class);
        var rule = PieceRateRule.builder().id(7L).factoryId("F006").build();
        when(repository.findById(7L)).thenReturn(Optional.of(rule));
        doAnswer(call -> { rule.softDelete(); return null; }).when(repository).delete(rule);
        var mvc = MockMvcBuilders.standaloneSetup(new WageController(null, repository, null, null, null))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
        String url = "/api/mobile/{factory}/wage/piece-rate-rules/{id}";
        try (var ignored = RequestLocaleContext.bind(language)) {
            mvc.perform(get(url, "F006", 7)).andExpect(status().isOk()).andExpect(jsonPath("$.data.id").value(7));
            mvc.perform(get(url, "F007", 7)).andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.message").value(message)).andExpect(jsonPath("$.actionHint").value(hint));
            mvc.perform(delete(url, "F006", 7)).andExpect(status().isOk());
            // Even a stale entity must not be exposed or edited.
            mvc.perform(get(url, "F006", 7)).andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.message").value(message)).andExpect(jsonPath("$.actionHint").value(hint));
            mvc.perform(put(url, "F006", 7).contentType("application/json").content("{}"))
                    .andExpect(status().isNotFound());
            mvc.perform(delete(url, "F006", 7)).andExpect(status().isNotFound());
            verify(repository, times(1)).delete(rule);
            // Normal Hibernate @Where lookup after soft deletion.
            when(repository.findById(7L)).thenReturn(Optional.empty());
            mvc.perform(get(url, "F006", 7)).andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.message").value(message)).andExpect(jsonPath("$.actionHint").value(hint));
        }
    }
}
