package com.example.demo.controller;

import java.util.List;
import java.util.Map;

import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.example.demo.service.ErpSalesService;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/** 매출 화면: 미수금·원장·집계 조회와 매출 전표·입금 등록. */
@RestController
@RequestMapping("/api/erp-sales/admin")
@RequiredArgsConstructor
@Slf4j
public class ErpSalesController {

    private final ErpSalesService service;

    @GetMapping("/balances")
    public List<Map<String, Object>> balances() {
        return service.balances();
    }

    @GetMapping("/ledger")
    public Map<String, Object> ledger(@RequestParam int customer, @RequestParam String from, @RequestParam String to) {
        return service.ledger(customer, from, to);
    }

    @GetMapping("/ledger/detail")
    public Map<String, Object> ledgerDetail(@RequestParam int customer, @RequestParam String from, @RequestParam String to) {
        return service.ledgerDetail(customer, from, to);
    }

    @GetMapping("/lines")
    public Map<String, Object> saleLines(@RequestParam String from, @RequestParam String to,
            @RequestParam(value = "q", required = false) String q,
            @RequestParam(value = "searchBy", defaultValue = "all") String searchBy) {
        return service.saleLines(from, to, q, searchBy);
    }

    @GetMapping("/summary")
    public List<Map<String, Object>> summary(@RequestParam String from, @RequestParam String to, @RequestParam String by) {
        return service.summary(from, to, by);
    }

    @PostMapping("/vouchers")
    public Map<String, Object> createSale(@RequestBody ErpSalesService.SaleRequest request, Authentication auth) {
        return service.createSale(request, auth.getName());
    }

    @PostMapping("/vouchers/cancel")
    public Map<String, Object> cancelSale(@RequestBody ErpSalesService.SaleCancel request, Authentication auth) {
        return service.cancelSale(request, auth.getName());
    }

    @PostMapping("/receipts")
    public Map<String, Object> createReceipt(@RequestBody ErpSalesService.ReceiptRequest request, Authentication auth) {
        return service.createReceipt(request, auth.getName());
    }

    @PostMapping("/receipts/delete")
    public Map<String, Object> deleteReceipt(@RequestBody ErpSalesService.ReceiptDelete request, Authentication auth) {
        return service.deleteReceipt(request, auth.getName());
    }

    /** 사용자가 고칠 수 있는 오류는 400 과 메시지로 내려 화면에 그대로 띄운다. */
    @ExceptionHandler({ IllegalArgumentException.class, IllegalStateException.class, java.time.DateTimeException.class })
    ResponseEntity<Map<String, String>> invalid(RuntimeException e) {
        String message = e instanceof java.time.DateTimeException ? "날짜를 확인해 주세요." : e.getMessage();
        return ResponseEntity.badRequest().body(Map.of("error", String.valueOf(message)));
    }

    @ExceptionHandler(org.springframework.dao.DataAccessException.class)
    ResponseEntity<Map<String, String>> failed(org.springframework.dao.DataAccessException e) {
        log.error("ERP 매출 처리 실패", e);
        return ResponseEntity.status(500).body(Map.of("error", "ERP 처리 중 오류가 났습니다. 저장 여부를 다시 조회해 주세요."));
    }
}
