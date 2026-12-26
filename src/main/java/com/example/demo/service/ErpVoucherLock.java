package com.example.demo.service;

import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 키오스크끼리(주문·입고·발주·매출·입금) 전표번호 채번을 직렬화하고,
 * 경영박사의 전표 잠금 테이블(JUNPO)까지 피해 새 전표번호를 뽑는다.
 * IL 테이블 자체는 잠그지 않아 경영박사를 막지 않는다. 호출한 ERP 트랜잭션이 끝나면 풀린다.
 */
final class ErpVoucherLock {

    private ErpVoucherLock() {
    }

    static void acquire(JdbcTemplate erp, String ilTable) {
        Integer result = erp.queryForObject(
                // autocommit=false 는 IMPLICIT_TRANSACTIONS 라 EXEC 만으로는 트랜잭션이 안 열려 -999 가 난다.
                // 테이블을 읽는 SELECT 하나로 먼저 열어 둔다(입고처럼 이게 첫 문장인 경우).
                "SET NOCOUNT ON; DECLARE @r int; SELECT TOP 0 @r = 0 FROM sys.objects;"
                        + " EXEC @r = sp_getapplock @Resource = ?, @LockMode = 'Exclusive',"
                        + " @LockOwner = 'Transaction', @LockTimeout = 30000;"
                        + " SELECT @r",
                Integer.class, "kiosk-dno-" + ilTable);
        if (result == null || result < 0) {
            throw new IllegalStateException("ERP 전표번호 잠금을 얻지 못했습니다(" + result + "). 잠시 후 다시 시도합니다.");
        }
    }

    /**
     * 당일 새 전표번호 채번.
     * 우리 쪽 동시 전송은 앱 잠금으로 직렬화하고, 원장(IL)과 경영박사 전표 잠금(JUNPO) 양쪽의
     * 최대 번호를 함께 확인한 뒤 +2 를 써서 경영박사가 방금 연 새 전표(MAX+1)도 비켜 간다.
     */
    static int nextVoucherNo(JdbcTemplate erp, String ilTable, String erpDate) {
        acquire(erp, ilTable);
        return maxUsedVoucherNo(erp, ilTable, erpDate) + 2;
    }

    /** 미리보기용 예상 전표번호(잠금 없음). 실제 저장 시 트랜잭션 안에서 다시 채번한다. */
    static int previewNextVoucherNo(JdbcTemplate erp, String ilTable, String erpDate) {
        return maxUsedVoucherNo(erp, ilTable, erpDate) + 2;
    }

    /**
     * 저장 직후 자기검증: 같은 순간 경영박사가 같은 dNO 로 원장에 쓰거나 JUNPO 잠금을 잡았는지 확인한다.
     * 겹쳤으면 롤백해 재시도한다.
     */
    static boolean hasVoucherConflict(JdbcTemplate erp, String ilTable, String erpDate, int dNo, String tag) {
        Integer conflicts = erp.queryForObject(
                "SELECT (SELECT COUNT(*) FROM " + ilTable
                        + " WHERE dDATE = ? AND dNO = ? AND ISNULL(BIGO2,'') <> ?)"
                        + " + (SELECT COUNT(*) FROM JUNPO WHERE LTRIM(RTRIM(dDATE)) = ? AND JUNNO = ?)",
                Integer.class, erpDate, dNo, tag, erpDate, dNo);
        return conflicts != null && conflicts > 0;
    }

    private static int maxUsedVoucherNo(JdbcTemplate erp, String ilTable, String erpDate) {
        Integer max = erp.queryForObject(
                "SELECT MAX(v) FROM ("
                        + "SELECT ISNULL(MAX(dNO), 0) AS v FROM " + ilTable + " WHERE dDATE = ?"
                        + " UNION ALL "
                        + "SELECT ISNULL(MAX(JUNNO), 0) AS v FROM JUNPO WHERE LTRIM(RTRIM(dDATE)) = ?"
                        + ") t",
                Integer.class, erpDate, erpDate);
        return max != null ? max : 0;
    }
}
