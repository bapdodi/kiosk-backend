package com.example.demo.entity;

import java.time.LocalDateTime;
import java.util.List;

import jakarta.persistence.CascadeType;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.OneToMany;
import jakarta.persistence.Table;
import jakarta.persistence.Column;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

@Entity
@Table(name = "orders")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class Order {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "request_id", unique = true, length = 64)
    private String requestId;

    // 주문 당시 도장 결과. 재요청/조회 시에도 동일하게 반환한다.
    private Integer stampCount;

    @Column(nullable = false)
    private boolean stampRewardEarned;

    @Column(nullable = false)
    private boolean stampRewardRedeemed;

    private String customerName;

    private String erpCustomerCode;

    // 관리자 화면은 주문 전체를 품목까지 주기적으로 받아 간다. 묶어 읽지 않으면 주문 수만큼 쿼리가 나간다.
    @OneToMany(cascade = CascadeType.ALL, orphanRemoval = true)
    @JoinColumn(name = "order_id")
    @org.hibernate.annotations.BatchSize(size = 500)
    private List<OrderItem> items;

    private Integer totalAmount;

    private LocalDateTime timestamp;

    private String status; // pending, completed, cancelled

    // 카드 선결제 정보 (관리자 주문내역관리에서 이지체크 단말기 승인 시 기록)
    @Column(nullable = false, length = 20)
    @Builder.Default
    private String paymentStatus = "UNPAID"; // UNPAID, PAID, CANCELLED

    @Column(length = 20)
    private String paymentMethod; // CARD

    private Integer paidAmount;

    @Column(length = 32)
    private String cardApprovalNo;

    @Column(length = 32)
    private String cardApprovalDate;

    @Column(length = 64)
    private String cardIssuerName;

    @Column(length = 32)
    private String cardMaskedNo;

    @Column(length = 8)
    private String cardInstallment;

    @Column(length = 32)
    private String cardTid;

    @Column(length = 64)
    private String cardTranSeq;

    private LocalDateTime paidAt;

    private LocalDateTime paymentCancelledAt;
}
