package com.cretas.aims.i18n;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class AiOutputGlossaryContractTest {
    @Test
    void javaAndPythonRejectExactlyTheSameAliases() throws Exception {
        var glossary = new ObjectMapper().readTree(Path.of("../../python/common/ai_output_glossary.json").toFile());
        var aliases = new HashMap<String, Set<String>>();
        glossary.forEach(term -> term.path("disallowed").fields().forEachRemaining(locale ->
                locale.getValue().forEach(alias -> aliases.computeIfAbsent(locale.getKey(), key -> new HashSet<>())
                        .add(alias.asText()))));
        assertThat(AiOutputLanguage.DISALLOWED_TERMS).isEqualTo(aliases);
        assertThat(AiOutputLanguage.valid("Il tasso di rendimento della produzione è del 49,0%.", "it-IT")).isFalse();
        assertThat(AiOutputLanguage.valid("La resa di produzione è del 49,0%.", "it-IT")).isTrue();
    }
}
