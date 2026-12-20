package com.example.demo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;

import com.example.demo.repository.ItemSupplierRepository;
import com.example.demo.service.ItemSupplierService;

class ItemSupplierServiceTest {

    private final ItemSupplierRepository repository = mock(ItemSupplierRepository.class);
    private final JdbcTemplate erp = mock(JdbcTemplate.class); // GURAE 조회는 아무 행도 안 준다 = 없는 구매처
    private final ItemSupplierService service = new ItemSupplierService(repository, erp);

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
}
