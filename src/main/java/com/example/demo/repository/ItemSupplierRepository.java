package com.example.demo.repository;

import org.springframework.data.jpa.repository.JpaRepository;

import com.example.demo.entity.ItemSupplier;

public interface ItemSupplierRepository extends JpaRepository<ItemSupplier, Integer> {
}
