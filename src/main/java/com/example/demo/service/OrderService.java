package com.example.demo.service;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.server.ResponseStatusException;

import com.example.demo.entity.Order;
import com.example.demo.entity.OrderItem;
import com.example.demo.repository.CombinationRepository;
import com.example.demo.repository.OrderRepository;
import com.example.demo.repository.ProductRepository;
import com.example.demo.repository.ErpOrderOutboxRepository;
import com.example.demo.entity.ErpOrderOutbox;
import com.example.demo.event.OrderCreatedEvent;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@Service
@Slf4j
@RequiredArgsConstructor
public class OrderService {

    private final OrderRepository orderRepository;
    private final ProductRepository productRepository;
    private final CombinationRepository combinationRepository;
    private final JdbcTemplate jdbcTemplate;
    private final ErpOrderOutboxRepository erpOrderOutboxRepository;
    private final ApplicationEventPublisher eventPublisher;
    private final CustomerStampService customerStampService;

    public List<Order> getAllOrders() {
        // DB의 기본 반환 순서는 보장되지 않는다. 동시 주문도 안정적으로 보이도록 ID를 보조 정렬로 둔다.
        return orderRepository.findAllByOrderByTimestampDescIdDesc();
    }

    @Transactional
    public Order createOrder(Order order, String requestId) {
        resetServerOwnedFields(order);
        if (requestId != null && !requestId.isBlank()) {
            String normalizedRequestId = requestId.trim();
            if (normalizedRequestId.length() > 64) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Idempotency-Key is too long");
            }
            // The transaction-scoped lock closes the concurrent duplicate-request race.
            jdbcTemplate.queryForObject("select pg_advisory_xact_lock(hashtextextended(?, 0))",
                    Object.class, normalizedRequestId);
            Optional<Order> existing = orderRepository.findByRequestId(normalizedRequestId);
            if (existing.isPresent()) {
                return existing.get();
            }
            order.setRequestId(normalizedRequestId);
        }
        order.setTimestamp(LocalDateTime.now());

        // Populate erpCode for each item
        for (OrderItem item : order.getItems()) {
            if (item.getErpCode() == null) {
                // Try to find product by name to get erpCode
                // Note: This is a fallback. Ideally the frontend should send erpCode or
                // productId.
                productRepository.findByName(item.getName()).stream().findFirst()
                        .ifPresent(p -> item.setErpCode(p.getErpCode()));
            }
        }
        priceOrder(order);
        customerStampService.award(order);

        Order savedOrder = orderRepository.save(order);
        orderRepository.flush();
        // ERP 전송은 접수 시점이 아니라 관리자가 '처리 완료'로 바꿀 때 예약한다.
        // updateOrderStatus() 참고.

        // 커밋된 뒤에만 관리자 화면으로 나가야 하므로 리스너 쪽에서 AFTER_COMMIT 으로 받는다.
        // 멱등 재요청으로 기존 주문을 돌려준 경우에는 여기까지 오지 않아 중복 알림이 없다.
        eventPublisher.publishEvent(new OrderCreatedEvent(savedOrder.getId(), savedOrder.getCustomerName()));

        return savedOrder;
    }

    /**
     * 손님 화면에서 온 본문 중 서버가 정하는 값은 버린다.
     *
     * 주문 접수는 인증 없이 열린 API 다. id 가 들어오면 save() 가 기존 주문을 덮어쓰고(merge),
     * 상태를 'completed' 로 보내면 처리 완료 전환이 일어나지 않아 ERP 전송이 예약되지 않는다.
     * chargedPrice 는 ERP 전송 결과로만 채워져야 한다.
     */
    private void resetServerOwnedFields(Order order) {
        if (order.getItems() == null || order.getItems().isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "주문 품목이 없습니다.");
        }
        order.setId(null);
        order.setStampCount(null);
        order.setStampRewardEarned(false);
        order.setStampRewardRedeemed(false);
        order.setStatus("pending");
        order.setPaymentStatus("UNPAID");
        order.setPaymentMethod(null);
        order.setPaidAmount(null);
        order.setCardApprovalNo(null);
        order.setCardApprovalDate(null);
        order.setCardIssuerName(null);
        order.setCardMaskedNo(null);
        order.setCardInstallment(null);
        order.setCardTid(null);
        order.setCardTranSeq(null);
        order.setPaidAt(null);
        order.setPaymentCancelledAt(null);
        for (OrderItem item : order.getItems()) {
            if (item.getQuantity() != null && item.getQuantity() < 1) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "수량은 1개 이상이어야 합니다.");
            }
            item.setId(null);
            item.setChargedPrice(null);
        }
    }

    /**
     * 주문 금액을 서버에서 다시 계산한다.
     *
     * 손님 화면에는 단가를 내려주지 않으므로 요청 본문의 금액은 신뢰할 수 없다(비어 있거나 조작됐을 수 있다).
     * 품목의 ERP 코드로 판매가를 직접 찾아 채운다. 복합옵션 상품은 규격마다 코드가 달라
     * 조합(Combination)을 먼저 보고, 없으면 상품 단위 코드로 찾는다.
     *
     * 단가는 거래처와 상관없이 모든 주문이 A단가({@link ErpPriceTier#price})다. 손님 화면에 보이는 가격과
     * 같은 규칙이라, 화면에서 본 금액이 그대로 청구된다. ERP 전송 때의 최종 확정은 그대로다.
     */
    private void priceOrder(Order order) {
        long total = 0;
        for (OrderItem item : order.getItems()) {
            int unitPrice = resolveUnitPrice(item);
            item.setFinalPrice(unitPrice);
            total += (long) unitPrice * (item.getQuantity() != null ? item.getQuantity() : 1);
        }
        order.setTotalAmount((int) total);
    }

    private int resolveUnitPrice(OrderItem item) {
        String erpCode = item.getErpCode();
        if (erpCode != null && !erpCode.isBlank()) {
            Integer comboPrice = combinationRepository.findFirstByErpCodeAndDeletedFalse(erpCode)
                    .map(c -> ErpPriceTier.price(c.getPriceA(), c.getPriceC()))
                    .orElse(null);
            if (comboPrice != null) {
                return comboPrice;
            }
            Integer productPrice = productRepository.findByErpCode(erpCode)
                    .map(p -> ErpPriceTier.price(p.getPriceA(), p.getPriceC()))
                    .orElse(null);
            if (productPrice != null) {
                return productPrice;
            }
        }
        // 코드로 못 찾은 품목은 0 으로 둔다. ERP 전송이 성공하면 실청구가로 덮어써진다.
        return 0;
    }

    /**
     * 주문 상태를 바꾼다.
     *
     * '처리 완료'로 넘어가는 순간에만 ERP 전송을 예약한다(아웃박스에 한 행). 실제 전송은
     * ErpOrderOutboxWorker 가 맡으므로 ERP 가 잠시 죽어 있어도 재시도로 살아난다.
     * 아웃박스 PK 가 주문 ID 라 완료 → 대기 → 완료 로 오가도 행은 하나뿐이고,
     * sendOrderToErp() 도 KIOSK_ORDER_RECEIPT 로 이미 보낸 주문을 건너뛰어 중복 전표가 생기지 않는다.
     */
    @Transactional
    public Optional<Order> updateOrderStatus(Long id, String status) {
        return orderRepository.findById(id)
                .map(order -> {
                    String next = status.replace("\"", "");
                    boolean becameCompleted = "completed".equals(next) && !"completed".equals(order.getStatus());
                    order.setStatus(next);
                    Order saved = orderRepository.save(order);
                    if (becameCompleted && !erpOrderOutboxRepository.existsById(id)) {
                        erpOrderOutboxRepository.save(new ErpOrderOutbox(id));
                    }
                    return saved;
                });
    }

    /** 상품을 실제로 건넨 뒤 관리자가 누른다. 중복 클릭은 한 번만 지급 처리한다. */
    @Transactional
    public Optional<Order> redeemStampReward(Long id) {
        jdbcTemplate.update("""
                UPDATE orders SET stamp_reward_redeemed = true
                WHERE id = ? AND stamp_reward_earned = true AND stamp_reward_redeemed = false
                  AND status <> 'cancelled'
                """, id);
        return orderRepository.findById(id);
    }

    @Transactional
    public boolean deleteOrder(Long id) {
        return orderRepository.findById(id)
                .map(order -> {
                    orderRepository.delete(order);
                    return true;
                })
                .orElse(false);
    }

    public record CardPaymentRequest(
            Integer paidAmount,
            String approvalNo,
            String approvalDate,
            String issuerName,
            String maskedCardNo,
            String installment,
            String tid,
            String tranSeq,
            Boolean completeOrder
    ) {}

    public record CardPaymentCancelRequest(
            String approvalNo,
            String approvalDate,
            String tranSeq
    ) {}

    /**
     * 관리자 주문내역관리에서 이지체크 단말기 카드 승인이 완료된 주문을 기록한다.
     * completeOrder 가 true 이면 주문 상태도 함께 completed 로 전환해 ERP 전송을 예약한다.
     */
    @Transactional
    public Optional<Order> recordCardPayment(Long id, CardPaymentRequest req) {
        return orderRepository.findById(id)
                .map(order -> {
                    if ("cancelled".equals(order.getStatus())) {
                        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "취소된 주문에는 결제할 수 없습니다.");
                    }
                    if ("PAID".equals(order.getPaymentStatus())) {
                        throw new ResponseStatusException(HttpStatus.CONFLICT, "이미 카드 결제가 완료된 주문입니다.");
                    }
                    if (req == null || req.approvalNo() == null || req.approvalNo().isBlank()) {
                        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "카드 승인번호가 필요합니다.");
                    }
                    int amount = req.paidAmount() != null ? req.paidAmount()
                            : (order.getTotalAmount() != null ? order.getTotalAmount() : 0);
                    if (amount <= 0) {
                        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "결제 금액이 0원 이하입니다.");
                    }

                    order.setPaymentStatus("PAID");
                    order.setPaymentMethod("CARD");
                    order.setPaidAmount(amount);
                    order.setCardApprovalNo(req.approvalNo().trim());
                    order.setCardApprovalDate(trimToNull(req.approvalDate()));
                    order.setCardIssuerName(trimToNull(req.issuerName()));
                    order.setCardMaskedNo(trimToNull(req.maskedCardNo()));
                    order.setCardInstallment(trimToNull(req.installment()));
                    order.setCardTid(trimToNull(req.tid()));
                    order.setCardTranSeq(trimToNull(req.tranSeq()));
                    order.setPaidAt(LocalDateTime.now());
                    order.setPaymentCancelledAt(null);

                    boolean becameCompleted = Boolean.TRUE.equals(req.completeOrder())
                            && !"completed".equals(order.getStatus());
                    if (becameCompleted) {
                        order.setStatus("completed");
                    }

                    Order saved = orderRepository.save(order);
                    if (becameCompleted && !erpOrderOutboxRepository.existsById(id)) {
                        erpOrderOutboxRepository.save(new ErpOrderOutbox(id));
                    }
                    return saved;
                });
    }

    /**
     * 이지체크 단말기에서 카드 결제 취소가 완료된 뒤 주문의 결제 상태를 CANCELLED 로 갱신한다.
     */
    @Transactional
    public Optional<Order> cancelCardPayment(Long id, CardPaymentCancelRequest req) {
        return orderRepository.findById(id)
                .map(order -> {
                    if (!"PAID".equals(order.getPaymentStatus())) {
                        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "결제 완료 상태의 주문만 취소할 수 있습니다.");
                    }
                    order.setPaymentStatus("CANCELLED");
                    order.setPaymentCancelledAt(LocalDateTime.now());
                    if (req != null && req.tranSeq() != null && !req.tranSeq().isBlank()) {
                        order.setCardTranSeq(req.tranSeq().trim());
                    }
                    return orderRepository.save(order);
                });
    }

    private static String trimToNull(String value) {
        if (value == null) return null;
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
