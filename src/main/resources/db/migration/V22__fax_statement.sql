-- 팩스를 Qwen 으로 읽은 결과. kind 가 NULL 이면 아직 안 읽은 것, statement 만 입고 초안으로 쓴다.
ALTER TABLE fax_inbox ADD COLUMN statement_kind character varying(20);
ALTER TABLE fax_inbox ADD COLUMN statement_json text;
ALTER TABLE fax_inbox ADD COLUMN statement_attempts integer NOT NULL DEFAULT 0;
-- 이 팩스로 입고 전표를 저장한 시각(같은 팩스를 두 번 넣지 않게 목록에 표시한다).
ALTER TABLE fax_inbox ADD COLUMN statement_entered_at timestamp;
