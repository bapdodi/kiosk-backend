package com.example.demo.service;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.List;

import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import com.example.demo.config.StorageProperties;
import com.example.demo.entity.FaxMessage;
import com.example.demo.repository.FaxMessageRepository;

import io.minio.GetObjectArgs;
import io.minio.MinioClient;
import io.minio.PutObjectArgs;
import io.minio.RemoveObjectArgs;
import io.minio.StatObjectArgs;
import io.minio.StatObjectResponse;
import io.minio.errors.ErrorResponseException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/** 수신 팩스 PDF/이미지를 MinIO(faxes/<filename>)와 PostgreSQL 에 저장하고 관리자 조회를 제공한다. */
@Slf4j
@Service
@RequiredArgsConstructor
public class FaxService {

    private static final String OBJECT_PREFIX = "faxes/";
    private static final DateTimeFormatter FAX_DATE_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final FaxMessageRepository repository;
    private final MinioClient minioClient;
    private final StorageProperties storageProps;

    public record FaxStream(FaxMessage message, InputStream stream, long size, MediaType mediaType) {}

    public List<FaxMessage> listAll() {
        return repository.findAllByOrderByReceivedAtDescIdDesc();
    }

    @Transactional
    public FaxMessage ingest(
            MultipartFile file,
            String fromNumber,
            String contactName,
            String faxDate,
            Integer pages,
            String serverIdx,
            String gdrivePath) throws IOException {
        if (file == null || file.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "팩스 파일이 비어 있습니다.");
        }

        String cleanName = sanitizeFilename(file.getOriginalFilename());
        String objectKey = OBJECT_PREFIX + cleanName;
        MediaType contentType = resolveMediaType(file.getContentType(), cleanName);

        try (InputStream in = file.getInputStream()) {
            minioClient.putObject(PutObjectArgs.builder()
                    .bucket(storageProps.getBucket())
                    .object(objectKey)
                    .stream(in, file.getSize(), -1)
                    .contentType(contentType.toString())
                    .build());
        } catch (Exception e) {
            throw new IOException("MinIO 팩스 저장 실패: " + objectKey, e);
        }

        FaxMessage msg = repository.findByFilename(cleanName).orElseGet(FaxMessage::new);
        msg.setFilename(cleanName);
        msg.setObjectKey(objectKey);
        msg.setContentType(contentType.toString());
        msg.setSizeBytes(file.getSize());
        msg.setFromNumber(trimMax(fromNumber, 40));
        msg.setContactName(trimMax(contactName, 100));
        msg.setFaxDate(trimMax(faxDate, 40));
        msg.setPages(pages);
        msg.setServerIdx(trimMax(serverIdx, 64));
        msg.setGdrivePath(trimMax(gdrivePath, 300));
        if (msg.getReceivedAt() == null) {
            msg.setReceivedAt(parseReceivedAt(faxDate));
        }
        return repository.save(msg);
    }

    public FaxStream openFile(Long id) {
        FaxMessage msg = repository.findById(id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "팩스 문서를 찾을 수 없습니다."));

        StatObjectResponse stat;
        try {
            stat = minioClient.statObject(StatObjectArgs.builder()
                    .bucket(storageProps.getBucket())
                    .object(msg.getObjectKey())
                    .build());
        } catch (ErrorResponseException e) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "저장소에서 팩스 파일을 찾을 수 없습니다.");
        } catch (Exception e) {
            log.warn("MinIO 팩스 조회 실패: {} ({})", msg.getObjectKey(), e.getMessage());
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "팩스 파일을 불러오지 못했습니다.");
        }

        try {
            InputStream stream = minioClient.getObject(GetObjectArgs.builder()
                    .bucket(storageProps.getBucket())
                    .object(msg.getObjectKey())
                    .build());
            MediaType mediaType = resolveMediaType(msg.getContentType(), msg.getFilename());
            return new FaxStream(msg, stream, stat.size(), mediaType);
        } catch (Exception e) {
            log.warn("MinIO 팩스 스트리밍 실패: {} ({})", msg.getObjectKey(), e.getMessage());
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "팩스 파일을 읽지 못했습니다.");
        }
    }

    /** 화면에 띄울 팩스 한 쪽(0부터). 안드로이드 크롬은 화면 안에 PDF 를 못 띄운다. 없는 쪽이면 404. */
    public byte[] pageImage(Long id, int page) throws IOException {
        byte[] data;
        try (InputStream in = openFile(id).stream()) {
            data = in.readAllBytes();
        }
        // 그림으로 온 팩스는 그 자체가 한 쪽이다.
        byte[] png = StatementQwen.isPdf(data) ? StatementQwen.pagePng(data, page) : page == 0 ? data : null;
        if (png == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "팩스에 없는 쪽입니다.");
        return png;
    }

    @Transactional
    public void delete(Long id) {
        FaxMessage msg = repository.findById(id).orElse(null);
        if (msg == null) {
            return;
        }
        try {
            minioClient.removeObject(RemoveObjectArgs.builder()
                    .bucket(storageProps.getBucket())
                    .object(msg.getObjectKey())
                    .build());
        } catch (Exception e) {
            log.warn("MinIO 팩스 삭제 실패(DB만 삭제 계속): {} ({})", msg.getObjectKey(), e.getMessage());
        }
        repository.delete(msg);
    }

    private static String sanitizeFilename(String original) {
        if (original == null || original.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "파일명이 비어 있습니다.");
        }
        String name = Path.of(original.replace('\\', '/')).getFileName().toString().trim();
        if (name.isEmpty() || "..".equals(name) || name.contains("/") || name.contains("\\")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "올바르지 않은 파일명입니다.");
        }
        if (name.length() > 255) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "파일명이 너무 깁니다.");
        }
        return name;
    }

    private static MediaType resolveMediaType(String raw, String filename) {
        String lower = filename.toLowerCase();
        if (lower.endsWith(".pdf")) {
            return MediaType.APPLICATION_PDF;
        }
        if (lower.endsWith(".png")) {
            return MediaType.IMAGE_PNG;
        }
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) {
            return MediaType.IMAGE_JPEG;
        }
        if (lower.endsWith(".webp")) {
            return MediaType.parseMediaType("image/webp");
        }
        if (raw != null && !raw.isBlank()) {
            try {
                MediaType parsed = MediaType.parseMediaType(raw);
                if (MediaType.APPLICATION_PDF.includes(parsed)
                        || ("image".equals(parsed.getType()) && !parsed.getSubtype().contains("svg"))) {
                    return parsed;
                }
            } catch (RuntimeException ignore) {
                // fall through
            }
        }
        return MediaType.APPLICATION_OCTET_STREAM;
    }

    private static LocalDateTime parseReceivedAt(String faxDate) {
        if (faxDate != null && !faxDate.isBlank()) {
            try {
                return LocalDateTime.parse(faxDate.trim(), FAX_DATE_FORMAT);
            } catch (DateTimeParseException ignore) {
                // fall back to current server time
            }
        }
        return LocalDateTime.now();
    }

    private static String trimMax(String value, int maxLen) {
        if (value == null) {
            return "";
        }
        String trimmed = value.trim();
        return trimmed.length() <= maxLen ? trimmed : trimmed.substring(0, maxLen);
    }
}
