-- 카드결제(V16)는 도입하지 않기로 해 컬럼을 걷어낸다. 단, 결제·승인 기록이 한 건이라도 있으면 지우지 않고 그대로 둔다(되돌릴 수 없으므로).
DO $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM orders
        WHERE payment_status <> 'UNPAID' OR payment_method IS NOT NULL OR paid_amount IS NOT NULL
           OR card_approval_no IS NOT NULL OR paid_at IS NOT NULL OR payment_cancelled_at IS NOT NULL
    ) THEN
        ALTER TABLE orders
            DROP COLUMN IF EXISTS payment_status,
            DROP COLUMN IF EXISTS payment_method,
            DROP COLUMN IF EXISTS paid_amount,
            DROP COLUMN IF EXISTS card_approval_no,
            DROP COLUMN IF EXISTS card_approval_date,
            DROP COLUMN IF EXISTS card_issuer_name,
            DROP COLUMN IF EXISTS card_masked_no,
            DROP COLUMN IF EXISTS card_installment,
            DROP COLUMN IF EXISTS card_tid,
            DROP COLUMN IF EXISTS card_tran_seq,
            DROP COLUMN IF EXISTS paid_at,
            DROP COLUMN IF EXISTS payment_cancelled_at;
    END IF;
END $$;
