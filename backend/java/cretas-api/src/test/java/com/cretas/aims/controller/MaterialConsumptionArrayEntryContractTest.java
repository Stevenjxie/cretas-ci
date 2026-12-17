package com.cretas.aims.controller;

import com.cretas.aims.config.PermissionInterceptor;
import com.cretas.aims.dto.user.UserDTO;
import com.cretas.aims.entity.User;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.service.MobileService;
import com.cretas.aims.service.PermissionService;
import com.cretas.aims.service.ProcessingService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class MaterialConsumptionArrayEntryContractTest {
    private static final String PATH = "/api/mobile/F006/processing/batches/42/material-consumption";
    private static final String ITEM = "{\"materialBatchId\":\"LOT-2\",\"quantity\":2.5}";
    private final ProcessingService processing = mock(ProcessingService.class);
    private final PermissionService permissions = mock(PermissionService.class);
    private final User operator = new User();
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        operator.setId(14L);
        operator.setFactoryId("F006");
        operator.setRoleCode("operator");
        operator.setIsActive(true);
        UserRepository users = mock(UserRepository.class);
        when(users.findById(14L)).thenReturn(Optional.of(operator));
        MobileService mobile = mock(MobileService.class);
        UserDTO recorder = mock(UserDTO.class);
        when(recorder.getId()).thenReturn(14L);
        when(mobile.getUserFromToken("issue-test")).thenReturn(recorder);

        ProcessingController controller = new ProcessingController(processing, mobile,
                null, null, null, null, null, null);
        mvc = MockMvcBuilders.standaloneSetup(controller)
                .addInterceptors(new PermissionInterceptor(permissions, users, new ObjectMapper()))
                .build();
    }

    private ResultActions submit(String body) throws Exception {
        return mvc.perform(post(PATH).requestAttr("userId", 14L)
                .header("Authorization", "Bearer issue-test")
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }

    @Test
    void arrayReachesServiceWithSelectedLotAndRecorder() throws Exception {
        when(permissions.hasAnyPermission(operator, "production:read_write")).thenReturn(true);
        submit("[" + ITEM + "]").andExpect(status().isOk());
        verify(processing).recordMaterialConsumption("F006", "42",
                List.of(Map.of("materialBatchId", "LOT-2", "quantity", 2.5)), 14L);
        verifyNoMoreInteractions(processing);
    }

    @Test
    void singleObjectIsRejectedBeforeService() throws Exception {
        when(permissions.hasAnyPermission(operator, "production:read_write")).thenReturn(true);
        submit(ITEM).andExpect(status().isBadRequest());
        verifyNoInteractions(processing);
    }

    @Test
    void arrayWithoutProductionWriteIsForbidden() throws Exception {
        submit("[" + ITEM + "]").andExpect(status().isForbidden());
        verify(permissions).hasAnyPermission(operator, "production:read_write");
        verifyNoInteractions(processing);
    }

    @Test
    void keyedReplayWithoutProductionWriteIsForbiddenBeforeService() throws Exception {
        mvc.perform(post(PATH).requestAttr("userId", 14L)
                .header("Authorization", "Bearer issue-test")
                .header("Idempotency-Key", "existing-key")
                .contentType(MediaType.APPLICATION_JSON).content("[" + ITEM + "]"))
                .andExpect(status().isForbidden());
        verifyNoInteractions(processing);
    }
}
