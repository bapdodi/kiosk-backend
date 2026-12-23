package com.example.demo.entity;

import java.io.Serializable;
import java.time.LocalDateTime;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.IdClass;
import jakarta.persistence.Table;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** ERP 품목(itemCode)을 사람이 구매처(vendorCode, GURAE.CODE)에 묶어 둔 것. 한 품목을 여러 구매처에 묶을 수 있다. */
@Entity
@Table(name = "item_supplier")
@IdClass(ItemSupplier.Key.class)
@Getter
@Setter
@NoArgsConstructor
public class ItemSupplier {

    @Id
    private Integer itemCode;

    @Id
    private Integer vendorCode;

    /** true 면 지정이 아니라 반대로, 매입 이력이 있어도 이 구매처에서 뺀 것이다. */
    private boolean excluded;

    private LocalDateTime updatedAt;

    @Getter
    @Setter
    @NoArgsConstructor
    @EqualsAndHashCode
    public static class Key implements Serializable {
        private Integer itemCode;
        private Integer vendorCode;
    }
}
