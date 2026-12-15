package com.example.demo.entity;

import java.time.LocalDateTime;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** 매입 이력이 없는 ERP 품목(itemCode)을 사람이 구매처(vendorCode, GURAE.CODE)에 묶어 둔 것. */
@Entity
@Table(name = "item_supplier")
@Getter
@Setter
@NoArgsConstructor
public class ItemSupplier {

    @Id
    private Integer itemCode;

    private Integer vendorCode;
    private LocalDateTime updatedAt;
}
