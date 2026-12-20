package com.example.demo.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.server.ResponseStatusException;

import com.example.demo.entity.ErpOrderOutbox;
import com.example.demo.entity.Order;
import com.example.demo.entity.OrderItem;
import com.example.demo.repository.CombinationRepository;
import com.example.demo.repository.ErpOrderOutboxRepository;
import com.example.demo.repository.OrderRepository;
import com.example.demo.repository.ProductRepository;

@ExtendWith(MockitoExtension.class)
class OrderServiceCardPaymentTest {

    @Mock
    private OrderRepository orderRepository;
    @Mock
    private ProductRepository productRepository;
    @Mock
    private CombinationRepository combinationRepository;
    @Mock
    private JdbcTemplate jdbcTemplate;
    @Mock
    private ErpOrderOutboxRepository erpOrderOutboxRepository;
    @Mock
    private ApplicationEventPublisher eventPublisher;
    @Mock
    private CustomerStampService customerStampService;

    private OrderService orderService;

    @BeforeEach
    void setUp() {
        orderService = new OrderService(
                orderRepository,
                productRepository,
                combinationRepository,
                jdbcTemplate,
                erpOrderOutboxRepository,
                eventPublisher,
                customerStampService
        );
    }

    @Test
    void createOrderResetsPaymentFieldsFromUntrustedClient() {
        Order incoming = Order.builder()
                .customerName("비회원")
                .paymentStatus("PAID")
                .cardApprovalNo("99999999")
                .paidAmount(100)
                .items(List.of(OrderItem.builder().name("장갑").quantity(1).build()))
                .build();

        when(orderRepository.save(any(Order.class))).thenAnswer(inv -> inv.getArgument(0));

        Order saved = orderService.createOrder(incoming, null);

        assertEquals("UNPAID", saved.getPaymentStatus());
        assertNull(saved.getCardApprovalNo());
        assertNull(saved.getPaidAmount());
    }

    @Test
    void recordCardPaymentMarksPaidAndQueuesErpOutboxWhenCompleted() {
        Order existing = Order.builder()
                .id(10L)
                .customerName("홍길동")
                .status("pending")
                .paymentStatus("UNPAID")
                .totalAmount(33000)
                .build();

        when(orderRepository.findById(10L)).thenReturn(Optional.of(existing));
        when(orderRepository.save(any(Order.class))).thenAnswer(inv -> inv.getArgument(0));
        when(erpOrderOutboxRepository.existsById(10L)).thenReturn(false);

        Order updated = orderService.recordCardPayment(10L, new OrderService.CardPaymentRequest(
                33000, "12345678", "261220150000", "신한카드", "4518-****-****-1111",
                "00", "TID01", "SEQ01", true
        )).orElseThrow();

        assertEquals("PAID", updated.getPaymentStatus());
        assertEquals("CARD", updated.getPaymentMethod());
        assertEquals("12345678", updated.getCardApprovalNo());
        assertEquals("completed", updated.getStatus());
        assertNotNull(updated.getPaidAt());
        verify(erpOrderOutboxRepository).save(any(ErpOrderOutbox.class));
    }

    @Test
    void recordCardPaymentRejectsAlreadyPaidAndCancelTransitionsPaidToCancelled() {
        Order paid = Order.builder()
                .id(11L)
                .status("completed")
                .paymentStatus("PAID")
                .totalAmount(15000)
                .cardApprovalNo("11112222")
                .build();

        when(orderRepository.findById(11L)).thenReturn(Optional.of(paid));
        when(orderRepository.save(any(Order.class))).thenAnswer(inv -> inv.getArgument(0));

        assertThrows(ResponseStatusException.class, () ->
                orderService.recordCardPayment(11L, new OrderService.CardPaymentRequest(
                        15000, "33334444", null, null, null, null, null, null, false
                ))
        );

        Order cancelled = orderService.cancelCardPayment(11L, new OrderService.CardPaymentCancelRequest(
                "11112222", "261220151000", "SEQ-CANCEL"
        )).orElseThrow();

        assertEquals("CANCELLED", cancelled.getPaymentStatus());
        assertEquals("SEQ-CANCEL", cancelled.getCardTranSeq());
        assertNotNull(cancelled.getPaymentCancelledAt());
    }
}
