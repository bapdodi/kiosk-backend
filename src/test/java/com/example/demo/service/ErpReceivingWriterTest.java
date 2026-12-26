package com.example.demo.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;

class ErpReceivingWriterTest {

    private JdbcTemplate erp;
    private ErpReceivingWriter writer;

    @BeforeEach
    void setUp() {
        erp = mock(JdbcTemplate.class);
        writer = new ErpReceivingWriter(erp);
        ReflectionTestUtils.setField(writer, "stockMode", "NONE");
    }

    @Test
    void 발주전표_삭제는_BALJU삭제와_ILHIS백업_후_원장행삭제를_수행한다() {
        when(erp.queryForList(anyString(), eq(13), eq("26.12.26"), eq(40), eq(792)))
                .thenReturn(List.of(
                        Map.of("AUTOKEY", 101L, "ITEMCODE", 3036, "EA", 1, "GUM", new BigDecimal("4917.00")),
                        Map.of("AUTOKEY", 102L, "ITEMCODE", 5062, "EA", 2, "GUM", new BigDecimal("24000.00"))));
        when(erp.update(anyString(), any(Object[].class))).thenReturn(1);

        int deleted = writer.deleteErpVoucher("IL26", "26.12.26", 40, 792, 13, 2, new BigDecimal("28917"), "admin");

        assertEquals(2, deleted);
        verify(erp).update("DELETE FROM BALJU WHERE AUTOKEYJ = ?", 101L);
        verify(erp).update("DELETE FROM BALJU WHERE AUTOKEYJ = ?", 102L);
        ArgumentCaptor<String> historyCaptor = ArgumentCaptor.forClass(String.class);
        verify(erp).update(contains("INSERT INTO ILHIS"), historyCaptor.capture(), eq(101L));
        verify(erp).update(contains("INSERT INTO ILHIS"), historyCaptor.capture(), eq(102L));
        assertTrue(historyCaptor.getAllValues().stream().allMatch(h -> h.contains("명세입력삭제 (발주) (웹 관리자) admin")));
        verify(erp).update("DELETE FROM IL26 WHERE AUTOKEY = ?", 101L);
        verify(erp).update("DELETE FROM IL26 WHERE AUTOKEY = ?", 102L);
    }

    @Test
    void 매입전표에_지급내역이_연결돼_있으면_삭제를_거부한다() {
        when(erp.queryForList(anyString(), eq(4), eq("26.12.26"), eq(12), eq(930)))
                .thenReturn(List.of(Map.of("AUTOKEY", 201L, "ITEMCODE", 375, "EA", 5, "GUM", new BigDecimal("18000"))));
        when(erp.queryForObject(contains("KIND = 6"), eq(Integer.class), eq("26.12.26"), eq(12), eq(930)))
                .thenReturn(1);

        IllegalStateException e = assertThrows(IllegalStateException.class, () ->
                writer.deleteErpVoucher("IL26", "26.12.26", 12, 930, 4, 1, new BigDecimal("18000"), "admin"));
        assertTrue(e.getMessage().contains("지급 내역"));
        verify(erp, never()).update(contains("DELETE FROM IL26"), any(Object[].class));
    }

    @Test
    void 줄수나_금액이_바뀌었으면_삭제를_거부한다() {
        when(erp.queryForList(anyString(), eq(13), eq("26.12.26"), eq(40), eq(792)))
                .thenReturn(List.of(Map.of("AUTOKEY", 101L, "ITEMCODE", 3036, "EA", 1, "GUM", new BigDecimal("5000"))));

        assertThrows(IllegalStateException.class, () ->
                writer.deleteErpVoucher("IL26", "26.12.26", 40, 792, 13, 2, new BigDecimal("5000"), "admin"));
        assertThrows(IllegalStateException.class, () ->
                writer.deleteErpVoucher("IL26", "26.12.26", 40, 792, 13, 1, new BigDecimal("4999"), "admin"));
        verify(erp, never()).update(contains("DELETE FROM IL26"), any(Object[].class));
    }
}
