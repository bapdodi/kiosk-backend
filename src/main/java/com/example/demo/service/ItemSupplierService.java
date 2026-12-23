package com.example.demo.service;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.example.demo.entity.ItemSupplier;
import com.example.demo.repository.ItemSupplierRepository;

/** 품목의 구매처를 수동으로 지정하거나, 매입 이력으로 연결된 구매처에서 뺀다. 저장은 키오스크 DB 에만 하고 ERP 는 읽기만 한다. */
@Service
public class ItemSupplierService {

    static final int MAX_ITEMS = 6000;

    private final ItemSupplierRepository repository;
    private final JdbcTemplate erp;
    private final ErpReceivingService receiving;

    public ItemSupplierService(ItemSupplierRepository repository, @Qualifier("erpJdbcTemplate") JdbcTemplate erp,
            ErpReceivingService receiving) {
        this.repository = repository;
        this.erp = erp;
        this.receiving = receiving;
    }

    /** 매입 이력(뺀 것 제외) 뒤에 같은 모양(vendorCode, vendorName, itemCode, price, purchased)의 수동 지정 행을 붙인다. */
    public List<Map<String, Object>> rows() {
        List<ItemSupplier> all = repository.findAll();
        Set<List<Integer>> excluded = new HashSet<>();
        for (ItemSupplier a : all) if (a.isExcluded()) excluded.add(List.of(a.getVendorCode(), a.getItemCode()));
        List<Map<String, Object>> rows = new ArrayList<>(receiving.stockSuppliers());
        rows.removeIf(row -> excluded.contains(List.of(code(row, "vendorCode"), code(row, "itemCode"))));
        List<ItemSupplier> manual = all.stream().filter(a -> !a.isExcluded()).toList();
        if (manual.isEmpty()) return rows;
        Map<Integer, String> names = vendorNames(manual.stream().map(ItemSupplier::getVendorCode).distinct().toList());
        for (ItemSupplier a : manual) {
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

    /**
     * 품목들을 구매처에 넣거나(assigned=true) 뺀다. 이미 그 상태인 품목은 그대로 둔다. 처리한 품목 수를 돌려준다.
     * 뺄 때 매입 이력이 있으면 뺀 기록을 남기고, 없으면 지정만 지운다(나중에 실제로 매입하면 다시 보이도록).
     */
    @Transactional
    public int assign(Integer vendorCode, List<Integer> itemCodes, boolean assigned) {
        if (vendorCode == null) throw new IllegalArgumentException("구매처를 선택해 주세요.");
        if (itemCodes == null || itemCodes.isEmpty()) throw new IllegalArgumentException("품목을 선택해 주세요.");
        if (itemCodes.size() > MAX_ITEMS) throw new IllegalArgumentException("한 번에 " + MAX_ITEMS + "개까지 지정할 수 있습니다.");
        List<Integer> codes = itemCodes.stream().filter(c -> c != null && c >= 100).distinct().toList();
        if (codes.isEmpty()) throw new IllegalArgumentException("올바른 품목이 없습니다.");
        if (!assigned) {
            Set<Integer> bought = new HashSet<>();
            for (Map<String, Object> row : receiving.stockSuppliers()) {
                if (vendorCode.equals(code(row, "vendorCode"))) bought.add(code(row, "itemCode"));
            }
            List<Integer> manualOnly = codes.stream().filter(c -> !bought.contains(c)).toList();
            if (!manualOnly.isEmpty()) repository.deleteByVendorCodeAndItemCodeIn(vendorCode, manualOnly);
            save(vendorCode, codes.stream().filter(bought::contains).toList(), true);
            return codes.size();
        }
        if (vendorNames(List.of(vendorCode)).isEmpty()) throw new IllegalArgumentException("없는 구매처입니다: " + vendorCode);
        save(vendorCode, codes, false);
        return codes.size();
    }

    private void save(Integer vendorCode, List<Integer> codes, boolean excluded) {
        if (codes.isEmpty()) return;
        Map<Integer, ItemSupplier> existing = new HashMap<>();
        repository.findByVendorCodeAndItemCodeIn(vendorCode, codes).forEach(a -> existing.put(a.getItemCode(), a));
        LocalDateTime now = LocalDateTime.now();
        List<ItemSupplier> changed = new ArrayList<>();
        for (Integer code : codes) {
            ItemSupplier a = existing.get(code);
            if (a != null && a.isExcluded() == excluded) continue;
            if (a == null) {
                a = new ItemSupplier();
                a.setItemCode(code);
                a.setVendorCode(vendorCode);
            }
            a.setExcluded(excluded);
            a.setUpdatedAt(now);
            changed.add(a);
        }
        repository.saveAll(changed);
    }

    private static Integer code(Map<String, Object> row, String key) {
        return ((Number) row.get(key)).intValue();
    }

    private Map<Integer, String> vendorNames(List<Integer> codes) {
        Map<Integer, String> names = new LinkedHashMap<>();
        String in = String.join(",", codes.stream().map(c -> "?").toList());
        erp.query("SELECT CODE, LTRIM(RTRIM(NAME)) AS NAME FROM GURAE WHERE CODE IN (" + in + ")",
                rs -> { names.put(rs.getInt("CODE"), rs.getString("NAME")); }, codes.toArray());
        return names;
    }
}
