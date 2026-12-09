package com.cretas.aims.dto.inventory;

import com.cretas.aims.entity.inventory.SalesDeliveryRecord;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class SalesDeliveryResponseCopiesContractTest {
    @Test void shippedOperatorNameSurvivesResponseCopyAndSerialization() throws Exception {
        SalesDeliveryRecord original = new SalesDeliveryRecord();
        original.setShippedByName("操作员甲");
        SalesDeliveryRecord copy = SalesDeliveryResponseCopies.record(original);
        assertThat(copy.getShippedByName()).isEqualTo("操作员甲");
        assertThat(new ObjectMapper().valueToTree(copy).path("shippedByName").asText()).isEqualTo("操作员甲");
    }
}
