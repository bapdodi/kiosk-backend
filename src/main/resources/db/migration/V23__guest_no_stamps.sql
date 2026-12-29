-- 비회원 공용 거래처 '3 번'(1196)은 도장·장갑 대상이 아니다. 이미 지급 완료한 주문 기록은 남긴다.
UPDATE orders SET stamp_count = NULL, stamp_reward_earned = false
WHERE trim(erp_customer_code) = '1196' AND stamp_reward_redeemed = false;
DELETE FROM customer_stamp_accounts WHERE customer_code = '1196';
