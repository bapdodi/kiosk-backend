package com.example.demo.service;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.example.demo.entity.ItemSupplier;
import com.example.demo.repository.ItemSupplierRepository;

/** 매입 전표가 없는 품목의 구매처를 수동으로 지정한다. 저장은 키오스크 DB 에만 하고 ERP 는 읽기만 한다. */
@Service
public class ItemSupplierService {

    static final int MAX_ITEMS = 6000;

    private final ItemSupplierRepository repository;
    private final JdbcTemplate erp;

    public ItemSupplierService(ItemSupplierRepository repository, @Qualifier("erpJdbcTemplate") JdbcTemplate erp) {
        this.repository = repository;
        this.erp = erp;
    }

    /** stockSuppliers() 와 같은 모양(vendorCode, vendorName, itemCode, price, purchased)의 수동 지정 행. */
    public List<Map<String, Object>> rows() {
        List<ItemSupplier> all = repository.findAll();
        if (all.isEmpty()) return List.of();
        Map<Integer, String> names = vendorNames(all.stream().map(ItemSupplier::getVendorCode).distinct().toList());
        List<Map<String, Object>> rows = new ArrayList<>();
        for (ItemSupplier a : all) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("vendorCode", a.getVendorCode());
            row.put("vendorName", names.getOrDefault(a.getVendorCode(), String.valueOf(a.getVendorCode())));
            row.put("itemCode", a.getItemCode());
            row.put("price", null);
            row.put("purchased", null);
            rows.add(row);
        }
        return rows;
    }

    /** 품목들을 구매처에 넣거나(assigned=true) 뺀다. 이미 그 상태인 품목은 그대로 둔다. 처리한 품목 수를 돌려준다. */
    @Transactional
    public int assign(Integer vendorCode, List<Integer> itemCodes, boolean assigned) {
        if (vendorCode == null) throw new IllegalArgumentException("구매처를 선택해 주세요.");
        if (itemCodes == null || itemCodes.isEmpty()) throw new IllegalArgumentException("품목을 선택해 주세요.");
        if (itemCodes.size() > MAX_ITEMS) throw new IllegalArgumentException("한 번에 " + MAX_ITEMS + "개까지 지정할 수 있습니다.");
        List<Integer> codes = itemCodes.stream().filter(c -> c != null && c >= 100).distinct().toList();
        if (codes.isEmpty()) throw new IllegalArgumentException("올바른 품목이 없습니다.");
        if (!assigned) {
            repository.deleteByVendorCodeAndItemCodeIn(vendorCode, codes);
            return codes.size();
        }
        if (vendorNames(List.of(vendorCode)).isEmpty()) throw new IllegalArgumentException("없는 구매처입니다: " + vendorCode);
        java.util.Set<Integer> existing = new java.util.HashSet<>();
        repository.findByVendorCodeAndItemCodeIn(vendorCode, codes).forEach(a -> existing.add(a.getItemCode()));
        LocalDateTime now = LocalDateTime.now();
        List<ItemSupplier> added = new ArrayList<>();
        for (Integer code : codes) {
            if (existing.contains(code)) continue;
            ItemSupplier a = new ItemSupplier();
            a.setItemCode(code);
            a.setVendorCode(vendorCode);
            a.setUpdatedAt(now);
            added.add(a);
        }
        repository.saveAll(added);
        return codes.size();
    }

    private Map<Integer, String> vendorNames(List<Integer> codes) {
        Map<Integer, String> names = new LinkedHashMap<>();
        String in = String.join(",", codes.stream().map(c -> "?").toList());
        erp.query("SELECT CODE, LTRIM(RTRIM(NAME)) AS NAME FROM GURAE WHERE CODE IN (" + in + ")",
                rs -> { names.put(rs.getInt("CODE"), rs.getString("NAME")); }, codes.toArray());
        return names;
    }
}
