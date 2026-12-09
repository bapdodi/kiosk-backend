package com.example.demo.service;

import static org.junit.jupiter.api.Assertions.*;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

class OrderVoiceServiceTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void refusesUnconfiguredAndDisabledSessions() throws Exception {
        var missing = new OrderVoiceService(json, "", "live-model", true, 60);
        assertFalse(missing.available());
        assertEquals(503, assertThrows(ResponseStatusException.class,
                () -> missing.reserveSession(Instant.now())).getStatusCode().value());
        assertFalse(new OrderVoiceService(json, "test-key", "live-model", false, 60).available());
    }

    @Test
    void publicSessionBudgetIsBoundedAndResetsAfterOneHour() throws Exception {
        var service = new OrderVoiceService(json, "test-key", "live-model", true, 2);
        var now = Instant.now();
        service.reserveSession(now);
        service.reserveSession(now);
        assertEquals(429, assertThrows(ResponseStatusException.class,
                () -> service.reserveSession(now)).getStatusCode().value());
        service.reserveSession(now.plusSeconds(3601));
    }

    @Test
    void locksSingleUseTokensToCustomerToolsWithConfirmedCheckout() throws Exception {
        var service = new OrderVoiceService(json, "test-key", "live-model", true, 60);
        var now = Instant.parse("2026-11-12T00:00:00Z");
        var request = json.valueToTree(service.tokenRequest(now));
        assertEquals(1, request.path("uses").asInt());
        assertEquals(now.plusSeconds(60).toString(), request.path("newSessionExpireTime").asText());
        assertEquals(now.plusSeconds(600).toString(), request.path("expireTime").asText());
        assertEquals("models/live-model", request.at("/bidiGenerateContentSetup/model").asText());
        assertEquals("AUDIO", request.at("/bidiGenerateContentSetup/generationConfig/responseModalities/0").asText());
        assertEquals("ko-KR", request.at("/bidiGenerateContentSetup/inputAudioTranscription/languageCodes/0").asText());
        assertEquals("START_SENSITIVITY_LOW", request.at("/bidiGenerateContentSetup/realtimeInputConfig/automaticActivityDetection/startOfSpeechSensitivity").asText());
        assertEquals("16000", request.at("/bidiGenerateContentSetup/contextWindowCompression/triggerTokens").asText());
        var tools = request.at("/bidiGenerateContentSetup/tools/0/functionDeclarations");
        assertEquals(23, tools.size());
        var instruction = request.at("/bidiGenerateContentSetup/systemInstruction/parts/0/text").asText();
        assertTrue(instruction.contains("주문 완료했습니다."));
        assertTrue(instruction.contains("말없이 도구만 호출"));
        assertTrue(instruction.contains("손님이 질문할 때"));
        var silentTools = java.util.Set.of("navigate_screen", "select_category", "open_list_product",
                "select_product_option", "update_product_selection", "show_product_image", "scroll_screen",
                "search_products", "select_customer");
        boolean hasConfirmation = false;
        boolean hasNavigation = false;
        boolean hasSearchSilent = false;
        for (var tool : tools) {
            var name = tool.path("name").asText();
            if (name.equals("confirm_order")) hasConfirmation = true;
            if (name.equals("search_products")) {
                hasSearchSilent = tool.at("/parameters/properties/silent/type").asText().equals("BOOLEAN");
            }
            if (name.equals("navigate_screen")) {
                hasNavigation = true;
                assertTrue(tool.at("/parameters/properties/target/enum").toString().contains("products"));
                assertFalse(tool.at("/parameters/properties/target/enum").toString().contains("admin"));
            }
            if (silentTools.contains(name)) {
                assertEquals("NON_BLOCKING", tool.path("behavior").asText(), name);
            } else {
                assertTrue(tool.path("behavior").isMissingNode(), name);
            }
            assertFalse(name.contains("admin"));
        }
        assertTrue(hasConfirmation);
        assertTrue(hasNavigation);
        assertTrue(hasSearchSilent);
        assertFalse(request.toString().contains("test-key"));
    }

    @Test
    void flashModeFiltersSilenceStripsBehaviorAndRunsTurnsSafely() throws Exception {
        List<ObjectNode> calls = new ArrayList<>();
        List<String> replies = new ArrayList<>(List.of(
                """
                {"candidates":[{"content":{"role":"model","parts":[{"text":"[무음]"}]}}]}
                """,
                """
                {"candidates":[{"content":{"role":"model","parts":[{"text":"배관 카테고리로 가줘"}]}}]}
                """,
                """
                {"candidates":[{"content":{"role":"model","parts":[{"thought":true,"text":"생각"},{"functionCall":{"name":"select_category","args":{"mainCategoryId":"1"}}}]}}]}
                """,
                """
                {"candidates":[{"content":{"role":"model","parts":[{"thought":true,"text":"숨김"},{"text":"주문 완료했습니다."}]}}]}
                """));
        var service = new OrderVoiceService(json, null, "test-key", "live-model", "gemini-3.8-flash", true, 60) {
            @Override
            JsonNode generateFlash(ObjectNode body) {
                calls.add(body);
                try {
                    return json.readTree(replies.remove(0));
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            }
        };

        assertEquals(List.of("live", "flash"), service.status().get("engines"));
        assertThrows(ResponseStatusException.class, () -> service.runFlashTurn(
                new OrderVoiceService.FlashTurnRequest("unknown", List.of(), null, null, "안녕")));

        String sessionId = (String) service.createFlashSession().get("sessionId");
        var silent = service.runFlashTurn(new OrderVoiceService.FlashTurnRequest(
                sessionId, List.of(), "AAAA", "audio/wav", null));
        assertEquals(true, silent.get("ignored"));
        assertEquals(1, calls.size());

        var voiceTurn = service.runFlashTurn(new OrderVoiceService.FlashTurnRequest(
                sessionId, List.of(), "BBBB", "audio/wav", null));
        assertEquals(false, voiceTurn.get("ignored"));
        assertEquals("배관 카테고리로 가줘", voiceTurn.get("transcript"));
        assertEquals("", voiceTurn.get("text"));
        @SuppressWarnings("unchecked")
        var fcs = (List<java.util.Map<String, Object>>) voiceTurn.get("functionCalls");
        assertEquals(1, fcs.size());
        assertEquals("select_category", fcs.get(0).get("name"));

        var chatBody = calls.get(2);
        assertEquals("LOW", chatBody.at("/generationConfig/thinkingConfig/thinkingLevel").asText());
        for (var tool : chatBody.at("/tools/0/functionDeclarations")) {
            assertTrue(tool.path("behavior").isMissingNode(), tool.path("name").asText());
        }

        @SuppressWarnings("unchecked")
        List<JsonNode> history = json.convertValue(voiceTurn.get("contents"),
                json.getTypeFactory().constructCollectionType(List.class, JsonNode.class));
        var followUp = service.runFlashTurn(new OrderVoiceService.FlashTurnRequest(
                sessionId, history, null, null, null));
        assertEquals("주문 완료했습니다.", followUp.get("text"));
    }
}
