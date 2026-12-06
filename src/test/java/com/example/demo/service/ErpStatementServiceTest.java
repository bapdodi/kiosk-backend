package com.example.demo.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import com.example.demo.entity.StatementItemAlias;
import com.example.demo.entity.StatementVendorAlias;
import com.example.demo.repository.StatementItemAliasRepository;
import com.example.demo.repository.StatementVendorAliasRepository;
import com.example.demo.service.ErpStatementService.LearnPair;
import com.example.demo.service.ErpStatementService.LearnRequest;

/** 2026-05-20 JK건축자재 명세서와 ERP 매입 전표(dNO 32)에서 가져온 실제 짝으로 매칭 규칙을 본다. */
class ErpStatementServiceTest {

    private static final List<Map<String, String>> VENDORS = List.of(
            Map.of("code", "560", "name", "(주)제이케이건축자재", "saup", ""),
            Map.of("code", "58", "name", "(주)경원종합배관", "saup", ""),
            Map.of("code", "9", "name", "경원", "saup", "1234567890"));

    @Test
    void sameItemWithDifferentNamesIsConfidentWhenPriceAndSpecMatch() {
        // 명세서 "DRF LT 100(LK)(6)" 11,226원 = ERP "디엘티 (DRF LT) 100A" 11,226원
        int hit = ErpStatementService.score("DRF LT 100(LK)(6)", 11226, "디엘티 (DRF LT) 100A", 11226);
        assertTrue(hit >= ErpStatementService.CONFIDENT_SCORE, "score=" + hit);
    }

    @Test
    void priceAloneIsNotConfident() {
        int hit = ErpStatementService.score("DRF LT 100(LK)(6)", 11226, "PVC플랜지 ㅎ250A (맹플랜지)", 11226);
        assertTrue(hit < ErpStatementService.CONFIDENT_SCORE, "score=" + hit);
    }

    @Test
    void differentPriceAndNameScoresZero() {
        assertEquals(0, ErpStatementService.score("DRF LT 100(LK)(6)", 11226, "PVC플랜지 맹플랜지", 89900));
    }

    @Test
    void vendorIsFoundByNameInHeaderAndLongestNameWins() {
        Map<String, String> v = ErpStatementService.matchVendor(VENDORS, List.of(), "2026 05 29 (주) 경원종합배관 귀하");
        assertEquals("58", v.get("code"));
    }

    @Test
    void businessNumberBeatsName() {
        Map<String, String> v = ErpStatementService.matchVendor(VENDORS, List.of("123-45-67890"), "제이케이건축자재");
        assertEquals("9", v.get("code"));
    }

    @Test
    void unknownVendorStaysEmptyForThePersonToPick() {
        assertNull(ErpStatementService.matchVendor(VENDORS, List.of(), "삼성화학 어쩌고"));
    }

    @Test
    void totalMatchesSupplyAmountOrAmountPlusVat() {
        List<Map<String, Object>> lines = List.of(
                Map.of("amount", 72500, "vat", 7250), Map.of("amount", 25810, "vat", 2581));
        long sum = 98310;
        // 공급가액이 찍힌 경우, 부가세 포함 합계가 찍힌 경우(줄별 부가세 합), 1원 어긋난 경우
        assertTrue(ErpStatementService.totalMatched(lines, sum, java.util.Set.of(98310L)));
        assertTrue(ErpStatementService.totalMatched(lines, sum, java.util.Set.of(108141L)));
        assertTrue(ErpStatementService.totalMatched(lines, sum, java.util.Set.of(108142L)));
        // 찍힌 숫자 중 어느 것도 줄의 합과 맞지 않으면 빠진 줄이 있는 것이다
        assertEquals(false, ErpStatementService.totalMatched(lines, sum, java.util.Set.of(72500L, 25810L, 500000L)));
    }

    @Test
    void vendorIsGuessedFromOverlappingPricesWhenNameDoesNotMatch() {
        Map<String, java.util.Set<Long>> prices = Map.of(
                "560", java.util.Set.of(39076L, 25287L, 15335L, 360L),
                "58", java.util.Set.of(22775L, 360L));
        assertEquals("560", ErpStatementService.vendorByPrices(prices, List.of(39076L, 25287L, 15335L, 360L)));
        // 겹치는 단가가 3개 미만이면 추정하지 않는다
        assertNull(ErpStatementService.vendorByPrices(prices, List.of(39076L, 25287L)));
        // 두 거래처가 비슷하게 겹치면 사람이 고르게 둔다
        Map<String, java.util.Set<Long>> tie = Map.of(
                "1", java.util.Set.of(100L, 200L, 300L), "2", java.util.Set.of(100L, 200L, 300L));
        assertNull(ErpStatementService.vendorByPrices(tie, List.of(100L, 200L, 300L)));
    }

    // ── 학습 ────────────────────────────────────────────────────────────────

    private static StatementItemAlias alias(String name, int itemCode, int hits) {
        StatementItemAlias a = new StatementItemAlias();
        a.setVendorCode(560); a.setNameKey(ErpStatementService.nameKey(name)); a.setItemCode(itemCode); a.setHits(hits);
        return a;
    }

    @Test
    void handwritingNoiseDoesNotBreakTheAliasMatch() {
        // OCR 이 같은 줄을 읽을 때마다 "박//", "본본본" 같은 잡음이 달라진다
        List<StatementItemAlias> aliases = List.of(alias("VN SDR 33 125 PPI 박//", 4249, 3));
        Map<Integer, Integer> hit = ErpStatementService.aliasScores(aliases, "VN SDR 33 125 PPI 본본본");
        assertEquals(ErpStatementService.ALIAS_SCORE + 3, hit.get(4249));
        // 규격 숫자가 다르면 다른 품목이다(125 와 100)
        assertTrue(ErpStatementService.aliasScores(aliases, "VN SDR 33 100 PPI(3)").isEmpty());
    }

    private final JdbcTemplate erp = mock(JdbcTemplate.class);
    private final StatementItemAliasRepository itemRepo = mock(StatementItemAliasRepository.class);
    private final StatementVendorAliasRepository vendorRepo = mock(StatementVendorAliasRepository.class);

    private final StatementGemini noAi = new StatementGemini(new com.fasterxml.jackson.databind.ObjectMapper(), "", "m", 600);

    private ErpStatementService service() {
        when(erp.queryForObject(anyString(), eq(Integer.class), any(Object[].class))).thenReturn(1);
        return new ErpStatementService(erp, mock(ErpReceivingService.class), itemRepo, vendorRepo, noAi, "", 600);
    }

    @Test
    void learnAddsNewPairAndReinforcesAcceptedOne() {
        StatementItemAlias accepted = alias("VN SDR 33 125 PPI", 4249, 2);
        when(itemRepo.findByVendorCode(560)).thenReturn(new ArrayList<>(List.of(accepted)));
        Map<String, Object> out = service().learn(new LearnRequest(560, "123-45-67891", List.of(
                new LearnPair("VN SDR 33 125 PPI 본본본", 4249, 4249), // 제안을 그대로 수락(OCR 잡음이 달라도 같은 별칭에 합쳐진다)
                new LearnPair("스리브고무링 35 vg2용", 2744, null)))); // 사람이 직접 고름
        assertEquals(2, out.get("learned"));
        assertEquals(3, accepted.getHits());
        verify(itemRepo, org.mockito.Mockito.times(2)).save(any(StatementItemAlias.class));
        // 사업자번호도 거래처와 짝으로 남긴다(숫자만)
        org.mockito.ArgumentCaptor<StatementVendorAlias> v = org.mockito.ArgumentCaptor.forClass(StatementVendorAlias.class);
        verify(vendorRepo).save(v.capture());
        assertEquals("1234567891", v.getValue().getBizNo());
        assertEquals(1, v.getValue().getHits());
    }

    @Test
    void learnPenalizesTheSuggestionThePersonCorrected() {
        StatementItemAlias wrong = alias("엘보 100", 111, 1);
        StatementItemAlias strong = alias("엘보 50", 222, 5);
        when(itemRepo.findByVendorCode(560)).thenReturn(new ArrayList<>(List.of(wrong, strong)));
        // 화면은 111 을 제안했지만 사람이 333 으로 고쳐 저장했다
        service().learn(new LearnRequest(560, null, List.of(new LearnPair("엘보 100", 333, 111))));
        verify(itemRepo).delete(wrong);                       // 한 번 맞았던 짝은 0 이 되어 사라진다
        verify(itemRepo, never()).delete(strong);             // 이름이 다른 별칭은 건드리지 않는다
        assertEquals(5, strong.getHits());
    }

    @Test
    void learnRejectsUnknownVendorAndSkipsBlankNames() {
        when(erp.queryForObject(anyString(), eq(Integer.class), any(Object[].class))).thenReturn(0);
        ErpStatementService svc = new ErpStatementService(erp, mock(ErpReceivingService.class), itemRepo, vendorRepo, noAi, "", 600);
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                () -> svc.learn(new LearnRequest(999, null, List.of())));
        assertFalse(ErpStatementService.nameKey("박//").length() > 0); // 잡음뿐인 품명은 키가 비어 배우지 않는다
    }

    @Test
    void pageNumbersAreReadFromTheHeader() {
        assertEquals(List.of(2, 3), java.util.Arrays.stream(ErpStatementService.pageOf("기업은행 (2/3) 송신 031-855")).boxed().toList());
        assertEquals(List.of(1, 1), java.util.Arrays.stream(ErpStatementService.pageOf("FAOM PAGE:001/001")).boxed().toList());
        assertNull(ErpStatementService.pageOf("2026 05 20 123-45-67891"));      // 사업자번호의 - 는 쪽 번호가 아니다
        assertNull(ErpStatementService.pageOf("(5/3)"));                         // 현재 쪽이 전체보다 크면 오독
    }

    @Test
    void misreadBusinessNumberIsNotLearned() {
        assertTrue(ErpStatementService.validBizNo("1234567891"));
        assertTrue(ErpStatementService.validBizNo("9876543215"));
        assertFalse(ErpStatementService.validBizNo("1234567890"));  // 검증 숫자가 틀린 번호(OCR 오독)
        when(itemRepo.findByVendorCode(560)).thenReturn(new ArrayList<>());
        service().learn(new LearnRequest(560, "123-45-67890", List.of(new LearnPair("엘보 100", 1, null))));
        verify(vendorRepo, never()).save(any(StatementVendorAlias.class));
    }

    @Test
    void conversionFactorComesFromTheLastErpPrice() {
        // 명세서 240 x 2,187 = ERP 60 x 8,748 (ERP 는 4개 묶음 단위로 입력)
        assertEquals(0.25, ErpStatementService.conversionFactor(240, 2187, 8748), 1e-9);
        // 단가가 이미 같으면 환산하지 않는다
        assertEquals(1.0, ErpStatementService.conversionFactor(10, 1359, 1359), 1e-9);
        // 지난 단가와 어떤 계수로도 안 맞으면 건드리지 않는다
        assertNull(ErpStatementService.conversionFactor(7, 5000, 123457));
        // 환산한 수량이 정수가 아니면(3 x 0.25) 쓰지 않는다
        assertNull(ErpStatementService.conversionFactor(3, 2187, 8748));
    }

    @Test
    void priceChangedWithin25PercentStillHelpsAndNameSpellingVariantsMatch() {
        int exact = ErpStatementService.score("엘보 100", 1000, "엘보 100A", 1000);
        int near = ErpStatementService.score("엘보 100", 1100, "엘보 100A", 1000);
        int far = ErpStatementService.score("엘보 100", 2000, "엘보 100A", 1000);
        assertTrue(exact > near && near > far, exact + " " + near + " " + far);
        // 스리브/슬리브 표기가 달라도 글자쌍이 겹쳐 점수가 붙는다
        assertTrue(ErpStatementService.score("스리브고무링 35", 360, "슬리브고무링VG2 35A", 9999) > 0);
    }

    @Test
    void twoLetterVendorNameNeedsACompanyMarkerRightNextToIt() {
        // "주식회사 지엔" 은 법인 표기를 빼면 "지엔" 두 글자라 예전에는 아무 헤더에서도 못 찾았다
        List<Map<String, String>> vendors = List.of(Map.of("code", "1352", "name", "주식회사 지엔", "saup", ""));
        assertEquals("1352", ErpStatementService.matchVendor(vendors, List.of(), "호 주식회사지엔 성명 이명용").get("code"));
        assertEquals("1352", ErpStatementService.matchVendor(vendors, List.of(), "상호 (주) 지엔 대표").get("code"));
        // 법인 표기 없이 "지엔" 만 우연히 들어 있으면 거래처로 보지 않는다
        assertNull(ErpStatementService.matchVendor(vendors, List.of(), "배관 지엔 규격 80A"));
    }

    @Test
    void rematchRejectsUnknownVendorAndTooManyLines() {
        when(erp.queryForObject(anyString(), eq(Integer.class), any(Object[].class))).thenReturn(0);
        ErpStatementService svc = new ErpStatementService(erp, mock(ErpReceivingService.class), itemRepo, vendorRepo, noAi, "", 600);
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                () -> svc.rematch(new ErpStatementService.RematchRequest(999, List.of())));
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                () -> svc.rematch(new ErpStatementService.RematchRequest(null, List.of())));
    }

    @Test
    void uniquePriceTopIsConfidentWithLowerScore() {
        List<Object[]> ranked = List.of(new Object[] {13, Map.of("code", 7)}, new Object[] {10, Map.of("code", 8)});
        // 16점 미만이라 원래 기준으로는 못 고르지만, 같은 단가 품목이 그것 하나뿐이면 고른다.
        assertTrue(ErpStatementService.confident(ranked, java.util.Set.of(7)));
        assertFalse(ErpStatementService.confident(ranked, java.util.Set.of(7, 8)));
        assertFalse(ErpStatementService.confident(ranked, java.util.Set.of(8)));
        assertFalse(ErpStatementService.confident(List.<Object[]>of(new Object[] {11, Map.of("code", 7)}), java.util.Set.of(7)));
        // 격차가 3 보다 작으면 단가가 유일해도 고르지 않는다.
        assertFalse(ErpStatementService.confident(
                List.of(new Object[] {13, Map.of("code", 7)}, new Object[] {11, Map.of("code", 8)}), java.util.Set.of(7)));
    }

    // ── Gemini ──────────────────────────────────────────────────────────────

    @Test
    void geminiPagesHaveTheOcrShape() throws Exception {
        var answer = new com.fasterxml.jackson.databind.ObjectMapper().readTree("""
                {"pages":[{"date":"2026-11-05","supplierName":"(주)태은플라자","bizNo":"127-86-57442","part":"(2/3)",
                  "rows":[{"name":"피비 정티(GIP) - 15A","unit":"EA","qty":40,"price":701,"amount":280400,"vat":28040},
                          {"name":"운송비","qty":1,"price":0,"amount":0}],
                  "totals":[1646740,164674]}]}""");
        Map<String, Object> page = StatementGemini.toPages(answer).get(0);
        List<Map<String, Object>> rows = (List<Map<String, Object>>) page.get("rows");
        assertEquals(1, rows.size());                    // 금액 0 인 줄은 버린다
        assertEquals(400L, rows.get(0).get("ea"));       // 수량을 잘못 읽어도 금액÷단가로 바로잡는다
        assertEquals(List.of("127-86-57442"), page.get("bizNos"));
        // 기존 거래처 매칭과 쪽 묶기가 header 로 그대로 돈다
        assertEquals("(주)태은플라자 (2/3)", page.get("header"));
        assertEquals(List.of(2, 3), java.util.Arrays.stream(ErpStatementService.pageOf((String) page.get("header"))).boxed().toList());
        assertEquals(280400L, page.get("sumAmount"));
        assertEquals("2026-11-05", page.get("date"));
        assertEquals("2026-11-05", StatementGemini.date("2026년 11월 5일"));
        assertEquals("2026-06-30", StatementGemini.date("2026.06.30(화)"));
        assertNull(StatementGemini.date("null"));
    }

    @Test
    void geminiPickIsSelectedButNotItemsOutsideTheHistory() {
        when(erp.queryForObject(anyString(), eq(Integer.class), any(Object[].class))).thenReturn(1);
        when(erp.queryForList(anyString(), eq(792))).thenReturn(List.of(
                Map.of("code", 2373, "name", "수도계량기(너트)", "gyu", "20", "danwi", "", "jego", 0, "price", 1200, "last", "26.05.22"),
                Map.of("code", 2374, "name", "수도계량기(너트)", "gyu", "25", "danwi", "", "jego", 0, "price", 1700, "last", "26.05.22")));
        StatementGemini ai = new StatementGemini(new com.fasterxml.jackson.databind.ObjectMapper(), "key", "m", 600) {
            @Override com.fasterxml.jackson.databind.JsonNode generate(List<com.fasterxml.jackson.databind.node.ObjectNode> parts) throws Exception {
                return new com.fasterxml.jackson.databind.ObjectMapper().readTree("[{\"line\":0,\"itemCode\":\"2373\"},{\"line\":1,\"itemCode\":9999}]");
            }
        };
        ErpStatementService svc = new ErpStatementService(erp, mock(ErpReceivingService.class), itemRepo, vendorRepo, ai, "", 600);
        List<Map<String, Object>> lines = svc.rematch(new ErpStatementService.RematchRequest(792, List.of(
                new ErpStatementService.RematchLine("계량기너트 - 20A", 10L, 1220L, 12200L),
                new ErpStatementService.RematchLine("계량기너트 - 25A", 10L, 2150L, 21500L))));
        assertEquals(2373, lines.get(0).get("itemCode"));   // 점수 규칙만으로는 못 고르던 줄(코드가 문자열로 와도 읽는다)
        assertNull(lines.get(1).get("itemCode"));            // 이력에 없는 코드(지어낸 코드)는 버린다
    }

    @Test
    void geminiReturnLinesAreNegativeWhereverTheSignWasPrinted() throws Exception {
        var answer = new com.fasterxml.jackson.databind.ObjectMapper().readTree("""
                {"pages":[{"date":"2026-11-05","supplierName":"A","bizNo":"","part":"",
                  "rows":[{"name":"엘보 15A","qty":10,"price":500,"amount":5000,"vat":500},
                          {"name":"티 15A 반품","qty":3,"price":800,"amount":2400,"vat":240,"isReturn":true},
                          {"name":"소켓 20A","qty":-2,"price":300,"amount":-600,"vat":-60},
                          {"name":"니플 20A","qty":2,"price":-300,"amount":-600}],
                  "totals":[]}]}""");
        List<Map<String, Object>> rows = (List<Map<String, Object>>) StatementGemini.toPages(answer).get(0).get("rows");
        assertEquals(List.of(10L, -3L, -2L, -2L), rows.stream().map(r -> r.get("ea")).toList());
        assertEquals(List.of(500L, 800L, 300L, 300L), rows.stream().map(r -> r.get("price")).toList());  // 단가는 항상 양수
        assertEquals(List.of(5000L, -2400L, -600L, -600L), rows.stream().map(r -> r.get("amount")).toList());
        assertEquals(-240L, rows.get(1).get("vat"));
        assertEquals(1400L, StatementGemini.toPages(answer).get(0).get("sumAmount"));
    }

    private Map<String, Object> page(String date, String header, Long amount) {
        return Map.of("date", date, "bizNos", List.of("1278657442"), "header", header,
                "rows", List.of(new java.util.HashMap<>(Map.of("name", "엘보", "ea", 1L, "price", amount, "amount", amount))), "sumAmount", amount, "numbers", List.of());
    }

    @Test
    void pagesOfTheSameVendorMergeIntoOneVoucher() {
        ErpStatementService svc = service();
        when(erp.queryForList(anyString())).thenReturn(List.of(Map.of("CODE", 792, "NAME", "태은플라자", "SAUP", "1278657442")));
        // 같은 날 두 장은 둘 다 "(1/1)" 이 찍혀 있고 다른 거래처 장이 사이에 끼어도 한 전표다.
        // 날짜를 못 읽은 장은 쪽 번호가 없으면 앞 장에 붙는다. 날짜가 다른 장은 새 전표.
        Map<String, Object> other = new java.util.HashMap<>(page("2026-11-05", "다른상사 (1/1)", 900L));
        other.put("bizNos", List.of("2208100001"));
        Map<String, Object> blank = new java.util.HashMap<>(page("2026-11-05", "태은플라자", 700L));
        blank.put("date", null);
        List<Map<String, Object>> drafts = (List<Map<String, Object>>) svc.draftsFrom(List.of(
                page("2026-11-05", "태은플라자 (1/1)", 500L), other, page("2026-11-05", "태은플라자 (1/1)", 600L), blank,
                page("2026-11-06", "태은플라자 (1/1)", 800L))).get("drafts");
        assertEquals(List.of(3, 1, 1), drafts.stream().map(d -> ((List<?>) d.get("lines")).size()).toList());
    }

    @Test
    void severalFilesOfTheSameVendorBecomeOneVoucher() throws Exception {
        // 사진 두 장을 한 번에 올리면 두 파일의 쪽을 모아 한 전표로 묶는다(파일마다 따로 읽으면 전표가 둘로 갈렸다).
        StatementGemini ai = mock(StatementGemini.class);
        when(ai.enabled()).thenReturn(true);
        when(ai.read(any(), anyString()))
                .thenReturn(List.of(page("2026-11-05", "태은플라자 (1/1)", 500L)))
                .thenReturn(List.of(page("2026-11-05", "태은플라자 (1/1)", 600L)));
        when(erp.queryForObject(anyString(), eq(Integer.class), any(Object[].class))).thenReturn(1);
        when(erp.queryForList(anyString())).thenReturn(List.of(Map.of("CODE", 792, "NAME", "태은플라자", "SAUP", "1278657442")));
        ErpStatementService svc = new ErpStatementService(erp, mock(ErpReceivingService.class), itemRepo, vendorRepo, ai, "", 600);
        var jpg = new org.springframework.mock.web.MockMultipartFile("file", "a.jpg", "image/jpeg", new byte[] {1, 2, 3, 4});
        var jpg2 = new org.springframework.mock.web.MockMultipartFile("file", "b.jpg", "image/jpeg", new byte[] {5, 6, 7, 8});
        List<Map<String, Object>> drafts = (List<Map<String, Object>>) svc.parse(List.of(jpg, jpg2)).get("drafts");
        assertEquals(1, drafts.size());
        assertEquals(2, ((List<?>) drafts.get(0).get("lines")).size());
    }

    @Test
    void inParallelRunsAtOnceKeepsOrderAndRethrowsTheOriginalError() throws Exception {
        long start = System.currentTimeMillis();
        List<Integer> out = ErpStatementService.inParallel(List.of(3, 1, 2), n -> { Thread.sleep(300); return n * 10; });
        assertEquals(List.of(30, 10, 20), out);
        assertTrue(System.currentTimeMillis() - start < 800, "동시에 돌지 않았다");
        var e = org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class, () -> ErpStatementService.inParallel(List.of(1, 2),
                n -> { if (n == 2) throw new IllegalArgumentException("명세서를 읽지 못했습니다"); return n; }));
        assertEquals("명세서를 읽지 못했습니다", e.getMessage());
    }
}
