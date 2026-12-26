package com.example.demo.service;

import java.util.List;
import java.util.Map;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import lombok.extern.slf4j.Slf4j;

/**
 * ERP 쪽 쓰기만 담당하는 별도 빈.
 *
 * ErpReceivingService 안에 두면 같은 클래스 안에서 호출(self-invocation)하게 되어
 * @Transactional 프록시가 걸리지 않는다. 트랜잭션이 실제로 적용되려면 다른 빈이어야 한다.
 */
@Service
@Slf4j
public class ErpReceivingWriter {

    /** ERP 거래원장의 구분. 3=매출, 4=매입, 5=입금(현금·이체), 11=카드결제, 13=발주. */
    static final int KIND_SALE = 3;
    static final int KIND_RECEIPT = 5;
    static final int KIND_CARD = 11;
    static final int KIND_PURCHASE = 4;
    static final int KIND_ORDER = 13;

    private final JdbcTemplate erpJdbcTemplate;

    /** NONE | JEGO. 검증 전까지는 NONE - JEGO 는 경영박사가 유지하는 파생값이라 함부로 더하면 이중가산된다. */
    @Value("${erp.receiving.stock-mode:NONE}")
    private String stockMode;

    public ErpReceivingWriter(@Qualifier("erpJdbcTemplate") JdbcTemplate erpJdbcTemplate) {
        this.erpJdbcTemplate = erpJdbcTemplate;
    }

    public String stockMode() {
        return stockMode;
    }

    /**
     * 전표번호 채번 → 멱등키 등록 → 라인 INSERT → 자기검증 → (설정 시) 재고 반영을 한 트랜잭션으로 처리.
     * 채번은 반드시 이 트랜잭션 안에서 해야 앱 잠금이 커밋까지 유지된다(밖에서 뽑으면 잠금이 바로 풀린다).
     * 실제로 쓴 전표번호를 돌려준다.
     */
    @Transactional("erpTransactionManager")
    public int insertVoucher(String requestId, String tag, String ilTable, String dDate,
            String vendorCode, String memo, List<Map<String, Object>> lines, String actor) {
        return insertVoucher(KIND_PURCHASE, requestId, tag, ilTable, dDate, vendorCode, memo, lines, actor);
    }

    /**
     * 발주(KIND=13)도 같은 구조라 kind 만 다르다. 발주는 재고를 움직이지 않는다 -
     * 물건이 들어오는 것은 나중에 명세서가 와서 KIND=4 매입으로 입력될 때다.
     */
    @Transactional("erpTransactionManager")
    public int insertVoucher(int kind, String requestId, String tag, String ilTable, String dDate,
            String vendorCode, String memo, List<Map<String, Object>> lines, String actor) {

        int dNo = nextDno(ilTable, dDate);

        // 멱등: 별도 테이블 없이 원장 줄의 추적 태그(BIGO2)가 곧 요청 ID 다.
        // 채번이 앱 잠금으로 직렬화돼 있어, 같은 요청이 겹쳐도 뒤에 온 쪽은 앞 쪽 커밋 뒤에 태그를 보게 된다.
        Integer already = erpJdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM " + ilTable + " WHERE BIGO2 = ?", Integer.class, tag);
        if (already != null && already > 0) {
            throw new IllegalStateException("이미 저장된 요청입니다. 화면을 새로고침하세요.");
        }

        boolean isOrder = (kind == KIND_ORDER);
        String baljuNo = isOrder ? (dDate.replace(".", "") + "-" + String.format("%05d", dNo)) : null;

        String insertIl = "INSERT INTO " + ilTable
                + " (dNO, EDITNO, dDATE, ITEMCODE, CUST, KIND, PRICE, EA, GUM, VAT, SA, DAECHE, EA2,"
                + " BIGO, BIGO2, BIGO3, ORDERCODE, POINT, JIJOM)"
                + (isOrder ? " OUTPUT INSERTED.AUTOKEY" : "")
                + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";

        String insertBalju = "INSERT INTO BALJU (dDATE, ITEMCODE, CUST, DATE2, PRICE, EA, EA2, JANEA, FOJANG, BALJUNO, PRINTED, AUTOKEYJ, SA, NABDATE)"
                + " VALUES (?, ?, ?, NULL, ?, ?, 0, ?, ?, ?, NULL, ?, 0, ?)";

        for (Map<String, Object> line : lines) {
            Object bigo = line.getOrDefault("bigo", line.getOrDefault("remark", memo));
            Object[] args = new Object[] {
                    dNo,
                    line.get("editNo"),
                    dDate,
                    line.get("itemCode"),
                    vendorCode,
                    kind,
                    line.get("price"),
                    line.get("ea"),
                    line.get("gum"),
                    line.get("vat"),
                    0, // SA
                    0, // DAECHE
                    0, // EA2
                    bigo, // BIGO - 줄 적요(발주는 단위) (null 불가)
                    tag, // BIGO2 - 우리 전표 추적용
                    line.getOrDefault("bigo3", ""), // BIGO3 - 발주의 줄 적요
                    null, // ORDERCODE - 경영박사는 항상 NULL. 빈 문자열이면 품명·규격 수정이 막힌다
                    0, // POINT
                    0 // JIJOM
            };

            if (isOrder) {
                Number autokey = erpJdbcTemplate.queryForObject(insertIl, Number.class, args);
                if (autokey != null) {
                    Object ea = line.get("ea");
                    Object price = line.get("price");
                    String fojang = String.valueOf(line.getOrDefault("danwi", bigo != null ? bigo : ""));
                    erpJdbcTemplate.update(insertBalju,
                            dDate,
                            line.get("itemCode"),
                            vendorCode,
                            price,
                            ea,
                            ea, // JANEA (초기 잔여 수량 = 발주 수량)
                            fojang,
                            baljuNo,
                            autokey.longValue(),
                            dDate);
                }
            } else {
                erpJdbcTemplate.update(insertIl, args);
            }
        }

        // 전표번호 자기검증: 경영박사가 같은 순간 같은 dNO 를 쓰면 한 전표에 남의 줄이 섞인다.
        Integer foreign = erpJdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM " + ilTable + " WHERE dDATE = ? AND dNO = ? AND ISNULL(BIGO2,'') <> ?",
                Integer.class, dDate, dNo, tag);
        if (foreign != null && foreign > 0) {
            throw new IllegalStateException("전표번호가 다른 전표와 겹쳤습니다. 다시 저장해 주세요.");
        }

        if (kind == KIND_PURCHASE) applyStockSideEffects(lines, 1);
        if (kind == KIND_SALE) applyStockSideEffects(lines, -1);
        return dNo;
    }

    /** 이미 있는 전표에 매출 줄을 덧붙인다. 전표번호 잠금은 부르는 쪽 트랜잭션이 잡는다. */
    void appendSaleLines(String ilTable, String dDate, int dNo, int customer, String tag,
            List<Map<String, Object>> lines) {
        int editNo = nextEditNo(ilTable, dDate, dNo);
        for (Map<String, Object> line : lines) {
            insertLine(ilTable, dNo, editNo++, dDate, line.get("itemCode"), customer, KIND_SALE, line.get("price"),
                    line.get("ea"), line.get("gum"), line.get("vat"), 0, line.get("remark"), tag);
        }
        applyStockSideEffects(lines, -1);
    }

    /**
     * 입금 한 줄. 경영박사가 쓰는 모양 그대로다: 품목 0, 단가 칸에 계정 16(외상매출금),
     * 카드는 KIND 11 · 수량 칸 33 · 대체 거래처 1008(카드결제), 그 밖은 KIND 5 · 0 · 0.
     */
    void insertReceipt(String ilTable, String dDate, int dNo, int customer, boolean card, long amount, String memo,
            String tag) {
        insertLine(ilTable, dNo, nextEditNo(ilTable, dDate, dNo), dDate, 0, customer, card ? KIND_CARD : KIND_RECEIPT,
                16, card ? 33 : 0, amount, 0, card ? 1008 : 0, memo, tag);
    }

    private int nextEditNo(String ilTable, String dDate, int dNo) {
        Integer max = erpJdbcTemplate.queryForObject("SELECT ISNULL(MAX(EDITNO),0) FROM " + ilTable
                + " WHERE dDATE = ? AND dNO = ?", Integer.class, dDate, dNo);
        return (max == null ? 0 : max) + 1;
    }

    private void insertLine(String ilTable, int dNo, int editNo, String dDate, Object itemCode, int customer, int kind,
            Object price, Object ea, Object gum, Object vat, int daeche, Object bigo, String tag) {
        erpJdbcTemplate.update("INSERT INTO " + ilTable
                + " (dNO, EDITNO, dDATE, ITEMCODE, CUST, KIND, PRICE, EA, GUM, VAT, SA, DAECHE, EA2,"
                + " BIGO, BIGO2, BIGO3, ORDERCODE, POINT, JIJOM)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0, ?, 0, ?, ?, '', NULL, 0, 0)",
                dNo, editNo, dDate, itemCode, customer, kind, price, ea, gum, vat, daeche, bigo, tag);
    }

    /** 줄을 지우기 전에 경영박사 수정 이력(ILHIS)에 원본을 남긴다. 지운 줄 수가 다르면 전체를 되돌린다. */
    void deleteLines(String ilTable, List<Long> lineIds, String actor) {
        deleteLines(ilTable, lineIds, actor, "");
    }

    /** 줄을 지우기 전에 경영박사 수정 이력(ILHIS)에 원본을 남긴다. kindLabel 예: "(발주)", "(외입)". */
    void deleteLines(String ilTable, List<Long> lineIds, String actor, String kindLabel) {
        String label = (kindLabel == null || kindLabel.isBlank()) ? "" : kindLabel.trim() + " ";
        String history = java.time.LocalDateTime.now(java.time.ZoneId.of("Asia/Seoul")).format(
                java.time.format.DateTimeFormatter.ofPattern("yy.MM.dd(E) HH:mm:ss", java.util.Locale.KOREAN))
                + " S 명세입력삭제 " + label + "(웹 관리자) " + actor;
        for (Long id : lineIds) {
            int saved = erpJdbcTemplate.update("INSERT INTO ILHIS (HISTORY, dNO, EDITNO, dDATE, ITEMCODE, CUST, KIND, BIGO,"
                    + " PRICE, EA, GUM, VAT, SA, DAECHE, EA2, BIGO2, JIJOM, BIGO3, OLDKEY)"
                    + " SELECT ?, dNO, EDITNO, dDATE, ITEMCODE, CUST, KIND, BIGO, PRICE, EA, GUM, VAT, SA, DAECHE, EA2,"
                    + " BIGO2, JIJOM, BIGO3, AUTOKEY FROM " + ilTable + " WHERE AUTOKEY = ?", history, id);
            if (saved != 1 || erpJdbcTemplate.update("DELETE FROM " + ilTable + " WHERE AUTOKEY = ?", id) != 1) {
                throw new IllegalStateException("다른 곳에서 전표가 변경되었습니다. 닫고 다시 열어 확인해 주세요.");
            }
        }
    }

    /**
     * ERP 발주(KIND=13)·매입(KIND=4) 전표 삭제. 경영박사에서 직접 만든 전표도 삭제할 수 있으며,
     * 삭제 전 ILHIS 에 원본을 백업하고 발주는 연결된 BALJU 행도 함께 삭제한다.
     * 매입 전표에 같은 전표번호의 지급(KIND=6) 내역이 붙어 있으면 삭제를 거부한다.
     */
    @Transactional("erpTransactionManager")
    public int deleteErpVoucher(String ilTable, String dDate, int dNo, int vendorCode, int kind,
            int expectedLines, java.math.BigDecimal expectedAmount, String actor) {
        if (kind != KIND_PURCHASE && kind != KIND_ORDER) {
            throw new IllegalArgumentException("삭제할 수 없는 전표 종류입니다.");
        }
        List<Map<String, Object>> rows = erpJdbcTemplate.queryForList(
                "SELECT AUTOKEY, ITEMCODE, ISNULL(EA, 0) AS EA, ISNULL(GUM, 0) AS GUM FROM " + ilTable
                        + " WITH (UPDLOCK, HOLDLOCK)"
                        + " WHERE KIND = ? AND dDATE = ? AND dNO = ? AND CUST = ?"
                        + " ORDER BY EDITNO, AUTOKEY",
                kind, dDate, dNo, vendorCode);
        if (rows.isEmpty()) {
            throw new IllegalStateException("전표를 찾을 수 없습니다(이미 삭제됐거나 없는 전표).");
        }
        java.math.BigDecimal actualAmount = java.math.BigDecimal.ZERO;
        List<Long> lineIds = new java.util.ArrayList<>(rows.size());
        List<Map<String, Object>> stockLines = new java.util.ArrayList<>(rows.size());
        for (Map<String, Object> row : rows) {
            Object gum = row.get("GUM");
            actualAmount = actualAmount.add(gum instanceof java.math.BigDecimal bd
                    ? bd : new java.math.BigDecimal(String.valueOf(gum == null ? 0 : gum)));
            lineIds.add(((Number) row.get("AUTOKEY")).longValue());
            stockLines.add(Map.of("itemCode", row.get("ITEMCODE"), "ea", row.get("EA")));
        }
        if (rows.size() != expectedLines || expectedAmount == null || actualAmount.compareTo(expectedAmount) != 0) {
            throw new IllegalStateException("다른 곳에서 전표가 변경되었습니다. 새로고침 후 다시 확인해 주세요.");
        }
        if (kind == KIND_PURCHASE) {
            Integer payments = erpJdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM " + ilTable + " WHERE KIND = 6 AND dDATE = ? AND dNO = ? AND CUST = ?",
                    Integer.class, dDate, dNo, vendorCode);
            if (payments != null && payments > 0) {
                throw new IllegalStateException("이 매입 전표에 연결된 지급 내역이 있어 삭제할 수 없습니다. 경영박사에서 확인해 주세요.");
            }
        }
        if (kind == KIND_ORDER) {
            for (Long id : lineIds) {
                erpJdbcTemplate.update("DELETE FROM BALJU WHERE AUTOKEYJ = ?", id);
            }
        }
        deleteLines(ilTable, lineIds, actor, kind == KIND_ORDER ? "(발주)" : "(외입)");
        if (kind == KIND_PURCHASE) {
            applyStockSideEffects(stockLines, -1);
        }
        return lineIds.size();
    }

    /** 지운 매출 줄만큼 재고를 되돌린다(재고 반영을 켠 경우에만). */
    void restoreSaleStock(List<Map<String, Object>> lines) {
        applyStockSideEffects(lines, 1);
    }

    /**
     * 당일 전표번호 채번. 우리끼리의 동시 저장은 앱 잠금으로 직렬화된다(주문 전송과 같은 잠금).
     * 경영박사가 미리 뽑아 둔 MAX+1 을 비켜 가려고 MAX+2 를 쓴다. 남은 경합은 INSERT 후 자기검증으로 잡는다.
     */
    int nextDno(String ilTable, String dDate) {
        ErpVoucherLock.acquire(erpJdbcTemplate, ilTable);
        Integer max = erpJdbcTemplate.queryForObject(
                "SELECT ISNULL(MAX(dNO),0) FROM " + ilTable + " WHERE dDATE = ?", Integer.class, dDate);
        return (max == null ? 0 : max) + 2;
    }

    /** 취소: BIGO2 태그가 붙은 우리 전표만 지운다. 남의 줄은 절대 건드리지 않는다. */
    @Transactional("erpTransactionManager")
    public void deleteVoucher(String requestId, String tag, String ilTable, String dDate, int dNo,
            int expectedLines, List<Map<String, Object>> lines) {
        // 발주 전표인 경우 경영박사 발주관리 테이블(BALJU)에서도 연결된 행을 삭제한다.
        try {
            erpJdbcTemplate.update(
                    "DELETE FROM BALJU WHERE AUTOKEYJ IN (SELECT AUTOKEY FROM " + ilTable + " WHERE dDATE = ? AND dNO = ? AND BIGO2 = ?)",
                    dDate, dNo, tag);
        } catch (Exception e) {
            // BALJU 테이블이 없거나 오류 발생 시에도 IL 테이블 취소는 진행
        }

        int deleted = erpJdbcTemplate.update(
                "DELETE FROM " + ilTable + " WHERE dDATE = ? AND dNO = ? AND BIGO2 = ?", dDate, dNo, tag);
        if (deleted != expectedLines) {
            // 경영박사에서 이미 수정/삭제했다는 뜻이다. 자동으로 맞추려 들지 않고 사람이 보게 한다.
            throw new IllegalStateException(
                    "삭제된 줄 수가 기록과 다릅니다(" + deleted + "/" + expectedLines + "). 경영박사에서 확인하세요.");
        }
        applyStockSideEffects(lines, -1);
    }

    /**
     * IL 테이블에만 들어가 있고 경영박사 BALJU 테이블에 누락된 발주 전표(KIND=13)를 동기화한다.
     * 키오스크에서 작성했으나 BALJU 에 없어 경영박사 [발주관리] 화면에 안 보이던 전표들을 복구한다.
     */
    @Transactional("erpTransactionManager")
    public int syncMissingBaljuRecords(String ilTable) {
        try {
            String syncSql = "INSERT INTO BALJU (dDATE, ITEMCODE, CUST, DATE2, PRICE, EA, EA2, JANEA, FOJANG, BALJUNO, PRINTED, AUTOKEYJ, SA, NABDATE) "
                    + "SELECT l.dDATE, l.ITEMCODE, l.CUST, NULL, l.PRICE, l.EA, 0, l.EA, ISNULL(l.BIGO, ''), "
                    + "REPLACE(l.dDATE, '.', '') + '-' + RIGHT('00000' + CAST(l.dNO AS VARCHAR), 5), "
                    + "NULL, l.AUTOKEY, 0, l.dDATE "
                    + "FROM " + ilTable + " l "
                    + "WHERE l.KIND = 13 "
                    + "AND NOT EXISTS (SELECT 1 FROM BALJU b WHERE b.AUTOKEYJ = l.AUTOKEY)";
            return erpJdbcTemplate.update(syncSql);
        } catch (Exception e) {
            return 0;
        }
    }

    /**
     * JEGO 반영 훅. 기본(NONE)은 아무것도 하지 않고 경영박사가 자기 규칙대로 반영하게 둔다.
     * 복제본에서 경영박사 입고 1건의 before/after 를 대조해 확정한 뒤에만 켠다.
     * sign 은 저장이면 +1, 취소면 -1.
     */
    private void applyStockSideEffects(List<Map<String, Object>> lines, int sign) {
        if (!"JEGO".equalsIgnoreCase(stockMode)) {
            if (!"NONE".equalsIgnoreCase(stockMode)) {
                throw new IllegalStateException("알 수 없는 erp.receiving.stock-mode: " + stockMode);
            }
            return;
        }
        for (Map<String, Object> line : lines) {
            erpJdbcTemplate.update("UPDATE ITEM SET JEGO = ISNULL(JEGO,0) + ? WHERE CODE = ?",
                    sign * ((Number) line.get("ea")).intValue(), line.get("itemCode"));
        }
    }
}
