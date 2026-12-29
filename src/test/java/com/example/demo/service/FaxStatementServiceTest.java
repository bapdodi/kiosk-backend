package com.example.demo.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.ByteArrayInputStream;
import java.net.ConnectException;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.web.client.ResourceAccessException;

import com.example.demo.entity.FaxMessage;
import com.example.demo.repository.FaxMessageRepository;
import com.fasterxml.jackson.databind.ObjectMapper;

class FaxStatementServiceTest {

    private final ObjectMapper json = new ObjectMapper();
    private final FaxMessageRepository repo = mock(FaxMessageRepository.class);
    private final FaxService faxes = mock(FaxService.class);
    private final StatementQwen qwen = mock(StatementQwen.class);
    private final FaxStatementService svc = new FaxStatementService(repo, faxes, qwen, json);
    private final StatementQwen real = new StatementQwen(json, "http://x", "", "", "m");
    private final FaxMessage fax = new FaxMessage();

    @BeforeEach
    void setUp() {
        fax.setId(7L);
        when(repo.findFirstByStatementKindIsNullAndStatementAttemptsLessThanOrderByStatementAttemptsAscReceivedAtDescIdDesc(anyInt()))
                .thenReturn(Optional.of(fax));
        when(repo.findById(7L)).thenReturn(Optional.of(fax));
        when(faxes.openFile(7L)).thenReturn(new FaxService.FaxStream(fax, new ByteArrayInputStream(new byte[] {1}), 1, MediaType.APPLICATION_PDF));
    }

    @Test
    void onlyStatementPagesBecomeDraftMaterial() throws Exception {
        // 표지 + 명세표 + 월 내역서가 한 팩스로 오면 명세표 쪽만 남는다(내역서를 넣으면 재고가 두 번 잡힌다).
        StatementQwen.Reading r = real.combine(List.of(
                json.readTree("{\"pages\":[{\"kind\":\"other\",\"rows\":[]}]}"),
                json.readTree("{\"pages\":[{\"kind\":\"statement\",\"date\":\"2026-12-24\",\"rows\":[{\"name\":\"GP 소켓\",\"qty\":400,\"price\":785,\"amount\":314000}]}]}"),
                json.readTree("{\"pages\":[{\"kind\":\"ledger\",\"rows\":[{\"name\":\"소켓\",\"qty\":1,\"price\":1,\"amount\":1}]}]}")));
        assertEquals("statement", r.kind());
        fax.setStatementKind(r.kind());
        fax.setStatementJson(r.pages());
        List<Map<String, Object>> pages = svc.pages(7L);
        assertEquals(1, pages.size());
        assertEquals(314000L, pages.get(0).get("sumAmount"));
    }

    @Test
    void ledgerAndOtherAreNotOfferedAsDraft() throws Exception {
        assertEquals("ledger", real.combine(List.of(json.readTree("{\"pages\":[{\"kind\":\"ledger\"}]}"))).kind());
        assertEquals("other", real.combine(List.of(json.readTree("{\"pages\":[{\"kind\":\"other\"}]}"))).kind());
        fax.setStatementKind("ledger");
        assertThrows(IllegalArgumentException.class, () -> svc.pages(7L));
        assertThrows(IllegalStateException.class, () -> real.combine(List.of(json.readTree("{}"))));
    }

    @Test
    void pdfPageBecomesPngAndMissingPageIsNull() throws Exception {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        try (var doc = new org.apache.pdfbox.pdmodel.PDDocument()) {
            doc.addPage(new org.apache.pdfbox.pdmodel.PDPage());
            doc.save(out);
        }
        assertEquals((byte) 'P', StatementQwen.pagePng(out.toByteArray(), 0)[1]);
        org.junit.jupiter.api.Assertions.assertNull(StatementQwen.pagePng(out.toByteArray(), 1));
        org.junit.jupiter.api.Assertions.assertNull(StatementQwen.pagePng(out.toByteArray(), -1));
    }

    @Test
    void answerMayBeFenced() {
        assertEquals("{\"a\":{}}", StatementQwen.jsonOnly("```json\n{\"a\":{}}\n```"));
        assertThrows(IllegalStateException.class, () -> StatementQwen.jsonOnly("모르겠습니다"));
    }

    @Test
    void readingIsSaved() throws Exception {
        when(qwen.read(any())).thenReturn(new StatementQwen.Reading("other", "{\"pages\":[]}"));
        svc.readNext();
        verify(repo).saveReading(7L, "other", "{\"pages\":[]}");
    }

    @Test
    void macBeingOffDoesNotUseUpAttemptsButABadAnswerDoes() throws Exception {
        when(qwen.read(any())).thenThrow(new ResourceAccessException("x", new ConnectException("refused")));
        svc.readNext();
        verify(repo, never()).addAttempt(any());

        FaxService.FaxStream again = new FaxService.FaxStream(fax, new ByteArrayInputStream(new byte[] {1}), 1, MediaType.APPLICATION_PDF);
        when(faxes.openFile(7L)).thenReturn(again);
        org.mockito.Mockito.reset(qwen);
        when(qwen.read(any())).thenThrow(new IllegalStateException("끊김"));
        svc.readNext();
        verify(repo).addAttempt(7L);
        verify(repo, never()).saveReading(any(), any(), any());
    }
}
