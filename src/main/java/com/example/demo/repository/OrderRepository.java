package com.example.demo.repository;

import org.springframework.data.jpa.repository.JpaRepository;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import com.example.demo.entity.Order;

public interface OrderRepository extends JpaRepository<Order, Long> {
    List<Order> findAllByOrderByTimestampDescIdDesc();

    List<Order> findByTimestampGreaterThanEqualAndTimestampLessThanOrderByTimestampDescIdDesc(
            LocalDateTime from, LocalDateTime to);

    List<Order> findByTimestampGreaterThanEqualOrderByTimestampDescIdDesc(LocalDateTime from);

    List<Order> findByTimestampLessThanOrderByTimestampDescIdDesc(LocalDateTime to);

    Optional<Order> findByRequestId(String requestId);
}
