-- ============================================================================
-- V6__memory_lifecycle_v2.sql — 记忆生命周期 V2（重要性门槛 / 冲突合并 / 遗忘曲线）
-- ============================================================================
-- 说明：项目未启用 Flyway（V2~V5 为手工迁移惯例，本文件延续该命名）。
-- 执行环境：PostgreSQL 16（pgvector/pgvector:pg16 镜像或自建含 pgvector 的实例）。
-- 所有语句幂等（IF NOT EXISTS），可重复执行。
--
-- 任务映射：
--   §1 生命周期语义列：kind（new/restates/changes/chatter）与
--      durability（lasting/momentary）—— 编码阶段由 LLM 判定，
--      遗忘曲线按 durability 选用不同半衰期。
--   §2 取代链：superseded 软标记 —— 冲突判定为 contradicted 时，
--      旧记忆标记 superseded=true（保留行以便追溯），新记忆正常入库；
--      召回侧统一过滤 superseded = false。
--   §3 可召回索引：覆盖 archived + superseded 两个过滤条件。
--      （同 §1/§2 列，Java 侧 PgvectorVectorStore.ensureHnswIndex() 自愈创建，
--        此文件供手工运维/评审存档）
-- ============================================================================

-- ----------------------------------------------------------------------------
-- §1 生命周期语义列
-- ----------------------------------------------------------------------------

-- 写入类型：new=全新 / restates=复述已有 / changes=修改已有 / chatter=闲聊
ALTER TABLE aether_memories ADD COLUMN IF NOT EXISTS kind VARCHAR(16) NOT NULL DEFAULT 'new';

-- 时效性：lasting=长期有效 / momentary=仅本次对话有效（更短半衰期）
ALTER TABLE aether_memories ADD COLUMN IF NOT EXISTS durability VARCHAR(16) NOT NULL DEFAULT 'lasting';

-- ----------------------------------------------------------------------------
-- §2 取代链（软删而非物理删除）
-- ----------------------------------------------------------------------------

ALTER TABLE aether_memories ADD COLUMN IF NOT EXISTS superseded BOOLEAN NOT NULL DEFAULT false;

-- ----------------------------------------------------------------------------
-- §3 可召回索引
-- ----------------------------------------------------------------------------

CREATE INDEX IF NOT EXISTS idx_memories_recallable
    ON aether_memories (archived, superseded, last_accessed_at DESC);
