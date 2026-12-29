package com.example.demo.service;

import java.io.InputStream;
import java.net.ConnectException;
import java.net.http.HttpConnectTimeoutException;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import com.example.demo.entity.FaxMessage;
import com.example.demo.repository.FaxMessageRepository;
import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/** 새로 들어온 팩스를 뒤에서 하나씩 Qwen 으로 읽어 두고, 거래명세서면 입고 초안의 재료(pages)를 내준다. ERP 에는 쓰지 않는다. */
@Service
@RequiredArgsConstructor
@Slf4j
public class FaxStatementService {

    static final int MAX_ATTEMPTS = 3;

    private final FaxMessageRepository repository;
    private final FaxService faxService;
    private final StatementQwen qwen;
    private final ObjectMapper json;

    // @Scheduled 스레드는 하나뿐이고 주문의 ERP 전송도 거기서 돈다. 한 쪽에 수십 초 걸리는 읽기는 따로 돌린다.
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "fax-statement");
        t.setDaemon(true);
        return t;
    });
    private final AtomicBoolean running = new AtomicBoolean();

    @Scheduled(fixedDelayString = "${fax.statement.delay-ms:15000}")
    void tick() {
        if (!qwen.enabled() || !running.compareAndSet(false, true)) return;
        worker.execute(() -> {
            try {
                readNext();
            } catch (RuntimeException e) {
                log.warn("팩스 명세서 읽기 작업 실패", e);
            } finally {
                running.set(false);
            }
        });
    }

    @PreDestroy
    void stop() {
        worker.shutdownNow();
    }

    /** 아직 안 읽은 팩스 하나를 읽는다. 읽는 동안 팩스가 지워질 수 있어 엔티티를 저장하지 않고 id 로 고친다. */
    void readNext() {
        FaxMessage fax = repository
                .findFirstByStatementKindIsNullAndStatementAttemptsLessThanOrderByStatementAttemptsAscReceivedAtDescIdDesc(MAX_ATTEMPTS)
                .orElse(null);
        if (fax == null) return;
        try {
            byte[] data;
            try (InputStream in = faxService.openFile(fax.getId()).stream()) {
                data = in.readAllBytes();
            }
            StatementQwen.Reading reading = qwen.read(data);
            repository.saveReading(fax.getId(), reading.kind(), reading.pages());
            log.info("팩스 {} 읽음: {}", fax.getFilename(), reading.kind());
        } catch (Exception e) {
            // 맥이 꺼져 있으면 팩스 탓이 아니니 횟수를 쓰지 않고 켜질 때까지 다시 해 본다.
            if (unreachable(e)) {
                log.warn("Qwen 에 연결하지 못했습니다: {}", e.getMessage());
                return;
            }
            log.warn("팩스 {} 읽기 실패", fax.getFilename(), e);
            repository.addAttempt(fax.getId());
        }
    }

    static boolean unreachable(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof ConnectException || t instanceof HttpConnectTimeoutException) return true;
        }
        return false;
    }

    /** ErpStatementService.draftsFrom 에 넣을 쪽들. */
    public List<Map<String, Object>> pages(Long id) throws Exception {
        FaxMessage fax = repository.findById(id).orElseThrow(() -> new IllegalArgumentException("팩스 문서를 찾을 수 없습니다."));
        if (!StatementQwen.STATEMENT.equals(fax.getStatementKind())) {
            throw new IllegalArgumentException("거래명세표로 읽힌 팩스가 아닙니다.");
        }
        return StatementGemini.toPages(json.readTree(fax.getStatementJson()));
    }

    public void reread(Long id) {
        repository.resetReading(id);
    }

    public void markEntered(Long id) {
        repository.markEntered(id, LocalDateTime.now());
    }
}
