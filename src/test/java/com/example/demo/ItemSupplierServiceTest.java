package com.example.demo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;

import com.example.demo.entity.ItemSupplier;
import com.example.demo.repository.ItemSupplierRepository;
import com.example.demo.service.ErpReceivingService;
import com.example.demo.service.ItemSupplierService;

class ItemSupplierServiceTest {

    private final ItemSupplierRepository repository = mock(ItemSupplierRepository.class);
    private final JdbcTemplate erp = mock(JdbcTemplate.class); // GURAE 조회는 아무 행도 안 준다 = 없는 구매처
    private final ErpReceivingService receiving = mock(ErpReceivingService.class);
    private final ItemSupplierService service = new ItemSupplierService(repository, erp, receiving);

    @Test
    void rejectsUnknownVendorWithoutSaving() {
        assertThrows(IllegalArgumentException.class, () -> service.assign(999, List.of(100), true));
        verify(repository, never()).saveAll(any());
        verify(erp).query(anyString(), any(RowCallbackHandler.class), any(Object[].class));
    }

    @Test
    void rejectsMissingVendorEmptyAndNonItemCodes() {
        assertThrows(IllegalArgumentException.class, () -> service.assign(null, List.of(100), true));
        assertThrows(IllegalArgumentException.class, () -> service.assign(1, List.of(), true));
        assertThrows(IllegalArgumentException.class, () -> service.assign(1, List.of(5), true));
    }

    @Test
    void removeOnlyDeletesThatVendorsRows() {
        assertEquals(2, service.assign(7, List.of(100, 100, 200), false));
        verify(repository).deleteByVendorCodeAndItemCodeIn(7, List.of(100, 200));
    }

    @Test
    void removingPurchasedItemRecordsExclusionInsteadOfDeleting() {
        when(receiving.stockSuppliers()).thenReturn(List.of(purchase(7, 100), purchase(8, 200)));
        service.assign(7, List.of(100, 200), false);
        verify(repository).deleteByVendorCodeAndItemCodeIn(7, List.of(200)); // 200 은 다른 구매처의 매입 이력뿐이다
        verify(repository).saveAll(argThat((Iterable<ItemSupplier> rows) -> {
            ItemSupplier only = rows.iterator().next();
            return only.isExcluded() && only.getItemCode() == 100 && only.getVendorCode() == 7;
        }));
    }

    @Test
    void rowsHideExcludedPurchaseForThatVendorOnly() {
        ItemSupplier excluded = new ItemSupplier();
        excluded.setVendorCode(7);
        excluded.setItemCode(100);
        excluded.setExcluded(true);
        when(repository.findAll()).thenReturn(List.of(excluded));
        when(receiving.stockSuppliers()).thenReturn(List.of(purchase(7, 100), purchase(8, 100), purchase(7, 200)));
        assertEquals(List.of(purchase(8, 100), purchase(7, 200)), service.rows());
    }

    private static Map<String, Object> purchase(int vendor, int item) {
        return Map.of("vendorCode", vendor, "itemCode", item, "purchased", "2026-12-01");
    }
}
