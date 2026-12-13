package com.example.demo.entity;

import java.time.LocalDateTime;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** 키오스크·모바일 일반 검색창의 검색어와 결과 건수 기록. */
@Entity
@Table(name = "search_query_log")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class SearchQueryLog {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false)
    private LocalDateTime createdAt;

    @Column(length = 64)
    private String sessionId;

    @Column(nullable = false, length = 150)
    private String query;

    @Column(nullable = false, length = 150)
    private String normalizedQuery;

    @Column(nullable = false)
    private Integer resultCount;

    @Builder.Default
    @Column(nullable = false)
    private Boolean fallbackUsed = false;

    @Builder.Default
    @Column(nullable = false, length = 32)
    private String source = "kiosk";

    @Builder.Default
    @Column(nullable = false)
    private Boolean resolved = false;
}
