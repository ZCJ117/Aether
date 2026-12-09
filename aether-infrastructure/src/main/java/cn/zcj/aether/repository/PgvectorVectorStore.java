package cn.zcj.aether.repository;

import cn.zcj.aether.domain.agent.service.memory.MemoryRecord;
import cn.zcj.aether.domain.agent.service.memory.MemoryScope;
import cn.zcj.aether.domain.agent.service.memory.MemorySearchResult;
import cn.zcj.aether.domain.agent.service.memory.VectorStore;
import cn.zcj.aether.domain.agent.service.retrieval.rag.CjkBigram;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.Resource;
import javax.sql.DataSource;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Pgvector 向量存储实现。
 * 使用 PostgreSQL + pgvector 扩展进行向量相似度搜索。
 *
 * 前置条件：
 * 1. PostgreSQL 数据库已安装 pgvector 扩展
 * 2. 执行初始化 SQL 创建表：
 *    CREATE EXTENSION IF NOT EXISTS vector;
 *    CREATE TABLE IF NOT EXISTS aether_memories (
 *        id VARCHAR(64) PRIMARY KEY,
 *        content TEXT NOT NULL,
 *        embedding vector(1024),
 *        scope_path VARCHAR(512),
 *        scope_private BOOLEAN DEFAULT false,
 *        categories JSONB DEFAULT '[]',
 *        importance REAL DEFAULT 0.5,
 *        metadata JSONB DEFAULT '{}',
 *        source VARCHAR(64) DEFAULT 'agent_extracted',
 *        created_at TIMESTAMP DEFAULT NOW(),
 *        last_accessed_at TIMESTAMP DEFAULT NOW(),
 *        access_count INTEGER DEFAULT 0
 *    );
 *    CREATE INDEX IF NOT EXISTS idx_memories_embedding_hnsw ON aether_memories
 *        USING hnsw (embedding vector_cosine_ops);
 *
 * 配置：
 *   spring.datasource.url=jdbc:postgresql://localhost:5432/aether
 *   aether.memory.pgvector.enabled=true
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "aether.memory.pgvector.enabled", havingValue = "true")
public class PgvectorVectorStore implements VectorStore {

    private static final int DEFAULT_DIMENSION = 1024;
    private static final ObjectMapper objectMapper = new ObjectMapper();

    /** 向量维度（来自配置，默认 1024） */
    @Value("${aether.memory.recall.vector-dimension:1024}")
    private int vectorDimension = DEFAULT_DIMENSION;

    private final JdbcTemplate jdbc;
    /** P0-1 统一线程资源管理：注入共享 memoryIoPool（aether.thread-pools.memory-io，默认 2/4/queue500）。 */
    private final ExecutorService executor;

    public PgvectorVectorStore(DataSource dataSource,
            @org.springframework.beans.factory.annotation.Qualifier("memoryIoPool") ExecutorService executor) {
        this.jdbc = new JdbcTemplate(dataSource);
        this.executor = executor;
        log.info("PgvectorVectorStore 已初始化，向量维度: {}", DEFAULT_DIMENSION);
    }

    @Override
    public CompletableFuture<Void> upsert(String id, float[] vector, MemoryRecord record) {
        return CompletableFuture.runAsync(() -> {
            try {
                String embeddingStr = vectorToDbString(vector);
                String categoriesJson = objectMapper.writeValueAsString(
                    record.getCategories() != null ? record.getCategories() : List.of());
                String metadataJson = record.getMetadata() != null
                    ? objectMapper.writeValueAsString(record.getMetadata()) : "{}";

                // pgvector 1.x 要求显式把 JDBC 字符串参数转换为 vector 类型；
                // NULL 会跳过转换语义，仍可安全插入。
                jdbc.update(conn -> {
                    PreparedStatement ps = conn.prepareStatement(
                        "INSERT INTO aether_memories (id, content, embedding, scope_path, scope_private, " +
                        "   categories, importance, metadata, source, created_at, last_accessed_at, access_count, " +
                        "   content_bigram, kind, durability, superseded) " +
                        "VALUES (?, ?, ?::vector, ?, ?, ?::jsonb, ?, ?::jsonb, ?, ?, ?, ?, ?, ?, ?, ?) " +
                        "ON CONFLICT (id) DO UPDATE SET " +
                        "   content = EXCLUDED.content, " +
                        // 向量回填：写入方未提供向量时保留旧值（避免取代链/无 EmbeddingModel 场景把历史向量冲成 NULL）
                        "   embedding = COALESCE(EXCLUDED.embedding, aether_memories.embedding), " +
                        "   importance = EXCLUDED.importance, " +
                        "   last_accessed_at = EXCLUDED.last_accessed_at, " +
                        "   access_count = aether_memories.access_count + 1, " +
                        "   content_bigram = EXCLUDED.content_bigram, " +
                        "   kind = EXCLUDED.kind, " +
                        "   durability = EXCLUDED.durability, " +
                        // V2: 取代是单向的 —— 一旦标记即保持（OR），避免普通 upsert 把已失效记忆复活
                        "   superseded = aether_memories.superseded OR EXCLUDED.superseded, " +
                        // P1(4.3): 复活 —— 归档记忆被再次写入时重新进入召回
                        "   archived = false");
                    ps.setString(1, id);
                    ps.setString(2, record.getContent());
                    ps.setString(3, embeddingStr);
                    ps.setString(4, record.getScope() != null ? record.getScope().path() : "");
                    ps.setBoolean(5, record.getScope() != null && record.getScope().isPrivate());
                    ps.setString(6, categoriesJson);
                    ps.setFloat(7, record.getImportance());
                    ps.setString(8, metadataJson);
                    ps.setString(9, record.getSource() != null ? record.getSource() : "agent_extracted");
                    ps.setTimestamp(10, record.getCreatedAt() != null
                        ? java.sql.Timestamp.from(record.getCreatedAt())
                        : new java.sql.Timestamp(System.currentTimeMillis()));
                    ps.setTimestamp(11, record.getLastAccessedAt() != null
                        ? java.sql.Timestamp.from(record.getLastAccessedAt())
                        : new java.sql.Timestamp(System.currentTimeMillis()));
                    ps.setInt(12, record.getAccessCount());
                    // P1(4.2): 中文词法召回支撑 —— content bigram（GIN tsvector 索引）
                    ps.setString(13, CjkBigram.bigram(record.getContent()));
                    // V2: 生命周期语义列
                    ps.setString(14, record.getKind() != null
                        ? record.getKind().name().toLowerCase(Locale.ROOT) : "new");
                    ps.setString(15, record.getDurability() != null
                        ? record.getDurability().name().toLowerCase(Locale.ROOT) : "lasting");
                    ps.setBoolean(16, record.isSuperseded());
                    return ps;
                });
            } catch (Exception e) {
                log.warn("Pgvector upsert 失败: id={}, error={}", id, e.getMessage());
            }
        }, executor);
    }

    //NOTE 这里是 PgvectorVectorStore 的 search 方法实现，
    // 使用了 pgvector 的余弦相似度搜索，如果查询向量无效（null 或全零），则回退为按最后访问时间排序的搜索。
    @Override
    public CompletableFuture<List<MemorySearchResult>> search(
            float[] queryVector, int topK, List<MemoryScope> scopes) {
        return CompletableFuture.supplyAsync(() -> {
            // 无效查询向量（null/全零）→ 回退按最后访问时间排序
            if (isInvalidQueryVector(queryVector)) {
                List<MemorySearchResult> results = searchByRecency(topK, scopes);
                touch(results, false);
                return results;
            }
            try {
                String sql = buildCosineSearchSql(scopes);
                String queryVecStr = vectorToDbString(queryVector);
                List<MemorySearchResult> results = jdbc.query(sql, ps -> {
                    int idx = 1;
                    ps.setString(idx++, queryVecStr);
                    if (scopes != null) {
                        for (MemoryScope sc : scopes) {
                            ps.setString(idx++, sc.path() + "%");
                        }
                    }
                    ps.setString(idx++, queryVecStr);
                    ps.setInt(idx, topK);
                }, this::mapRow);
                // P1(4.3): 访问回填 —— access_count/last_accessed_at 是遗忘曲线的输入信号
                touch(results, true);
                return results;
            } catch (Exception e) {
                log.warn("Pgvector 余弦搜索失败（列可能未迁移为 vector），回退时间排序: {}",
                    e.getMessage());
                List<MemorySearchResult> results = searchByRecency(topK, scopes);
                touch(results, false);
                return results;
            }
        }, executor);
    }

    @Override
    public CompletableFuture<Void> upsertBatch(List<MemoryRecord> records) {
        CompletableFuture<?>[] futures = records.stream()
            .map(r -> upsert(r.getId(), r.getEmbedding(), r))
            .toArray(CompletableFuture[]::new);
        return CompletableFuture.allOf(futures);
    }

    @Override
    public CompletableFuture<Void> delete(String id) {
        return CompletableFuture.runAsync(() ->
            jdbc.update("DELETE FROM aether_memories WHERE id = ?", id), executor);
    }

    @Override
    public CompletableFuture<Void> deleteByScope(MemoryScope scope) {
        return CompletableFuture.runAsync(() ->
            jdbc.update("DELETE FROM aether_memories WHERE scope_path LIKE ?",
                scope.path() + "%"), executor);
    }

    @Override
    public int dimension() {
        return vectorDimension;
    }

    @Override
    public CompletableFuture<List<MemoryRecord>> findMissingEmbeddings(int limit) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                return jdbc.query(
                    "SELECT id, content, scope_path, scope_private, categories, importance, source, " +
                    "created_at, last_accessed_at, access_count, kind, durability, superseded " +
                    "FROM aether_memories WHERE embedding IS NULL LIMIT ?",
                    ps -> ps.setInt(1, limit), rs -> {
                        List<MemoryRecord> list = new ArrayList<>();
                        while (rs.next()) {
                            try {
                                list.add(extractRecord(rs));
                            } catch (JsonProcessingException e) {
                                log.warn("回填扫描记录反序列化失败: id={}", rs.getString("id"));
                            }
                        }
                        return list;
                    });
            } catch (Exception e) {
                log.warn("回填扫描失败: {}", e.getMessage());
                return List.of();
            }
        }, executor);
    }

    @Override
    public CompletableFuture<Void> updateEmbedding(String id, float[] vector) {
        return CompletableFuture.runAsync(() -> {
            try {
                if (vector == null || vector.length == 0) return;
                    jdbc.update("UPDATE aether_memories SET embedding = ?::vector WHERE id = ?",
                    vectorToDbString(vector), id);
            } catch (Exception e) {
                log.warn("回填向量更新失败: id={}, error={}", id, e.getMessage());
            }
        }, executor);
    }

    // =========================================================
    // 内部方法
    // =========================================================

    /** 余弦检索 SQL（package-private 便于单测）。占位符顺序：queryVec, ...scopePaths, queryVec, LIMIT */
    static String buildCosineSearchSql(List<MemoryScope> scopes) {
        StringBuilder scopeFilter = new StringBuilder();
        if (scopes != null && !scopes.isEmpty()) {
            scopeFilter.append(" AND (");
            for (int i = 0; i < scopes.size(); i++) {
                if (i > 0) scopeFilter.append(" OR ");
                scopeFilter.append("scope_path LIKE ?");
            }
            scopeFilter.append(")");
        }
        // P1(4.3): archived=false —— 遗忘曲线归档的记忆不再进入召回
        // V2: superseded=false —— 被新记忆取代的矛盾记忆不再进入召回（保留行以便追溯）
        return "SELECT id, content, scope_path, scope_private, categories, importance, source, " +
            "created_at, last_accessed_at, access_count, kind, durability, superseded, " +
            "1 - (embedding <=> ?::vector) AS similarity " +
            "FROM aether_memories WHERE embedding IS NOT NULL AND archived = false" +
            " AND superseded = false" + scopeFilter +
            " ORDER BY embedding <=> ?::vector LIMIT ?";
    }

    /** 回退：按最后访问时间排序（无 pgvector / 未迁移 schema / 无效查询向量时使用） */
    private List<MemorySearchResult> searchByRecency(int topK, List<MemoryScope> scopes) {
        StringBuilder scopeFilter = new StringBuilder();
        if (scopes != null && !scopes.isEmpty()) {
            scopeFilter.append(" AND (");
            for (int i = 0; i < scopes.size(); i++) {
                if (i > 0) scopeFilter.append(" OR ");
                scopeFilter.append("scope_path LIKE ?");
            }
            scopeFilter.append(")");
        }
        String sql = "SELECT id, content, scope_path, scope_private, categories, importance, source, " +
            "created_at, last_accessed_at, access_count, kind, durability, superseded, " +
            "0.5 AS similarity " +
            "FROM aether_memories WHERE archived = false AND superseded = false" + scopeFilter +
            " ORDER BY last_accessed_at DESC LIMIT ?";
        return jdbc.query(sql, ps -> {
            int idx = 1;
            if (scopes != null) {
                for (MemoryScope sc : scopes) {
                    ps.setString(idx++, sc.path() + "%");
                }
            }
            ps.setInt(idx, topK);
        }, this::mapRow);
    }

    /** 判断查询向量是否无效（null/空/全零） */
    private boolean isInvalidQueryVector(float[] v) {
        if (v == null || v.length == 0) return true;
        for (float f : v) {
            if (f != 0f) return false;
        }
        return true;
    }

    /** 启动时幂等创建 HNSW 索引；列未迁移为 vector 时失败仅告警 */
    @PostConstruct
    void ensureHnswIndex() {
        try {
            jdbc.execute("CREATE INDEX IF NOT EXISTS idx_memories_embedding_hnsw " +
                "ON aether_memories USING hnsw (embedding vector_cosine_ops)");
            log.info("HNSW 向量索引已就绪");
        } catch (Exception e) {
            log.warn("HNSW 索引创建失败（需 embedding 列为 vector 类型）: {}", e.getMessage());
        }
        // P1(4.3): 生命周期列自愈（archived 软删列 + 活跃扫描索引），幂等可重复执行
        try {
            jdbc.execute("ALTER TABLE aether_memories ADD COLUMN IF NOT EXISTS archived " +
                "BOOLEAN NOT NULL DEFAULT false");
            jdbc.execute("CREATE INDEX IF NOT EXISTS idx_memories_active " +
                "ON aether_memories (archived, last_accessed_at DESC)");
            log.info("记忆生命周期列（archived）已就绪");
        } catch (Exception e) {
            log.warn("记忆生命周期列创建失败: {}", e.getMessage());
        }
        // V2: 生命周期语义列自愈（kind/durability/superseded + 可召回索引），幂等可重复执行
        try {
            jdbc.execute("ALTER TABLE aether_memories ADD COLUMN IF NOT EXISTS kind " +
                "VARCHAR(16) NOT NULL DEFAULT 'new'");
            jdbc.execute("ALTER TABLE aether_memories ADD COLUMN IF NOT EXISTS durability " +
                "VARCHAR(16) NOT NULL DEFAULT 'lasting'");
            jdbc.execute("ALTER TABLE aether_memories ADD COLUMN IF NOT EXISTS superseded " +
                "BOOLEAN NOT NULL DEFAULT false");
            jdbc.execute("CREATE INDEX IF NOT EXISTS idx_memories_recallable " +
                "ON aether_memories (archived, superseded, last_accessed_at DESC)");
            log.info("记忆生命周期语义列（kind/durability/superseded）已就绪");
        } catch (Exception e) {
            log.warn("记忆生命周期语义列创建失败: {}", e.getMessage());
        }
    }

    /** P1(4.3): 命中记忆访问回填（access_count/last_accessed_at 是遗忘曲线输入信号；best-effort）。 */
    private void touch(List<MemorySearchResult> results, boolean refreshLastAccessed) {
        if (results == null || results.isEmpty()) {
            return;
        }
        try {
            String[] ids = results.stream().map(r -> r.getRecord().getId()).toArray(String[]::new);
            jdbc.update((java.sql.Connection conn) -> {
                java.sql.PreparedStatement ps = conn.prepareStatement(
                    "UPDATE aether_memories SET access_count = access_count + 1" +
                    (refreshLastAccessed ? ", last_accessed_at = NOW()" : "") +
                    " WHERE id = ANY(?::text[])");
                ps.setArray(1, conn.createArrayOf("text", ids));
                return ps;
            });
        } catch (Exception e) {
            log.debug("记忆访问回填失败（忽略）: {}", e.getMessage());
        }
    }

    /** 将 float[] 转为 pgvector 可接受的字符串格式 '[1.0,2.0,3.0,...]' */
    private String vectorToDbString(float[] vector) {
        if (vector == null || vector.length == 0) return null;
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < vector.length; i++) {
            if (i > 0) sb.append(",");
            sb.append(vector[i]);
        }
        sb.append("]");
        return sb.toString();
    }

    private List<MemorySearchResult> mapRow(ResultSet rs) throws SQLException {
        List<MemorySearchResult> results = new ArrayList<>();
        while (rs.next()) {
            try {
                double similarity = rs.getDouble("similarity");
                results.add(new MemorySearchResult(extractRecord(rs), similarity));
            } catch (JsonProcessingException e) {
                log.warn("Pgvector 搜索结果反序列化失败: id={}", rs.getString("id"));
            }
        }
        return results;
    }

    /** 从 ResultSet 构建 MemoryRecord（不含 similarity），供回填与搜索复用 */
    private MemoryRecord extractRecord(ResultSet rs) throws SQLException, JsonProcessingException {
        @SuppressWarnings("unchecked")
        List<String> categories = objectMapper.readValue(rs.getString("categories"), List.class);
        return MemoryRecord.builder()
            .id(rs.getString("id"))
            .content(rs.getString("content"))
            .scope(new MemoryScope(rs.getString("scope_path"), rs.getBoolean("scope_private")))
            .categories(categories)
            .importance(rs.getFloat("importance"))
            .source(rs.getString("source"))
            .createdAt(toInstant(rs.getTimestamp("created_at")))
            .lastAccessedAt(toInstant(rs.getTimestamp("last_accessed_at")))
            .accessCount(rs.getInt("access_count"))
            .isPrivate(rs.getBoolean("scope_private"))
            .kind(parseKind(rs.getString("kind")))
            .durability(parseDurability(rs.getString("durability")))
            .superseded(rs.getBoolean("superseded"))
            .build();
    }

    /** DB 小写枚举 → MemoryRecord.Kind；缺失/非法回退 NEW */
    private static MemoryRecord.Kind parseKind(String raw) {
        if (raw == null || raw.isBlank()) {
            return MemoryRecord.Kind.NEW;
        }
        try {
            return MemoryRecord.Kind.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return MemoryRecord.Kind.NEW;
        }
    }

    /** DB 小写枚举 → MemoryRecord.Durability；缺失/非法回退 LASTING */
    private static MemoryRecord.Durability parseDurability(String raw) {
        if (raw == null || raw.isBlank()) {
            return MemoryRecord.Durability.LASTING;
        }
        try {
            return MemoryRecord.Durability.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return MemoryRecord.Durability.LASTING;
        }
    }

    private Instant toInstant(java.sql.Timestamp ts) {
        return ts != null ? ts.toInstant() : Instant.now();
    }
}
