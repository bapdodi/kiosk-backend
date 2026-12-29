package com.example.demo.service;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

import javax.imageio.ImageIO;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.rendering.ImageType;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import lombok.extern.slf4j.Slf4j;

/**
 * 수신 팩스를 사내 Qwen(OpenAI 호환 API)으로 읽는다. 종류를 가르고, 거래명세서면 StatementGemini 와 같은 모양으로 줄을 뽑는다.
 * 쪽 그림과 OCR 글자를 함께 준다: 그림만 주면 VN 을 WN 으로 읽거나 규격이 단위 칸으로 밀렸다.
 */
@Component
@Slf4j
public class StatementQwen {

    static final String STATEMENT = "statement", LEDGER = "ledger", OTHER = "other";

    /** ledger 를 따로 두는 이유: 월 거래내역서에도 품목 줄이 있어, 입고로 넣으면 재고가 두 번 잡힌다. */
    static final String PROMPT = StatementGemini.READ_PROMPT + """
            먼저 쪽마다 문서 종류를 kind 로 정하라. 각 쪽 객체에 "kind" 를 "page" 다음에 넣는다.
            - "statement": 한 번의 거래(납품)에 대한 거래명세서/거래명세표. 품목·수량·단가·금액 줄이 있다.
            - "ledger": 기간(예: 20261201-20261230)이나 여러 날짜의 거래를 모은 거래내역서·거래원장·잔액확인서·월 청구서. 품목 줄이 있어도 이것이다.
            - "other": 팩스 표지, 공문, 안내문, 견적서, 발주서, 광고 등 나머지 전부.
            공급받는자인 우리 상호는 "동광배관자재"다. 이 상호와 그 옆 사업자번호는 supplierName, bizNo 로 쓰지 않는다.
            "statement" 가 아니면 rows 와 totals 는 빈 배열로 둔다.
            """;

    /** 팩스 가로 해상도(204)에 맞춘다. 150 으로 줄이면 작은 글자가 뭉개져 28A 를 200A 로 읽었다. */
    private static final int DPI = 200;
    private static final int MAX_TOKENS = 12000;

    /** pages 는 거래명세서인 쪽만 담은 {"pages":[...]} JSON. */
    public record Reading(String kind, String pages) {}

    private final ObjectMapper json;
    private final String url;
    private final String ocrUrl;
    private final String apiKey;
    private final String model;
    private final RestClient client;

    public StatementQwen(ObjectMapper json,
            @Value("${fax.statement.qwen-url:}") String url,
            @Value("${fax.statement.ocr-url:}") String ocrUrl,
            @Value("${fax.statement.api-key:}") String apiKey,
            @Value("${fax.statement.model:}") String model) {
        this.json = json;
        this.url = url;
        this.ocrUrl = ocrUrl;
        this.apiKey = apiKey;
        this.model = model;
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(10)).build());
        factory.setReadTimeout(Duration.ofMinutes(5));
        this.client = RestClient.builder().requestFactory(factory).build();
    }

    public boolean enabled() {
        return !url.isBlank() && !model.isBlank();
    }

    public Reading read(byte[] data) throws Exception {
        List<JsonNode> answers = new ArrayList<>();
        if (isPdf(data)) {
            try (PDDocument doc = Loader.loadPDF(data)) {
                PDFRenderer renderer = new PDFRenderer(doc);
                for (int i = 0; i < doc.getNumberOfPages(); i++) {
                    answers.add(ask(png(renderer, i)));
                }
            }
        } else {
            answers.add(ask(data));
        }
        return combine(answers);
    }

    static boolean isPdf(byte[] data) {
        return new String(data, 0, Math.min(4, data.length), java.nio.charset.StandardCharsets.ISO_8859_1).equals("%PDF");
    }

    /** PDF 의 한 쪽(0부터)을 PNG 로. 없는 쪽이면 null. */
    static byte[] pagePng(byte[] pdf, int page) throws IOException {
        try (PDDocument doc = Loader.loadPDF(pdf)) {
            return page < 0 || page >= doc.getNumberOfPages() ? null : png(new PDFRenderer(doc), page);
        }
    }

    private static byte[] png(PDFRenderer renderer, int page) throws IOException {
        BufferedImage image = renderer.renderImageWithDPI(page, DPI, ImageType.GRAY);
        ByteArrayOutputStream png = new ByteArrayOutputStream();
        ImageIO.write(image, "png", png);
        return png.toByteArray();
    }

    /** 한 쪽이라도 거래명세서면 거래명세서 팩스다. 표지·내역서 쪽은 초안에 섞이지 않게 버린다. */
    Reading combine(List<JsonNode> answers) {
        ObjectNode out = json.createObjectNode();
        ArrayNode pages = out.putArray("pages");
        String kind = OTHER;
        for (JsonNode answer : answers) {
            if (!answer.path("pages").isArray() || answer.path("pages").isEmpty()) throw new IllegalStateException("Qwen 답에 pages 가 없습니다.");
            for (JsonNode page : answer.path("pages")) {
                String k = page.path("kind").asText();
                if (STATEMENT.equals(k)) { pages.add(page); kind = STATEMENT; }
                else if (LEDGER.equals(k) && OTHER.equals(kind)) kind = LEDGER;
            }
        }
        return new Reading(kind, out.toString());
    }

    /** 쪽 그림 한 장을 묻는다. 테스트에서 가짜 응답으로 바꿔 끼운다. */
    JsonNode ask(byte[] image) throws Exception {
        ObjectNode body = json.createObjectNode().put("model", model).put("temperature", 0)
                .put("max_tokens", MAX_TOKENS).put("reasoning_effort", "low");
        ArrayNode content = body.putArray("messages").addObject().put("role", "user").putArray("content");
        content.addObject().put("type", "text").put("text", PROMPT + ocr(image));
        content.addObject().put("type", "image_url").putObject("image_url")
                .put("url", "data:image/png;base64," + Base64.getEncoder().encodeToString(image));
        // 바이트로 보내야 Content-Length 가 붙는다. 이 서버는 chunked 요청을 400 으로 거절한다.
        JsonNode choice = client.post().uri(url + "/chat/completions").header("Authorization", "Bearer " + apiKey)
                .contentType(MediaType.APPLICATION_JSON).body(json.writeValueAsBytes(body)).retrieve().body(JsonNode.class).path("choices").path(0);
        if (!"stop".equals(choice.path("finish_reason").asText())) {
            throw new IllegalStateException("Qwen 답이 중간에 끊겼습니다: " + choice.path("finish_reason").asText());
        }
        return json.readTree(jsonOnly(choice.path("message").path("content").asText()));
    }

    /** ```json 울타리나 앞뒤 말이 붙어도 JSON 만 꺼낸다. */
    static String jsonOnly(String text) {
        int from = text.indexOf('{'), to = text.lastIndexOf('}');
        if (from < 0 || to < from) throw new IllegalStateException("Qwen 이 JSON 으로 답하지 않았습니다.");
        return text.substring(from, to + 1);
    }

    /** OCR 은 철자를 돕는 참고 자료라, 안 되면 그림만으로 읽는다. */
    private String ocr(byte[] image) {
        if (ocrUrl.isBlank()) return "";
        try {
            byte[] text = client.post().uri(ocrUrl + "/ocr?format=compact&level=accurate&lang=ko-KR,en-US")
                    .header("Authorization", "Bearer " + apiKey).contentType(MediaType.APPLICATION_OCTET_STREAM)
                    .body(image).retrieve().body(byte[].class);
            return "\n아래는 같은 쪽을 OCR 로 읽은 [x,y] 글자다. 표 구조와 숫자는 이미지를 따르고, 글자 철자는 OCR 을 참고하라.\n"
                    + new String(text, java.nio.charset.StandardCharsets.UTF_8);
        } catch (Exception e) {
            log.warn("팩스 OCR 실패, 그림만으로 읽습니다: {}", e.getMessage());
            return "";
        }
    }
}
