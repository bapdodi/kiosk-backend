package com.example.demo.repository;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.transaction.annotation.Transactional;

import com.example.demo.entity.FaxMessage;

public interface FaxMessageRepository extends JpaRepository<FaxMessage, Long> {

    Optional<FaxMessage> findByFilename(String filename);

    List<FaxMessage> findAllByOrderByReceivedAtDescIdDesc();

    Optional<FaxMessage> findFirstByStatementKindIsNullAndStatementAttemptsLessThanOrderByStatementAttemptsAscReceivedAtDescIdDesc(int maxAttempts);

    @Transactional
    @Modifying
    @Query("update FaxMessage f set f.statementKind = :kind, f.statementJson = :json where f.id = :id")
    void saveReading(Long id, String kind, String json);

    @Transactional
    @Modifying
    @Query("update FaxMessage f set f.statementAttempts = f.statementAttempts + 1 where f.id = :id")
    void addAttempt(Long id);

    @Transactional
    @Modifying
    @Query("update FaxMessage f set f.statementKind = null, f.statementJson = null, f.statementAttempts = 0 where f.id = :id")
    void resetReading(Long id);

    @Transactional
    @Modifying
    @Query("update FaxMessage f set f.statementEnteredAt = :at where f.id = :id")
    void markEntered(Long id, LocalDateTime at);
}
