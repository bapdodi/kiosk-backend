-- 매입 전표로 자동 연결된 구매처에서 품목을 뺀 기록(ERP 전표는 그대로 둔다). 기존 수동 지정 행은 모두 false 로 남는다.
ALTER TABLE item_supplier ADD COLUMN excluded boolean NOT NULL DEFAULT false;
