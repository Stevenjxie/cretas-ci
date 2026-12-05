package com.cretas.aims.service.intent.flywheel;

import com.cretas.aims.entity.intent.IntentFlywheelTurn;
import org.junit.jupiter.api.Test;
import java.util.List;
import static org.assertj.core.api.Assertions.assertThat;

class FlywheelReactionRulesContractTest {
    @Test
    void sameIntentReplacementIsSkipped() {
        assertThat(FlywheelReactionRules.judge(card("A"), List.of(), card("A")).reaction())
                .isEqualTo(IntentFlywheelTurn.Reaction.CONFIRM_SKIPPED);
    }

    @Test
    void differentIntentCardLeavesPreviousUnjudged() {
        assertThat(FlywheelReactionRules.judge(card("A"), List.of(), card("B"))).isNull();
    }

    private IntentFlywheelTurn card(String intent) {
        var row = new IntentFlywheelTurn();
        row.setFinalStatus("WRITE_CONFIRM_REQUIRED");
        row.setResponseIntentCode(intent);
        return row;
    }
}
