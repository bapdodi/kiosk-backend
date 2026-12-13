package com.example.demo.service;

import java.io.IOException;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.UncheckedIOException;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.server.ResponseStatusException;

import com.example.demo.entity.Category;
import com.example.demo.entity.CategoryRef;
import com.example.demo.entity.Product;
import com.example.demo.entity.SearchQueryLog;
import com.example.demo.repository.CategoryRepository;
import com.example.demo.repository.ProductRepository;
import com.example.demo.repository.SearchQueryLogRepository;
import com.example.demo.repository.SearchQueryLogRepository.Counts;
import com.example.demo.repository.SearchQueryLogRepository.Filter;
import com.example.demo.repository.SearchQueryLogRepository.MissedQuery;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;

@Service
public class SearchOptimizationService {

    private static final Logger log = LoggerFactory.getLogger(SearchOptimizationService.class);
    private static final Set<String> SOURCES = Set.of("kiosk", "mobile", "voice");
    private static final List<String> EXPORT_COLUMNS = List.of(
            "id", "createdAt", "sessionId", "query", "normalizedQuery", "resultCount", "fallbackUsed", "source", "resolved");
    private static final Pattern WHITESPACE = Pattern.compile("\\s+");
    private static final Duration AI_SUGGEST_TTL = Duration.ofMinutes(10);
    private static final int AI_SUGGEST_CACHE_LIMIT = 500;
    private static final int AI_SUGGEST_RATE_PER_MINUTE = 30;

    private final SearchQueryLogRepository logRepository;
    private final ProductRepository productRepository;
    private final CategoryRepository categoryRepository;
    private final ProductCatalogCache productCatalogCache;
    private final ObjectMapper json;
    private final String apiKey;
    private final String model;
    private final RestClient gemini;

    private final Map<String, CachedAiSuggestion> aiSuggestCache = new ConcurrentHashMap<>();
    private Instant rateWindow = Instant.EPOCH;
    private int rateCount = 0;

    private record CachedAiSuggestion(Instant expiresAt, List<Long> productIds) {}

    public record SearchLogRequest(
            @Size(max = 64) String sessionId,
            @NotBlank @Size(max = 150) String query,
            @NotNull @PositiveOrZero Integer resultCount,
            Boolean fallbackUsed,
            @Size(max = 32) String source) {}

    public record AiSuggestRequest(@NotBlank @Size(max = 100) String query) {}
    public record AiSuggestResult(boolean available, List<Long> productIds, String message) {}

    public record Summary(Counts counts, List<MissedQuery> missedQueries) {}
    public record Dashboard(List<SearchQueryLog> logs, Summary summary, int page, int size) {}
    public record ResolveRequest(@NotBlank @Size(max = 150) String normalizedQuery, boolean resolved) {}

    public record EnrichRequest(
            @Size(max = 40) List<Long> productIds,
            Boolean onlyLowTag,
            @Min(1) @Max(40) Integer limit) {}

    public record TagSuggestion(
            Long productId,
            String productName,
            List<String> categoryNames,
            List<String> existingTags,
            List<String> suggestedTags) {}

    public record EnrichResponse(List<TagSuggestion> suggestions, int remainingLowTagCount) {}

    public record TagApplyItem(
            @NotNull Long productId,
            @NotNull @Size(max = 50) List<@NotBlank @Size(max = 40) String> tags,
            Boolean replace) {}

    public record ApplyTagsRequest(@NotNull @Size(max = 100) List<@Valid @NotNull TagApplyItem> items) {}

    public record QuickAddTagRequest(
            @NotNull Long productId,
            @NotBlank @Size(max = 40) String tag,
            @Size(max = 150) String resolveNormalizedQuery) {}

    @Autowired
    public SearchOptimizationService(
            SearchQueryLogRepository logRepository,
            ProductRepository productRepository,
            CategoryRepository categoryRepository,
            ProductCatalogCache productCatalogCache,
            ObjectMapper json,
            @Value("${assistant.gemini.api-key:}") String apiKey,
            @Value("${assistant.gemini.model:gemini-3.8-flash}") String model) {
        this.logRepository = logRepository;
        this.productRepository = productRepository;
        this.categoryRepository = categoryRepository;
        this.productCatalogCache = productCatalogCache;
        this.json = json;
        this.apiKey = apiKey;
        this.model = model;
        var factory = new JdkClientHttpRequestFactory(java.net.http.HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10)).build());
        factory.setReadTimeout(Duration.ofSeconds(45));
        this.gemini = RestClient.builder().requestFactory(factory)
                .baseUrl("https://generativelanguage.googleapis.com").build();
    }

    public boolean available() {
        return apiKey != null && !apiKey.isBlank();
    }

    public static String normalizeQuery(String query) {
        if (query == null) return "";
        String nfkc = Normalizer.normalize(query, Normalizer.Form.NFKC).strip().toLowerCase(Locale.ROOT);
        return WHITESPACE.matcher(nfkc).replaceAll("");
    }

    public static String normalizeTag(String raw) {
        if (raw == null) return "";
        String cleaned = Normalizer.normalize(raw, Normalizer.Form.NFKC).strip();
        while (cleaned.startsWith("#")) cleaned = cleaned.substring(1).strip();
        if (cleaned.isEmpty() || cleaned.length() > 40) return "";
        return "#" + cleaned;
    }

    public void recordLog(SearchLogRequest request) {
        String cleanQuery = Normalizer.normalize(request.query(), Normalizer.Form.NFKC).strip();
        String normalized = normalizeQuery(cleanQuery);
        if (normalized.isEmpty()) return;
        String source = request.source() != null && SOURCES.contains(request.source()) ? request.source() : "kiosk";
        String sessionId = request.sessionId() == null ? null : request.sessionId().strip();
        if (sessionId != null && sessionId.isEmpty()) sessionId = null;

        logRepository.insert(SearchQueryLog.builder()
                .createdAt(LocalDateTime.now())
                .sessionId(sessionId)
                .query(cleanQuery)
                .normalizedQuery(normalized)
                .resultCount(request.resultCount())
                .fallbackUsed(Boolean.TRUE.equals(request.fallbackUsed()))
                .source(source)
                .resolved(false)
                .build());
    }

    public static Filter filter(int days, boolean onlyMissed, boolean unresolvedOnly, String search) {
        if (!Set.of(0, 7, 30).contains(days) || search.length() > 150) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "기간 또는 검색어가 유효하지 않습니다.");
        }
        LocalDateTime since = days == 0 ? LocalDateTime.of(1, 1, 1, 0, 0) : LocalDateTime.now().minusDays(days);
        return new Filter(since, onlyMissed, unresolvedOnly, search.strip());
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Dashboard dashboard(Filter filter, int page, int size) {
        if (page < 0 || size < 1 || size > 100) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        Counts counts = logRepository.counts(filter);
        int lastPage = (int) Math.min(Integer.MAX_VALUE, Math.max(0, (counts.total() - 1) / size));
        int current = Math.min(page, lastPage);
        return new Dashboard(
                logRepository.find(filter, size, (long) current * size),
                new Summary(counts, logRepository.topMissedQueries(filter, 30)),
                current,
                size);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Map<String, Object> improvementReport(int days) {
        Filter filter = filter(days, false, false, "");
        return Map.of(
                "days", days,
                "counts", logRepository.counts(filter),
                "topMissedQueries", logRepository.topMissedQueries(filter, 20));
    }

    @Transactional
    public int markResolved(String normalizedQuery, boolean resolved) {
        String key = normalizeQuery(normalizedQuery);
        if (key.isEmpty()) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "검색어가 비어 있습니다.");
        return logRepository.markResolved(key, resolved);
    }

    @Transactional(readOnly = true)
    public void export(Filter filter, String format, OutputStream output) throws IOException {
        try {
            if ("csv".equals(format)) writeCsv(filter, output);
            else writeJson(filter, output);
        } catch (UncheckedIOException e) {
            throw e.getCause();
        }
    }

    /** 3단계: 키오스크 일반 검색이 0건일 때만 AI로 의미상 가장 가까운 실제 상품을 찾는다. */
    public AiSuggestResult suggestProductsForZeroResult(String rawQuery) {
        if (!available()) {
            return new AiSuggestResult(false, List.of(), "AI 추천이 비활성화되어 있습니다.");
        }
        String query = Normalizer.normalize(rawQuery == null ? "" : rawQuery, Normalizer.Form.NFKC).strip();
        String key = normalizeQuery(query);
        if (key.length() < 2) {
            return new AiSuggestResult(true, List.of(), "");
        }

        Instant now = Instant.now();
        CachedAiSuggestion cached = aiSuggestCache.get(key);
        if (cached != null && cached.expiresAt().isAfter(now)) {
            return new AiSuggestResult(true, cached.productIds(), "");
        }
        if (!allowAiSuggest(now)) {
            return new AiSuggestResult(true, List.of(), "잠시 후 다시 시도해 주세요.");
        }

        try {
            JsonNode catalog = json.readTree(productCatalogCache.getPublicCatalogJson());
            Map<String, String> categoryMap = loadCategoryNames();
            Set<Long> validIds = new LinkedHashSet<>();
            StringBuilder catalogLines = new StringBuilder();
            for (JsonNode p : catalog) {
                long id = p.path("id").asLong(-1);
                if (id <= 0) continue;
                validIds.add(id);
                catalogLines.append(id).append('|').append(p.path("name").asText(""));
                List<String> cats = extractCategoryNames(p.path("categories"), categoryMap);
                if (!cats.isEmpty()) catalogLines.append('|').append(String.join(",", cats));
                JsonNode tags = p.path("hashtags");
                if (tags.isArray() && !tags.isEmpty()) {
                    List<String> tagList = new ArrayList<>();
                    tags.forEach(t -> tagList.add(t.asText("")));
                    catalogLines.append('|').append(String.join(" ", tagList));
                }
                catalogLines.append('\n');
            }

            if (validIds.isEmpty()) return new AiSuggestResult(true, List.of(), "");

            String prompt = """
                    동광배관자재 키오스크 검색 도우미다. 손님이 검색창에 "%s" 라고 입력했지만 일반 검색이 0건이었다.
                    아래 실제 상품 목록(ID|상품명|카테고리|태그)에서 현장 은어·용도·서술형 표현으로 가장 알맞은 상품 ID를 최대 6개 골라 JSON으로만 답하라.
                    규칙:
                    - 목록에 있는 ID만 반환한다. 전혀 관련 없으면 빈 배열을 반환한다.
                    - 출력 형식: {"productIds": [123, 456]}

                    [상품 목록]
                    %s
                    """.formatted(query.replace("\"", "'"), catalogLines.toString());

            ObjectNode body = json.createObjectNode();
            body.putArray("contents").addObject().put("role", "user")
                    .putArray("parts").addObject().put("text", prompt);
            ObjectNode config = body.putObject("generationConfig");
            config.put("responseMimeType", "application/json");
            config.put("temperature", 0.1);

            JsonNode reply = parseJsonText(generate(body));
            List<Long> matched = new ArrayList<>();
            for (JsonNode node : reply.path("productIds")) {
                long id = node.asLong(-1);
                if (validIds.contains(id) && !matched.contains(id)) {
                    matched.add(id);
                    if (matched.size() >= 6) break;
                }
            }
            if (aiSuggestCache.size() >= AI_SUGGEST_CACHE_LIMIT) aiSuggestCache.clear();
            aiSuggestCache.put(key, new CachedAiSuggestion(now.plus(AI_SUGGEST_TTL), List.copyOf(matched)));
            return new AiSuggestResult(true, matched, "");
        } catch (Exception e) {
            log.warn("0건 AI 추천 실패: query={}", query, e);
            return new AiSuggestResult(true, List.of(), "");
        }
    }

    /** 2단계: 태그가 부족하거나 약어인 상품들에 대해 AI로 현장 은어·풀네임 해시태그 초안을 생성한다. */
    @Transactional(readOnly = true)
    public EnrichResponse generateTagSuggestions(List<Long> productIds, boolean onlyLowTag, int limit) {
        if (!available()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "GEMINI_API_KEY가 설정되지 않았습니다.");
        }
        int batchLimit = Math.min(Math.max(1, limit), 40);
        List<Product> all = productRepository.findAllByDeletedAtIsNullOrderBySortOrderAscIdAsc();
        Map<String, String> categoryMap = loadCategoryNames();

        List<Product> lowTagProducts = all.stream()
                .filter(p -> p.getHashtags() == null || p.getHashtags().size() < 3)
                .toList();

        List<Product> targets;
        if (productIds != null && !productIds.isEmpty()) {
            Set<Long> wanted = new LinkedHashSet<>(productIds);
            targets = all.stream().filter(p -> wanted.contains(p.getId())).limit(batchLimit).toList();
        } else if (onlyLowTag) {
            // 태그가 아예 없거나 이름이 짧은 약어 품목을 우선 추천한다.
            targets = lowTagProducts.stream()
                    .sorted((a, b) -> {
                        int tagDiff = Integer.compare(
                                a.getHashtags() == null ? 0 : a.getHashtags().size(),
                                b.getHashtags() == null ? 0 : b.getHashtags().size());
                        if (tagDiff != 0) return tagDiff;
                        return Integer.compare(a.getName().length(), b.getName().length());
                    })
                    .limit(batchLimit)
                    .toList();
        } else {
            targets = all.stream().limit(batchLimit).toList();
        }

        if (targets.isEmpty()) {
            return new EnrichResponse(List.of(), 0);
        }

        StringBuilder itemsText = new StringBuilder();
        Map<Long, Product> byId = new LinkedHashMap<>();
        for (Product p : targets) {
            byId.put(p.getId(), p);
            List<String> cats = extractCategoryNames(p.getCategories(), categoryMap);
            itemsText.append("ID=").append(p.getId())
                    .append(" | 상품명=").append(p.getName())
                    .append(" | 카테고리=").append(cats.isEmpty() ? "-" : String.join(",", cats))
                    .append(" | 규격=").append(p.getGyu() == null ? "-" : p.getGyu())
                    .append(" | 기존태그=").append(p.getHashtags() == null ? "[]" : p.getHashtags())
                    .append('\n');
        }

        String prompt = """
                동광배관자재 키오스크 검색 품질 개선용 해시태그(은어·별칭·약어 풀이) 생성기다.
                아래 배관·설비·철물 상품들에 대해 손님이 실제로 검색창에 칠 만한 현장 은어, 한글 풀네임, 유사 표현, 약어 해설을 상품당 3~7개 제안하라.
                규칙:
                - 상품명에 이미 그대로 들어 있는 단어는 빼고, 다른 표현(은어/약어풀이/한영변환/관련 용어)만 적는다.
                - 예: "E 25" -> ["PVC엘보", "VG2엘보"], "피비캡" -> ["메꾸라", "메꾸기", "엔드캡", "마개"], "피비아답타M" -> ["수나사아답타", "겉나사", "숫아답타"]
                - 15A, 20A, 25mm 같은 단순 치수 규격만 단독 태그로 넣지 말라.
                - 각 태그는 # 없이 2~15자 한국어/영문 단어로 간결하게 작성한다.
                - 출력 JSON 형식: {"items": [{"productId": 123, "tags": ["태그1", "태그2"]}]}

                [대상 상품]
                %s
                """.formatted(itemsText.toString());

        ObjectNode body = json.createObjectNode();
        body.putArray("contents").addObject().put("role", "user")
                .putArray("parts").addObject().put("text", prompt);
        ObjectNode config = body.putObject("generationConfig");
        config.put("responseMimeType", "application/json");
        config.put("temperature", 0.2);

        JsonNode parsed;
        try {
            parsed = parseJsonText(generate(body));
        } catch (IOException e) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "AI 응답을 해석하지 못했습니다.", e);
        }
        List<TagSuggestion> suggestions = new ArrayList<>();
        for (JsonNode item : parsed.path("items")) {
            long id = item.path("productId").asLong(-1);
            Product product = byId.get(id);
            if (product == null) continue;
            String normalizedName = normalizeQuery(product.getName());
            Set<String> existingNorm = new LinkedHashSet<>();
            List<String> existing = new ArrayList<>();
            if (product.getHashtags() != null) {
                for (String t : product.getHashtags()) {
                    String nt = normalizeTag(t);
                    if (!nt.isEmpty()) {
                        existing.add(nt);
                        existingNorm.add(normalizeQuery(nt.substring(1)));
                    }
                }
            }
            List<String> suggested = new ArrayList<>();
            for (JsonNode tNode : item.path("tags")) {
                String nt = normalizeTag(tNode.asText(""));
                if (nt.isEmpty()) continue;
                String bareNorm = normalizeQuery(nt.substring(1));
                if (bareNorm.length() < 2 || normalizedName.contains(bareNorm) || !existingNorm.add(bareNorm)) {
                    continue;
                }
                suggested.add(nt);
                if (suggested.size() >= 8) break;
            }
            suggestions.add(new TagSuggestion(
                    product.getId(),
                    product.getName(),
                    extractCategoryNames(product.getCategories(), categoryMap),
                    existing,
                    suggested));
        }

        return new EnrichResponse(suggestions, lowTagProducts.size());
    }

    @Transactional
    public int applyTagSuggestions(List<TagApplyItem> items) {
        if (items == null || items.isEmpty()) return 0;
        Map<Long, TagApplyItem> byId = new LinkedHashMap<>();
        for (TagApplyItem item : items) {
            byId.put(item.productId(), item);
        }
        List<Product> products = productRepository.findAllById(byId.keySet());
        int updated = 0;
        for (Product product : products) {
            if (product.getDeletedAt() != null) continue;
            TagApplyItem item = byId.get(product.getId());
            if (item == null) continue;
            LinkedHashSet<String> merged = new LinkedHashSet<>();
            if (!Boolean.TRUE.equals(item.replace()) && product.getHashtags() != null) {
                for (String existing : product.getHashtags()) {
                    String norm = normalizeTag(existing);
                    if (!norm.isEmpty()) merged.add(norm);
                }
            }
            for (String tag : item.tags()) {
                String norm = normalizeTag(tag);
                if (!norm.isEmpty()) merged.add(norm);
            }
            product.setHashtags(new ArrayList<>(merged));
            updated++;
        }
        if (updated > 0) {
            productRepository.saveAll(products);
            productCatalogCache.invalidate();
        }
        return updated;
    }

    @Transactional
    public Product addTagToProduct(QuickAddTagRequest request) {
        Product product = productRepository.findByIdAndDeletedAtIsNull(request.productId())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "상품을 찾을 수 없습니다."));
        String normTag = normalizeTag(request.tag());
        if (normTag.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "유효한 태그를 입력해 주세요.");
        }
        LinkedHashSet<String> tags = new LinkedHashSet<>();
        if (product.getHashtags() != null) {
            for (String t : product.getHashtags()) {
                String nt = normalizeTag(t);
                if (!nt.isEmpty()) tags.add(nt);
            }
        }
        tags.add(normTag);
        product.setHashtags(new ArrayList<>(tags));
        Product saved = productRepository.save(product);
        productCatalogCache.invalidate();
        if (request.resolveNormalizedQuery() != null && !request.resolveNormalizedQuery().isBlank()) {
            String key = normalizeQuery(request.resolveNormalizedQuery());
            if (!key.isEmpty()) logRepository.markResolved(key, true);
        }
        return saved;
    }

    JsonNode generate(ObjectNode body) {
        try {
            return gemini.post().uri("/v1beta/models/{model}:generateContent", model)
                    .header("x-goog-api-key", apiKey)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(body).retrieve().body(JsonNode.class);
        } catch (RestClientResponseException e) {
            log.warn("Gemini 검색 최적화 응답 오류 {}: {}", e.getStatusCode(), e.getResponseBodyAsString());
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "AI 서비스 응답 오류 (" + e.getStatusCode().value() + ")");
        } catch (RestClientException e) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "AI 서비스 연결 실패: " + e.getMessage());
        }
    }

    private JsonNode parseJsonText(JsonNode response) throws IOException {
        ArrayNode parts = (ArrayNode) response.path("candidates").path(0).path("content").path("parts");
        StringBuilder sb = new StringBuilder();
        for (JsonNode part : parts) {
            if (part.has("text") && !part.path("thought").asBoolean(false)) {
                sb.append(part.get("text").asText());
            }
        }
        String raw = sb.toString().trim();
        if (raw.startsWith("```")) {
            int nl = raw.indexOf('\n');
            if (nl > 0) raw = raw.substring(nl + 1);
            if (raw.endsWith("```")) raw = raw.substring(0, raw.length() - 3);
            raw = raw.trim();
        }
        return json.readTree(raw);
    }

    private synchronized boolean allowAiSuggest(Instant now) {
        if (Duration.between(rateWindow, now).toSeconds() >= 60) {
            rateWindow = now;
            rateCount = 0;
        }
        if (rateCount >= AI_SUGGEST_RATE_PER_MINUTE) return false;
        rateCount++;
        return true;
    }

    private Map<String, String> loadCategoryNames() {
        Map<String, String> map = new LinkedHashMap<>();
        for (Category c : categoryRepository.findAllByOrderBySortOrderAscIdAsc()) {
            if (c.getId() != null && c.getName() != null) {
                map.put(c.getId(), c.getName().trim());
            }
        }
        return map;
    }

    private List<String> extractCategoryNames(Set<CategoryRef> refs, Map<String, String> map) {
        if (refs == null || refs.isEmpty()) return List.of();
        LinkedHashSet<String> names = new LinkedHashSet<>();
        for (CategoryRef ref : refs) {
            if (ref.getMainCategory() != null && map.containsKey(ref.getMainCategory())) {
                names.add(map.get(ref.getMainCategory()));
            }
            if (ref.getSubCategory() != null && map.containsKey(ref.getSubCategory())) {
                names.add(map.get(ref.getSubCategory()));
            }
        }
        return new ArrayList<>(names);
    }

    private List<String> extractCategoryNames(JsonNode refsNode, Map<String, String> map) {
        if (!refsNode.isArray()) return List.of();
        LinkedHashSet<String> names = new LinkedHashSet<>();
        for (JsonNode ref : refsNode) {
            String main = ref.path("mainCategory").asText("");
            String sub = ref.path("subCategory").asText("");
            if (map.containsKey(main)) names.add(map.get(main));
            if (map.containsKey(sub)) names.add(map.get(sub));
        }
        return new ArrayList<>(names);
    }

    private void writeJson(Filter filter, OutputStream output) throws IOException {
        try (var generator = json.getFactory().createGenerator(output)) {
            generator.writeStartArray();
            logRepository.forEach(filter, entry -> {
                try {
                    generator.writeObject(entry);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
            generator.writeEndArray();
        }
    }

    private void writeCsv(Filter filter, OutputStream output) throws IOException {
        Writer writer = new OutputStreamWriter(output, StandardCharsets.UTF_8);
        writer.write('\uFEFF');
        writer.write(String.join(",", EXPORT_COLUMNS) + "\r\n");
        logRepository.forEach(filter, entry -> {
            try {
                var fields = json.readTree(json.writeValueAsBytes(entry));
                List<String> cells = EXPORT_COLUMNS.stream().map(column -> {
                    var field = fields.path(column);
                    if (field.isNull() || field.isMissingNode()) return "\"\"";
                    return csvCell(field.isValueNode() ? field.asText() : field.toString(), field.isNumber());
                }).toList();
                writer.write(String.join(",", cells) + "\r\n");
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        });
        writer.flush();
    }

    static String csvCell(String text, boolean number) {
        String trimmed = text.stripLeading();
        if (!number && (text.startsWith("\t") || text.startsWith("\r") || text.startsWith("\n")
                || (!trimmed.isEmpty() && "=+-@＝＋－＠".indexOf(trimmed.charAt(0)) >= 0))) {
            text = "'" + text;
        }
        return "\"" + text.replace("\"", "\"\"") + "\"";
    }
}
