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

    @Test
    void 최근거래는_올해와_작년_원장을_합쳐_건수상한을_적용해_조회한다() {
        LocalDate today = LocalDate.now(java.time.ZoneId.of("Asia/Seoul"));
        String thisYearTable = "IL" + String.format("%02d", today.getYear() % 100);
        String lastYearTable = "IL" + String.format("%02d", (today.getYear() - 1) % 100);

        service.recentTransactions(5062, 50);
        service.recentTransactions(5062, 999);
        service.recentTransactions(5062, 0);

        org.mockito.ArgumentCaptor<String> sqlCaptor = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(erp, org.mockito.Mockito.times(3)).queryForList(sqlCaptor.capture(), eq(5062), eq(5062));
        List<String> queries = sqlCaptor.getAllValues();

        assertTrue(queries.get(0).contains("TOP (50)")
                && queries.get(0).contains("[" + thisYearTable + "]")
                && queries.get(0).contains("[" + lastYearTable + "]")
                && queries.get(0).contains("UNION ALL")
                && queries.get(0).contains("AS BIGO"));
        assertTrue(queries.get(1).contains("TOP (200)"));
        assertTrue(queries.get(2).contains("TOP (1)"));

        when(erp.queryForObject(anyString(), eq(Integer.class), any(Object[].class))).thenReturn(0);
        assertEquals(List.of(), service.recentTransactions(5062, 50));
    }

    @Test
    void 통합삭제는_허용기간내_발주와_매입을_삭제하고_로컬로그를_취소상태로_바꾼다() {
        String todayErp = LocalDate.now(java.time.ZoneId.of("Asia/Seoul"))
                .format(java.time.format.DateTimeFormatter.ofPattern("yy.MM.dd"));
        String ilTable = "IL" + todayErp.substring(0, 2);
        var logRow = new com.example.demo.entity.ErpReceiptLog();
        logRow.setVoucherNo(40);
        logRow.setVendorCode("792");
        logRow.setStatus("CREATED");
        when(repository.findByErpDateBetweenOrderByCreatedAtDesc(todayErp, todayErp))
                .thenReturn(List.of(logRow));
        when(writer.deleteErpVoucher(ilTable, todayErp, 40, 792, 4, 2, new java.math.BigDecimal("24000"), "admin"))
                .thenReturn(2);

        var req = new ErpReceivingService.VoucherDeleteRequest(
                todayErp, 40, 792, 4, 2, new java.math.BigDecimal("24000"));
        var res = service.deleteErpVoucher(req, "admin");

        assertEquals(true, res.get("cancelled"));
        assertEquals(2, res.get("deleted"));
        assertEquals("CANCELLED", logRow.getStatus());
        verify(repository).save(logRow);

        // KIND=3 거부
        assertThrows(IllegalArgumentException.class, () -> service.deleteErpVoucher(
                new ErpReceivingService.VoucherDeleteRequest(todayErp, 40, 792, 3, 2, new java.math.BigDecimal("24000")),
                "admin"));

        // 기간 밖 날짜 거부
        String oldDate = LocalDate.now(java.time.ZoneId.of("Asia/Seoul")).minusDays(30)
                .format(java.time.format.DateTimeFormatter.ofPattern("yy.MM.dd"));
        assertThrows(IllegalArgumentException.class, () -> service.deleteErpVoucher(
                new ErpReceivingService.VoucherDeleteRequest(oldDate, 40, 792, 13, 1, new java.math.BigDecimal("1000")),
                "admin"));

        // 읽기 전용 거부
        ReflectionTestUtils.setField(service, "writeEnabled", false);
        assertThrows(IllegalStateException.class, () -> service.deleteErpVoucher(req, "admin"));
    }

    @Test
    void 발주와_매입_조회및상세는_허용기간에_따라_cancellable을_내려준다() {
        LocalDate today = LocalDate.now(java.time.ZoneId.of("Asia/Seoul"));
        String todayErp = today.format(java.time.format.DateTimeFormatter.ofPattern("yy.MM.dd"));
        String oldErp = today.minusDays(30).format(java.time.format.DateTimeFormatter.ofPattern("yy.MM.dd"));

        var todayRow = new java.util.HashMap<String, Object>(Map.of("erpDate", todayErp, "voucherNo", 1, "vendorCode", 792, "tag", ""));
        var oldRow = new java.util.HashMap<String, Object>(Map.of("erpDate", oldErp, "voucherNo", 2, "vendorCode", 792, "tag", ""));
        when(erp.queryForList(anyString(), any(Object[].class)))
                .thenReturn(new java.util.ArrayList<>(List.of(todayRow, oldRow)));
        when(repository.findByErpDateBetweenOrderByCreatedAtDesc(anyString(), anyString())).thenReturn(List.of());

        var rows = service.erpHistory(today.minusDays(30).toString(), today.toString(), "", 13);
        assertEquals(true, rows.get(0).get("cancellable"));
        assertEquals(false, rows.get(1).get("cancellable"));

        when(erp.queryForList(org.mockito.ArgumentMatchers.contains("AS itemName"), eq(13), eq(todayErp), eq(1), eq(792)))
                .thenReturn(List.of(new java.util.HashMap<>(Map.of("editNo", 1, "itemCode", 5062, "gum", 12000, "vat", 1200))));
        when(erp.queryForList(org.mockito.ArgumentMatchers.contains("AS unit"), eq(13), eq(todayErp), eq(1), eq(792)))
                .thenReturn(List.of(Map.of("EDITNO", 1, "unit", "롤", "memo", "")));
        when(erp.queryForList(org.mockito.ArgumentMatchers.contains("AS itemName"), eq(13), eq(oldErp), eq(2), eq(792)))
                .thenReturn(List.of(new java.util.HashMap<>(Map.of("editNo", 1, "itemCode", 5062, "gum", 12000, "vat", 1200))));
        when(erp.queryForList(org.mockito.ArgumentMatchers.contains("AS unit"), eq(13), eq(oldErp), eq(2), eq(792)))
                .thenReturn(List.of(Map.of("EDITNO", 1, "unit", "롤", "memo", "")));
        assertEquals(true, service.erpHistoryDetail(todayErp, 1, 792, 13).get("cancellable"));
        assertEquals(false, service.erpHistoryDetail(oldErp, 2, 792, 13).get("cancellable"));
    }

    @Test
    void stockSuppliers는_60초_캐시로_중복스캔을_피하고_발주이력_동기화는_테이블당_1회만_실행한다() {
        when(erp.queryForList(org.mockito.ArgumentMatchers.contains("sys.tables"), eq(String.class)))
                .thenReturn(List.of("IL26"));
        when(erp.queryForList(org.mockito.ArgumentMatchers.contains("WITH purchases AS"), any(Object[].class)))
                .thenReturn(List.of(Map.of("vendorCode", 792, "vendorName", "(주)태은플라자", "itemCode", 5062, "price", 12000)));

        var first = service.stockSuppliers();
        var second = service.stockSuppliers();
        assertEquals(first, second);
        verify(erp, org.mockito.Mockito.times(1))
                .queryForList(org.mockito.ArgumentMatchers.contains("WITH purchases AS"), any(Object[].class));

        when(erp.queryForList(org.mockito.ArgumentMatchers.contains("GROUP BY l.dDATE"), any(Object[].class)))
                .thenReturn(List.of());
        service.erpHistory("2026-12-01", "2026-12-26", "", 13);
        service.erpHistory("2026-12-01", "2026-12-26", "", 13);
        verify(writer, org.mockito.Mockito.times(1)).syncMissingBaljuRecords("IL26");
    }

    @Test
    void erpHistory는_searchBy에_따라_상호_품명_규격_전체_조건을_만들고_잘못된_값은_거부한다() {
        when(erp.queryForList(org.mockito.ArgumentMatchers.contains("GROUP BY l.dDATE"), any(Object[].class)))
                .thenReturn(List.of());

        service.erpHistory("2026-12-01", "2026-12-26", "원우", 3, "vendor");
        service.erpHistory("2026-12-01", "2026-12-26", "볼밸브", 3, "item");
        service.erpHistory("2026-12-01", "2026-12-26", "15A", 3, "gyu");
        service.erpHistory("2026-12-01", "2026-12-26", "동관", 3, "all");

        org.mockito.ArgumentCaptor<String> sqlCaptor = org.mockito.ArgumentCaptor.forClass(String.class);
        org.mockito.ArgumentCaptor<Object[]> argsCaptor = org.mockito.ArgumentCaptor.forClass(Object[].class);
        verify(erp, org.mockito.Mockito.times(5)).queryForList(sqlCaptor.capture(), argsCaptor.capture());

        List<String> sqls = sqlCaptor.getAllValues();
        List<Object[]> argsList = argsCaptor.getAllValues();

        assertTrue(sqls.get(0).contains("AND g.NAME LIKE ?") && !sqls.get(0).contains("EXISTS"));
        assertEquals(List.of(3, "26.12.01", "26.12.26", "%원우%"), List.of(argsList.get(0)));

        assertTrue(sqls.get(1).contains("AND ix.ITEM LIKE ?") && !sqls.get(1).contains("g.NAME LIKE ?") && !sqls.get(1).contains("ix.GYU LIKE ?"));
        assertEquals(List.of(3, "26.12.01", "26.12.26", 3, "%볼밸브%"), List.of(argsList.get(1)));

        assertTrue(sqls.get(2).contains("AND ix.GYU LIKE ?") && !sqls.get(2).contains("g.NAME LIKE ?") && !sqls.get(2).contains("ix.ITEM LIKE ?"));
        assertEquals(List.of(3, "26.12.01", "26.12.26", 3, "%15A%"), List.of(argsList.get(2)));

        // 영문자가 포함된 규격 검색어("15A")의 한영 변환 재조회도 동일한 gyu 조건을 유지한다.
        assertTrue(sqls.get(3).contains("AND ix.GYU LIKE ?") && !sqls.get(3).contains("g.NAME LIKE ?") && !sqls.get(3).contains("ix.ITEM LIKE ?"));
        assertEquals(List.of(3, "26.12.01", "26.12.26", 3, "%15ㅁ%"), List.of(argsList.get(3)));

        assertTrue(sqls.get(4).contains("g.NAME LIKE ?") && sqls.get(4).contains("ix.ITEM LIKE ?") && sqls.get(4).contains("ix.GYU LIKE ?"));
        assertEquals(List.of(3, "26.12.01", "26.12.26", "%동관%", 3, "%동관%", "%동관%"), List.of(argsList.get(4)));

        assertThrows(IllegalArgumentException.class,
                () -> service.erpHistory("2026-12-01", "2026-12-26", "원우", 3, "unknown"));
    }
}
