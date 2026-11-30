package com.cretas.aims.controller;

import com.cretas.aims.entity.BatchRelation;
import com.cretas.aims.repository.BatchRelationRepository;
import com.cretas.aims.service.impl.BatchRelationServiceImpl;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * B262 N4: 新建批次关联忽略请求体 id。别厂已有编号与不存在编号必须得到同一个响应 (都新建成功, 落新编号),
 * 否则「批次关联已存在」就是一个跨厂存在性探针。
 */
@DisplayName("B262 N4 batch relation create ignores client-supplied id")
class BatchRelationCreateIgnoresBodyIdTest {

    private final BatchRelationRepository repo = mock(BatchRelationRepository.class);
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        when(repo.existsById("OTHER-FACTORY-ROW")).thenReturn(true);
        when(repo.save(any(BatchRelation.class))).thenAnswer(inv -> inv.getArgument(0));
        mvc = MockMvcBuilders.standaloneSetup(
                new BatchRelationController(new BatchRelationServiceImpl(repo))).build();
    }

    private MvcResult create(String id) throws Exception {
        return mvc.perform(post("/api/mobile/F_A/batch-relations")
                .requestAttr("userId", 9L)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"id\":\"" + id + "\",\"productionBatchId\":1,\"materialBatchId\":\"MB-1\"}"))
                .andReturn();
    }

    @Test
    @DisplayName("existing foreign id and unknown id answer identically and never overwrite the given id")
    void foreignAndUnknownIdsAreIndistinguishable() throws Exception {
        MvcResult foreign = create("OTHER-FACTORY-ROW");
        MvcResult unknown = create("NO-SUCH-ROW");
        // 性质 (不是字面): 已存在编号与不存在编号, 响应的 HTTP 状态 / success / code / message 逐字段相同
        String foreignBody = foreign.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        String unknownBody = unknown.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        System.out.println("N4 foreign=" + foreign.getResponse().getStatus() + " " + foreignBody);
        System.out.println("N4 unknown=" + unknown.getResponse().getStatus() + " " + unknownBody);
        assertEquals(unknown.getResponse().getStatus(), foreign.getResponse().getStatus(), "HTTP status differs");
        com.fasterxml.jackson.databind.ObjectMapper json = new com.fasterxml.jackson.databind.ObjectMapper();
        com.fasterxml.jackson.databind.JsonNode f = foreignBody.isEmpty() ? json.nullNode() : json.readTree(foreignBody);
        com.fasterxml.jackson.databind.JsonNode u = unknownBody.isEmpty() ? json.nullNode() : json.readTree(unknownBody);
        for (String field : new String[]{"success", "code", "message"}) {
            assertEquals(u.path(field).toString(), f.path(field).toString(), field + " differs");
        }
        assertTrue(f.path("success").asBoolean(false), foreignBody); // 阳性对照: 比的是真实成功响应, 不是两个空体
        assertEquals(200, foreign.getResponse().getStatus(), foreignBody);

        ArgumentCaptor<BatchRelation> saved = ArgumentCaptor.forClass(BatchRelation.class);
        verify(repo, times(2)).save(saved.capture());
        for (BatchRelation row : saved.getAllValues()) {
            assertNotEquals("OTHER-FACTORY-ROW", row.getId());
            assertNotEquals("NO-SUCH-ROW", row.getId());
            assertEquals("F_A", row.getFactoryId());
        }
        verify(repo, never()).existsById(anyString());
    }

    @Test
    @DisplayName("negative control: same-factory duplicate pair is still rejected")
    void duplicatePairStillRejected() throws Exception {
        when(repo.existsByFactoryIdAndProductionBatchIdAndMaterialBatchIdAndDeletedAtIsNull("F_A", 1L, "MB-1"))
                .thenReturn(true);
        MvcResult dup = create("");
        assertEquals(400, dup.getResponse().getStatus());
        verify(repo, never()).save(any(BatchRelation.class));
    }
}
