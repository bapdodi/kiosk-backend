package com.example.demo.repository;

import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;

import com.example.demo.entity.FaxMessage;

public interface FaxMessageRepository extends JpaRepository<FaxMessage, Long> {

    Optional<FaxMessage> findByFilename(String filename);

    List<FaxMessage> findAllByOrderByReceivedAtDescIdDesc();
}
