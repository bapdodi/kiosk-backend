-- 품목 하나를 여러 구매처에 지정할 수 있게 기본키를 (품목, 구매처)로 바꾼다. 기존 행은 그대로 남는다.
ALTER TABLE item_supplier DROP CONSTRAINT item_supplier_pkey;
ALTER TABLE item_supplier ADD CONSTRAINT item_supplier_pkey PRIMARY KEY (item_code, vendor_code);
