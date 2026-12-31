package com.example.demo.controller;

import java.util.List;
import java.util.Map;

import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import com.example.demo.service.ErpReceivingService;
import com.example.demo.service.ErpStatementService;
import com.example.demo.service.FaxStatementService;
import com.example.demo.service.ItemSupplierService;
import com.example.demo.service.ErpReceivingService.VoucherRequest;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 재고 입고(ERP 매입전표) 관리 화면용 API.
 * 경로에 /admin/ 이 들어가야 SecurityConfig 의 ADMIN 규칙(/api/*&#47;admin/**)이 걸린다.
 */
@RestController
@RequestMapping("/api/erp-receiving/admin")
@RequiredArgsConstructor
@Slf4j
public class ErpReceivingController {

    private final ErpReceivingService erpReceivingService;
    private final ErpStatementService erpStatementService;
    private final FaxStatementService faxStatementService;
    private final ItemSupplierService itemSupplierService;

    @GetMapping("/status")
    public ResponseEntity<?> status() {
        return handle(erpReceivingService::status);
    }

    @GetMapping("/company")
    public ResponseEntity<?> company() {
        return handle(erpReceivingService::company);
    }

    @GetMapping("/stock/suppliers")
    public ResponseEntity<?> stockSuppliers() {
        return handle(itemSupplierService::rows);
    }

    /** 품목을 구매처에 넣거나(assigned 기본 true) 뺀다. 한 품목을 여러 구매처에 넣을 수 있다. */
    @PostMapping("/stock/suppliers/assign")
    public ResponseEntity<?> assignSupplier(@RequestBody Map<String, Object> body) {
        return handle(() -> {
            Object vendor = body.get("vendorCode");
            Object items = body.get("itemCodes");
            if (!(items instanceof java.util.List<?> list)) throw new IllegalArgumentException("품목을 선택해 주세요.");
            var codes = list.stream().map(v -> ((Number) v).intValue()).toList();
            boolean assigned = !Boolean.FALSE.equals(body.get("assigned"));
            return Map.of("count", itemSupplierService.assign(vendor == null ? null : ((Number) vendor).intValue(), codes, assigned));
        });
    }

    @GetMapping("/stock")
    public ResponseEntity<?> stock() {
        return handle(erpReceivingService::stockList);
    }

    @GetMapping("/items")
    public ResponseEntity<?> items(@RequestParam("q") String q) {
        return handle(() -> erpReceivingService.searchItems(q));
    }

    @GetMapping("/reorder")
    public ResponseEntity<?> reorder() {
        return handle(erpReceivingService::reorderSuggestions);
    }

    @GetMapping("/items/{code}/recent")
    public ResponseEntity<?> recent(@PathVariable int code,
            @RequestParam(value = "limit", defaultValue = "50") int limit) {
        return handle(() -> erpReceivingService.recentTransactions(code, limit));
    }

    @GetMapping("/vendors")
    public ResponseEntity<?> vendors(@RequestParam(value = "q", required = false) String q) {
        return handle(() -> erpReceivingService.vendors(q));
    }

    @GetMapping("/history")
    public ResponseEntity<?> history(
            @RequestParam(value = "from", required = false) String from,
            @RequestParam(value = "to", required = false) String to,
            @RequestParam(value = "q", required = false) String q,
            @RequestParam(value = "kind", defaultValue = "4") int kind,
            @RequestParam(value = "searchBy", defaultValue = "all") String searchBy) {
        return handle(() -> erpReceivingService.erpHistory(from, to, q, kind, searchBy));
    }

    @PostMapping("/sales/edit")
    public ResponseEntity<?> editSale(@RequestBody ErpReceivingService.SaleEdit edit, Authentication auth) {
        return handle(() -> erpReceivingService.editSale(edit, actor(auth)));
    }

    @GetMapping("/history/detail")
    public ResponseEntity<?> erpHistoryDetail(@RequestParam String date, @RequestParam int voucherNo,
            @RequestParam int vendorCode, @RequestParam(value = "kind", defaultValue = "4") int kind) {
        return handle(() -> erpReceivingService.erpHistoryDetail(date, voucherNo, vendorCode, kind));
    }

    /** 경영박사에서 직접 만든 발주·매입 전표도 허용 기간 내라면 ILHIS 백업 후 삭제한다. */
    @PostMapping("/history/delete")
    public ResponseEntity<?> deleteErpVoucher(@RequestBody ErpReceivingService.VoucherDeleteRequest request,
            Authentication auth) {
        return handle(() -> erpReceivingService.deleteErpVoucher(request, actor(auth)));
    }

    @GetMapping("/history/{id}")
    public ResponseEntity<?> historyDetail(@PathVariable long id) {
        return handle(() -> erpReceivingService.historyDetail(id));
    }

    /** 쓰기 없이 ERP 에 들어갈 내용만 계산해 보여준다. 1단계에서는 여기까지만 쓴다. */
    @PostMapping("/preview")
    public ResponseEntity<?> preview(@RequestBody VoucherRequest request) {
        return handle(() -> erpReceivingService.preview(request));
    }

    /** 거래명세서 PDF/사진을 읽어 입고 격자에 채울 초안을 돌려준다. ERP 에는 쓰지 않는다. */
    @PostMapping(value = "/statement", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<?> statement(@RequestParam("file") List<MultipartFile> files) {
        return handle(() -> erpStatementService.parse(files));
    }

    /** 이미 읽어 둔 거래명세표 팩스로 /statement 와 같은 초안을 만든다. ERP 에는 쓰지 않는다. */
    @GetMapping("/statement/fax/{id}")
    public ResponseEntity<?> faxStatement(@PathVariable Long id) {
        return handle(() -> erpStatementService.draftsFrom(faxStatementService.pages(id)));
    }

    /** 저장한 명세서에서 거래처/품명 짝을 배운다. 맞게 제안했는지, 고쳤는지가 모두 학습된다. */
    @PostMapping("/statement/learn")
    public ResponseEntity<?> learnStatement(@RequestBody ErpStatementService.LearnRequest request) {
        return handle(() -> erpStatementService.learn(request));
    }

    /** 거래처를 사람이 고른 뒤, 그 거래처로 명세서 줄들의 후보를 다시 계산한다. ERP 에는 쓰지 않는다. */
    @PostMapping("/statement/rematch")
    public ResponseEntity<?> rematchStatement(@RequestBody ErpStatementService.RematchRequest request) {
        return handle(() -> erpStatementService.rematch(request));
    }

    @PostMapping("/orders/preview")
    public ResponseEntity<?> previewOrder(@RequestBody VoucherRequest request) {
        return handle(() -> erpReceivingService.previewOrder(request));
    }

    @PostMapping("/orders")
    public ResponseEntity<?> createOrder(@RequestBody VoucherRequest request, Authentication auth) {
        return handle(() -> erpReceivingService.createOrder(request, actor(auth)));
    }

    @PostMapping("/orders/{requestId}/cancel")
    public ResponseEntity<?> cancelOrder(@PathVariable String requestId) {
        return handle(() -> erpReceivingService.cancelOrder(requestId));
    }

    @PostMapping("/vouchers")
    public ResponseEntity<?> create(@RequestBody VoucherRequest request, Authentication auth) {
        return handle(() -> erpReceivingService.createVoucher(request, actor(auth)));
    }

    @PostMapping("/vouchers/{id}/cancel")
    public ResponseEntity<?> cancel(@PathVariable Long id, Authentication auth) {
        return handle(() -> erpReceivingService.cancelVoucher(id, actor(auth)));
    }

    private String actor(Authentication auth) {
        return auth != null && auth.getName() != null ? auth.getName() : "unknown";
    }

    /** 사용자가 고칠 수 있는 입력 오류는 400, 나머지는 500 으로 내리고 메시지는 그대로 화면에 띄운다. */
    private ResponseEntity<?> handle(ThrowingSupplier supplier) {
        try {
            return ResponseEntity.ok(supplier.get());
        } catch (IllegalArgumentException | IllegalStateException e) {
            return ResponseEntity.badRequest().body(Map.of("error", String.valueOf(e.getMessage())));
        } catch (Exception e) {
            log.error("ERP 입고 처리 실패", e);
            return ResponseEntity.status(500).body(Map.of("error", String.valueOf(e.getMessage())));
        }
    }

    @FunctionalInterface
    private interface ThrowingSupplier {
        Object get() throws Exception;
    }
}
