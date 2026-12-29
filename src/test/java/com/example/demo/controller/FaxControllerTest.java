package com.example.demo.controller;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.ByteArrayInputStream;
import java.time.LocalDateTime;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import com.example.demo.config.SecurityConfig;
import com.example.demo.entity.FaxMessage;
import com.example.demo.service.CustomUserDetailsService;
import com.example.demo.service.FaxService;
import com.example.demo.service.FaxService.FaxStream;
import com.example.demo.service.FaxStatementService;

@WebMvcTest(FaxController.class)
@Import(SecurityConfig.class)
@TestPropertySource(properties = "fax.ingest-token=test-fax-secret")
class FaxControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @MockBean
    private FaxService faxService;

    @MockBean
    private FaxStatementService faxStatementService;

    @MockBean
    private CustomUserDetailsService customUserDetailsService;

    private final MockMultipartFile pdf =
            new MockMultipartFile("file", "20261228-1517.pdf", "application/pdf", "%PDF-1.4".getBytes());

    @Test
    @DisplayName("비로그인 사용자는 관리자 팩스 목록을 조회할 수 없다")
    void anonymousCannotListFaxes() throws Exception {
        mockMvc.perform(get("/api/faxes/admin"))
                .andExpect(status().isForbidden());

        verify(faxService, never()).listAll();

        mockMvc.perform(get("/api/faxes/admin/1/pages/0"))
                .andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("관리자는 팩스 목록을 조회할 수 있다")
    @WithMockUser(roles = "ADMIN")
    void adminCanListFaxes() throws Exception {
        FaxMessage msg = sampleFax();
        given(faxService.listAll()).willReturn(List.of(msg));

        mockMvc.perform(get("/api/faxes/admin"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].filename").value("20261228-1517.pdf"))
                .andExpect(jsonPath("$[0].fromNumber").value("0319161610"));
    }

    @Test
    @DisplayName("잘못된 토큰으로 팩스 등록 시 403 반환")
    void ingestRejectsWrongToken() throws Exception {
        mockMvc.perform(multipart("/api/faxes/ingest").file(pdf).header("X-Fax-Token", "wrong"))
                .andExpect(status().isForbidden());

        verify(faxService, never()).ingest(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("유효한 토큰으로 팩스를 등록할 수 있다")
    void ingestAcceptsValidToken() throws Exception {
        given(faxService.ingest(any(), eq("0319161610"), any(), any(), eq(1), any(), any()))
                .willReturn(sampleFax());

        mockMvc.perform(multipart("/api/faxes/ingest")
                        .file(pdf)
                        .param("fromNumber", "0319161610")
                        .param("pages", "1")
                        .header("X-Fax-Token", "test-fax-secret"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.filename").value("20261228-1517.pdf"));
    }

    @Test
    @DisplayName("관리자는 PDF 를 inline 으로 미리보기 하거나 attachment 로 내려받을 수 있다")
    @WithMockUser(roles = "ADMIN")
    void adminCanPreviewAndDownloadPdf() throws Exception {
        FaxMessage msg = sampleFax();
        byte[] bytes = "%PDF-1.4".getBytes();
        given(faxService.openFile(1L)).willReturn(
                new FaxStream(msg, new ByteArrayInputStream(bytes), bytes.length, MediaType.APPLICATION_PDF));

        mockMvc.perform(get("/api/faxes/admin/1/file"))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Type", "application/pdf"))
                .andExpect(header().string("X-Frame-Options", "SAMEORIGIN"))
                .andExpect(header().string("Content-Disposition", org.hamcrest.Matchers.startsWith("inline;")));

        given(faxService.openFile(1L)).willReturn(
                new FaxStream(msg, new ByteArrayInputStream(bytes), bytes.length, MediaType.APPLICATION_PDF));

        mockMvc.perform(get("/api/faxes/admin/1/file").param("download", "true"))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Disposition", org.hamcrest.Matchers.startsWith("attachment;")));
    }

    @Test
    @DisplayName("관리자는 팩스를 삭제할 수 있다")
    @WithMockUser(roles = "ADMIN")
    void adminCanDeleteFax() throws Exception {
        mockMvc.perform(delete("/api/faxes/admin/1"))
                .andExpect(status().isNoContent());

        verify(faxService).delete(1L);
    }

    private FaxMessage sampleFax() {
        FaxMessage msg = new FaxMessage();
        msg.setId(1L);
        msg.setFilename("20261228-1517.pdf");
        msg.setObjectKey("faxes/20261228-1517.pdf");
        msg.setContentType("application/pdf");
        msg.setSizeBytes(36766L);
        msg.setFromNumber("0319161610");
        msg.setContactName("031-916-1610");
        msg.setFaxDate("2026-12-28 14:13:42");
        msg.setPages(1);
        msg.setReceivedAt(LocalDateTime.of(2026, 12, 28, 14, 13, 42));
        return msg;
    }
}
