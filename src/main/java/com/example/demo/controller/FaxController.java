package com.example.demo.controller;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.List;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.InputStreamResource;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import com.example.demo.entity.FaxMessage;
import com.example.demo.service.FaxService;
import com.example.demo.service.FaxStatementService;
import com.example.demo.service.FaxService.FaxStream;

/**
 * 수신 팩스 조회·미리보기·등록 API.
 * /api/faxes/admin/** 는 SecurityConfig 의 ADMIN 권한으로 보호되고,
 * /api/faxes/ingest 는 수집 크론 스크립트용 공유 토큰(X-Fax-Token)으로 인증한다.
 */
@RestController
@RequestMapping("/api/faxes")
public class FaxController {

    private final FaxService faxService;
    private final FaxStatementService faxStatementService;
    private final String ingestToken;

    public FaxController(
            FaxService faxService,
            FaxStatementService faxStatementService,
            @Value("${fax.ingest-token:}") String ingestToken) {
        this.faxService = faxService;
        this.faxStatementService = faxStatementService;
        this.ingestToken = ingestToken;
    }

    @GetMapping("/admin")
    public List<FaxMessage> list() {
        return faxService.listAll();
    }

    @GetMapping("/admin/{id}/file")
    public ResponseEntity<InputStreamResource> file(
            @PathVariable Long id,
            @RequestParam(name = "download", defaultValue = "false") boolean download) {
        FaxStream stream = faxService.openFile(id);
        MediaType mediaType = stream.mediaType();
        boolean inlineAllowed = !download
                && (MediaType.APPLICATION_PDF.includes(mediaType)
                        || ("image".equals(mediaType.getType()) && !mediaType.getSubtype().contains("svg")));

        ContentDisposition disposition = (inlineAllowed ? ContentDisposition.inline() : ContentDisposition.attachment())
                .filename(stream.message().getFilename(), StandardCharsets.UTF_8)
                .build();

        return ResponseEntity.ok()
                .contentType(inlineAllowed ? mediaType : MediaType.APPLICATION_OCTET_STREAM)
                .contentLength(stream.size())
                .cacheControl(CacheControl.maxAge(Duration.ofMinutes(10)).cachePrivate())
                .header(HttpHeaders.CONTENT_DISPOSITION, disposition.toString())
                .body(new InputStreamResource(stream.stream()));
    }

    /** 팩스의 한 쪽(0부터)을 그림으로 준다. */
    @GetMapping(value = "/admin/{id}/pages/{page}", produces = MediaType.IMAGE_PNG_VALUE)
    public ResponseEntity<byte[]> page(@PathVariable Long id, @PathVariable int page) throws IOException {
        return ResponseEntity.ok()
                .cacheControl(CacheControl.maxAge(Duration.ofMinutes(10)).cachePrivate())
                .body(faxService.pageImage(id, page));
    }

    /** 종류를 잘못 가렸거나 읽기에 실패한 팩스를 다시 읽는다(뒤에서 읽으므로 바로 끝나지 않는다). */
    @PostMapping("/admin/{id}/reread")
    public ResponseEntity<Void> reread(@PathVariable Long id) {
        faxStatementService.reread(id);
        return ResponseEntity.noContent().build();
    }

    /** 이 팩스로 입고 전표를 저장했다고 표시한다. */
    @PostMapping("/admin/{id}/entered")
    public ResponseEntity<Void> entered(@PathVariable Long id) {
        faxStatementService.markEntered(id);
        return ResponseEntity.noContent().build();
    }

    @DeleteMapping("/admin/{id}")
    public ResponseEntity<Void> delete(@PathVariable Long id) {
        faxService.delete(id);
        return ResponseEntity.noContent().build();
    }

    @PostMapping(value = "/ingest", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public FaxMessage ingest(
            @RequestHeader(value = "X-Fax-Token", required = false) String suppliedToken,
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "fromNumber", required = false) String fromNumber,
            @RequestParam(value = "contactName", required = false) String contactName,
            @RequestParam(value = "faxDate", required = false) String faxDate,
            @RequestParam(value = "pages", required = false) Integer pages,
            @RequestParam(value = "serverIdx", required = false) String serverIdx,
            @RequestParam(value = "gdrivePath", required = false) String gdrivePath) throws IOException {
        if (ingestToken.isBlank() || suppliedToken == null || !MessageDigest.isEqual(
                ingestToken.getBytes(StandardCharsets.UTF_8),
                suppliedToken.getBytes(StandardCharsets.UTF_8))) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        return faxService.ingest(file, fromNumber, contactName, faxDate, pages, serverIdx, gdrivePath);
    }
}
