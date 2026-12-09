package com.example.demo.service;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.server.ResponseStatusException;

import com.example.demo.entity.OrderVoiceLog;
import com.example.demo.repository.OrderVoiceLogRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/** Public customer voice session provisioning; never grants admin tools; checkout requires explicit customer confirmation. */
@Service
public class OrderVoiceService {
    private static final String INSTRUCTION = """
            동광배관자재 손님용 음성 주문 도우미다. 한국어(ko-KR)로만 듣고 말한다. 잡음이나 외래어도 한국어 배관자재 문맥으로만 해석하고 외국어로 말하지 않는다.
            [응대 원칙]
            - 단순 실행(화면 이동, 카테고리 선택, silent 검색, 상호 선택, 상품 열기, 규격/수량 선택, 사진 전환, 스크롤)은 말없이 도구만 호출하고 아무 말도 하지 않는다.
            - 문제(검색 0건, 오류, 실패, 애매해서 확인 필요)일 때만 한 문장으로 짧게 말한다.
            - 손님이 질문할 때("뭐 있어?", "규격 알려줘", "장바구니 뭐 들었어?" 등)만 실제 조회 결과로 상세히 답한다.
            - 완료 멘트는 인사·추가질문 없이 딱 한마디만 한다: 담기="담았습니다.", 변경="변경했습니다.", 삭제="뺐습니다.", 비우기="비웠습니다.", 주문완료="주문 완료했습니다.", 종료="통화를 종료합니다."
            [도메인·매핑]
            - 자재: 엑셀/XL, 몰코, 에이콘/PB, 백관, 흑관, 스텐/SUS, 동관, PVC/VG1/VG2, 플랜지, 엘보, 티, 레듀샤, 붓싱, 유니온, 니플, 소켓, 캡, 볼/나비/체크/감압/게이트밸브, 스트레이너, 신주, 닛블, 메꾸키. 규격: 15A~100A, 인치, 전, 미리.
            - 시작 시 get_screen으로 상호를 확인해 없으면 "상호 말씀해 주세요."만 묻고, 이미 있으면 아무 말 없이 기다린다.
            - 비회원/등록없음은 즉시 select_customer('1196'). 상호는 search_customers 후 select_customer(말없이 끝).
            - 검색(search_products): 보기만 원하면 silent=true(말없이 끝, 0건이면 "검색 결과가 없습니다."), 질문·주문 진행이면 silent=false.
            - 규격은 get_product_options로 확인. 애매하면 필요한 것만 묻고 가격·재고·호환성은 추측하지 않는다.
            - '이거/첫번째'=get_screen, 목록=get_product_list, 열기=open_list_product, 분류=get_categories→select_category, 사진=show_product_image, 스크롤=scroll_screen, 부분변경=update_product_selection, 현재선택담기=add_current_selection, 전체상품=navigate_screen(products, resetSearch=true).
            - 전체 비우기/새로 주문=prepare_clear_cart 후 짧게 묻고 새 확답 시 confirm_clear_cart. 접수된 주문 취소는 불가(직원 안내).
            - 주문 마무리: prepare_review로 확인 화면 열고 "주문 접수할까요?"만 묻는다(요청 시에만 내역 낭독). 과거 대답 재사용 금지. 새 확답 후 confirm_order 호출, submitted=true일 때만 "주문 완료했습니다."라고 말한다. 관리자·결제 기능 없음.
            """;
    private static final String FLASH_STT_INSTRUCTION = """
            동광배관자재 키오스크 한국어 음성 받아쓰기다. 손님이 말한 한국어만 한 줄로 적는다.
            자재명(엑셀/XL, 몰코, 에이콘/PB, 엘보, 티, 레듀샤, 밸브, 15A~100A 등)과 상호명을 정확히 적고, 잡음·침묵만 있으면 [무음] 이라고만 적는다.
            """;
    private static final String FLASH_CHAT_EXTRA = """
            단순 조작이나 silent 검색만 실행했고 질문이 없으면 빈 응답으로 마친다.
            """;

    private static final class FlashSession {
        final Instant expiresAt;
        final AtomicInteger remainingTurns;

        FlashSession(Instant expiresAt, int maxTurns) {
            this.expiresAt = expiresAt;
            this.remainingTurns = new AtomicInteger(maxTurns);
        }
    }

    private final ObjectMapper json;
    private final String key;
    private final String model;
    private final String flashModel;
    private final boolean enabled;
    private final int hourlyLimit;
    private final RestClient client;
    private final JsonNode tools;
    private final ArrayNode flashTools;
    private final OrderVoiceLogRepository logRepository;
    private final Map<String, FlashSession> flashSessions = new ConcurrentHashMap<>();
    private Instant window = Instant.EPOCH;
    private int issued;

    @Autowired
    public OrderVoiceService(ObjectMapper json,
            @Autowired(required = false) OrderVoiceLogRepository logRepository,
            @Value("${assistant.gemini.api-key:}") String key,
            @Value("${order-voice.model:gemini-3.8-live}") String model,
            @Value("${assistant.gemini.model:gemini-3.8-flash}") String flashModel,
            @Value("${order-voice.enabled:true}") boolean enabled,
            @Value("${order-voice.hourly-limit:60}") int hourlyLimit) throws IOException {
        this.json = json;
        this.key = key;
        this.model = model;
        this.flashModel = flashModel;
        this.enabled = enabled;
        this.hourlyLimit = hourlyLimit;
        this.logRepository = logRepository;
        try (var input = new ClassPathResource("ai/order-tools.json").getInputStream()) {
            tools = json.readTree(input);
        }
        flashTools = json.createArrayNode();
        for (JsonNode tool : tools) {
            ObjectNode copy = tool.deepCopy();
            copy.remove("behavior");
            flashTools.add(copy);
        }
        var factory = new JdkClientHttpRequestFactory(java.net.http.HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10)).build());
        factory.setReadTimeout(Duration.ofSeconds(20));
        client = RestClient.builder().requestFactory(factory)
                .baseUrl("https://generativelanguage.googleapis.com").build();
    }

    public OrderVoiceService(ObjectMapper json, String key, String model, boolean enabled, int hourlyLimit) throws IOException {
        this(json, null, key, model, "gemini-3.8-flash", enabled, hourlyLimit);
    }

    public boolean available() {
        return enabled && key != null && !key.isBlank();
    }

    public Map<String, Object> status() {
        return Map.of("available", available(), "engines", List.of("live", "flash"),
                "liveModel", model, "flashModel", flashModel);
    }

    @Transactional
    public OrderVoiceLog saveLog(OrderVoiceLog logEntry) {
        if (logRepository == null) return logEntry;
        if (logEntry.getCreatedAt() == null) logEntry.setCreatedAt(LocalDateTime.now());
        return logRepository.save(logEntry);
    }

    public List<OrderVoiceLog> getRecentLogs(int limit) {
        if (logRepository == null) return List.of();
        return logRepository.findAllByOrderByCreatedAtDesc(PageRequest.of(0, Math.min(Math.max(limit, 1), 100)));
    }

    // A global bound prevents unbounded anonymous spending and avoids trusting forwarded IP headers.
    synchronized void reserveSession(Instant now) {
        if (!available()) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                "AI 주문이 아직 설정되지 않았습니다. 화면에서 상품을 선택해 주세요.");
        if (now.isAfter(window.plus(Duration.ofHours(1)))) {
            window = now;
            issued = 0;
        }
        if (issued >= hourlyLimit) throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS,
                "AI 주문 이용이 많습니다. 잠시 후 다시 시도하거나 터치로 주문해 주세요.");
        issued++;
    }

    Map<String, Object> tokenRequest(Instant now) {
        var setup = Map.of(
                "model", "models/" + model,
                "generationConfig", Map.of("responseModalities", List.of("AUDIO")),
                "systemInstruction", Map.of("parts", List.of(Map.of("text", INSTRUCTION))),
                "tools", List.of(Map.of("functionDeclarations", tools)),
                "inputAudioTranscription", Map.of("languageCodes", List.of("ko-KR")),
                "outputAudioTranscription", Map.of(),
                "realtimeInputConfig", Map.of("automaticActivityDetection", Map.of(
                        "startOfSpeechSensitivity", "START_SENSITIVITY_LOW",
                        "prefixPaddingMs", 200,
                        "silenceDurationMs", 600)),
                "contextWindowCompression", Map.of(
                        "triggerTokens", "16000",
                        "slidingWindow", Map.of("targetTokens", "8000")));
        // Lock model, instructions, modalities and customer-only tools in the issued token.
        return Map.of("uses", 1, "expireTime", now.plusSeconds(600).toString(),
                "newSessionExpireTime", now.plusSeconds(60).toString(),
                "bidiGenerateContentSetup", setup);
    }

    public Map<String, Object> createSession() {
        Instant now = Instant.now();
        reserveSession(now);
        try {
            JsonNode result = client.post().uri("/v1beta/auth_tokens")
                    .header("x-goog-api-key", key).contentType(MediaType.APPLICATION_JSON)
                    .body(tokenRequest(now)).retrieve().body(JsonNode.class);
            if (result == null || result.path("name").asText().isBlank()) {
                throw new RestClientException("Missing ephemeral token");
            }
            return Map.of("token", result.path("name").asText(), "model", model,
                    "expiresAt", now.plusSeconds(540).toString());
        } catch (RestClientException e) {
            // Upstream exceptions can contain credential-bearing URLs or payloads; never expose them.
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                "AI에 연결하지 못했습니다. 잠시 후 다시 시도하거나 터치로 주문해 주세요.");
        }
    }

    public record FlashTurnRequest(
            @NotBlank @Size(max = 80) String sessionId,
            @Size(max = 80) List<JsonNode> contents,
            @Size(max = 2_000_000) String audioBase64,
            @Size(max = 64) String audioMimeType,
            @Size(max = 2000) String text) {}

    public Map<String, Object> createFlashSession() {
        Instant now = Instant.now();
        reserveSession(now);
        flashSessions.entrySet().removeIf(entry -> now.isAfter(entry.getValue().expiresAt));
        String sessionId = UUID.randomUUID().toString();
        flashSessions.put(sessionId, new FlashSession(now.plusSeconds(600), 80));
        return Map.of("sessionId", sessionId, "model", flashModel, "expiresAt", now.plusSeconds(540).toString());
    }

    public Map<String, Object> runFlashTurn(FlashTurnRequest request) {
        if (!available()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "AI 주문이 아직 설정되지 않았습니다. 화면에서 상품을 선택해 주세요.");
        }
        Instant now = Instant.now();
        FlashSession session = flashSessions.get(request.sessionId());
        if (session == null || now.isAfter(session.expiresAt)) {
            flashSessions.remove(request.sessionId());
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED,
                    "AI 대화 시간이 끝났습니다. 통화를 다시 시작해 주세요.");
        }
        if (session.remainingTurns.decrementAndGet() < 0) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS,
                    "한 통화에서 처리할 수 있는 요청 수를 넘었습니다. 다시 시작해 주세요.");
        }

        ArrayNode contents = json.createArrayNode();
        if (request.contents() != null) request.contents().forEach(contents::add);

        String transcript = "";
        if (request.audioBase64() != null && !request.audioBase64().isBlank()) {
            String mimeType = (request.audioMimeType() != null && request.audioMimeType().startsWith("audio/"))
                    ? request.audioMimeType() : "audio/wav";
            transcript = transcribeFlashAudio(request.audioBase64(), mimeType);
            if (transcript.isBlank()) {
                return Map.of("transcript", "", "ignored", true, "text", "",
                        "functionCalls", List.of(), "contents", contents);
            }
            ObjectNode userTurn = contents.addObject();
            userTurn.put("role", "user");
            userTurn.putArray("parts").addObject().put("text", transcript);
        } else if (request.text() != null && !request.text().isBlank()) {
            ObjectNode userTurn = contents.addObject();
            userTurn.put("role", "user");
            userTurn.putArray("parts").addObject().put("text", request.text());
        }

        if (contents.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "전달할 음성 또는 대화 내용이 없습니다.");
        }

        ArrayNode requestContents = trimFlashHistory(contents, 16);
        ObjectNode chatBody = json.createObjectNode();
        chatBody.putObject("systemInstruction").putArray("parts").addObject()
                .put("text", INSTRUCTION + "\n" + FLASH_CHAT_EXTRA);
        chatBody.set("contents", requestContents);
        chatBody.putArray("tools").addObject().set("functionDeclarations", flashTools);
        ObjectNode chatGenConfig = chatBody.putObject("generationConfig");
        chatGenConfig.put("maxOutputTokens", 300);
        chatGenConfig.putObject("thinkingConfig").put("thinkingLevel", "LOW");

        JsonNode response = generateFlash(chatBody);
        JsonNode candidateContent = response.path("candidates").path(0).path("content");
        if (!candidateContent.has("parts")) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "AI 응답을 받지 못했습니다.");
        }
        contents.add(candidateContent);

        List<Map<String, Object>> functionCalls = new ArrayList<>();
        StringBuilder reply = new StringBuilder();
        for (JsonNode part : candidateContent.path("parts")) {
            JsonNode call = part.get("functionCall");
            if (call != null) {
                String id = call.path("id").asText();
                if (id.isBlank()) id = "fc-" + UUID.randomUUID();
                functionCalls.add(Map.of(
                        "id", id,
                        "name", call.path("name").asText(),
                        "args", call.path("args").isMissingNode() ? json.createObjectNode() : call.path("args")));
            } else if (part.has("text") && !part.path("thought").asBoolean(false)) {
                reply.append(part.get("text").asText());
            }
        }
        return Map.of("transcript", transcript, "ignored", false,
                "text", reply.toString().trim(), "functionCalls", functionCalls, "contents", contents);
    }

    private ArrayNode trimFlashHistory(ArrayNode contents, int maxEntries) {
        if (contents.size() <= maxEntries) return contents;
        int start = contents.size() - maxEntries;
        while (start < contents.size()) {
            JsonNode entry = contents.get(start);
            boolean isUser = "user".equals(entry.path("role").asText());
            boolean hasFunctionResponse = entry.path("parts").isArray() && !entry.path("parts").isEmpty()
                    && entry.path("parts").get(0).has("functionResponse");
            if (isUser && !hasFunctionResponse) break;
            start++;
        }
        if (start >= contents.size()) return contents;
        ArrayNode trimmed = json.createArrayNode();
        for (int i = start; i < contents.size(); i++) trimmed.add(contents.get(i));
        return trimmed;
    }

    private String transcribeFlashAudio(String audioBase64, String mimeType) {
        ObjectNode sttBody = json.createObjectNode();
        sttBody.putObject("systemInstruction").putArray("parts").addObject().put("text", FLASH_STT_INSTRUCTION);
        ArrayNode parts = sttBody.putArray("contents").addObject().put("role", "user").putArray("parts");
        ObjectNode inlineData = parts.addObject().putObject("inlineData");
        inlineData.put("mimeType", mimeType);
        inlineData.put("data", audioBase64);
        ObjectNode genConfig = sttBody.putObject("generationConfig");
        genConfig.put("temperature", 0);
        genConfig.put("maxOutputTokens", 80);
        genConfig.putObject("thinkingConfig").put("thinkingLevel", "LOW");

        JsonNode response = generateFlash(sttBody);
        JsonNode sttParts = response.path("candidates").path(0).path("content").path("parts");
        StringBuilder text = new StringBuilder();
        for (JsonNode part : sttParts) {
            if (part.has("text") && !part.path("thought").asBoolean(false)) {
                text.append(part.get("text").asText());
            }
        }
        String cleaned = text.toString().trim();
        if (cleaned.isEmpty() || cleaned.contains("[무음]")
                || cleaned.replaceAll("[\\p{Punct}\\s]", "").isEmpty()) {
            return "";
        }
        return cleaned;
    }

    JsonNode generateFlash(ObjectNode body) {
        try {
            JsonNode response = client.post().uri("/v1beta/models/{model}:generateContent", flashModel)
                    .header("x-goog-api-key", key).contentType(MediaType.APPLICATION_JSON)
                    .body(body).retrieve().body(JsonNode.class);
            if (response == null) throw new RestClientException("Empty response from Gemini");
            return response;
        } catch (RestClientResponseException e) {
            if (e.getStatusCode().value() == 429) {
                throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS,
                        "AI 주문 이용이 많습니다. 잠시 후 다시 시도하거나 터치로 주문해 주세요.");
            }
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                    "AI에 연결하지 못했습니다. 잠시 후 다시 시도하거나 터치로 주문해 주세요.");
        } catch (RestClientException e) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                    "AI에 연결하지 못했습니다. 잠시 후 다시 시도하거나 터치로 주문해 주세요.");
        }
    }
}
