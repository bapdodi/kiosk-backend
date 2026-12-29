package com.example.demo.entity;

import java.time.LocalDateTime;

import com.fasterxml.jackson.annotation.JsonIgnore;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** 자동 수집된 수신 팩스 한 건. 실제 PDF/이미지는 MinIO(objectKey)에 저장한다. */
@Entity
@Table(name = "fax_inbox")
@Getter
@Setter
@NoArgsConstructor
public class FaxMessage {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, length = 255, unique = true)
    private String filename;

    @Column(nullable = false, length = 300)
    private String objectKey;

    @Column(nullable = false, length = 100)
    private String contentType = "application/pdf";

    @Column(nullable = false)
    private long sizeBytes;

    @Column(nullable = false, length = 40)
    private String fromNumber = "";

    @Column(nullable = false, length = 100)
    private String contactName = "";

    @Column(nullable = false, length = 40)
    private String faxDate = "";

    private Integer pages;

    @Column(nullable = false, length = 64)
    private String serverIdx = "";

    @Column(nullable = false, length = 300)
    private String gdrivePath = "";

    @Column(nullable = false)
    private LocalDateTime receivedAt;

    /** statement(거래명세서) / ledger(월 내역서·원장) / other. null 이면 아직 안 읽었다. */
    @Column(length = 20)
    private String statementKind;

    @JsonIgnore
    @Column(columnDefinition = "text")
    private String statementJson;

    @Column(nullable = false)
    private int statementAttempts;

    /** 이 팩스로 입고 전표를 저장한 시각. */
    private LocalDateTime statementEnteredAt;
}
