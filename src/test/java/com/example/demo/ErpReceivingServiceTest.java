package com.example.demo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import com.example.demo.repository.ErpReceiptLogRepository;
import com.example.demo.service.ErpReceivingService;
import com.example.demo.service.ErpReceivingService.VoucherLine;
import com.example.demo.service.ErpReceivingService.VoucherRequest;
import com.example.demo.service.ErpReceivingWriter;

/**
 * 입고 전표 계산/검증 단위 테스트.
 * ERP 에 실제로 쓰는 경로는 ErpReceivingWriter 라, 여기서는 "무엇을 넘기는지"까지만 본다.
 */
class ErpReceivingServiceTest {

    private JdbcTemplate erp;
    private ErpReceiptLogRepository repository;
    private ErpReceivingWriter writer;
    private ErpReceivingService service;

    @BeforeEach
    void setUp() {
        erp = mock(JdbcTemplate.class);
        repository = mock(ErpReceiptLogRepository.class);
        writer = mock(ErpReceivingWriter.class);
        service = new ErpReceivingService(erp, repository, writer);
        ReflectionTestUtils.setField(service, "writeEnabled", true);
        ReflectionTestUtils.setField(service, "dateWindowDays", 7);
        when(writer.stockMode()).thenReturn("NONE");

        // 품목/거래처 조회와 전표번호 채번은 ERP 조회라 전부 스텁으로 대신한다.
        when(erp.queryForList(anyString(), any(Object[].class)))
                .thenReturn(List.of(Map.of("CODE", 375, "ITEM", "국산볼밸브황동", "GYU", " 15A", "JEGO", 270)));
        when(erp.queryForObject(anyString(), eq(Integer.class), any(Object[].class))).thenReturn(1);
        when(erp.queryForObject(anyString(), eq(String.class), any(Object[].class))).thenReturn("원우배관");
    }

    private VoucherRequest request(List<VoucherLine> lines) {
        return new VoucherRequest("req-1", LocalDate.now().toString(), 930, "메모", lines);
    }

    @Test
    void editsSaleOnlyForMatchingVersionAndRecalculatesVat() {
        String date = LocalDate.now(java.time.ZoneId.of("Asia/Seoul"))
                .format(java.time.format.DateTimeFormatter.ofPattern("yy.MM.dd"));
        Map<String,Object> line = Map.of("lineId", 61L, "itemCode", 375, "ea", 2, "price", 100,
                "gum", 200, "vat", 20, "amountLock", "", "remark", "");
        when(erp.queryForList(anyString(), eq(date), eq(2), eq(100))).thenReturn(List.of(line));
        when(erp.update(anyString(), any(Object[].class))).thenReturn(1);
        var changes = List.of(new ErpReceivingService.SaleChange(61, 3L, 151L, "예약"));
        var stale = new ErpReceivingService.SaleEdit(date, 2, 100, "stale", changes, null, null);
        assertThrows(IllegalStateException.class, () -> service.editSale(stale, "admin"));
        verify(erp, never()).update(anyString(), any(Object[].class));

        String version = (String) service.erpHistoryDetail(date, 2, 100, 3).get("version");
        var edit = new ErpReceivingService.SaleEdit(date, 2, 100, version, changes, null, null);
        service.editSale(edit, "admin");
        verify(erp).update(anyString(), eq("예약"), eq(3L), eq(151L), eq(453L), eq(45L),
                eq(61L), eq(date), eq(2), eq(100));
        ReflectionTestUtils.setField(service, "writeEnabled", false);
        assertThrows(IllegalStateException.class, () -> service.editSale(edit, "admin"));
    }

    @Test
    void salesDetailIncludesReturnsAndVat() {
        when(erp.queryForList(anyString(), eq("26.12.15"), eq(2), eq(100)))
                .thenReturn(List.of(Map.of("gum", 174000, "vat", 17400),
                        Map.of("gum", -10000, "vat", -1000)));
        var detail = service.erpHistoryDetail("26.12.15", 2, 100, 3);
        assertEquals(164000L, detail.get("totalAmount"));
        assertEquals(16400L, detail.get("totalVat"));
        assertEquals(2, ((List<?>) detail.get("lines")).size());
    }

    @Test
    void salesHistoryDoesNotLinkReceiptCancellation() {
        var row = new java.util.HashMap<String, Object>(Map.of("erpDate", "26.12.15", "tag", "internal"));
        when(erp.queryForList(anyString(), any(Object[].class)))
                .thenReturn(new java.util.ArrayList<>(List.of(row)));
        var rows = service.erpHistory("2026-12-15", "2026-12-15", "", 3);
        assertEquals(1, rows.size());
        assertTrue(!rows.get(0).containsKey("tag") && !rows.get(0).containsKey("localLogId"));
        org.mockito.Mockito.verifyNoInteractions(repository);
    }

    @Test
    void 미리보기는_공급가와_부가세와_라인번호를_계산한다() {
        Map<String, Object> preview = service.preview(request(List.of(
                new VoucherLine(375, 10, 3600, null),
                new VoucherLine(377, 5, 5376, null))));

        assertEquals(62880L, preview.get("totalAmount"));
        assertEquals(6288L, preview.get("totalVat")); // 라인별 GUM/10 의 합
        assertEquals("KIOSK-IN-req-1", preview.get("tag"));
        assertEquals("IL" + LocalDate.now().format(java.time.format.DateTimeFormatter.ofPattern("yy")),
                preview.get("ilTable"));

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> lines = (List<Map<String, Object>>) preview.get("lines");
        assertEquals(List.of(1, 2), lines.stream().map(l -> l.get("editNo")).toList());
        assertEquals(36000L, lines.get(0).get("gum"));
        assertEquals(3600L, lines.get(0).get("vat"));
    }

    @Test
    void 미리보기는_ERP_에_쓰지_않는다() {
        service.preview(request(List.of(new VoucherLine(375, 1, 100, null))));
        verify(writer, never()).insertVoucher(anyString(), anyString(), anyString(), anyString(),
                anyString(), anyString(), any(), anyString());
    }

    @Test
    void 수량이_0이면_거부한다() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> service.preview(request(List.of(new VoucherLine(375, 0, 100, null)))));
        assertTrue(e.getMessage().contains("수량"));
    }

    @Test
    void 품목이_비면_거부한다() {
        assertThrows(IllegalArgumentException.class, () -> service.preview(request(List.of())));
    }

    @Test
    void 요청_식별자가_없으면_거부한다() {
        assertThrows(IllegalArgumentException.class, () -> service.preview(
                new VoucherRequest("  ", LocalDate.now().toString(), 930, "", List.of(new VoucherLine(375, 1, 100, null)))));
    }

    @Test
    void 월마감_보호를_위해_오래된_일자는_거부한다() {
        VoucherRequest old = new VoucherRequest("req-1", LocalDate.now().minusDays(30).toString(), 930, "",
                List.of(new VoucherLine(375, 1, 100, null)));
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> service.preview(old));
        assertTrue(e.getMessage().contains("입고일자"));
    }

    @Test
    void 쓰기가_꺼져_있으면_저장을_거부한다() {
        ReflectionTestUtils.setField(service, "writeEnabled", false);
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> service.createVoucher(request(List.of(new VoucherLine(375, 1, 100, null))), "admin"));
        assertTrue(e.getMessage().contains("읽기 전용"));
    }

    @Test
    void 품목검색과_발주추천도_재고조회와_같은_ERP_현재고_계산쿼리를_쓴다() {
        service.stockList();
        service.searchItems("볼밸브");
        service.reorderSuggestions();

        org.mockito.ArgumentCaptor<String> sqlCaptor = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(erp, org.mockito.Mockito.atLeastOnce()).queryForList(sqlCaptor.capture());
        List<String> noArgQueries = sqlCaptor.getAllValues();
        assertTrue(noArgQueries.stream().anyMatch(sql ->
                sql.contains("ORDER BY ITEM, GYU") && sql.contains("current_stock") && sql.contains("COALESCE(s.quantity, 0) AS JEGO")));
        assertTrue(noArgQueries.stream().anyMatch(sql ->
                !sql.contains("ORDER BY ITEM, GYU") && sql.contains("current_stock") && sql.contains("COALESCE(s.quantity, 0) AS JEGO")));

        org.mockito.ArgumentCaptor<String> searchCaptor = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(erp, org.mockito.Mockito.atLeastOnce()).queryForList(searchCaptor.capture(), any(Object[].class));
        assertTrue(searchCaptor.getAllValues().stream().anyMatch(sql ->
                sql.contains("TOP 50") && sql.contains("current_stock") && sql.contains("COALESCE(s.quantity, 0) AS JEGO")));
    }
}
