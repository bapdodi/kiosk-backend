package com.example.demo.service;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.example.demo.service.ErpReceivingService.VoucherLine;
import com.example.demo.util.HangulKeyboard;

import lombok.extern.slf4j.Slf4j;

/** 매출 화면의 미수금·거래처 원장·집계 조회와 매출 전표·입금 등록. 장부는 경영박사(DR_ERP)를 그대로 쓴다. */
@Service
@Slf4j
public class ErpSalesService {

    private static final ZoneId ZONE = ZoneId.of("Asia/Seoul");
    private static final DateTimeFormatter ERP_DATE = DateTimeFormatter.ofPattern("yy.MM.dd");

    /**
     * 전표 한 줄이 거래처 잔액(받을 돈)을 바꾸는 값. 매출은 늘리고 입금·카드는 줄인다. 같은 거래처에서
     * 매입(4)·지급(6)도 했으면 서로 상계한다. 2026-12-23 운영 MISU26 의 12개월 월별 증감과 대조한 공식이다.
     */
    private static final String EFFECT = "CASE KIND WHEN 3 THEN GUM+VAT WHEN 5 THEN -GUM WHEN 11 THEN -GUM"
            + " WHEN 4 THEN -(GUM+VAT) WHEN 6 THEN GUM ELSE 0 END";

    private final JdbcTemplate erp;
    private final ErpReceivingService receiving;
    private final ErpReceivingWriter writer;

    public ErpSalesService(@Qualifier("erpJdbcTemplate") JdbcTemplate erp, ErpReceivingService receiving,
            ErpReceivingWriter writer) {
        this.erp = erp;
        this.receiving = receiving;
        this.writer = writer;
    }

    // ── 조회 ────────────────────────────────────────────────────────────────

    /** 판매 거래처 전체와 오늘 기준 미수 잔액. 잔액이 음수면 미리 받은 돈이다. */
    public List<Map<String, Object>> balances() {
        LocalDate today = LocalDate.now(ZONE);
        int base = baseYear(today.getYear());
        String month = today.format(ERP_DATE).substring(0, 5) + "%";
        return erp.queryForList("WITH l AS (" + union(base, today.getYear(), "CUST, KIND, dDATE, GUM, VAT",
                "KIND IN (3,4,5,6,11)") + """
                ), s AS (
                    SELECT CUST, SUM(%s) AS change,
                           SUM(CASE WHEN KIND=3 AND dDATE LIKE ? THEN GUM+VAT ELSE 0 END) AS monthSales,
                           SUM(CASE WHEN KIND IN (5,11) AND dDATE LIKE ? THEN GUM ELSE 0 END) AS monthReceipts,
                           MAX(CASE WHEN KIND=3 THEN dDATE END) AS lastSale,
                           MAX(CASE WHEN KIND IN (5,11) THEN dDATE END) AS lastReceipt
                    FROM l WHERE dDATE <= ? GROUP BY CUST
                )
                SELECT g.CODE AS code, LTRIM(RTRIM(ISNULL(g.NAME,''))) AS name, LTRIM(RTRIM(ISNULL(g.TEL,''))) AS tel,
                       ISNULL(g.DANGA,0) AS danga, CASE WHEN g.VAT=1 THEN 1 ELSE 0 END AS vatFree,
                       ISNULL(m.IWOL1,0) + ISNULL(s.change,0) AS balance, ISNULL(s.monthSales,0) AS monthSales,
                       ISNULL(s.monthReceipts,0) AS monthReceipts, s.lastSale, s.lastReceipt
                FROM GURAE g LEFT JOIN %s m ON m.CODE=g.CODE LEFT JOIN s ON s.CUST=g.CODE
                WHERE g.KIND='1' AND ISNULL(g.DANGA,0) <> 1
                ORDER BY balance DESC, name
                """.formatted(EFFECT, table("MISU", base)), month, month, today.format(ERP_DATE));
    }

    private static final int MAX_DETAIL_LINES = 5000;

    private BigDecimal openingBalance(int customer, LocalDate from) {
        int base = baseYear(from.getYear());
        BigDecimal carry = erp.query("SELECT IWOL1 FROM " + table("MISU", base) + " WHERE CODE=?",
                rs -> rs.next() ? rs.getBigDecimal(1) : BigDecimal.ZERO, customer);
        BigDecimal before = erp.queryForObject("WITH l AS (" + union(base, from.getYear(), "KIND, GUM, VAT, dDATE, CUST",
                "KIND IN (3,4,5,6,11)") + ") SELECT ISNULL(SUM(" + EFFECT + "),0) FROM l WHERE CUST=? AND dDATE < ?",
                BigDecimal.class, customer, from.format(ERP_DATE));
        return (carry == null ? BigDecimal.ZERO : carry).add(before == null ? BigDecimal.ZERO : before);
    }

    /** 거래처 원장: 시작일 전 잔액(opening)과 기간 안의 전표별 증감·잔액. */
    public Map<String, Object> ledger(int customer, String fromText, String toText) {
        LocalDate from = LocalDate.parse(fromText), to = LocalDate.parse(toText);
        checkPeriod(from, to);
        BigDecimal opening = openingBalance(customer, from);

        List<Map<String, Object>> rows = erp.queryForList("WITH l AS (" + union(from.getYear(), to.getYear(),
                "AUTOKEY, dDATE, dNO, KIND, CUST, ITEMCODE, GUM, VAT, BIGO", "KIND IN (3,4,5,6,11)") + """
                ) SELECT l.dDATE AS date, l.dNO AS voucherNo, l.KIND AS kind, COUNT(*) AS lineCount, MAX(l.AUTOKEY) AS lineId,
                         LTRIM(RTRIM(ISNULL(MIN(i.ITEM),''))) AS firstItem,
                         LTRIM(RTRIM(ISNULL(MAX(l.BIGO),''))) AS memo, SUM(%s) AS change
                FROM l LEFT JOIN ITEM i ON i.CODE=l.ITEMCODE AND l.ITEMCODE >= 100
                WHERE l.CUST=? AND l.dDATE BETWEEN ? AND ?
                GROUP BY l.dDATE, l.dNO, l.KIND ORDER BY l.dDATE, l.dNO, l.KIND
                """.formatted(EFFECT.replace("KIND", "l.KIND").replace("GUM", "l.GUM").replace("VAT", "l.VAT")), customer, from.format(ERP_DATE), to.format(ERP_DATE));
        BigDecimal balance = opening;
        for (Map<String, Object> row : rows) {
            balance = balance.add((BigDecimal) row.get("change"));
            row.put("balance", balance);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("customer", customer);
        result.put("name", receiving.vendorName(customer));
        result.put("opening", opening);
        result.put("closing", balance);
        result.put("rows", rows);
        return result;
    }

    /** 경영박사식 품목별 거래처 원장. 전표를 묶지 않고 행 단위로 누적 잔액을 계산한다. */
    public Map<String, Object> ledgerDetail(int customer, String fromText, String toText) {
        LocalDate from = LocalDate.parse(fromText), to = LocalDate.parse(toText);
        checkPeriod(from, to);
        BigDecimal opening = openingBalance(customer, from);
        List<Map<String, Object>> rows = erp.queryForList("WITH l AS (" + union(from.getYear(), to.getYear(),
                "AUTOKEY, dDATE, dNO, EDITNO, KIND, CUST, ITEMCODE, EA, PRICE, GUM, VAT, BIGO",
                "KIND IN (3,4,5,6,11)") + """
                ) SELECT l.AUTOKEY AS lineId, l.dDATE AS date, l.dNO AS voucherNo, l.EDITNO AS editNo,
                         l.KIND AS kind, l.ITEMCODE AS itemCode,
                         LTRIM(RTRIM(ISNULL(i.ITEM,''))) AS itemName,
                         LTRIM(RTRIM(ISNULL(i.GYU,''))) AS gyu,
                         LTRIM(RTRIM(ISNULL(i.DANWI,''))) AS danwi,
                         ISNULL(l.EA,0) AS ea, ISNULL(l.PRICE,0) AS price,
                         ISNULL(l.GUM,0) AS gum, ISNULL(l.VAT,0) AS vat,
                         LTRIM(RTRIM(ISNULL(l.BIGO,''))) AS remark,
                         (%s) AS change
                FROM l LEFT JOIN ITEM i ON i.CODE=l.ITEMCODE AND l.ITEMCODE >= 100
                WHERE l.CUST=? AND l.dDATE BETWEEN ? AND ?
                ORDER BY l.dDATE, l.dNO, l.EDITNO, l.AUTOKEY
                """.formatted(EFFECT.replace("KIND", "l.KIND").replace("GUM", "l.GUM").replace("VAT", "l.VAT")),
                customer, from.format(ERP_DATE), to.format(ERP_DATE));
        BigDecimal balance = opening;
        for (Map<String, Object> row : rows) {
            Object ch = row.get("change");
            BigDecimal delta = ch instanceof BigDecimal bd ? bd : new BigDecimal(String.valueOf(ch == null ? 0 : ch));
            balance = balance.add(delta);
            row.put("balance", balance);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("customer", customer);
        result.put("name", receiving.vendorName(customer));
        result.put("opening", opening);
        result.put("closing", balance);
        result.put("rows", rows);
        return result;
    }

    /** 기간 내 매출 전표 개별 품목 행 조회(전체보기용, 최대 5,000건). */
    public Map<String, Object> saleLines(String fromText, String toText, String q) {
        return saleLines(fromText, toText, q, "all");
    }

    public Map<String, Object> saleLines(String fromText, String toText, String q, String searchBy) {
        String mode = normalizeSearchBy(searchBy);
        LocalDate from = LocalDate.parse(fromText), to = LocalDate.parse(toText);
        checkPeriod(from, to);
        String keyword = q == null ? "" : q.trim();
        List<Map<String, Object>> found = saleLinesExact(from, to, keyword, mode);
        if (!keyword.isEmpty() && HangulKeyboard.looksLikeMistypedHangul(keyword)) {
            Map<Object, Map<String, Object>> merged = new LinkedHashMap<>();
            for (Map<String, Object> row : found) merged.put(row.get("lineId"), row);
            for (Map<String, Object> row : saleLinesExact(from, to, HangulKeyboard.toHangul(keyword), mode)) {
                merged.putIfAbsent(row.get("lineId"), row);
            }
            found = new ArrayList<>(merged.values());
            found.sort(java.util.Comparator
                    .comparing((Map<String, Object> r) -> String.valueOf(r.get("date")))
                    .thenComparingInt(r -> ((Number) r.get("voucherNo")).intValue())
                    .thenComparingInt(r -> ((Number) r.get("vendorCode")).intValue())
                    .thenComparingInt(r -> r.get("editNo") == null ? 0 : ((Number) r.get("editNo")).intValue())
                    .thenComparingLong(r -> ((Number) r.get("lineId")).longValue()));
        }
        boolean truncated = found.size() > MAX_DETAIL_LINES;
        List<Map<String, Object>> rows = truncated ? new ArrayList<>(found.subList(0, MAX_DETAIL_LINES)) : found;
        return Map.of("rows", rows, "truncated", truncated);
    }

    private String normalizeSearchBy(String searchBy) {
        if (searchBy == null || searchBy.isBlank()) return "all";
        String mode = searchBy.trim().toLowerCase(java.util.Locale.ROOT);
        return switch (mode) {
            case "all", "vendor", "item", "gyu" -> mode;
            default -> throw new IllegalArgumentException("검색 기준을 확인해 주세요.");
        };
    }

    private List<Map<String, Object>> saleLinesExact(LocalDate from, LocalDate to, String keyword, String mode) {
        String ilUnion = union(from.getYear(), to.getYear(),
                "AUTOKEY, dDATE, dNO, EDITNO, KIND, CUST, ITEMCODE, EA, PRICE, GUM, VAT, BIGO", "KIND=3");
        String searchClause = "";
        List<Object> args = new ArrayList<>();
        args.add(from.format(ERP_DATE));
        args.add(to.format(ERP_DATE));
        if (!keyword.isEmpty()) {
            String like = "%" + keyword + "%";
            switch (mode) {
                case "vendor" -> {
                    searchClause = " AND g.NAME LIKE ?";
                    args.add(like);
                }
                case "item" -> {
                    searchClause = " AND EXISTS (SELECT 1 FROM l sx"
                            + " JOIN ITEM ix ON ix.CODE=sx.ITEMCODE"
                            + " WHERE sx.dDATE=l.dDATE AND sx.dNO=l.dNO AND sx.CUST=l.CUST"
                            + " AND ix.ITEM LIKE ?)";
                    args.add(like);
                }
                case "gyu" -> {
                    searchClause = " AND EXISTS (SELECT 1 FROM l sx"
                            + " JOIN ITEM ix ON ix.CODE=sx.ITEMCODE"
                            + " WHERE sx.dDATE=l.dDATE AND sx.dNO=l.dNO AND sx.CUST=l.CUST"
                            + " AND ix.GYU LIKE ?)";
                    args.add(like);
                }
                default -> {
                    searchClause = " AND (g.NAME LIKE ? OR EXISTS (SELECT 1 FROM l sx"
                            + " JOIN ITEM ix ON ix.CODE=sx.ITEMCODE"
                            + " WHERE sx.dDATE=l.dDATE AND sx.dNO=l.dNO AND sx.CUST=l.CUST"
                            + " AND (ix.ITEM LIKE ? OR ix.GYU LIKE ?)))";
                    args.add(like);
                    args.add(like);
                    args.add(like);
                }
            }
        }
        return erp.queryForList("WITH l AS (" + ilUnion + """
                ) SELECT TOP (%d) l.AUTOKEY AS lineId, l.dDATE AS date, l.dNO AS voucherNo,
                         l.CUST AS vendorCode, LTRIM(RTRIM(ISNULL(g.NAME,''))) AS vendorName,
                         l.EDITNO AS editNo, l.KIND AS kind, l.ITEMCODE AS itemCode,
                         LTRIM(RTRIM(ISNULL(i.ITEM,''))) AS itemName,
                         LTRIM(RTRIM(ISNULL(i.GYU,''))) AS gyu,
                         LTRIM(RTRIM(ISNULL(i.DANWI,''))) AS danwi,
                         ISNULL(l.EA,0) AS ea, ISNULL(l.PRICE,0) AS price,
                         ISNULL(l.GUM,0) AS gum, ISNULL(l.VAT,0) AS vat,
                         LTRIM(RTRIM(ISNULL(l.BIGO,''))) AS remark
                FROM l LEFT JOIN GURAE g ON g.CODE=l.CUST LEFT JOIN ITEM i ON i.CODE=l.ITEMCODE AND l.ITEMCODE >= 100
                WHERE l.dDATE BETWEEN ? AND ?%s
                ORDER BY l.dDATE, l.dNO, l.CUST, l.EDITNO, l.AUTOKEY
                """.formatted(MAX_DETAIL_LINES + 1, searchClause), args.toArray());
    }

    /** 매출 집계. cost 는 판매 당시 원가가 아니라 지금 입고가(ITEM.INPR)로 계산한 추정 원가다. */
    public List<Map<String, Object>> summary(String fromText, String toText, String by) {
        LocalDate from = LocalDate.parse(fromText), to = LocalDate.parse(toText);
        checkPeriod(from, to);
        String key, name, join = "";
        switch (by == null ? "" : by) {
            case "customer" -> { key = "l.CUST"; name = "LTRIM(RTRIM(ISNULL(g.NAME,'')))"; join = " LEFT JOIN GURAE g ON g.CODE=l.CUST"; }
            case "item" -> { key = "l.ITEMCODE"; name = "LTRIM(RTRIM(ISNULL(i.ITEM,''))) + ' ' + LTRIM(RTRIM(ISNULL(i.GYU,'')))"; }
            case "day" -> { key = "l.dDATE"; name = "l.dDATE"; }
            case "month" -> { key = "LEFT(l.dDATE,5)"; name = "LEFT(l.dDATE,5)"; }
            default -> throw new IllegalArgumentException("집계 기준을 확인해 주세요.");
        }
        return erp.queryForList("WITH l AS (" + union(from.getYear(), to.getYear(),
                "dDATE, dNO, CUST, ITEMCODE, EA, GUM, VAT", "KIND=3") + ") SELECT " + key + " AS [key], MAX(" + name + ") AS name,"
                + " COUNT(DISTINCT l.dDATE + '-' + CAST(l.dNO AS varchar(12))) AS vouchers, SUM(l.EA) AS ea,"
                + " SUM(l.GUM) AS amount, SUM(l.VAT) AS vat, SUM(l.EA * ISNULL(i.INPR,0)) AS cost"
                + " FROM l LEFT JOIN ITEM i ON i.CODE=l.ITEMCODE" + join
                + " WHERE l.dDATE BETWEEN ? AND ? GROUP BY " + key, from.format(ERP_DATE), to.format(ERP_DATE));
    }

    // ── 쓰기 ────────────────────────────────────────────────────────────────

    /** payment: CREDIT(외상) | CARD | CASH | TRANSFER. 외상이 아니면 합계 전액을 같은 전표에 입금으로 적는다. */
    public record SaleRequest(String requestId, String date, Integer customer, boolean vat, String payment,
            List<VoucherLine> lines) {}

    /** voucherNo 가 있으면 그 매출 전표에 붙이고, 없으면 새 번호로 적는다. 환불은 음수다. */
    public record ReceiptRequest(String requestId, String date, Integer customer, Integer voucherNo, String method,
            Long amount, String memo) {}

    public record SaleCancel(String date, int voucherNo, int vendorCode, String version, long paid) {}

    public record ReceiptDelete(String date, long lineId, int customer, long amount) {}

    @Transactional("erpTransactionManager")
    public Map<String, Object> createSale(SaleRequest request, String actor) {
        LocalDate date = writableDate(request.date());
        requireCustomer(request.customer());
        if (request.lines() == null || request.lines().isEmpty()) throw new IllegalArgumentException("품목을 넣어 주세요.");
        String payment = request.payment() == null ? "CREDIT" : request.payment();
        if (!"CREDIT".equals(payment)) methodLabel(payment);
        List<Map<String, Object>> lines = receiving.buildSaleLines(request.lines(), request.vat());
        String table = receiving.ilTableFor(date), day = date.format(ERP_DATE), tag = tag("WEB-SALE-", request.requestId());
        int no = writer.insertVoucher(ErpReceivingWriter.KIND_SALE, request.requestId(), tag, table, day,
                String.valueOf(request.customer()), "", lines, actor);
        long total = lines.stream().mapToLong(l -> (Long) l.get("gum") + (Long) l.get("vat")).sum();
        if (!"CREDIT".equals(payment) && total != 0) {
            writer.insertReceipt(table, day, no, request.customer(), "CARD".equals(payment), total, methodLabel(payment), tag);
        }
        log.info("ERP 매출 전표 작성 actor={} date={} no={} 거래처={} {}줄 합계={} 결제={}", actor, day, no,
                request.customer(), lines.size(), total, payment);
        return Map.of("erpDate", day, "voucherNo", no, "vendorCode", request.customer(), "total", total);
    }

    /** 매출 전표 취소. 같은 전표에 붙은 입금도 함께 지운다. 화면이 본 입금액과 다르면 멈춘다. */
    @Transactional("erpTransactionManager")
    public Map<String, Object> cancelSale(SaleCancel request, String actor) {
        LocalDate date = writableDate(isoDate(request.date()));
        String table = receiving.ilTableFor(date);
        var lines = receiving.saleLines(table, request.date(), request.voucherNo(), request.vendorCode(), true);
        if (lines.isEmpty() || !receiving.saleVersion(lines).equals(request.version())) {
            throw new IllegalStateException("다른 곳에서 전표가 변경되었습니다. 닫고 다시 열어 확인해 주세요.");
        }
        ErpReceivingService.requireUnlinked(lines);
        var payments = receiving.salePayments(table, request.date(), request.voucherNo(), request.vendorCode());
        long paid = payments.stream().mapToLong(p -> ((Number) p.get("amount")).longValue()).sum();
        if (paid != request.paid()) {
            throw new IllegalStateException("입금 내역이 바뀌었습니다. 닫고 다시 열어 확인해 주세요.");
        }
        List<Long> ids = new ArrayList<>();
        lines.forEach(l -> ids.add(((Number) l.get("lineId")).longValue()));
        payments.forEach(p -> ids.add(((Number) p.get("lineId")).longValue()));
        writer.deleteLines(table, ids, actor);
        writer.restoreSaleStock(lines);
        log.info("ERP 매출 전표 취소 actor={} date={} no={} 거래처={} 줄={} 입금={}", actor, request.date(),
                request.voucherNo(), request.vendorCode(), lines.size(), paid);
        return Map.of("deleted", ids.size());
    }

    @Transactional("erpTransactionManager")
    public Map<String, Object> createReceipt(ReceiptRequest request, String actor) {
        LocalDate date = writableDate(request.date());
        requireCustomer(request.customer());
        if (request.amount() == null || request.amount() == 0 || Math.abs(request.amount()) > 1_000_000_000L) {
            throw new IllegalArgumentException("입금액을 확인해 주세요.");
        }
        String memo = request.memo() == null || request.memo().isBlank() ? methodLabel(request.method()) : request.memo().trim();
        methodLabel(request.method());
        if (memo.length() > 100) throw new IllegalArgumentException("메모는 100자까지 입력할 수 있습니다.");
        String table = receiving.ilTableFor(date), day = date.format(ERP_DATE), tag = tag("WEB-RCP-", request.requestId());

        ErpVoucherLock.acquire(erp, table);
        Integer already = erp.queryForObject("SELECT COUNT(*) FROM " + table + " WHERE BIGO2=?", Integer.class, tag);
        if (already != null && already > 0) throw new IllegalStateException("이미 저장된 입금입니다. 화면을 새로고침하세요.");
        int no;
        if (request.voucherNo() != null) {
            no = request.voucherNo();
            Integer sale = erp.queryForObject("SELECT COUNT(*) FROM " + table
                    + " WHERE KIND=3 AND dDATE=? AND dNO=? AND CUST=?", Integer.class, day, no, request.customer());
            if (sale == null || sale == 0) throw new IllegalStateException("매출 전표를 찾을 수 없습니다. 다시 조회해 주세요.");
        } else {
            no = writer.nextDno(table, day);
        }
        writer.insertReceipt(table, day, no, request.customer(), "CARD".equals(request.method()), request.amount(), memo, tag);
        // 새 번호를 경영박사가 같은 순간에 쓰거나 JUNPO 잠금을 잡았다면 되돌린다.
        if (request.voucherNo() == null && ErpVoucherLock.hasVoucherConflict(erp, table, day, no, tag)) {
            throw new IllegalStateException("전표번호가 겹쳤습니다. 다시 저장해 주세요.");
        }
        log.info("ERP 입금 등록 actor={} date={} no={} 거래처={} 금액={} 방법={}", actor, day, no, request.customer(),
                request.amount(), request.method());
        return Map.of("erpDate", day, "voucherNo", no);
    }

    @Transactional("erpTransactionManager")
    public Map<String, Object> deleteReceipt(ReceiptDelete request, String actor) {
        LocalDate date = writableDate(isoDate(request.date()));
        String table = receiving.ilTableFor(date);
        Integer found = erp.queryForObject("SELECT COUNT(*) FROM " + table
                + " WHERE AUTOKEY=? AND KIND IN (5,11) AND dDATE=? AND CUST=? AND GUM=?", Integer.class,
                request.lineId(), request.date(), request.customer(), request.amount());
        if (found == null || found != 1) throw new IllegalStateException("입금 내역이 바뀌었습니다. 다시 조회해 주세요.");
        writer.deleteLines(table, List.of(request.lineId()), actor);
        log.info("ERP 입금 삭제 actor={} date={} line={} 거래처={} 금액={}", actor, request.date(), request.lineId(),
                request.customer(), request.amount());
        return Map.of("deleted", 1);
    }

    // ── 공통 ────────────────────────────────────────────────────────────────

    private static String isoDate(String erpDate) {
        if (erpDate == null || !erpDate.matches("\\d{2}\\.\\d{2}\\.\\d{2}")) throw new IllegalArgumentException("날짜를 확인해 주세요.");
        return "20" + erpDate.replace('.', '-');
    }

    private LocalDate writableDate(String iso) {
        if (iso == null || iso.isBlank()) throw new IllegalArgumentException("날짜를 선택해 주세요.");
        LocalDate date = LocalDate.parse(iso);
        String reason = receiving.saleReadOnly(date);
        if (!reason.isEmpty()) throw new IllegalStateException(reason);
        return date;
    }

    private void requireCustomer(Integer code) {
        Integer found = code == null ? 0 : erp.queryForObject(
                "SELECT COUNT(*) FROM GURAE WHERE CODE=? AND KIND='1' AND ISNULL(DANGA,0)<>1", Integer.class, code);
        if (found == null || found == 0) throw new IllegalArgumentException("판매 거래처를 선택해 주세요.");
    }

    private static String methodLabel(String method) {
        return switch (method == null ? "" : method) {
            case "CARD" -> "카드";
            case "CASH" -> "현금";
            case "TRANSFER" -> "이체";
            default -> throw new IllegalArgumentException("입금 방법을 선택해 주세요.");
        };
    }

    private static String tag(String prefix, String requestId) {
        if (requestId == null || !requestId.matches("[0-9A-Za-z-]{8,64}")) throw new IllegalArgumentException("요청 식별자가 없습니다.");
        return prefix + requestId;
    }

    private static void checkPeriod(LocalDate from, LocalDate to) {
        if (from.isAfter(to)) throw new IllegalArgumentException("시작일은 종료일보다 늦을 수 없습니다.");
        if (from.plusYears(2).isBefore(to)) throw new IllegalArgumentException("조회 기간은 2년 이내로 선택하세요.");
    }

    private static String table(String prefix, int year) {
        return prefix + String.format("%02d", year % 100);
    }

    /** 이월 잔액을 가져올 해. 새해 미수표는 경영박사가 만들어 줄 때까지 없으므로, 있는 것 중 가장 최근 해를 쓴다. */
    private int baseYear(int year) {
        for (int y = year; y >= year - 3; y--) {
            Integer exists = erp.queryForObject("SELECT COUNT(*) FROM sys.tables WHERE name=?", Integer.class, table("MISU", y));
            if (exists == null || exists == 0) continue;
            Integer rows = erp.queryForObject("SELECT COUNT(*) FROM " + table("MISU", y), Integer.class);
            if (rows != null && rows > 0) return y;
        }
        throw new IllegalStateException("경영박사 미수표를 찾을 수 없습니다.");
    }

    /** 여러 해의 거래원장을 한 번에 읽는다. 없는 해는 건너뛴다. */
    private String union(int fromYear, int toYear, String columns, String where) {
        List<String> parts = new ArrayList<>();
        for (int y = fromYear; y <= toYear; y++) {
            Integer exists = erp.queryForObject("SELECT COUNT(*) FROM sys.tables WHERE name=?", Integer.class, table("IL", y));
            if (exists != null && exists > 0) parts.add("SELECT " + columns + " FROM " + table("IL", y) + " WHERE " + where);
        }
        if (parts.isEmpty()) throw new IllegalArgumentException("그 기간의 거래원장이 없습니다.");
        return String.join(" UNION ALL ", parts);
    }
}
