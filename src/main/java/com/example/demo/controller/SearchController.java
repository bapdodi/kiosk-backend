package com.example.demo.controller;

import java.io.IOException;
import java.util.Map;

import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import com.example.demo.entity.Product;
import com.example.demo.service.SearchOptimizationService;
import com.example.demo.service.SearchOptimizationService.AiSuggestRequest;
import com.example.demo.service.SearchOptimizationService.AiSuggestResult;
import com.example.demo.service.SearchOptimizationService.ApplyTagsRequest;
import com.example.demo.service.SearchOptimizationService.Dashboard;
import com.example.demo.service.SearchOptimizationService.EnrichRequest;
import com.example.demo.service.SearchOptimizationService.EnrichResponse;
import com.example.demo.service.SearchOptimizationService.QuickAddTagRequest;
import com.example.demo.service.SearchOptimizationService.ResolveRequest;
import com.example.demo.service.SearchOptimizationService.SearchLogRequest;

import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;

@RestController
@RequestMapping("/api/search")
@RequiredArgsConstructor
public class SearchController {

    private final SearchOptimizationService service;

    @PostMapping("/log")
    public ResponseEntity<Void> recordLog(@Valid @RequestBody SearchLogRequest request) {
        service.recordLog(request);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/ai-suggest")
    public ResponseEntity<AiSuggestResult> aiSuggest(@Valid @RequestBody AiSuggestRequest request) {
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(service.suggestProductsForZeroResult(request.query()));
    }

    @GetMapping("/admin/logs")
    public ResponseEntity<Dashboard> getLogs(
            @RequestParam(defaultValue = "7") int days,
            @RequestParam(defaultValue = "true") boolean onlyMissed,
            @RequestParam(defaultValue = "false") boolean unresolvedOnly,
            @RequestParam(defaultValue = "") String search,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "50") int size) {
        var filter = SearchOptimizationService.filter(days, onlyMissed, unresolvedOnly, search);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(service.dashboard(filter, page, size));
    }

    @PostMapping("/admin/resolve")
    public ResponseEntity<Map<String, Object>> resolve(@Valid @RequestBody ResolveRequest request) {
        int updated = service.markResolved(request.normalizedQuery(), request.resolved());
        return ResponseEntity.ok(Map.of("updated", updated));
    }

    @GetMapping("/admin/export")
    public void export(
            @RequestParam(defaultValue = "7") int days,
            @RequestParam(defaultValue = "false") boolean onlyMissed,
            @RequestParam(defaultValue = "false") boolean unresolvedOnly,
            @RequestParam(defaultValue = "") String search,
            @RequestParam String format,
            HttpServletResponse response) throws IOException {
        var filter = SearchOptimizationService.filter(days, onlyMissed, unresolvedOnly, search);
        if (!"json".equals(format) && !"csv".equals(format)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        response.setContentType("json".equals(format) ? "application/json" : "text/csv;charset=UTF-8");
        response.setHeader(HttpHeaders.CACHE_CONTROL, CacheControl.noStore().getHeaderValue());
        response.setHeader(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=kiosk-search-logs." + format);
        service.export(filter, format, response.getOutputStream());
    }

    @PostMapping("/admin/ai-enrich-tags")
    public ResponseEntity<EnrichResponse> aiEnrichTags(@Valid @RequestBody EnrichRequest request) {
        boolean onlyLowTag = request.onlyLowTag() == null || request.onlyLowTag();
        int limit = request.limit() == null ? 20 : request.limit();
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(service.generateTagSuggestions(request.productIds(), onlyLowTag, limit));
    }

    @PostMapping("/admin/apply-tags")
    public ResponseEntity<Map<String, Object>> applyTags(@Valid @RequestBody ApplyTagsRequest request) {
        int updated = service.applyTagSuggestions(request.items());
        return ResponseEntity.ok(Map.of("updated", updated));
    }

    @PostMapping("/admin/add-tag")
    public ResponseEntity<Product> addTag(@Valid @RequestBody QuickAddTagRequest request) {
        return ResponseEntity.ok(service.addTagToProduct(request));
    }
}
