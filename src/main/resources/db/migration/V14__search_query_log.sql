CREATE TABLE search_query_log (
    id BIGSERIAL PRIMARY KEY,
    created_at TIMESTAMP NOT NULL DEFAULT now(),
    session_id VARCHAR(64),
    query VARCHAR(150) NOT NULL,
    normalized_query VARCHAR(150) NOT NULL,
    result_count INTEGER NOT NULL,
    fallback_used BOOLEAN NOT NULL DEFAULT false,
    source VARCHAR(32) NOT NULL DEFAULT 'kiosk',
    resolved BOOLEAN NOT NULL DEFAULT false
);

CREATE INDEX idx_search_query_log_created ON search_query_log (created_at DESC);
CREATE INDEX idx_search_query_log_missed ON search_query_log (result_count, resolved, created_at DESC);
CREATE INDEX idx_search_query_log_norm ON search_query_log (normalized_query);
