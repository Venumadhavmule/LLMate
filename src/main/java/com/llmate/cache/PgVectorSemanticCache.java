package com.llmate.cache;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.llmate.model.LlmChatResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.Optional;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;

/**
 * {@link SemanticCache} on PostgreSQL with the pgvector extension (LiteLLM {@code redis_semantic_cache.py} /
 * {@code qdrant_semantic_cache.py} play the same role). One table
 * {@code (id, scope, embedding vector(n), response json text, expires_at ms)} with an HNSW cosine index; the dimension
 * is taken from the first embedding stored (the table is created then, {@code CREATE EXTENSION vector} must have been
 * run by a superuser beforehand). Lookup is {@code ORDER BY embedding <=> :v LIMIT 1} within the scope, then the
 * similarity ({@code 1 - cosine distance}) is compared with the threshold. Expired rows are never served and are
 * swept at most once a minute; each scope keeps at most {@code maxEntries} rows (oldest out). Any SQL failure (database
 * down, dimension changed) is a miss or a dropped write, never an error for the request.
 */
public class PgVectorSemanticCache implements SemanticCache {

    private static final Logger log = LoggerFactory.getLogger(PgVectorSemanticCache.class);
    private static final Pattern IDENT = Pattern.compile("[A-Za-z_][A-Za-z0-9_]{0,62}");
    private static final long SWEEP_EVERY_MS = 60_000;

    private final DataSource ds;
    private final ObjectMapper mapper;
    private final String table;
    private final int maxEntries;
    private final LongSupplier nowMs;
    private volatile boolean ready;
    private long lastSweepMs;

    public PgVectorSemanticCache(DataSource ds, ObjectMapper mapper, String table, int maxEntries, LongSupplier nowMs) {
        if (table == null || !IDENT.matcher(table).matches()) {
            throw new IllegalArgumentException("Invalid semantic cache table name: " + table);
        }
        this.ds = ds;
        this.mapper = mapper;
        this.table = table;
        this.maxEntries = Math.max(1, maxEntries);
        this.nowMs = nowMs;
    }

    @Override
    public Optional<Hit> lookup(String scope, float[] vector, double threshold) {
        String v = literal(vector);
        String sql = "SELECT response, 1 - (embedding <=> ?::vector) FROM " + table
                + " WHERE scope = ? AND expires_at > ? ORDER BY embedding <=> ?::vector LIMIT 1";
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, v);
            ps.setString(2, scope);
            ps.setLong(3, nowMs.getAsLong());
            ps.setString(4, v);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                double sim = rs.getDouble(2);
                if (sim < threshold) {
                    return Optional.empty();
                }
                return Optional.of(new Hit(mapper.readValue(rs.getString(1), LlmChatResponse.class), sim));
            }
        } catch (Exception e) {
            log.debug("LLMate: pgvector semantic lookup failed: {}", e.toString());
            return Optional.empty();
        }
    }

    @Override
    public void store(String scope, float[] vector, LlmChatResponse response, Duration ttl) {
        try (Connection c = ds.getConnection()) {
            ensureTable(c, vector.length);
            long now = nowMs.getAsLong();
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO " + table
                    + " (scope, embedding, response, expires_at, created_at) VALUES (?, ?::vector, ?, ?, ?)")) {
                ps.setString(1, scope);
                ps.setString(2, literal(vector));
                ps.setString(3, mapper.writeValueAsString(response));
                ps.setLong(4, now + ttl.toMillis());
                ps.setLong(5, now);
                ps.executeUpdate();
            }
            try (PreparedStatement ps = c.prepareStatement("DELETE FROM " + table + " WHERE scope = ? AND id IN ("
                    + "SELECT id FROM " + table + " WHERE scope = ? ORDER BY id DESC OFFSET ?)")) {
                ps.setString(1, scope);
                ps.setString(2, scope);
                ps.setInt(3, maxEntries);
                ps.executeUpdate();
            }
            sweep(c, now);
        } catch (Exception e) {
            log.debug("LLMate: pgvector semantic store failed: {}", e.toString());
        }
    }

    @Override
    public int size() {
        try (Connection c = ds.getConnection(); Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT count(*) FROM " + table + " WHERE expires_at > " + nowMs.getAsLong())) {
            return rs.next() ? rs.getInt(1) : 0;
        } catch (SQLException e) {
            return 0; // table not created yet
        }
    }

    private void ensureTable(Connection c, int dim) throws SQLException {
        if (ready) {
            return;
        }
        try (Statement st = c.createStatement()) {
            st.execute("CREATE TABLE IF NOT EXISTS " + table + " (id bigserial PRIMARY KEY, scope text NOT NULL, "
                    + "embedding vector(" + dim + ") NOT NULL, response text NOT NULL, expires_at bigint NOT NULL, "
                    + "created_at bigint NOT NULL)");
            st.execute("CREATE INDEX IF NOT EXISTS " + table + "_hnsw ON " + table
                    + " USING hnsw (embedding vector_cosine_ops)");
            st.execute("CREATE INDEX IF NOT EXISTS " + table + "_scope ON " + table + " (scope, expires_at)");
        }
        ready = true;
    }

    private synchronized void sweep(Connection c, long now) throws SQLException {
        if (now - lastSweepMs < SWEEP_EVERY_MS) {
            return;
        }
        lastSweepMs = now;
        try (PreparedStatement ps = c.prepareStatement("DELETE FROM " + table + " WHERE expires_at <= ?")) {
            ps.setLong(1, now);
            ps.executeUpdate();
        }
    }

    private static String literal(float[] v) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < v.length; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(v[i]);
        }
        return sb.append(']').toString();
    }
}
