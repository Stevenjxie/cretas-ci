package com.cretas.aims.service.factorydata;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.HexFormat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * B541: a redacted column guarded by exactly {@code col IS NULL OR col ~ '^[0-9a-f]{64}$'} gets a
 * package-keyed 64-hex marker; every other CHECK shape stays refused by the shared decision.
 */
class FactoryDataRedactionHex64ContractTest {

    static final String COLUMN = "push_token_sha256";
    /** pg_get_constraintdef text of V20261115_51 ck_fei_token_hex (PostgreSQL 17). */
    static final String REAL_DEF =
            "CHECK (((push_token_sha256 IS NULL) OR ((push_token_sha256)::text ~ '^[0-9a-f]{64}$'::text)))";
    static final String SOURCE = "0f".repeat(32);

    @Test
    void realConstraintShapeOnVarchar64IsAccepted() {
        assertThat(FactoryDataRedaction.isHex64DigestCheck(COLUMN, REAL_DEF, "character varying", 64)).isTrue();
        assertThat(FactoryDataRedaction.isHex64DigestCheck(COLUMN, REAL_DEF, "character varying", 255L)).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            // regex shape mutated
            "CHECK (((push_token_sha256 IS NULL) OR ((push_token_sha256)::text ~ '^[0-9a-f]{32}$'::text)))",
            "CHECK (((push_token_sha256 IS NULL) OR ((push_token_sha256)::text ~ '^[0-9a-fA-F]{64}$'::text)))",
            "CHECK (((push_token_sha256 IS NULL) OR ((push_token_sha256)::text ~ '[0-9a-f]{64}'::text)))",
            // extra condition
            "CHECK ((((push_token_sha256 IS NULL) OR ((push_token_sha256)::text ~ '^[0-9a-f]{64}$'::text)) AND (length((push_token_sha256)::text) < 70)))",
            "CHECK (((push_token_sha256 IS NULL) OR ((push_token_sha256)::text ~ '^[0-9a-f]{64}$'::text) OR (status = 'X'::text)))",
            // not nullable-or, NOT VALID, or a different column
            "CHECK (((push_token_sha256)::text ~ '^[0-9a-f]{64}$'::text))",
            "CHECK (((push_token_sha256 IS NULL) OR ((push_token_sha256)::text ~ '^[0-9a-f]{64}$'::text))) NOT VALID",
            "CHECK (((other_sha256 IS NULL) OR ((other_sha256)::text ~ '^[0-9a-f]{64}$'::text)))",
            // unrelated CHECK on the sensitive column
            "CHECK ((length((push_token_sha256)::text) = 64))",
    })
    void anyOtherCheckShapeIsRefused(String definition) {
        assertThat(FactoryDataRedaction.isHex64DigestCheck(COLUMN, definition, "character varying", 64)).isFalse();
    }

    @Test
    void columnTypeAndWidthMustAllowTheMarker() {
        assertThat(FactoryDataRedaction.isHex64DigestCheck(COLUMN, REAL_DEF, "character varying", 63)).isFalse();
        assertThat(FactoryDataRedaction.isHex64DigestCheck(COLUMN, REAL_DEF, "character varying", null)).isFalse();
        assertThat(FactoryDataRedaction.isHex64DigestCheck(COLUMN, REAL_DEF, "text", null)).isFalse();
        assertThat(FactoryDataRedaction.isHex64DigestCheck(COLUMN, REAL_DEF, "character", 64)).isFalse();
        assertThat(FactoryDataRedaction.isHex64DigestCheck("Push_Token", REAL_DEF, "character varying", 64)).isFalse();
    }

    @Test
    void hex64MarkerMatchesTheCheckAndIsNeverTheSourceValue() {
        byte[] key = FactoryDataRedaction.newKey();
        String marker = FactoryDataRedaction.value("factory_external_integrations", COLUMN, SOURCE, key, 64, true);
        assertThat(marker).matches(FactoryDataRedaction.HEX64).matches("^[0-9a-f]{64}$")
                .isNotEqualTo(SOURCE).doesNotContain(SOURCE.substring(0, 16));
        assertThat(FactoryDataRedaction.value("factory_external_integrations", COLUMN, SOURCE, key, 64, true))
                .as("stable within one package").isEqualTo(marker);
        assertThat(FactoryDataRedaction.value("factory_external_integrations", COLUMN, "1a".repeat(32), key, 64, true))
                .as("distinct sources keep the partial UNIQUE index satisfiable").isNotEqualTo(marker);
        assertThat(FactoryDataRedaction.value("factory_external_integrations", COLUMN, SOURCE,
                FactoryDataRedaction.newKey(), 64, true)).as("package-keyed").isNotEqualTo(marker);
        // The default marker (r + 32 hex) cannot satisfy the CHECK; that is why the gate used to refuse.
        assertThat(FactoryDataRedaction.value("factory_external_integrations", COLUMN, SOURCE, key, 64, false))
                .matches("r[0-9a-f]{32}").doesNotMatch(FactoryDataRedaction.HEX64);
        HexFormat.of().parseHex(marker);
    }

    @Test
    void hex64MarkerRefusesNarrowColumns() {
        assertThatThrownBy(() -> FactoryDataRedaction.hex64Value("t", COLUMN, SOURCE, FactoryDataRedaction.newKey(), 63))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("hex-64");
        assertThat(FactoryDataRedaction.hex64Value("t", COLUMN, null, FactoryDataRedaction.newKey(), 64)).isNull();
    }
}
