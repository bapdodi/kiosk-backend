package com.example.demo.repository;

import java.util.Collection;
import java.util.List;

import org.springframework.data.jpa.repository.JpaRepository;

import com.example.demo.entity.ItemSupplier;

public interface ItemSupplierRepository extends JpaRepository<ItemSupplier, ItemSupplier.Key> {
    List<ItemSupplier> findByVendorCodeAndItemCodeIn(Integer vendorCode, Collection<Integer> itemCodes);

    void deleteByVendorCodeAndItemCodeIn(Integer vendorCode, Collection<Integer> itemCodes);
}
