package com.example.demo.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;

class ErpVoucherLockTest {

    @Test
    void 채번은_앱잠금을_잡고_IL과_JUNPO_최댓값에_2를_더한다() {
        JdbcTemplate erp = mock(JdbcTemplate.class);
        when(erp.queryForObject(contains("sp_getapplock"), eq(Integer.class), eq("kiosk-dno-IL26")))
                .thenReturn(0);
        when(erp.queryForObject(contains("JUNPO"), eq(Integer.class), eq("26.12.26"), eq("26.12.26")))
                .thenReturn(45);

        int dNo = ErpVoucherLock.nextVoucherNo(erp, "IL26", "26.12.26");

        assertEquals(47, dNo);
        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
        verify(erp).queryForObject(sqlCaptor.capture(), eq(Integer.class), eq("26.12.26"), eq("26.12.26"));
        String sql = sqlCaptor.getValue();
        assertTrue(sql.contains("FROM IL26 WHERE dDATE = ?"));
        assertTrue(sql.contains("FROM JUNPO WHERE LTRIM(RTRIM(dDATE)) = ?"));
    }

    @Test
    void 미리보기_채번도_JUNPO를_포함해_계산한다() {
        JdbcTemplate erp = mock(JdbcTemplate.class);
        when(erp.queryForObject(contains("JUNPO"), eq(Integer.class), eq("26.12.26"), eq("26.12.26")))
                .thenReturn(45);

        assertEquals(47, ErpVoucherLock.previewNextVoucherNo(erp, "IL26", "26.12.26"));
    }

    @Test
    void 앱잠금_실패시_예외를_던진다() {
        JdbcTemplate erp = mock(JdbcTemplate.class);
        when(erp.queryForObject(anyString(), eq(Integer.class), eq("kiosk-dno-IL26"))).thenReturn(-1);

        assertThrows(IllegalStateException.class, () -> ErpVoucherLock.nextVoucherNo(erp, "IL26", "26.12.26"));
    }

    @Test
    void 자기검증은_IL타전표와_JUNPO잠금을_함께_확인한다() {
        JdbcTemplate erp = mock(JdbcTemplate.class);
        when(erp.queryForObject(contains("JUNPO"), eq(Integer.class),
                eq("26.12.26"), eq(45), eq("KIOSK-1572"), eq("26.12.26"), eq(45)))
                .thenReturn(0, 1);

        assertFalse(ErpVoucherLock.hasVoucherConflict(erp, "IL26", "26.12.26", 45, "KIOSK-1572"));
        assertTrue(ErpVoucherLock.hasVoucherConflict(erp, "IL26", "26.12.26", 45, "KIOSK-1572"));
    }
}
