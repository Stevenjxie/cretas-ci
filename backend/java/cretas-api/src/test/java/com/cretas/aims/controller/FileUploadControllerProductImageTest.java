package com.cretas.aims.controller;

import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.service.OssService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.mock.web.MockMultipartFile;

import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class FileUploadControllerProductImageTest {

    @Mock OssService ossService;

    @Test
    void validPngReadsMetadataThenUploadsToFactoryProductImagePath() {
        byte[] png = Base64.getDecoder().decode(
                "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAusB9Y9ZQmcAAAAASUVORK5CYII=");
        MockMultipartFile file = new MockMultipartFile("file", "sku.png", "image/png", png);
        String stored = "https://media.example.com/F006/images/product-images/2026/07/16/a.png";
        when(ossService.uploadImage(file, "product-images", "F006")).thenReturn(stored);
        when(ossService.signBusinessRead("F006", stored, "images/product-images")).thenReturn(stored + "?sig=sample");

        var response = new FileUploadController(ossService).uploadProductImage("F006", file);

        assertThat(response.getData().get("url")).contains("/F006/images/product-images/");
        assertThat(response.getData().get("url")).isEqualTo(stored);
        assertThat(response.getData().get("displayUrl")).isEqualTo(stored + "?sig=sample");
        verify(ossService).uploadImage(file, "product-images", "F006");
    }

    @Test
    void spoofedImageContentIsRejectedBeforeOssUpload() {
        MockMultipartFile file = new MockMultipartFile("file", "sku.png", "image/png", "not-png".getBytes());

        assertThatThrownBy(() -> new FileUploadController(ossService).uploadProductImage("F006", file))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("JPEG/PNG");
        verify(ossService, never()).uploadImage(file, "product-images", "F006");
    }

    @Test
    void olderWarehouseAppUploadIsKeptInTheOwnedWastageDirectory() throws Exception {
        String stored = "https://media.example.com/F006/images/wastage-evidence/uploader/42/2026/07/16/proof.jpg";
        when(ossService.uploadImage(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.eq("wastage-evidence/uploader/42"),
                org.mockito.ArgumentMatchers.eq("F006"))).thenReturn(stored);
        when(ossService.signBusinessRead("F006", stored, "images/wastage-evidence/uploader", "videos/yield-evidence/uploader"))
                .thenReturn(stored + "?sig=fresh");
        var mvc = org.springframework.test.web.servlet.setup.MockMvcBuilders
                .standaloneSetup(new FileUploadController(ossService)).build();
        var origin = new MockMultipartFile("file", "wastage_1760000000000.jpg", "image/jpeg", new byte[]{1, 2, 3});
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .multipart("/api/mobile/F006/upload/yield-evidence").file(origin).requestAttr("userId", 42L))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.data.url").value(stored))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.data.displayUrl").value(stored + "?sig=fresh"));
    }
}
