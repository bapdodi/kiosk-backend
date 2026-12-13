package com.example.demo.repository;

import java.time.LocalDateTime;
import java.util.List;
import java.util.function.Consumer;

import org.springframework.jdbc.core.BeanPropertyRowMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import com.example.demo.entity.SearchQueryLog;

@Repository
public class SearchQueryLogRepository {

    private static final String FILTERED = """
            WITH base AS (
                SELECT * FROM search_query_log
                WHERE created_at >= :since
                  AND (NOT :onlyMissed OR result_count = 0 OR fallback_used = true)
                  AND (NOT :unresolvedOnly OR resolved = false)
                  AND (:search = '' OR strpos(lower(concat_ws(' ', query, normalized_query, source)), lower(:search)) > 0)
            )
            """;

    private static final String LOGS = """
            SELECT id, created_at, session_id, query, normalized_query, result_count, fallback_used, source, resolved
            FROM base
            ORDER BY created_at DESC, id DESC
            """;

    private static final BeanPropertyRowMapper<SearchQueryLog> ROW = new BeanPropertyRowMapper<>(SearchQueryLog.class);

    public record Filter(LocalDateTime since, boolean onlyMissed, boolean unresolvedOnly, String search) {}
    public record Counts(long total, long zeroResult, long fallbackCount, long unresolvedZero) {}
    public record MissedQuery(String normalizedQuery, String sampleQuery, long count, long zeroCount,
            long fallbackCount, LocalDateTime lastSeenAt, boolean resolved) {}

    private final NamedParameterJdbcTemplate jdbc;

    public SearchQueryLogRepository(JdbcTemplate jdbc) {
        this.jdbc = new NamedParameterJdbcTemplate(jdbc);
    }

    public void insert(SearchQueryLog entry) {
        var params = new MapSqlParameterSource()
                .addValue("createdAt", entry.getCreatedAt() != null ? entry.getCreatedAt() : LocalDateTime.now())
                .addValue("sessionId", entry.getSessionId())
                .addValue("query", entry.getQuery())
                .addValue("normalizedQuery", entry.getNormalizedQuery())
                .addValue("resultCount", entry.getResultCount())
                .addValue("fallbackUsed", Boolean.TRUE.equals(entry.getFallbackUsed()))
                .addValue("source", entry.getSource() != null ? entry.getSource() : "kiosk")
                .addValue("resolved", Boolean.TRUE.equals(entry.getResolved()));
        jdbc.update("""
                INSERT INTO search_query_log (created_at, session_id, query, normalized_query,
                    result_count, fallback_used, source, resolved)
                VALUES (:createdAt, :sessionId, :query, :normalizedQuery,
                    :resultCount, :fallbackUsed, :source, :resolved)
                """, params);
    }

    public Counts counts(Filter filter) {
        return jdbc.queryForObject(FILTERED + """
                SELECT count(*) AS total,
                    count(*) FILTER (WHERE result_count = 0) AS zero_result,
                    count(*) FILTER (WHERE fallback_used = true) AS fallback_count,
                    count(*) FILTER (WHERE result_count = 0 AND resolved = false) AS unresolved_zero
                FROM base
                """, parameters(filter), (row, index) -> new Counts(
                row.getLong("total"),
                row.getLong("zero_result"),
                row.getLong("fallback_count"),
                row.getLong("unresolved_zero")));
    }

    public List<MissedQuery> topMissedQueries(Filter filter, int limit) {
        return jdbc.query(FILTERED + """
                SELECT normalized_query,
                    (array_agg(query ORDER BY created_at DESC, id DESC))[1] AS sample_query,
                    count(*) AS count,
                    count(*) FILTER (WHERE result_count = 0) AS zero_count,
                    count(*) FILTER (WHERE fallback_used = true) AS fallback_count,
                    max(created_at) AS last_seen_at,
                    bool_and(resolved) AS resolved
                FROM base
                WHERE result_count = 0 OR fallback_used = true
                GROUP BY normalized_query
                ORDER BY bool_and(resolved) ASC, count(*) DESC, max(created_at) DESC
                LIMIT :limit
                """, parameters(filter).addValue("limit", limit),
                (row, index) -> new MissedQuery(
                        row.getString("normalized_query"),
                        row.getString("sample_query"),
                        row.getLong("count"),
                        row.getLong("zero_count"),
                        row.getLong("fallback_count"),
                        row.getTimestamp("last_seen_at").toLocalDateTime(),
                        row.getBoolean("resolved")));
    }

    public List<SearchQueryLog> find(Filter filter, int limit, long offset) {
        return jdbc.query(FILTERED + LOGS + " LIMIT :limit OFFSET :offset",
                parameters(filter).addValue("limit", limit).addValue("offset", offset), ROW);
    }

    public int markResolved(String normalizedQuery, boolean resolved) {
        return jdbc.update("""
                UPDATE search_query_log
                SET resolved = :resolved
                WHERE normalized_query = :normalizedQuery
                """, new MapSqlParameterSource()
                .addValue("normalizedQuery", normalizedQuery)
                .addValue("resolved", resolved));
    }

    public void forEach(Filter filter, Consumer<SearchQueryLog> consumer) {
        jdbc.execute(FILTERED + LOGS, parameters(filter), statement -> {
            statement.setFetchSize(100);
            try (var rows = statement.executeQuery()) {
                int index = 0;
                while (rows.next()) consumer.accept(ROW.mapRow(rows, index++));
            }
            return null;
        });
    }

    private static MapSqlParameterSource parameters(Filter filter) {
        return new MapSqlParameterSource()
                .addValue("since", filter.since())
                .addValue("onlyMissed", filter.onlyMissed())
                .addValue("unresolvedOnly", filter.unresolvedOnly())
                .addValue("search", filter.search());
    }
}
