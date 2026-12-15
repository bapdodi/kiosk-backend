-- 매입 전표가 없는 품목을 구매처에 수동으로 묶는다(ERP 는 건드리지 않는다). 품목 하나에 구매처 하나.
CREATE TABLE item_supplier (
    item_code integer NOT NULL,
    vendor_code integer NOT NULL,
    updated_at timestamp NOT NULL DEFAULT now(),
    CONSTRAINT item_supplier_pkey PRIMARY KEY (item_code)
);

CREATE INDEX idx_item_supplier_vendor ON item_supplier (vendor_code);
