package com.example.demo;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import com.example.demo.repository.ErpReceiptLogRepository;
import com.example.demo.service.ErpReceivingService;
import com.example.demo.service.ErpReceivingService.VoucherLine;
import com.example.demo.service.ErpReceivingWriter;
import com.example.demo.service.ErpSalesService;

/** 매출 전표·입금 쓰기의 막는 규칙. 실제 SQL 은 일회용 ERP 복사본에서 따로 확인한다. */
class ErpSalesServiceTest {

    private static final LocalDate TODAY = LocalDate.now(ZoneId.of("Asia/Seoul"));

    private final JdbcTemplate erp = mock(JdbcTemplate.class);
    private final ErpReceivingWriter writer = mock(ErpReceivingWriter.class);
    private final ErpReceivingService receiving =
            new ErpReceivingService(erp, mock(ErpReceiptLogRepository.class), writer);
    private final ErpSalesService service = new ErpSalesService(erp, receiving, writer);

    @BeforeEach
    void setUp() {
        ReflectionTestUtils.setField(receiving, "writeEnabled", true);
        ReflectionTestUtils.setField(receiving, "dateWindowDays", 7);
        when(erp.queryForObject(anyString(), eq(Integer.class), any(Object[].class))).thenReturn(1);
        when(erp.queryForList(anyString(), any(Object[].class))).thenReturn(List.of(Map.of("CODE", 375, "ITEM", "볼밸브")));
    }

    private ErpSalesService.SaleRequest sale(LocalDate date, String payment, VoucherLine... lines) {
        return new ErpSalesService.SaleRequest("request-1", date.toString(), 60, true, payment, List.of(lines));
    }

    @Test
    void refusesOldDatesUnknownPaymentAndZeroQuantity() {
        VoucherLine ok = new VoucherLine(375, 1, 1000, "");
        assertThrows(IllegalStateException.class, () -> service.createSale(sale(TODAY.minusDays(30), "CREDIT", ok), "admin"));
        assertThrows(IllegalArgumentException.class, () -> service.createSale(sale(TODAY, "BITCOIN", ok), "admin"));
        assertThrows(IllegalArgumentException.class,
                () -> service.createSale(sale(TODAY, "CREDIT", new VoucherLine(375, 0, 1000, "")), "admin"));
        ReflectionTestUtils.setField(receiving, "writeEnabled", false);
        assertThrows(IllegalStateException.class, () -> service.createSale(sale(TODAY, "CREDIT", ok), "admin"));
        verify(erp, never()).update(anyString(), any(Object[].class));
    }

    @Test
    void refusesReceiptWithoutAmountOrMethod() {
        assertThrows(IllegalArgumentException.class, () -> service.createReceipt(new ErpSalesService.ReceiptRequest(
                "request-1", TODAY.toString(), 60, null, "CASH", 0L, ""), "admin"));
        assertThrows(IllegalArgumentException.class, () -> service.createReceipt(new ErpSalesService.ReceiptRequest(
                "request-1", TODAY.toString(), 60, null, null, 1000L, ""), "admin"));
        verify(erp, never()).update(anyString(), any(Object[].class));
    }

    @Test
    void refusesCancelOfKioskOrderVoucher() {
        String day = TODAY.format(DateTimeFormatter.ofPattern("yy.MM.dd"));
        List<Map<String, Object>> lines = List.of(Map.of("lineId", 1L, "gum", 100, "vat", 10, "amountLock", "연결 주문"));
        when(erp.queryForList(contains("KIND=3"), eq(day), eq(2), eq(60))).thenReturn(lines);
        when(erp.queryForList(contains("KIND IN (5,11)"), eq(day), eq(2), eq(60))).thenReturn(List.of());
        String version = (String) receiving.erpHistoryDetail(day, 2, 60, 3).get("version");
        assertThrows(IllegalStateException.class,
                () -> service.cancelSale(new ErpSalesService.SaleCancel(day, 2, 60, version, 0), "admin"));
        verify(erp, never()).update(anyString(), any(Object[].class), anyLong());
    }

    @Test
    @SuppressWarnings("unchecked")
    void ledgerDetailComputesRunningBalancesFromOpening() {
        when(erp.queryForObject(contains("SELECT COUNT(*) FROM MISU"), eq(Integer.class))).thenReturn(1);
        when(erp.query(contains("MISU"), any(org.springframework.jdbc.core.ResultSetExtractor.class), eq(22)))
                .thenReturn(java.math.BigDecimal.ZERO);
        when(erp.queryForObject(contains("dDATE < ?"), eq(java.math.BigDecimal.class), eq(22), eq("26.12.01")))
                .thenReturn(new java.math.BigDecimal("-14100"));
        when(erp.queryForObject(contains("FROM GURAE WHERE CODE = ?"), eq(String.class), eq(22)))
                .thenReturn("가림설비인테리어");
        var r1 = new java.util.HashMap<String, Object>(Map.of("date", "26.12.14", "voucherNo", 53, "kind", 3, "change", new java.math.BigDecimal("15180")));
        var r2 = new java.util.HashMap<String, Object>(Map.of("date", "26.12.14", "voucherNo", 53, "kind", 3, "change", new java.math.BigDecimal("14300")));
        var r3 = new java.util.HashMap<String, Object>(Map.of("date", "26.12.15", "voucherNo", 54, "kind", 11, "change", new java.math.BigDecimal("-10000")));
        when(erp.queryForList(contains("ORDER BY l.dDATE, l.dNO, l.EDITNO, l.AUTOKEY"), eq(22), eq("26.12.01"), eq("26.12.24")))
                .thenReturn(List.of(r1, r2, r3));

        var detail = service.ledgerDetail(22, "2026-12-01", "2026-12-24");

        org.junit.jupiter.api.Assertions.assertEquals(new java.math.BigDecimal("-14100"), detail.get("opening"));
        org.junit.jupiter.api.Assertions.assertEquals(new java.math.BigDecimal("5380"), detail.get("closing"));
        var rows = (List<Map<String, Object>>) detail.get("rows");
        org.junit.jupiter.api.Assertions.assertEquals(new java.math.BigDecimal("1080"), rows.get(0).get("balance"));
        org.junit.jupiter.api.Assertions.assertEquals(new java.math.BigDecimal("15380"), rows.get(1).get("balance"));
        org.junit.jupiter.api.Assertions.assertEquals(new java.math.BigDecimal("5380"), rows.get(2).get("balance"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void saleLinesUsesTop5001AndMarksTruncated() {
        List<Map<String, Object>> over = java.util.stream.IntStream.range(0, 5001)
                .<Map<String, Object>>mapToObj(i -> Map.of("lineId", (long) i, "date", "26.12.01", "voucherNo", 1, "vendorCode", 22))
                .toList();
        when(erp.queryForList(contains("TOP (5001)"), eq("26.12.01"), eq("26.12.26"))).thenReturn(over);

        var result = service.saleLines("2026-12-01", "2026-12-26", "");

        org.junit.jupiter.api.Assertions.assertEquals(true, result.get("truncated"));
        org.junit.jupiter.api.Assertions.assertEquals(5000, ((List<?>) result.get("rows")).size());
    }

    @Test
    void saleLinesFiltersBySearchByAndRejectsInvalidMode() {
        when(erp.queryForList(contains("TOP (5001)"), any(Object[].class))).thenReturn(List.of());

        service.saleLines("2026-12-01", "2026-12-26", "원우", "vendor");
        service.saleLines("2026-12-01", "2026-12-26", "볼밸브", "item");
        service.saleLines("2026-12-01", "2026-12-26", "15A", "gyu");
        service.saleLines("2026-12-01", "2026-12-26", "동관", "all");

        org.mockito.ArgumentCaptor<String> sqlCaptor = org.mockito.ArgumentCaptor.forClass(String.class);
        org.mockito.ArgumentCaptor<Object[]> argsCaptor = org.mockito.ArgumentCaptor.forClass(Object[].class);
        verify(erp, org.mockito.Mockito.times(5)).queryForList(sqlCaptor.capture(), argsCaptor.capture());

        List<String> sqls = sqlCaptor.getAllValues();
        List<Object[]> argsList = argsCaptor.getAllValues();

        org.junit.jupiter.api.Assertions.assertTrue(
                sqls.get(0).contains("AND g.NAME LIKE ?") && !sqls.get(0).contains("EXISTS"));
        org.junit.jupiter.api.Assertions.assertEquals(
                List.of("26.12.01", "26.12.26", "%원우%"), List.of(argsList.get(0)));

        org.junit.jupiter.api.Assertions.assertTrue(
                sqls.get(1).contains("AND ix.ITEM LIKE ?") && !sqls.get(1).contains("g.NAME LIKE ?") && !sqls.get(1).contains("ix.GYU LIKE ?"));
        org.junit.jupiter.api.Assertions.assertEquals(
                List.of("26.12.01", "26.12.26", "%볼밸브%"), List.of(argsList.get(1)));

        org.junit.jupiter.api.Assertions.assertTrue(
                sqls.get(2).contains("AND ix.GYU LIKE ?") && !sqls.get(2).contains("g.NAME LIKE ?") && !sqls.get(2).contains("ix.ITEM LIKE ?"));
        org.junit.jupiter.api.Assertions.assertEquals(
                List.of("26.12.01", "26.12.26", "%15A%"), List.of(argsList.get(2)));

        // 영문자가 포함된 규격 검색어("15A")의 한영 변환 재조회도 동일한 gyu 조건을 유지한다.
        org.junit.jupiter.api.Assertions.assertTrue(
                sqls.get(3).contains("AND ix.GYU LIKE ?") && !sqls.get(3).contains("g.NAME LIKE ?") && !sqls.get(3).contains("ix.ITEM LIKE ?"));
        org.junit.jupiter.api.Assertions.assertEquals(
                List.of("26.12.01", "26.12.26", "%15ㅁ%"), List.of(argsList.get(3)));

        org.junit.jupiter.api.Assertions.assertTrue(
                sqls.get(4).contains("g.NAME LIKE ?") && sqls.get(4).contains("ix.ITEM LIKE ?") && sqls.get(4).contains("ix.GYU LIKE ?"));
        org.junit.jupiter.api.Assertions.assertEquals(
                List.of("26.12.01", "26.12.26", "%동관%", "%동관%", "%동관%"), List.of(argsList.get(4)));

        assertThrows(IllegalArgumentException.class,
                () -> service.saleLines("2026-12-01", "2026-12-26", "원우", "invalid"));
    }
}
