package com.example.demo.service;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import com.example.demo.entity.ErpReceiptLog;
import com.example.demo.entity.ErpReceiptLogLine;
import com.example.demo.repository.ErpReceiptLogRepository;
import com.example.demo.util.HangulKeyboard;

import lombok.extern.slf4j.Slf4j;

/**
 * 관리자 화면에서 ERP 매입전표(입고)를 직접 넣는 기능.
 *
 * 경영박사(DrNet)는 동시접속 2대 제한이 있어 세 번째 담당자가 ERP 를 띄울 수 없다.
 * 그래서 입고만 이 화면에서 처리하고, ERP 에는 경영박사가 넣는 것과 같은 형태의
 * IL&lt;yy&gt; KIND=4(매입) 전표를 기록한다. 매출 전송(ErpOrderSender)과 같은 구조다.
 *
 * ITEM.JEGO(현재고)는 기본적으로 건드리지 않는다. 운영 데이터에서 확인해 보면
 * 기초이월 + 매입 - 매출 이 JEGO 와 일치하지 않는다(품목 103: 12+15-12=15 인데 JEGO=9).
 * JEGO 는 경영박사가 자체 규칙으로 유지하는 파생값이라, 우리가 더하면 이중가산되거나
 * 경영박사 재계산에 덮인다. 복제본에서 경영박사 입고 1건의 before/after 를 대조해
 * 확정한 뒤에만 erp.receiving.stock-mode 로 켠다.
 *
 * 거래명세서 자동 입력: 명세서를 올리면 ErpStatementService 가 OCR 서비스(statement-ocr/)로 읽어
 * 이 화면의 거래처·품목 줄을 채우고, 사람이 확인한 뒤 기존 preview → createVoucher 로 등록한다.
 * 아직 안 한 것(TODO): 확정한 품명 짝 저장(별칭), 단가 M당 환산, 반품(음수) 줄, OCR 이 안 될 때의 LLM 대체.
 * 2026-09-23 로컬 DR_ERP 에서 확인한 사실:
 * - 매입처 거래는 KIND=13(발주)이 먼저 찍히고 명세서가 오면 KIND=4(매입)로 다시 들어간다.
 *   명세서 줄은 같은 거래처의 최근 KIND=13 발주 줄과 먼저 대조한다.
 * - 명세서 품명은 ERP 품명과 다르다(예: "일반배관용 강관 304 NH (40S u)42.7x1.2x6000" =
 *   "수파이프 KS 3595 40A(42.7*1.2)"). 규격 숫자로 검색하고, 확정한 짝은 거래처별 별칭으로 저장한다.
 * - 파이프 명세서 단가는 M당이다. 수량은 본이고 ERP 단가는 공급가액 ÷ 수량(= M당 × 6)이다.
 * - 명세서 세액은 GUM/10 과 1원씩 다를 수 있다. 막지 말고 경고만 한다.
 * - GURAE.SAUP(사업자번호)는 매입처 172곳 중 6곳만 채워져 있어 거래처는 상호로 맞춘다.
 * 추출은 CPU OCR 이 먼저이고, OCR 로 안 되는 양식이 나오면 그때 LLM 을 붙인다.
 */
@Service
@Slf4j
public class ErpReceivingService {

    /** 우리가 넣은 전표만 골라내기 위한 BIGO2 태그. 매출 전송의 "KIOSK-" 와 구분된다. */
    private static final String TAG_PREFIX = "KIOSK-IN-";
    private static final String ORDER_TAG_PREFIX = "KIOSK-ORD-";

    private static final DateTimeFormatter ERP_DATE = DateTimeFormatter.ofPattern("yy.MM.dd");
    private static final DateTimeFormatter ERP_YEAR = DateTimeFormatter.ofPattern("yy");

    private static final long SUPPLIERS_CACHE_TTL_MS = 60_000L;

    private record SuppliersCache(long expiresAt, List<Map<String, Object>> rows) {}

    private final JdbcTemplate erpJdbcTemplate;
    private final ErpReceiptLogRepository receiptLogRepository;
    private final ErpReceivingWriter writer;
    private final java.util.Set<String> syncedBaljuTables = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private volatile SuppliersCache suppliersCache;

    @Value("${erp.receiving.write-enabled:false}")
    private boolean writeEnabled;

    /** 월마감된 과거 전표를 건드리지 않도록 입력 가능한 날짜 범위를 오늘 기준으로 제한한다. */
    @Value("${erp.receiving.date-window-days:7}")
    private int dateWindowDays;

    public ErpReceivingService(@Qualifier("erpJdbcTemplate") JdbcTemplate erpJdbcTemplate,
            ErpReceiptLogRepository receiptLogRepository,
            ErpReceivingWriter writer) {
        this.erpJdbcTemplate = erpJdbcTemplate;
        this.receiptLogRepository = receiptLogRepository;
        this.writer = writer;
    }

    // ── 읽기 ────────────────────────────────────────────────────────────────

    public Map<String, Object> status() {
        return Map.of(
                "writeEnabled", writeEnabled,
                "stockMode", writer.stockMode(),
                "dateWindowDays", dateWindowDays,
                "today", LocalDate.now().format(ERP_DATE));
    }

    /**
     * 품목 검색. 담당자가 수량만 넣으면 되도록 직전 매입의 매입처/단가를 같이 붙여 준다.
     * 숫자를 넣으면 품목코드 완전일치를 먼저 보여준다.
     */
    public List<Map<String, Object>> searchItems(String q) {
        String keyword = q == null ? "" : q.trim();
        if (keyword.isEmpty()) {
            throw new IllegalArgumentException("검색어를 입력하세요.");
        }
        List<Map<String, Object>> found = searchItemsExact(keyword);
        // 한영키를 안 누르고 쳤다면("dpfqh") 한글로 바꾼 검색어("엘보")로도 찾아 뒤에 붙인다.
        if (!HangulKeyboard.looksLikeMistypedHangul(keyword)) return found;
        String hangul = HangulKeyboard.toHangul(keyword);
        if (hangul.equals(keyword)) return found;
        Map<Object, Map<String, Object>> merged = new LinkedHashMap<>();
        for (Map<String, Object> row : found) merged.put(row.get("CODE"), row);
        for (Map<String, Object> row : searchItemsExact(hangul)) merged.putIfAbsent(row.get("CODE"), row);
        return new ArrayList<>(merged.values()).subList(0, Math.min(50, merged.size()));
    }

    private List<Map<String, Object>> searchItemsExact(String keyword) {
        String ilTable = ilTableFor(LocalDate.now());
        // 띄어쓰기로 나눈 낱말이 모두 품명이나 규격에 들어 있으면 찾는다("수도계량기 25" → 품명 수도계량기·규격 25).
        // 공백은 양쪽 다 지우고 비교해 "수도계량기닛플"로 쳐도 "수도계량기 닛플"이 나온다.
        String[] tokens = keyword.split("\\s+");
        String haystack = "REPLACE(i.ITEM,' ','') + '|' + REPLACE(ISNULL(i.GYU,''),' ','')";
        Integer code = parseIntOrNull(keyword);

        // 가나다순으로만 정렬하면 "피비"를 쳤을 때 "가위 피비용..." 이 먼저 올라온다.
        // 찾는 물건은 보통 친 글자로 시작하므로, 관련도를 먼저 보고 그 안에서 이름순으로 준다.
        //   0 품목코드 일치 · 1 품명이 첫 낱말로 시작 · 2 품명에 첫 낱말 포함 · 3 규격에만 포함
        String relevance = "CASE"
                + (code != null ? " WHEN i.CODE = ? THEN 0" : "")
                + " WHEN REPLACE(i.ITEM,' ','') LIKE ? THEN 1"
                + " WHEN REPLACE(i.ITEM,' ','') LIKE ? THEN 2"
                + " ELSE 3 END";

        String sql = ErpStockQuery.withCurrentStock("SELECT TOP 50 i.CODE, i.ITEM, i.GYU, COALESCE(s.quantity, 0) AS JEGO, i.PARTCODE,"
                + " LTRIM(RTRIM(ISNULL(i.DANWI,''))) AS DANWI,"
                // 경영박사 품목 조회 화면과 같은 값들이다(입고가=INPR, 출고A/B/C가=OUTA/OUTB/OUTC).
                + " ISNULL(i.INPR,0) AS INPR, ISNULL(i.OUTA,0) AS OUTA,"
                + " ISNULL(i.OUTB,0) AS OUTB, ISNULL(i.OUTC,0) AS OUTC,"
                + " p.CUST AS lastVendorCode, LTRIM(RTRIM(ISNULL(g.NAME,''))) AS lastVendorName,"
                + " p.PRICE AS lastPrice, p.dDATE AS lastDate"
                + " FROM [ITEM] i"
                + " LEFT JOIN current_stock s ON s.ITEMCODE = i.CODE"
                // 품목마다 OUTER APPLY 로 거래원장을 훑으면 검색 한 번에 0.5초가 걸려서, 직전 매입을 한 번에 구한다.
                + " LEFT JOIN (SELECT ITEMCODE, CUST, PRICE, dDATE, ROW_NUMBER() OVER (PARTITION BY ITEMCODE"
                + "            ORDER BY dDATE DESC, dNO DESC, EDITNO DESC) AS rn"
                + "            FROM " + ilTable + " WHERE KIND = " + ErpReceivingWriter.KIND_PURCHASE + ") p"
                + "   ON p.ITEMCODE = i.CODE AND p.rn = 1"
                + " LEFT JOIN GURAE g ON g.CODE = p.CUST"
                + " WHERE i.CODE >= 100 AND (("
                + String.join(" AND ", Collections.nCopies(tokens.length, haystack + " LIKE ?")) + ")"
                + (code != null ? " OR i.CODE = ?" : "") + ")"
                + " ORDER BY " + relevance + ", i.ITEM, i.GYU");

        List<Object> args = new ArrayList<>();
        for (String token : tokens) args.add("%" + token + "%");   // WHERE 낱말마다 LIKE
        if (code != null) args.add(code);     // WHERE i.CODE =
        if (code != null) args.add(code);     // ORDER BY CASE WHEN i.CODE =
        args.add(tokens[0] + "%");            // ORDER BY 품명이 첫 낱말로 시작
        args.add("%" + tokens[0] + "%");      // ORDER BY 품명에 첫 낱말 포함

        return erpJdbcTemplate.queryForList(sql, args.toArray());
    }

    /** 품목의 최근 거래(기본 50건). 올해·작년 원장을 합쳐 매입/매출/발주 등을 한 번에 보여준다. */
    public List<Map<String, Object>> recentTransactions(int itemCode) {
        return recentTransactions(itemCode, 50);
    }

    /** 품목의 최근 거래. 올해·작년 IL&lt;yy&gt; 테이블 중 존재하는 것만 합산해 최신순으로 limit 건 돌려준다. */
    public List<Map<String, Object>> recentTransactions(int itemCode, int limit) {
        int safeLimit = Math.max(1, Math.min(200, limit));
        LocalDate today = LocalDate.now(java.time.ZoneId.of("Asia/Seoul"));
        List<String> sources = new ArrayList<>();
        List<Object> args = new ArrayList<>();
        for (int year = today.getYear(); year >= today.getYear() - 1; year--) {
            String table = "IL" + String.format("%02d", year % 100);
            Integer exists = erpJdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM sys.tables WHERE name = ?", Integer.class, table);
            if (exists == null || exists == 0) continue;
            sources.add("SELECT dDATE, dNO, EDITNO, KIND, CUST, PRICE, EA, GUM, BIGO, BIGO2"
                    + " FROM [" + table + "] WHERE ITEMCODE = ?");
            args.add(itemCode);
        }
        if (sources.isEmpty()) return List.of();
        // GURAE 에도 dDATE 가 있어 접두어 없이 쓰면 ambiguous 로 깨진다.
        String sql = "SELECT TOP (" + safeLimit + ") l.dDATE, l.dNO, l.EDITNO, l.KIND, l.CUST, l.PRICE, l.EA, l.GUM,"
                + " LTRIM(RTRIM(ISNULL(g.NAME,''))) AS custName,"
                + " LTRIM(RTRIM(ISNULL(l.BIGO,''))) AS BIGO,"
                + " ISNULL(l.BIGO2,'') AS BIGO2"
                + " FROM (" + String.join(" UNION ALL ", sources) + ") l"
                + " LEFT JOIN GURAE g ON g.CODE = l.CUST"
                + " ORDER BY l.dDATE DESC, l.dNO DESC, l.EDITNO DESC";
        return erpJdbcTemplate.queryForList(sql, args.toArray());
    }

    /**
     * 발주 추천. 사람이 기준을 넣지 않고 품목별 실제 거래 이력으로 스스로 계산한다(읽기 전용).
     *
     * - 하루 판매량: 최근 30/90/365일 평균을 5:3:2 로 섞어 최근 추세에 무게를 둔다.
     * - 변동: 최근 13주 주간 판매량의 표준편차. 들쭉날쭉한 품목은 안전재고를 더 잡는다.
     * - 입고까지 걸리는 기간: 그 품목의 발주(KIND=13) 뒤 첫 매입(KIND=4)까지 걸린 날의 중앙값(없으면 5일).
     * - 발주 주기: 그 품목 매입일 간격의 중앙값(7~45일로 제한, 없으면 14일).
     * - 이미 넣은 발주: 최근 21일 발주 수량에서 그 뒤 입고된 수량을 뺀 만큼은 곧 들어올 재고로 본다.
     * - 발주점 = 하루 판매량 × 입고 기간 + 안전재고(95% 서비스 수준). 재고가 발주점 이하면 추천한다.
     * - 추천 수량 = 하루 판매량 × (입고 기간 + 발주 주기) + 안전재고 - (재고 + 입고 예정).
     * 현재고는 재고 조회(ErpStockQuery)와 같은 기준(당해 기초이월 + 오늘까지 매입·매출·기타 전표)으로 계산한다. 음수면 0 으로 보고 표시해 준다.
     */
    public Map<String, Object> reorderSuggestions() {
        final int history = 365;
        final double z = 1.65;
        LocalDate today = LocalDate.now();
        LocalDate from = today.minusDays(history - 1);

        // 판매(KIND=3): 품목별 "며칠 전" 배열
        Map<Integer, double[]> sales = new java.util.HashMap<>();
        // 발주(13)/매입(4): 품목별 (날짜, 종류, 거래처, 수량, 단가)
        Map<Integer, List<Object[]>> flows = new java.util.HashMap<>();
        for (int year = from.getYear(); year <= today.getYear(); year++) {
            String table = "IL" + String.format("%02d", year % 100);
            Integer exists = erpJdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM sys.tables WHERE name = ?", Integer.class, table);
            if (exists == null || exists == 0) continue;
            LocalDate partFrom = year == from.getYear() ? from : LocalDate.of(year, 1, 1);
            LocalDate partTo = year == today.getYear() ? today : LocalDate.of(year, 12, 31);
            erpJdbcTemplate.query(
                    "SELECT ITEMCODE, dDATE, KIND, CUST, EA, PRICE FROM " + table
                            + " WHERE KIND IN (3, 4, 13) AND dDATE BETWEEN ? AND ? AND ITEMCODE >= 100",
                    rs -> {
                        int item = rs.getInt("ITEMCODE");
                        LocalDate d;
                        try {
                            d = LocalDate.parse("20" + rs.getString("dDATE").trim().replace('.', '-'));
                        } catch (Exception e) {
                            return;
                        }
                        int ago = (int) java.time.temporal.ChronoUnit.DAYS.between(d, today);
                        if (ago < 0 || ago >= history) return;
                        int kind = rs.getInt("KIND");
                        double ea = rs.getDouble("EA");
                        if (kind == 3) {
                            sales.computeIfAbsent(item, k -> new double[history])[ago] += ea;
                        } else {
                            flows.computeIfAbsent(item, k -> new ArrayList<>())
                                    .add(new Object[] {d, kind, rs.getInt("CUST"), ea, rs.getDouble("PRICE")});
                        }
                    },
                    partFrom.format(ERP_DATE), partTo.format(ERP_DATE));
        }

        Map<Integer, Map<String, Object>> items = new java.util.HashMap<>();
        for (Map<String, Object> r : erpJdbcTemplate.queryForList(ErpStockQuery.withCurrentStock("""
                SELECT i.CODE, LTRIM(RTRIM(ISNULL(i.ITEM,''))) AS ITEM, LTRIM(RTRIM(ISNULL(i.GYU,''))) AS GYU,
                       LTRIM(RTRIM(ISNULL(i.DANWI,''))) AS DANWI, COALESCE(s.quantity, 0) AS JEGO,
                       ISNULL(i.INPR,0) AS INPR
                FROM [ITEM] i
                LEFT JOIN current_stock s ON s.ITEMCODE = i.CODE
                WHERE i.CODE >= 100
                """))) {
            items.put(((Number) r.get("CODE")).intValue(), r);
        }
        Map<Integer, String> vendorNames = new java.util.HashMap<>();
        for (Map<String, Object> r : erpJdbcTemplate.queryForList("SELECT CODE, LTRIM(RTRIM(ISNULL(NAME,''))) AS NAME FROM GURAE")) {
            vendorNames.put(((Number) r.get("CODE")).intValue(), String.valueOf(r.get("NAME")));
        }

        List<Map<String, Object>> rows = new ArrayList<>();
        for (Map.Entry<Integer, double[]> e : sales.entrySet()) {
            Map<String, Object> item = items.get(e.getKey());
            if (item == null) continue;
            double[] day = e.getValue();

            int saleDays = 0;
            int lastSale = -1;
            double s30 = 0, s90 = 0, s365 = 0;
            for (int i = 0; i < history; i++) {
                if (day[i] <= 0) continue;
                saleDays++;
                if (lastSale < 0) lastSale = i;
                s365 += day[i];
                if (i < 90) s90 += day[i];
                if (i < 30) s30 += day[i];
            }
            // 거의 안 팔리거나(연 3일 미만) 석 달 넘게 안 팔린 품목은 추천하지 않는다.
            if (saleDays < 3 || lastSale > 90) continue;
            double rate = 0.5 * (s30 / 30) + 0.3 * (s90 / 90) + 0.2 * (s365 / history);
            if (rate <= 0) continue;

            // 최근 13주 주간 판매량의 표준편차
            double[] week = new double[13];
            for (int i = 0; i < 91; i++) week[i / 7] += day[i];
            double mean = 0;
            for (double w : week) mean += w;
            mean /= week.length;
            double var = 0;
            for (double w : week) var += (w - mean) * (w - mean);
            double sigmaWeek = Math.sqrt(var / week.length);

            // 입고 기간(발주→매입)과 발주 주기(매입 간격), 입고 예정, 주 거래처
            List<Object[]> flow = flows.getOrDefault(e.getKey(), List.of());
            List<LocalDate> orders = new ArrayList<>();
            List<LocalDate> buys = new ArrayList<>();
            Map<Integer, Integer> vendorCount = new java.util.HashMap<>();
            Map<Integer, Object[]> vendorLast = new java.util.HashMap<>();
            double open13 = 0, in4 = 0;
            for (Object[] f : flow) {
                LocalDate d = (LocalDate) f[0];
                int kind = (Integer) f[1];
                boolean recent = d.isAfter(today.minusDays(22));
                if (kind == 13) {
                    orders.add(d);
                    if (recent) open13 += (Double) f[3];
                } else {
                    buys.add(d);
                    if (recent) in4 += (Double) f[3];
                    int cust = (Integer) f[2];
                    vendorCount.merge(cust, 1, Integer::sum);
                    Object[] last = vendorLast.get(cust);
                    if (last == null || ((LocalDate) last[0]).isBefore(d)) vendorLast.put(cust, f);
                }
            }
            java.util.Collections.sort(buys);
            List<Integer> leads = new ArrayList<>();
            for (LocalDate o : orders) {
                for (LocalDate b : buys) {
                    if (!b.isBefore(o)) {
                        long gap = java.time.temporal.ChronoUnit.DAYS.between(o, b);
                        if (gap <= 45) leads.add((int) gap);
                        break;
                    }
                }
            }
            int lead = leads.isEmpty() ? 5 : Math.max(1, Math.min(30, median(leads)));
            List<Integer> gaps = new ArrayList<>();
            List<LocalDate> distinctBuys = new ArrayList<>(new java.util.TreeSet<>(buys));
            for (int i = 1; i < distinctBuys.size(); i++) {
                gaps.add((int) java.time.temporal.ChronoUnit.DAYS.between(distinctBuys.get(i - 1), distinctBuys.get(i)));
            }
            int cycle = gaps.isEmpty() ? 14 : Math.max(7, Math.min(45, median(gaps)));
            double incoming = Math.max(0, open13 - in4);
            // 한 번 발주하는 기간(입고 기간 + 발주 주기) 동안 1개도 안 팔릴 만큼 느린 품목은 추천하지 않는다.
            if (rate * (lead + cycle) < 1) continue;

            double jego = ((Number) item.get("JEGO")).doubleValue();
            double stock = Math.max(jego, 0) + incoming;
            double safety = z * sigmaWeek * Math.sqrt(lead / 7.0);
            double reorderPoint = rate * lead + safety;
            if (stock > reorderPoint) continue;

            double daysLeft = jego <= 0 ? 0 : jego / rate;
            int qty = (int) Math.max(1, Math.ceil(rate * (lead + cycle) + safety - stock));
            int urgency = jego <= 0 ? 0 : (daysLeft < lead ? 1 : 2);

            Integer vendor = vendorCount.entrySet().stream()
                    .max(java.util.Map.Entry.<Integer, Integer>comparingByValue()).map(java.util.Map.Entry::getKey).orElse(null);
            Map<String, Object> row = new LinkedHashMap<>(item);
            row.put("dailyAvg", Math.round(rate * 100) / 100.0);
            row.put("leadDays", lead);
            row.put("reorderPoint", (int) Math.ceil(reorderPoint));
            row.put("daysLeft", Math.round(daysLeft * 10) / 10.0);
            row.put("incoming", (int) Math.round(incoming));
            row.put("suggestQty", qty);
            row.put("urgency", urgency); // 0 품절, 1 긴급(입고 전에 바닥), 2 권장
            row.put("negativeStock", jego < 0);
            if (vendor != null) {
                Object[] last = vendorLast.get(vendor);
                row.put("lastVendorCode", vendor);
                row.put("lastVendorName", vendorNames.getOrDefault(vendor, ""));
                row.put("lastPrice", last == null ? null : last[4]);
            }
            rows.add(row);
        }
        rows.sort(java.util.Comparator
                .comparingInt((Map<String, Object> r) -> (Integer) r.get("urgency"))
                .thenComparingDouble(r -> ((Number) r.get("daysLeft")).doubleValue())
                .thenComparing(r -> -((Number) r.get("dailyAvg")).doubleValue()));
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("from", from.toString());
        result.put("to", today.toString());
        result.put("items", rows);
        return result;
    }

    private static int median(List<Integer> values) {
        List<Integer> sorted = new ArrayList<>(values);
        java.util.Collections.sort(sorted);
        return sorted.get(sorted.size() / 2);
    }

    /** 구매처마다 마지막으로 매입한 단가. 재고는 품목 단위이므로 별도로 조회한다. (27개 연도 테이블 스캔이라 60초 캐시) */
    public List<Map<String, Object>> stockSuppliers() {
        long now = System.currentTimeMillis();
        SuppliersCache cached = suppliersCache;
        if (cached != null && now < cached.expiresAt()) {
            return cached.rows();
        }
        LocalDate today = LocalDate.now(java.time.ZoneId.of("Asia/Seoul"));
        List<String> sources = new ArrayList<>();
        for (String table : erpJdbcTemplate.queryForList(
                "SELECT name FROM sys.tables WHERE name LIKE 'IL[0-9][0-9]'", String.class)) {
            if (!table.matches("(?i)IL[0-9]{2}") || Integer.parseInt(table.substring(2)) > today.getYear() % 100) continue;
            sources.add("SELECT CUST, ITEMCODE, PRICE, dDATE, AUTOKEY FROM [" + table
                    + "] WHERE KIND=4 AND EA>0 AND ITEMCODE>=100 AND CUST IS NOT NULL");
        }
        if (sources.isEmpty()) return List.of();
        List<Map<String, Object>> rows = List.copyOf(erpJdbcTemplate.queryForList("""
                WITH purchases AS (%s), ranked AS (
                    SELECT *, ROW_NUMBER() OVER (PARTITION BY CUST, ITEMCODE ORDER BY dDATE DESC, AUTOKEY DESC) AS rn
                    FROM purchases WHERE dDATE <= ?
                )
                SELECT r.CUST AS vendorCode, LTRIM(RTRIM(g.NAME)) AS vendorName,
                       r.ITEMCODE AS itemCode, r.PRICE AS price, r.dDATE AS purchased
                FROM ranked r LEFT JOIN GURAE g ON g.CODE=r.CUST WHERE r.rn=1
                ORDER BY g.NAME, r.CUST
                """.formatted(String.join(" UNION ALL ", sources)), today.format(ERP_DATE)));
        suppliersCache = new SuppliersCache(now + SUPPLIERS_CACHE_TTL_MS, rows);
        return rows;
    }

    /** 재고 조회용 전체 품목. 검색 없이 처음부터 다 보여 주고 거르는 것은 화면에서 한다(약 5천 건). */
    public List<Map<String, Object>> stockList() {
        return erpJdbcTemplate.queryForList(ErpStockQuery.withCurrentStock("""
                SELECT i.CODE, LTRIM(RTRIM(ISNULL(i.ITEM,''))) AS ITEM, LTRIM(RTRIM(ISNULL(i.GYU,''))) AS GYU,
                       LTRIM(RTRIM(ISNULL(i.DANWI,''))) AS DANWI, COALESCE(s.quantity, 0) AS JEGO,
                       ISNULL(i.INPR,0) AS INPR, ISNULL(i.OUTA,0) AS OUTA, ISNULL(i.OUTB,0) AS OUTB
                FROM [ITEM] i
                LEFT JOIN current_stock s ON s.ITEMCODE = i.CODE
                WHERE i.CODE >= 100
                ORDER BY ITEM, GYU
                """));
    }

    /** 매입 거래처 목록. DANGA=1 이 입고(매입) 거래처다 - 판매 단가표가 없어 주문 화면에서는 제외된다. */
    public List<Map<String, Object>> vendors(String q) {
        String keyword = q == null ? "" : q.trim();
        if (keyword.isEmpty()) {
            return erpJdbcTemplate.queryForList(
                    "SELECT CODE, LTRIM(RTRIM(NAME)) AS NAME FROM GURAE WHERE DANGA = 1 ORDER BY NAME");
        }
        String sql = "SELECT TOP 50 CODE, LTRIM(RTRIM(NAME)) AS NAME FROM GURAE WHERE DANGA = 1 AND NAME LIKE ? ORDER BY NAME";
        List<Map<String, Object>> found = erpJdbcTemplate.queryForList(sql, "%" + keyword + "%");
        if (!HangulKeyboard.looksLikeMistypedHangul(keyword)) return found;
        Map<Object, Map<String, Object>> merged = new LinkedHashMap<>();
        for (Map<String, Object> row : found) merged.put(row.get("CODE"), row);
        for (Map<String, Object> row : erpJdbcTemplate.queryForList(sql, "%" + HangulKeyboard.toHangul(keyword) + "%")) {
            merged.putIfAbsent(row.get("CODE"), row);
        }
        return new ArrayList<>(merged.values()).subList(0, Math.min(50, merged.size()));
    }

    /** 경영박사 MSSQL의 실제 매입(KIND=4) 전표를 기간별로 조회한다. */
    public List<Map<String, Object>> erpHistory(String from, String to, String q, int kind) {
        return erpHistory(from, to, q, kind, "all");
    }

    public List<Map<String, Object>> erpHistory(String from, String to, String q, int kind, String searchBy) {
        String mode = normalizeHistorySearchBy(searchBy);
        List<Map<String, Object>> found = erpHistoryExact(from, to, q, kind, mode);
        String keyword = q == null ? "" : q.trim();
        // 한영키를 안 누르고 친 검색어도 한글로 바꿔 한 번 더 찾는다(품목/거래처 검색과 같은 규칙).
        if (!HangulKeyboard.looksLikeMistypedHangul(keyword)) return found;
        Map<String, Map<String, Object>> merged = new LinkedHashMap<>();
        for (Map<String, Object> row : found) merged.put(historyKey(row), row);
        for (Map<String, Object> row : erpHistoryExact(from, to, HangulKeyboard.toHangul(keyword), kind, mode)) {
            merged.putIfAbsent(historyKey(row), row);
        }
        List<Map<String, Object>> all = new ArrayList<>(merged.values());
        all.sort((a, b) -> {
            int dateCompare = String.valueOf(b.get("erpDate")).compareTo(String.valueOf(a.get("erpDate")));
            if (dateCompare != 0) return dateCompare;
            return Integer.compare(((Number) b.get("voucherNo")).intValue(), ((Number) a.get("voucherNo")).intValue());
        });
        return all;
    }

    private String normalizeHistorySearchBy(String searchBy) {
        if (searchBy == null || searchBy.isBlank()) return "all";
        String mode = searchBy.trim().toLowerCase(java.util.Locale.ROOT);
        return switch (mode) {
            case "all", "vendor", "item", "gyu" -> mode;
            default -> throw new IllegalArgumentException("검색 기준을 확인해 주세요.");
        };
    }

    private String historyKey(Map<String, Object> row) {
        return row.get("erpDate") + "|" + row.get("voucherNo") + "|" + row.get("vendorCode");
    }

    private List<Map<String, Object>> erpHistoryExact(String from, String to, String q, int kind, String searchBy) {
        String mode = normalizeHistorySearchBy(searchBy);
        if (kind != 3 && kind != ErpReceivingWriter.KIND_PURCHASE && kind != ErpReceivingWriter.KIND_ORDER) {
            throw new IllegalArgumentException("조회할 수 없는 전표 종류입니다.");
        }
        LocalDate fromDate = from == null || from.isBlank() ? LocalDate.now().withDayOfMonth(1) : LocalDate.parse(from);
        LocalDate toDate = to == null || to.isBlank() ? LocalDate.now() : LocalDate.parse(to);
        if (fromDate.isAfter(toDate)) throw new IllegalArgumentException("시작일은 종료일보다 늦을 수 없습니다.");
        if (fromDate.plusYears(2).isBefore(toDate)) throw new IllegalArgumentException("조회 기간은 2년 이내로 선택하세요.");
        String keyword = q == null ? "" : q.trim();

        List<Map<String, Object>> result = new ArrayList<>();
        for (int year = fromDate.getYear(); year <= toDate.getYear(); year++) {
            String table = "IL" + String.format("%02d", year % 100);
            Integer exists = erpJdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM sys.tables WHERE name = ?", Integer.class, table);
            if (exists == null || exists == 0) continue;
            if (kind == ErpReceivingWriter.KIND_ORDER && syncedBaljuTables.add(table)) {
                writer.syncMissingBaljuRecords(table);
            }
            LocalDate partFrom = year == fromDate.getYear() ? fromDate : LocalDate.of(year, 1, 1);
            LocalDate partTo = year == toDate.getYear() ? toDate : LocalDate.of(year, 12, 31);
            String searchClause = "";
            List<Object> args = new ArrayList<>();
            args.add(kind);
            args.add(partFrom.format(ERP_DATE));
            args.add(partTo.format(ERP_DATE));
            if (!keyword.isEmpty()) {
                String like = "%" + keyword + "%";
                switch (mode) {
                    case "vendor" -> {
                        searchClause = " AND g.NAME LIKE ?";
                        args.add(like);
                    }
                    case "item" -> {
                        searchClause = " AND EXISTS (SELECT 1 FROM " + table + " sx"
                                + " JOIN ITEM ix ON ix.CODE=sx.ITEMCODE"
                                + " WHERE sx.KIND=? AND sx.dDATE=l.dDATE AND sx.dNO=l.dNO AND sx.CUST=l.CUST"
                                + " AND ix.ITEM LIKE ?)";
                        args.add(kind);
                        args.add(like);
                    }
                    case "gyu" -> {
                        searchClause = " AND EXISTS (SELECT 1 FROM " + table + " sx"
                                + " JOIN ITEM ix ON ix.CODE=sx.ITEMCODE"
                                + " WHERE sx.KIND=? AND sx.dDATE=l.dDATE AND sx.dNO=l.dNO AND sx.CUST=l.CUST"
                                + " AND ix.GYU LIKE ?)";
                        args.add(kind);
                        args.add(like);
                    }
                    default -> {
                        searchClause = " AND (g.NAME LIKE ? OR EXISTS (SELECT 1 FROM " + table + " sx"
                                + " JOIN ITEM ix ON ix.CODE=sx.ITEMCODE"
                                + " WHERE sx.KIND=? AND sx.dDATE=l.dDATE AND sx.dNO=l.dNO AND sx.CUST=l.CUST"
                                + " AND (ix.ITEM LIKE ? OR ix.GYU LIKE ?)))";
                        args.add(like);
                        args.add(kind);
                        args.add(like);
                        args.add(like);
                    }
                }
            }
            String sql = "SELECT l.dDATE AS erpDate, l.dNO AS voucherNo, l.CUST AS vendorCode,"
                            + " LTRIM(RTRIM(ISNULL(g.NAME,''))) AS vendorName, COUNT(*) AS lineCount,"
                            + " SUM(CASE WHEN l.GUM < 0 THEN -l.GUM ELSE 0 END) AS returnsAmount, SUM(ISNULL(l.GUM,0)) AS totalAmount, SUM(ISNULL(l.VAT,0)) AS totalVat,"
                            + " LTRIM(RTRIM(ISNULL(MIN(i.ITEM),''))) AS firstItem, MIN(ISNULL(l.BIGO2,'')) AS tag"
                            + " FROM " + table + " l"
                            + " LEFT JOIN GURAE g ON g.CODE=l.CUST LEFT JOIN ITEM i ON i.CODE=l.ITEMCODE"
                            + " WHERE l.KIND=? AND l.dDATE BETWEEN ? AND ?" + searchClause
                            + " GROUP BY l.dDATE,l.dNO,l.CUST,g.NAME ORDER BY l.dDATE DESC,l.dNO DESC";
            result.addAll(erpJdbcTemplate.queryForList(sql, args.toArray()));
        }

        if (kind == 3) {
            result.forEach(row -> row.remove("tag"));
            result.sort((a, b) -> b.get("erpDate").toString().compareTo(a.get("erpDate").toString()));
            return result;
        }
        // 우리 화면에서 만든 살아 있는 전표만 취소 버튼을 허용한다.
        Map<String, ErpReceiptLog> local = new LinkedHashMap<>();
        for (ErpReceiptLog logRow : receiptLogRepository.findByErpDateBetweenOrderByCreatedAtDesc(
                fromDate.format(ERP_DATE), toDate.format(ERP_DATE))) {
            local.put(logRow.getErpDate() + "|" + logRow.getVoucherNo() + "|" + logRow.getVendorCode(), logRow);
        }
        for (Map<String, Object> row : result) {
            String key = row.get("erpDate") + "|" + row.get("voucherNo") + "|" + row.get("vendorCode");
            ErpReceiptLog logRow = local.get(key);
            row.put("localLogId", logRow != null && "CREATED".equals(logRow.getStatus()) ? logRow.getId() : null);
            row.put("status", "CREATED");
            // 이 화면에서 만든 발주 전표면 취소할 수 있도록 요청 ID 를 알려 준다.
            String tag = String.valueOf(row.remove("tag"));
            row.put("orderRequestId", kind == ErpReceivingWriter.KIND_ORDER && tag.startsWith(ORDER_TAG_PREFIX)
                    ? tag.substring(ORDER_TAG_PREFIX.length()) : null);
            String erpDate = String.valueOf(row.get("erpDate"));
            boolean cancellable = erpDate.matches("\\d{2}\\.\\d{2}\\.\\d{2}")
                    && withinDateWindow(LocalDate.parse("20" + erpDate.replace('.', '-')));
            row.put("cancellable", cancellable);
        }
        result.sort((a, b) -> {
            int dateCompare = String.valueOf(b.get("erpDate")).compareTo(String.valueOf(a.get("erpDate")));
            if (dateCompare != 0) return dateCompare;
            return Integer.compare(((Number) b.get("voucherNo")).intValue(), ((Number) a.get("voucherNo")).intValue());
        });
        return result;
    }

    public record SaleChange(long lineId, Long ea, Long price, String remark) {}
    /** changes 는 고친 줄, deletes 는 뺄 줄의 lineId, adds 는 새로 넣을 줄. 한 번에 모두 저장되거나 모두 취소된다. */
    public record SaleEdit(String date, int voucherNo, int vendorCode, String version, List<SaleChange> changes,
            List<Long> deletes, List<VoucherLine> adds) {}

    String saleReadOnly(LocalDate date) {
        if (!writeEnabled) return "ERP 기록이 꺼져 있습니다.";
        LocalDate today = LocalDate.now(java.time.ZoneId.of("Asia/Seoul"));
        if (date.isBefore(today.minusDays(dateWindowDays)) || date.isAfter(today.plusDays(dateWindowDays))) {
            return "수정 기간 밖의 전표입니다. 오늘 기준 " + dateWindowDays + "일 이내만 수정할 수 있습니다.";
        }
        return "";
    }

    List<Map<String,Object>> saleLines(String table, String date, int no, int customer, boolean lock) {
        String sql = """
                SELECT l.AUTOKEY AS lineId, l.EDITNO AS editNo, l.ITEMCODE AS itemCode,
                       RTRIM(i.ITEM) AS itemName, RTRIM(i.GYU) AS gyu, RTRIM(i.DANWI) AS danwi,
                       l.EA AS ea, l.PRICE AS price, ISNULL(l.GUM,0) AS gum, ISNULL(l.VAT,0) AS vat,
                       RTRIM(ISNULL(l.BIGO,'')) AS remark, RTRIM(ISNULL(l.BIGO3,'')) AS memo,
                       CASE WHEN l.BIGO2 LIKE 'KIOSK-%%' OR l.ORDERCODE IS NOT NULL THEN '연결 주문'
                            WHEN l.ITEMCODE >= 100 AND l.EA <> 0 AND l.EA = FLOOR(l.EA)
                              AND l.PRICE >= 0 AND l.PRICE = FLOOR(l.PRICE)
                              AND l.GUM = l.EA * l.PRICE AND ISNULL(l.EA2,0) = 0
                              AND ISNULL(l.VAT,0) IN (0,ROUND(l.GUM / 10.0,0,1)) THEN ''
                            ELSE '별도 금액·수량' END AS amountLock
                FROM %s l %s LEFT JOIN ITEM i ON i.CODE=l.ITEMCODE
                WHERE l.KIND=3 AND l.dDATE=? AND l.dNO=? AND l.CUST=?
                ORDER BY l.EDITNO, l.AUTOKEY
                """.formatted(table, lock ? "WITH (UPDLOCK,HOLDLOCK)" : "");
        return erpJdbcTemplate.queryForList(sql, date, no, customer);
    }

    String saleVersion(List<Map<String,Object>> lines) {
        try {
            var hash = java.security.MessageDigest.getInstance("SHA-256");
            for (var line : lines) {
                for (Object value : line.values()) {
                    String text = String.valueOf(value);
                    hash.update((text.length() + ":" + text).getBytes(java.nio.charset.StandardCharsets.UTF_8));
                }
            }
            return java.util.HexFormat.of().formatHex(hash.digest());
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    @org.springframework.transaction.annotation.Transactional("erpTransactionManager")
    public Map<String,Object> editSale(SaleEdit edit, String actor) {
        if (edit.date() == null || !edit.date().matches("[0-9]{2}\\.[0-9]{2}\\.[0-9]{2}")
                || edit.changes() == null) {
            throw new IllegalArgumentException("수정할 전표와 변경 내용을 확인해 주세요.");
        }
        LocalDate date = LocalDate.parse("20" + edit.date().replace('.', '-'));
        String reason = saleReadOnly(date);
        if (!reason.isEmpty()) throw new IllegalStateException(reason);
        String table = ilTableFor(date);
        var current = saleLines(table, edit.date(), edit.voucherNo(), edit.vendorCode(), true);
        if (!saleVersion(current).equals(edit.version())) {
            throw new IllegalStateException("다른 곳에서 전표가 변경되었습니다. 닫고 다시 열어 확인해 주세요.");
        }
        List<Long> deletes = edit.deletes() == null ? List.of() : edit.deletes().stream().distinct().toList();
        List<VoucherLine> adds = edit.adds() == null ? List.of() : edit.adds();
        if (edit.changes().isEmpty() && deletes.isEmpty() && adds.isEmpty()) {
            throw new IllegalArgumentException("수정할 전표와 변경 내용을 확인해 주세요.");
        }
        Map<Long, Map<String,Object>> byId = new LinkedHashMap<>();
        current.forEach(line -> byId.put(((Number) line.get("lineId")).longValue(), line));
        if (!deletes.isEmpty() || !adds.isEmpty()) {
            requireUnlinked(current);
            if (current.size() - deletes.size() + adds.size() < 1) {
                throw new IllegalArgumentException("모든 품목을 뺄 수는 없습니다. 전표 취소를 사용하세요.");
            }
            List<Map<String,Object>> removed = new ArrayList<>();
            for (Long id : deletes) {
                var old = byId.remove(id);
                if (old == null) throw new IllegalArgumentException("뺄 행을 확인해 주세요.");
                removed.add(old);
            }
            if (!adds.isEmpty()) {
                ErpVoucherLock.acquire(erpJdbcTemplate, table);
                boolean vat = current.stream().anyMatch(line -> ((Number) line.get("vat")).longValue() != 0);
                writer.appendSaleLines(table, edit.date(), edit.voucherNo(), edit.vendorCode(), "WEB-EDIT",
                        buildSaleLines(adds, vat));
            }
            writer.deleteLines(table, deletes, actor);
            writer.restoreSaleStock(removed);
            log.info("ERP 매출 줄 추가·삭제 actor={} date={} no={} 추가={} 삭제={}", actor, edit.date(),
                    edit.voucherNo(), adds.size(), deletes);
        }
        for (SaleChange change : edit.changes()) {
            var old = byId.remove(change.lineId());
            if (old == null || change.remark() == null || change.remark().length() > 255) {
                throw new IllegalArgumentException("수정할 행 또는 적요를 확인해 주세요.");
            }
            boolean financial = change.ea() != null || change.price() != null;
            List<Object> args = new ArrayList<>();
            String set = "BIGO=?";
            args.add(change.remark());
            if (financial) {
                if (!"".equals(old.get("amountLock")) || change.ea() == null || change.price() == null
                        || change.ea() == 0 || change.ea() < -999999 || change.ea() > 999999
                        || change.price() < 0 || change.price() > 2147483647L) {
                    throw new IllegalArgumentException("수량·단가를 수정할 수 없는 행이거나 범위를 벗어났습니다.");
                }
                long gum = change.ea() * change.price();
                long vat = ((Number) old.get("vat")).longValue() == 0 ? 0 : gum / 10;
                set += ", EA=?, PRICE=?, GUM=?, VAT=?";
                Collections.addAll(args, change.ea(), change.price(), gum, vat);
                long delta = ((Number) old.get("ea")).longValue() - change.ea();
                if (delta != 0 && "JEGO".equalsIgnoreCase(writer.stockMode())) {
                    if (erpJdbcTemplate.update("UPDATE ITEM SET JEGO=ISNULL(JEGO,0)+? WHERE CODE=?",
                            delta, old.get("itemCode")) != 1) throw new IllegalStateException("재고 반영 실패");
                }
            }
            Collections.addAll(args, change.lineId(), edit.date(), edit.voucherNo(), edit.vendorCode());
            int updated = erpJdbcTemplate.update("UPDATE " + table + " SET " + set
                    + " WHERE AUTOKEY=? AND KIND=3 AND dDATE=? AND dNO=? AND CUST=?", args.toArray());
            if (updated != 1) throw new IllegalStateException("매출 전표 수정 실패");
            log.info("ERP 매출 수정 actor={} date={} no={} line={} ea={}→{} price={}→{}",
                    actor, edit.date(), edit.voucherNo(), change.lineId(), old.get("ea"), change.ea(),
                    old.get("price"), change.price());
        }
        return erpHistoryDetail(edit.date(), edit.voucherNo(), edit.vendorCode(), 3);
    }

    /** 키오스크 주문에서 온 전표는 주문 내역과 어긋나므로 줄을 넣고 빼거나 취소할 수 없다. */
    static void requireUnlinked(List<Map<String,Object>> lines) {
        if (lines.stream().anyMatch(line -> "연결 주문".equals(line.get("amountLock")))) {
            throw new IllegalStateException("키오스크 주문과 연결된 전표는 품목을 넣고 빼거나 취소할 수 없습니다.");
        }
    }

    /** 매출 줄 검증과 금액 계산. 반품은 음수 수량이다. */
    List<Map<String,Object>> buildSaleLines(List<VoucherLine> lines, boolean withVat) {
        List<Map<String,Object>> rows = new ArrayList<>();
        for (VoucherLine line : lines) {
            if (line.itemCode() == null) throw new IllegalArgumentException("품목 코드가 없습니다.");
            Map<String,Object> item = findItem(line.itemCode());
            if (line.ea() == null || line.ea() == 0 || Math.abs((long) line.ea()) > 999999) {
                throw new IllegalArgumentException("수량을 확인해 주세요: " + item.get("ITEM"));
            }
            if (line.price() == null || line.price() < 0) {
                throw new IllegalArgumentException("단가를 확인해 주세요: " + item.get("ITEM"));
            }
            String remark = line.remark() == null ? "" : line.remark().trim();
            if (remark.length() > 255) throw new IllegalArgumentException("적요는 255자까지 입력할 수 있습니다.");
            long gum = (long) line.price() * line.ea();
            Map<String,Object> row = new LinkedHashMap<>();
            row.put("editNo", rows.size() + 1);
            row.put("itemCode", line.itemCode());
            row.put("ea", line.ea());
            row.put("price", line.price());
            row.put("gum", gum);
            row.put("vat", withVat ? gum / 10 : 0L);
            row.put("remark", remark);
            rows.add(row);
        }
        return rows;
    }

    /** 매출 전표와 같은 번호로 들어간 입금(현금·이체 5, 카드 11) 줄. */
    List<Map<String,Object>> salePayments(String table, String date, int no, int customer) {
        return erpJdbcTemplate.queryForList("SELECT AUTOKEY AS lineId, KIND AS kind, GUM AS amount,"
                + " LTRIM(RTRIM(ISNULL(BIGO,''))) AS memo FROM " + table
                + " WHERE KIND IN (5,11) AND dDATE=? AND dNO=? AND CUST=? ORDER BY EDITNO", date, no, customer);
    }

    public Map<String, Object> erpHistoryDetail(String date, int voucherNo, int vendorCode, int kind) {
        if (kind != 3 && kind != ErpReceivingWriter.KIND_PURCHASE && kind != ErpReceivingWriter.KIND_ORDER) {
            throw new IllegalArgumentException("조회할 수 없는 전표 종류입니다.");
        }
        LocalDate parsed = LocalDate.parse("20" + date.replace('.', '-'));
        String table = ilTableFor(parsed);
        List<Map<String, Object>> lines = kind == 3
                ? saleLines(table, date, voucherNo, vendorCode, false)
                : erpJdbcTemplate.queryForList(
                "SELECT l.EDITNO AS editNo,l.ITEMCODE AS itemCode,LTRIM(RTRIM(ISNULL(i.ITEM,''))) AS itemName,"
                        + " LTRIM(RTRIM(ISNULL(i.GYU,''))) AS gyu,LTRIM(RTRIM(ISNULL(i.DANWI,''))) AS danwi,"
                        + " l.EA AS ea,l.PRICE AS price,ISNULL(l.GUM,0) AS gum,ISNULL(l.VAT,0) AS vat,"
                        + " LTRIM(RTRIM(ISNULL(l.BIGO,''))) AS remark, LTRIM(RTRIM(ISNULL(l.BIGO3,''))) AS memo"
                        + " FROM " + table + " l LEFT JOIN ITEM i ON i.CODE=l.ITEMCODE"
                        + " WHERE l.KIND=? AND l.dDATE=? AND l.dNO=? AND l.CUST=? ORDER BY l.EDITNO",
                kind, date, voucherNo, vendorCode);
        if (lines.isEmpty()) throw new IllegalArgumentException("ERP 전표를 찾을 수 없습니다.");
        if (kind == ErpReceivingWriter.KIND_ORDER) {
            // 발주 줄은 BIGO 가 단위다. 적요는 우리가 BIGO3 에 넣는다.
            Map<Integer, Map<String, Object>> extra = new java.util.HashMap<>();
            for (Map<String, Object> r : erpJdbcTemplate.queryForList(
                    "SELECT EDITNO, LTRIM(RTRIM(ISNULL(BIGO,''))) AS unit, LTRIM(RTRIM(ISNULL(BIGO3,''))) AS memo"
                            + " FROM " + table + " WHERE KIND=? AND dDATE=? AND dNO=? AND CUST=?",
                    kind, date, voucherNo, vendorCode)) {
                extra.put(((Number) r.get("EDITNO")).intValue(), r);
            }
            for (Map<String, Object> line : lines) {
                Map<String, Object> e = extra.get(((Number) line.get("editNo")).intValue());
                if (e == null) continue;
                String unit = String.valueOf(e.get("unit"));
                if (!unit.isEmpty()) line.put("danwi", unit);
                line.put("remark", e.get("memo"));
            }
        }
        String vendorName = vendorName(vendorCode);
        long amount = lines.stream().mapToLong(line -> ((Number) line.get("gum")).longValue()).sum();
        long vat = lines.stream().mapToLong(line -> ((Number) line.get("vat")).longValue()).sum();
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("erpDate", date); detail.put("ilTable", table); detail.put("voucherNo", voucherNo);
        detail.put("vendorCode", vendorCode); detail.put("vendorName", vendorName);
        detail.put("status", "CREATED"); detail.put("totalAmount", amount); detail.put("totalVat", vat);
        if (kind == 3) {
            detail.put("readOnlyReason", saleReadOnly(parsed));
            detail.put("version", saleVersion(lines));
            detail.put("payments", salePayments(table, date, voucherNo, vendorCode));
        } else {
            detail.put("cancellable", withinDateWindow(parsed));
        }
        detail.put("lines", lines);
        return detail;
    }

    /** 이 화면에서 등록한 전표의 머리와 실제 ERP 품목 행을 상세 조회한다. */
    public Map<String, Object> historyDetail(long id) {
        ErpReceiptLog logRow = receiptLogRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("입고 이력을 찾을 수 없습니다: " + id));

        List<Map<String, Object>> lines = erpJdbcTemplate.queryForList(
                "SELECT l.EDITNO AS editNo, l.ITEMCODE AS itemCode,"
                        + " LTRIM(RTRIM(ISNULL(i.ITEM,''))) AS itemName,"
                        + " LTRIM(RTRIM(ISNULL(i.GYU,''))) AS gyu,"
                        + " LTRIM(RTRIM(ISNULL(i.DANWI,''))) AS danwi,"
                        + " l.EA AS ea, l.PRICE AS price, l.GUM AS gum,"
                        + " ISNULL(l.VAT,0) AS vat, LTRIM(RTRIM(ISNULL(l.BIGO,''))) AS remark"
                        + " FROM " + logRow.getIlTable() + " l LEFT JOIN ITEM i ON i.CODE = l.ITEMCODE"
                        + " WHERE l.dDATE = ? AND l.dNO = ? AND l.KIND = ? AND l.CUST = ?"
                        + " AND l.BIGO2 = ? ORDER BY l.EDITNO",
                logRow.getErpDate(), logRow.getVoucherNo(), ErpReceivingWriter.KIND_PURCHASE,
                Integer.valueOf(logRow.getVendorCode()), TAG_PREFIX + logRow.getRequestId());

        // 취소된 전표는 ERP 행이 이미 지워졌으므로 로컬 보조 이력을 사용한다.
        if (lines.isEmpty()) {
            lines = logRow.getLines().stream().map(line -> {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("editNo", line.getEditNo());
                item.put("itemCode", line.getItemCode());
                item.put("itemName", line.getItemName());
                item.put("gyu", "");
                item.put("danwi", "");
                item.put("ea", line.getEa());
                item.put("price", line.getPrice());
                item.put("gum", line.getGum());
                item.put("vat", line.getVat());
                item.put("remark", logRow.getMemo() == null ? "" : logRow.getMemo());
                return item;
            }).toList();
        }

        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("id", logRow.getId());
        detail.put("erpDate", logRow.getErpDate());
        detail.put("ilTable", logRow.getIlTable());
        detail.put("voucherNo", logRow.getVoucherNo());
        detail.put("vendorCode", logRow.getVendorCode());
        detail.put("vendorName", logRow.getVendorName());
        detail.put("memo", logRow.getMemo());
        detail.put("status", logRow.getStatus());
        detail.put("createdBy", logRow.getCreatedBy());
        detail.put("createdAt", logRow.getCreatedAt());
        detail.put("totalAmount", logRow.getTotalAmount());
        detail.put("totalVat", lines.stream().mapToLong(line -> ((Number) line.get("vat")).longValue()).sum());
        detail.put("lines", lines);
        return detail;
    }

    // ── 미리보기 ────────────────────────────────────────────────────────────

    /** 쓰기 없이, 실제로 INSERT 될 IL 행을 그대로 계산해 돌려준다. */
    public Map<String, Object> preview(VoucherRequest request) {
        Voucher voucher = build(request);
        return Map.of(
                "ilTable", voucher.ilTable,
                "dDate", voucher.dDate,
                "dNo", voucher.dNo,
                "vendorCode", voucher.vendorCode,
                "vendorName", voucher.vendorName,
                "totalAmount", voucher.totalAmount,
                "totalVat", voucher.totalVat,
                "tag", voucher.tag,
                "stockMode", writer.stockMode(),
                "lines", voucher.lines);
    }

    // ── 쓰기 ────────────────────────────────────────────────────────────────

    /**
     * 전표 저장. ERP 를 한 트랜잭션으로 묶고, 로컬 이력은 커밋 이후 별도로 남긴다.
     * (두 DB 라 2PC 가 없다. ERP 가 진실의 원천이고 이력은 보조다.)
     */
    public Map<String, Object> createVoucher(VoucherRequest request, String actor) {
        if (!writeEnabled) {
            throw new IllegalStateException("읽기 전용 모드입니다. 관리자에게 문의하세요. (erp.receiving.write-enabled)");
        }
        Voucher voucher = build(request);

        Optional<ErpReceiptLog> already = receiptLogRepository.findByRequestId(voucher.requestId);
        if (already.isPresent() && "CREATED".equals(already.get().getStatus())) {
            log.info("입고 전표 {} 는 이미 처리됨", voucher.requestId);
            return result(already.get(), true);
        }

        // 전표번호는 ERP 트랜잭션 안에서 채번된다. build() 가 미리 계산한 값은 미리보기용 추정치일 뿐이다.
        voucher.dNo = writer.insertVoucher(voucher.requestId, voucher.tag, voucher.ilTable, voucher.dDate,
                voucher.vendorCode, voucher.memo, voucher.lines, actor);
        ErpReceiptLog saved = saveLog(voucher, actor);
        suppliersCache = null;
        log.info("ERP 입고 전표 저장: {} {} dNO={} {}줄 {}원", voucher.ilTable, voucher.dDate, voucher.dNo,
                voucher.lines.size(), voucher.totalAmount);
        return result(saved, false);
    }

    /**
     * ERP 발주·매입 전표 통합 삭제. 경영박사에서 직접 만든 전표도 허용 기간 내라면 삭제할 수 있다.
     * 매입 전표에 대응하는 로컬 이력(ErpReceiptLog)이 있으면 함께 CANCELLED 로 표시한다.
     */
    public Map<String, Object> deleteErpVoucher(VoucherDeleteRequest request, String actor) {
        if (!writeEnabled) {
            throw new IllegalStateException("읽기 전용 모드입니다.");
        }
        if (request == null || (request.kind() != ErpReceivingWriter.KIND_PURCHASE && request.kind() != ErpReceivingWriter.KIND_ORDER)
                || request.date() == null || !request.date().matches("\\d{2}\\.\\d{2}\\.\\d{2}")
                || request.expectedLines() <= 0 || request.expectedAmount() == null) {
            throw new IllegalArgumentException("삭제할 전표 정보를 확인해 주세요.");
        }
        LocalDate parsed = LocalDate.parse("20" + request.date().replace('.', '-'));
        checkDateWindow(parsed);
        int deleted = writer.deleteErpVoucher(ilTableFor(parsed), request.date(), request.voucherNo(),
                request.vendorCode(), request.kind(), request.expectedLines(), request.expectedAmount(), actor);
        if (request.kind() == ErpReceivingWriter.KIND_PURCHASE) {
            suppliersCache = null;
            for (ErpReceiptLog logRow : receiptLogRepository.findByErpDateBetweenOrderByCreatedAtDesc(
                    request.date(), request.date())) {
                if ("CREATED".equals(logRow.getStatus())
                        && logRow.getVoucherNo() == request.voucherNo()
                        && String.valueOf(request.vendorCode()).equals(logRow.getVendorCode())) {
                    logRow.setStatus("CANCELLED");
                    logRow.setCancelledAt(LocalDateTime.now());
                    logRow.setCancelledBy(actor);
                    receiptLogRepository.save(logRow);
                }
            }
        }
        log.info("ERP 전표 삭제 actor={} kind={} date={} no={} vendor={} lines={}",
                actor, request.kind(), request.date(), request.voucherNo(), request.vendorCode(), deleted);
        return Map.of("cancelled", true, "deleted", deleted);
    }

    /** 취소: BIGO2 태그가 붙은 우리 전표만 지운다. 남의 줄은 절대 건드리지 않는다. */
    public Map<String, Object> cancelVoucher(Long logId, String actor) {
        if (!writeEnabled) {
            throw new IllegalStateException("읽기 전용 모드입니다.");
        }
        ErpReceiptLog logRow = receiptLogRepository.findById(logId)
                .orElseThrow(() -> new IllegalArgumentException("입고 이력을 찾을 수 없습니다: " + logId));
        if (!"CREATED".equals(logRow.getStatus())) {
            throw new IllegalStateException("이미 취소된 전표입니다.");
        }
        checkDateWindow(LocalDate.parse("20" + logRow.getErpDate().replace('.', '-')));

        List<Map<String, Object>> lines = logRow.getLines().stream()
                .map(l -> Map.<String, Object>of("itemCode", l.getItemCode(), "ea", l.getEa()))
                .toList();
        writer.deleteVoucher(logRow.getRequestId(), TAG_PREFIX + logRow.getRequestId(), logRow.getIlTable(),
                logRow.getErpDate(), logRow.getVoucherNo(), logRow.getLineCount(), lines);

        logRow.setStatus("CANCELLED");
        logRow.setCancelledAt(LocalDateTime.now());
        logRow.setCancelledBy(actor);
        receiptLogRepository.save(logRow);
        suppliersCache = null;
        return Map.of("cancelled", true, "id", logRow.getId());
    }

    private ErpReceiptLog saveLog(Voucher voucher, String actor) {
        ErpReceiptLog row = new ErpReceiptLog();
        row.setRequestId(voucher.requestId);
        row.setIlTable(voucher.ilTable);
        row.setErpDate(voucher.dDate);
        row.setVoucherNo(voucher.dNo);
        row.setVendorCode(voucher.vendorCode);
        row.setVendorName(voucher.vendorName);
        row.setTotalAmount(voucher.totalAmount);
        row.setLineCount(voucher.lines.size());
        row.setMemo(voucher.memo);
        row.setCreatedBy(actor);
        row.setCreatedAt(LocalDateTime.now());
        row.setStatus("CREATED");
        for (Map<String, Object> line : voucher.lines) {
            ErpReceiptLogLine l = new ErpReceiptLogLine();
            l.setEditNo((Integer) line.get("editNo"));
            l.setItemCode(String.valueOf(line.get("itemCode")));
            l.setItemName(String.valueOf(line.get("itemName")));
            l.setEa((Integer) line.get("ea"));
            l.setPrice((Integer) line.get("price"));
            l.setGum((Long) line.get("gum"));
            l.setVat((Long) line.get("vat"));
            row.addLine(l);
        }
        return receiptLogRepository.save(row);
    }

    /**
     * 발주서 머리에 찍을 우리 회사 정보. 경영박사 설정 테이블(sqCFGSV)에서 읽는다.
     * 같은 테이블에 라이선스/시리얼 값도 있으므로 필요한 항목만 골라서 준다.
     */
    public Map<String, Object> company() {
        Map<String, String> fields = new LinkedHashMap<>();
        fields.put("COMPANY", "name");
        fields.put("COMPMAN", "ceo");
        fields.put("COMPNO", "bizNo");
        fields.put("COMPJUSO", "address");
        fields.put("COMPUP", "bizType");
        fields.put("COMPJONG", "bizItem");
        fields.put("COMPTEL", "tel");
        fields.put("COMPFAX", "fax");
        Map<String, Object> out = new LinkedHashMap<>();
        fields.values().forEach(k -> out.put(k, ""));
        for (Map<String, Object> row : erpJdbcTemplate.queryForList(
                "SELECT FIELD, DATA FROM sqCFGSV WHERE FIELD IN (" + String.join(",", Collections.nCopies(fields.size(), "?")) + ")",
                fields.keySet().toArray())) {
            String key = fields.get(String.valueOf(row.get("FIELD")).trim());
            if (key != null && row.get("DATA") != null) out.put(key, String.valueOf(row.get("DATA")).trim());
        }
        return out;
    }

    // ── 발주(KIND=13) ────────────────────────────────────────────────────────

    /** 발주 미리보기. 입고와 같은 검증/계산을 쓰고 태그만 발주용이다. */
    public Map<String, Object> previewOrder(VoucherRequest request) {
        Voucher voucher = build(request, ORDER_TAG_PREFIX);
        return Map.of(
                "ilTable", voucher.ilTable,
                "dDate", voucher.dDate,
                "dNo", voucher.dNo,
                "vendorCode", voucher.vendorCode,
                "vendorName", voucher.vendorName,
                "totalAmount", voucher.totalAmount,
                "totalVat", voucher.totalVat,
                "tag", voucher.tag,
                "stockMode", "NONE", // 발주는 재고를 움직이지 않는다
                "lines", voucher.lines);
    }

    /**
     * 발주 전표 기록(ERP 거래원장 KIND=13). 입고 입력과 같은 형태로 매입처 하나에 전표 하나다.
     * 같은 품목을 다른 회사에도 시키려면 매입처를 바꿔 전표를 하나 더 만든다.
     * 발주는 재고를 바꾸지 않는다 - 물건이 와서 KIND=4 로 입고 처리될 때 반영된다.
     */
    public Map<String, Object> createOrder(VoucherRequest request, String actor) {
        if (!writeEnabled) {
            throw new IllegalStateException("읽기 전용 모드입니다. 관리자에게 문의하세요. (erp.receiving.write-enabled)");
        }
        Voucher voucher = build(request, ORDER_TAG_PREFIX);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("requestId", voucher.requestId);
        out.put("ilTable", voucher.ilTable);
        out.put("dDate", voucher.dDate);
        out.put("vendorName", voucher.vendorName);
        out.put("lineCount", voucher.lines.size());
        out.put("totalAmount", voucher.totalAmount);

        // 멱등: 같은 요청을 다시 보내면 이미 저장된 전표를 돌려준다(태그로 원장에서 찾는다).
        Map<String, Object> existing = locateOrder(voucher.tag, LocalDate.parse(request.date() == null || request.date().isBlank()
                ? LocalDate.now().toString() : request.date()));
        if (existing != null) {
            out.put("dNo", existing.get("dNo"));
            out.put("duplicate", true);
            return out;
        }
        int dNo = writer.insertVoucher(ErpReceivingWriter.KIND_ORDER, voucher.requestId, voucher.tag,
                voucher.ilTable, voucher.dDate, voucher.vendorCode, voucher.memo, voucher.lines, actor);
        log.info("ERP 발주 전표 저장: {} {} dNO={} 거래처={} {}줄 {}원", voucher.ilTable, voucher.dDate, dNo,
                voucher.vendorCode, voucher.lines.size(), voucher.totalAmount);
        out.put("dNo", dNo);
        out.put("duplicate", false);
        return out;
    }

    /**
     * 추적 태그로 원장의 발주 전표를 찾는다. 입고일 ±허용 일수 안의 해(年) 테이블만 본다(월마감 보호 범위와 같다).
     * 없으면 null. (별도 멱등 테이블을 두지 않고 원장 줄의 BIGO2 태그를 기준으로 삼는다.)
     */
    private Map<String, Object> locateOrder(String tag, LocalDate around) {
        java.util.Set<String> tables = new java.util.LinkedHashSet<>();
        tables.add(ilTableFor(around));
        tables.add(ilTableFor(around.minusDays(dateWindowDays)));
        tables.add(ilTableFor(around.plusDays(dateWindowDays)));
        for (String table : tables) {
            Integer exists = erpJdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM sys.tables WHERE name = ?", Integer.class, table);
            if (exists == null || exists == 0) continue;
            List<Map<String, Object>> rows = erpJdbcTemplate.queryForList(
                    "SELECT dDATE, dNO, COUNT(*) AS n FROM " + table + " WHERE BIGO2 = ? AND KIND = ? GROUP BY dDATE, dNO",
                    tag, ErpReceivingWriter.KIND_ORDER);
            if (rows.isEmpty()) continue;
            Map<String, Object> row = rows.get(0);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ilTable", table);
            out.put("dDate", String.valueOf(row.get("dDATE")).trim());
            out.put("dNo", ((Number) row.get("dNO")).intValue());
            out.put("lines", ((Number) row.get("n")).intValue());
            return out;
        }
        return null;
    }

    /** 발주 전표 취소. BIGO2 태그가 맞는 우리 줄만 지운다. */
    public Map<String, Object> cancelOrder(String requestId) {
        if (!writeEnabled) {
            throw new IllegalStateException("읽기 전용 모드입니다.");
        }
        String tag = ORDER_TAG_PREFIX + requestId;
        Map<String, Object> found = locateOrder(tag, LocalDate.now());
        if (found == null) throw new IllegalArgumentException("발주 전표를 찾을 수 없습니다(이미 취소됐거나 없는 전표): " + requestId);
        String dDate = String.valueOf(found.get("dDate"));
        checkDateWindow(LocalDate.parse("20" + dDate.replace('.', '-')));
        writer.deleteVoucher(requestId, tag, String.valueOf(found.get("ilTable")), dDate,
                ((Number) found.get("dNo")).intValue(), ((Number) found.get("lines")).intValue(), List.of());
        return Map.of("cancelled", true, "requestId", requestId);
    }

    // ── 조립/검증 ───────────────────────────────────────────────────────────

    /** 요청을 검증해 실제 INSERT 될 값까지 계산한다. preview 와 저장이 같은 계산을 쓴다. */
    private Voucher build(VoucherRequest request) {
        return build(request, TAG_PREFIX);
    }

    private Voucher build(VoucherRequest request, String tagPrefix) {
        if (request == null || request.lines() == null || request.lines().isEmpty()) {
            throw new IllegalArgumentException("입고할 품목이 없습니다.");
        }
        if (request.clientRequestId() == null || request.clientRequestId().isBlank()) {
            throw new IllegalArgumentException("요청 식별자가 없습니다.");
        }

        LocalDate date = request.date() == null || request.date().isBlank()
                ? LocalDate.now()
                : LocalDate.parse(request.date());
        checkDateWindow(date);

        Voucher v = new Voucher();
        v.requestId = request.clientRequestId().trim();
        v.tag = tagPrefix + v.requestId;
        v.dDate = date.format(ERP_DATE);
        v.ilTable = ilTableFor(date);
        v.memo = request.memo() == null ? "" : request.memo().trim();

        v.vendorCode = String.valueOf(requireVendor(request.vendorCode()));
        v.vendorName = vendorName(request.vendorCode());

        List<Map<String, Object>> lines = new ArrayList<>();
        long total = 0;
        long totalVat = 0;
        int editNo = 0;
        for (VoucherLine line : request.lines()) {
            Integer itemCode = line.itemCode();
            if (itemCode == null) {
                throw new IllegalArgumentException("품목 코드가 없습니다.");
            }
            Map<String, Object> item = findItem(itemCode);
            int ea = line.ea() == null ? 0 : line.ea();
            // 매입(KIND=4)은 반품이 음수 수량으로 들어간다(경영박사도 같다). 발주는 음수 불가.
            if (ea == 0 || (ea < 0 && ORDER_TAG_PREFIX.equals(tagPrefix))) {
                throw new IllegalArgumentException((ea == 0 ? "수량은 0 일 수 없습니다: " : "발주 수량은 1 이상이어야 합니다: ") + item.get("ITEM"));
            }
            int price = line.price() == null ? 0 : line.price();
            if (price < 0) {
                throw new IllegalArgumentException("단가가 올바르지 않습니다: " + item.get("ITEM"));
            }
            long gum = (long) price * ea;
            long vat = gum / 10;
            total += gum;
            totalVat += vat;

            Map<String, Object> row = new LinkedHashMap<>();
            row.put("editNo", ++editNo);
            row.put("itemCode", itemCode);
            row.put("itemName", String.valueOf(item.get("ITEM")).trim());
            row.put("gyu", String.valueOf(item.getOrDefault("GYU", "")).trim());
            row.put("danwi", String.valueOf(item.getOrDefault("DANWI", "")).trim());
            row.put("jego", item.get("JEGO"));
            row.put("ea", ea);
            row.put("price", price);
            row.put("gum", gum);
            row.put("vat", vat);
            // 적요는 줄마다 다를 수 있다(경영박사도 줄 단위로 적는다). 비면 전표 메모를 쓴다.
            String remark = line.remark() == null || line.remark().isBlank()
                    ? (request.memo() == null ? "" : request.memo().trim())
                    : line.remark().trim();
            row.put("remark", remark);
            if (ORDER_TAG_PREFIX.equals(tagPrefix)) {
                // 경영박사의 발주(KIND=13) 줄은 BIGO 에 단위(개/박스/마대…)를 적는다. 적요는 BIGO3 로 보낸다.
                String unit = line.unit() == null || line.unit().isBlank()
                        ? String.valueOf(item.getOrDefault("DANWI", "")).trim() : line.unit().trim();
                if (unit.length() > 20) {
                    throw new IllegalArgumentException("단위는 20자 이내로 입력하세요: " + item.get("ITEM"));
                }
                row.put("danwi", unit);
                row.put("bigo", unit);
                row.put("bigo3", remark);
            }
            lines.add(row);
        }
        v.lines = lines;
        v.totalAmount = total;
        v.totalVat = totalVat;
        v.dNo = previewDno(v.ilTable, v.dDate); // 저장 시에는 ERP 트랜잭션 안에서 다시 채번한다
        return v;
    }

    private boolean withinDateWindow(LocalDate date) {
        LocalDate today = LocalDate.now(java.time.ZoneId.of("Asia/Seoul"));
        return !date.isAfter(today.plusDays(dateWindowDays)) && !date.isBefore(today.minusDays(dateWindowDays));
    }

    private void checkDateWindow(LocalDate date) {
        if (!withinDateWindow(date)) {
            throw new IllegalArgumentException(
                    "입고일자는 오늘 기준 " + dateWindowDays + "일 이내만 가능합니다. (경영박사 월마감 보호)");
        }
    }

    /** 미리보기용 예상 전표번호. 실제 번호는 저장 트랜잭션 안에서 다시 채번된다. */
    private int previewDno(String ilTable, String dDate) {
        return ErpVoucherLock.previewNextVoucherNo(erpJdbcTemplate, ilTable, dDate);
    }

    Map<String, Object> findItem(int itemCode) {
        List<Map<String, Object>> rows = erpJdbcTemplate.queryForList(ErpStockQuery.withCurrentStock("""
                SELECT i.CODE, i.ITEM, i.GYU, COALESCE(s.quantity, 0) AS JEGO,
                       LTRIM(RTRIM(ISNULL(i.DANWI,''))) AS DANWI
                FROM [ITEM] i
                LEFT JOIN current_stock s ON s.ITEMCODE = i.CODE
                WHERE i.CODE = ?
                """), itemCode);
        if (rows.isEmpty()) {
            throw new IllegalArgumentException("ERP 에 없는 품목입니다: " + itemCode);
        }
        return rows.get(0);
    }

    int requireVendor(Integer vendorCode) {
        if (vendorCode == null) {
            throw new IllegalArgumentException("매입처를 선택하세요.");
        }
        Integer found = erpJdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM GURAE WHERE CODE = ?", Integer.class, vendorCode);
        if (found == null || found == 0) {
            throw new IllegalArgumentException("ERP 에 없는 거래처입니다: " + vendorCode);
        }
        return vendorCode;
    }

    String vendorName(Integer vendorCode) {
        try {
            return erpJdbcTemplate.queryForObject(
                    "SELECT LTRIM(RTRIM(ISNULL(NAME,''))) FROM GURAE WHERE CODE = ?", String.class, vendorCode);
        } catch (Exception e) {
            return "";
        }
    }

    String ilTableFor(LocalDate date) {
        return "IL" + date.format(ERP_YEAR);
    }

    private Integer parseIntOrNull(String s) {
        try {
            return Integer.valueOf(s.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private Map<String, Object> result(ErpReceiptLog row, boolean duplicate) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", row.getId());
        out.put("requestId", row.getRequestId());
        out.put("ilTable", row.getIlTable());
        out.put("dDate", row.getErpDate());
        out.put("dNo", row.getVoucherNo());
        out.put("lineCount", row.getLineCount());
        out.put("totalAmount", row.getTotalAmount());
        out.put("duplicate", duplicate);
        return out;
    }

    // ── 요청/내부 타입 ──────────────────────────────────────────────────────

    /** unit 은 발주 전표에서만 쓴다(직접 입력한 단위). 비면 품목의 기본 단위를 쓴다. */
    public record VoucherLine(Integer itemCode, Integer ea, Integer price, String remark, String unit) {
        public VoucherLine(Integer itemCode, Integer ea, Integer price, String remark) {
            this(itemCode, ea, price, remark, null);
        }
    }

    public record VoucherRequest(String clientRequestId, String date, Integer vendorCode, String memo,
            List<VoucherLine> lines) {}

    public record VoucherDeleteRequest(String date, int voucherNo, int vendorCode, int kind,
            int expectedLines, java.math.BigDecimal expectedAmount) {}

    /** 검증까지 끝난, ERP 에 들어갈 최종 형태. */
    private static class Voucher {
        String requestId;
        String tag;
        String ilTable;
        String dDate;
        int dNo;
        String vendorCode;
        String vendorName;
        String memo;
        long totalAmount;
        long totalVat;
        List<Map<String, Object>> lines = List.of();
    }
}
