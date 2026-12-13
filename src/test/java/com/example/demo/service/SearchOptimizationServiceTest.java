package com.example.demo.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import org.junit.jupiter.api.Test;

import com.example.demo.entity.Category;
import com.example.demo.entity.CategoryRef;
import com.example.demo.entity.Product;
import com.example.demo.repository.CategoryRepository;
import com.example.demo.repository.ProductRepository;
import com.example.demo.repository.SearchQueryLogRepository;
import com.example.demo.service.SearchOptimizationService.TagApplyItem;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

class SearchOptimizationServiceTest {

    private final ObjectMapper json = new ObjectMapper();
    private final SearchQueryLogRepository logRepository = mock(SearchQueryLogRepository.class);
    private final ProductRepository productRepository = mock(ProductRepository.class);
    private final CategoryRepository categoryRepository = mock(CategoryRepository.class);
    private final ProductCatalogCache catalogCache = mock(ProductCatalogCache.class);

    private SearchOptimizationService serviceWithReplies(String key, List<String> replies) {
        return new SearchOptimizationService(logRepository, productRepository, categoryRepository,
                catalogCache, json, key, "test-model") {
            @Override
            JsonNode generate(ObjectNode body) {
                try {
                    String text = replies.remove(0);
                    ObjectNode root = json.createObjectNode();
                    root.putArray("candidates").addObject()
                            .putObject("content")
                            .putArray("parts").addObject().put("text", text);
                    return root;
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            }
        };
    }

    @Test
    void normalizesQueriesAndTagsConsistently() {
        assertEquals("에이콘엘보", SearchOptimizationService.normalizeQuery("  에이콘  엘보 "));
        assertEquals("20a", SearchOptimizationService.normalizeQuery("２０Ａ"));
        assertEquals("#메꾸라", SearchOptimizationService.normalizeTag("메꾸라"));
        assertEquals("#메꾸라", SearchOptimizationService.normalizeTag("##메꾸라 "));
        assertEquals("", SearchOptimizationService.normalizeTag("  # "));
    }

    @Test
    void zeroResultAiSuggestReturnsOnlyValidCatalogIdsAndGracefullySkipsWhenDisabled() throws Exception {
        var disabled = serviceWithReplies("", List.of());
        var disabledRes = disabled.suggestProductsForZeroResult("물 새는 거 막는 테이프");
        assertFalse(disabledRes.available());
        assertTrue(disabledRes.productIds().isEmpty());

        when(catalogCache.getPublicCatalogJson()).thenReturn("""
                [{"id": 10, "name": "테프론테이프", "categories": [{"mainCategory": "m1"}], "hashtags": ["#씰테이프"]}]
                """);
        when(categoryRepository.findAllByOrderBySortOrderAscIdAsc()).thenReturn(List.of(
                Category.builder().id("m1").name("테프론/가스켓").level("main").build()));

        var svc = serviceWithReplies("test-key", new ArrayList<>(List.of("{\"productIds\": [10, 9999]}")));
        var res = svc.suggestProductsForZeroResult("물 새는 거 막는 테이프");
        assertTrue(res.available());
        assertEquals(List.of(10L), res.productIds());
    }

    @Test
    void aiTagEnrichmentFiltersExistingAndProductNameDuplicatesAndAppliesCleanly() {
        Product p = Product.builder()
                .id(5L)
                .name("E 25")
                .categories(Set.of(new CategoryRef("m1", "s1")))
                .hashtags(new ArrayList<>(List.of("#배관")))
                .build();
        when(productRepository.findAllByDeletedAtIsNullOrderBySortOrderAscIdAsc()).thenReturn(List.of(p));
        when(categoryRepository.findAllByOrderBySortOrderAscIdAsc()).thenReturn(List.of(
                Category.builder().id("m1").name("PVC").level("main").build()));

        var svc = serviceWithReplies("test-key", new ArrayList<>(List.of(
                "{\"items\": [{\"productId\": 5, \"tags\": [\"E 25\", \"배관\", \"PVC엘보\", \"#VG2엘보\"]}]}")));
        var enriched = svc.generateTagSuggestions(List.of(), true, 10);
        assertEquals(1, enriched.suggestions().size());
        assertEquals(List.of("#PVC엘보", "#VG2엘보"), enriched.suggestions().get(0).suggestedTags());

        when(productRepository.findAllById(any())).thenReturn(List.of(p));
        int updated = svc.applyTagSuggestions(List.of(new TagApplyItem(5L, List.of("PVC엘보", "#VG2엘보"), false)));
        assertEquals(1, updated);
        assertEquals(List.of("#배관", "#PVC엘보", "#VG2엘보"), p.getHashtags());
        verify(catalogCache).invalidate();

        when(productRepository.findByIdAndDeletedAtIsNull(5L)).thenReturn(Optional.of(p));
        svc.addTagToProduct(new SearchOptimizationService.QuickAddTagRequest(5L, "삼방", "삼방 엘보"));
        assertTrue(p.getHashtags().contains("#삼방"));
        verify(logRepository).markResolved(eq("삼방엘보"), eq(true));
    }
}
