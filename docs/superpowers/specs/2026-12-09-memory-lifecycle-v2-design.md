# 记忆生命周期 V2 设计（重要性门槛 / 冲突合并 / 遗忘曲线归档）

- 日期：2026-12-09
- 范围：`aether-domain` 记忆子系统 + `aether-infrastructure` PG 实现
- 状态：已实施并通过代码审查修复（2026-12-09；domain 645 测试 + infrastructure 47 测试全绿；
  PG 集成测试需 Docker 环境执行 `mvn verify -Pintegration`）

## 1. 背景与目标

Aether 现有记忆生命周期（P1 4.3）已具备写入门槛、冲突合并、遗忘曲线归档三件套，
但三处都存在可验证的缺陷：

1. **门槛只有一维**：LLM 只输出单个 `importance`，闲聊内容也要走完整打分链路才被阈值拦下；
   记忆没有"该活多久"的语义。
2. **冲突合并默认 concat**：`MemoryProperties.Conflict.strategy` 默认 `concat`，把新旧内容
   直接拼接 —— 用户偏好改变时会产生自相矛盾的记忆（"编辑器是 IDEA" 与 "编辑器换成 VSCode" 并存）。
   `llm` 策略也只让模型输出一段融合文本，不区分"重复"与"矛盾"。
3. **新近度是阶梯函数**：`RecallFlow.computeRecencyScore` 与 `PgMemoryDecayStore` 的保留分
   都按 1.0/0.8/0.5/0.2 四档硬切，存在断崖；且所有记忆共用同一个 30 天半衰期。

目标：在不引入新组件、不改召回主链路语义的前提下，把这三处升级为有开源实践支撑的实现。

## 2. 借鉴来源与取舍

| 维度 | 借鉴项目 | 采用的机制 | 明确不采用 |
|---|---|---|---|
| 重要性门槛 | hindsight (66.9k, MIT) | `kind = new/restates/changes/chatter` 预筛；`durability = momentary/lasting` | 其 `proof_count`（需跨记录计数，超出本次范围） |
| 冲突合并 | graphiti (33.4k, Apache-2.0) | 先判 `duplicate/changes/contradicted/unrelated` 再决定动作；强约束"不得仅凭时间推断矛盾" | — |
| 冲突合并 | mem0 (70.2k, Apache-2.0) | 矛盾不物理删，用取代标记 | 其 ADD/UPDATE/DELETE/NONE 四操作完整版（本设计收敛为 4 个 action） |
| 遗忘归档 | OpenViking (43.4k, **AGPL-3.0**) | `exp` 形式的时间衰减（仅借鉴数学形式，**不复制任何代码**） | 其 `ov compile memory` 原地整理（架构级，另立项） |
| — | Stanford generative_agents (22.5k) | 审查后**不采用** | 三维归一化加权：Aether 三个分量已在 [0,1] 且权重和为 1，再做归一化属多余 |
| — | MemoryOS / A-MEM | 审查后**不采用** | heat 公式 + 90 维人格画像 / 周期性 evolution：架构级重构，超出三部分范围 |

许可证说明：OpenViking 为 AGPL-3.0，本设计只借用"指数衰减"这一通用数学形式，
不引用其代码、函数名或常量命名。

## 3. 数据模型变更

新增迁移 `data/sql/V6__memory_lifecycle_v2.sql`（沿用 V5 的幂等手工迁移惯例）：

```sql
ALTER TABLE aether_memories ADD COLUMN IF NOT EXISTS durability VARCHAR(16) NOT NULL DEFAULT 'lasting';
ALTER TABLE aether_memories ADD COLUMN IF NOT EXISTS kind       VARCHAR(16) NOT NULL DEFAULT 'new';
ALTER TABLE aether_memories ADD COLUMN IF NOT EXISTS superseded BOOLEAN     NOT NULL DEFAULT false;
CREATE INDEX IF NOT EXISTS idx_memories_recallable
    ON aether_memories (archived, superseded, last_accessed_at DESC);
```

`PgvectorVectorStore.ensureHnswIndex()` 增加同样的幂等 `ALTER TABLE`，旧库启动自愈
（与现有 `archived` 列的自愈模式一致）。

`MemoryRecord` 新增：

```java
public enum Kind { NEW, RESTATES, CHANGES, CHATTER, UNKNOWN }
public enum Durability { LASTING, MOMENTARY }

@Builder.Default Kind kind = Kind.NEW;
@Builder.Default Durability durability = Durability.LASTING;
@Builder.Default boolean superseded = false;
```

默认值选择：`kind=NEW` / `durability=LASTING` 与旧行为（无这两维语义）等价，
旧数据迁移后不会被新逻辑误伤。

## 4. 维度一：重要性门槛

### 4.1 EncodingFlow 契约扩展

`ENCODE_PROMPT` 输出 JSON 扩展为：

```json
{"categories":["标签"],"importance":0.75,"kind":"new|restates|changes|chatter",
 "durability":"lasting|momentary","shouldConsolidate":false,"consolidationHint":""}
```

`EncodeResult` 新增 `kind`、`durability` 两个组件。为避免改动现有 4 处测试调用点，
保留原 7 参构造器（委托到新 9 参，`kind=UNKNOWN`、`durability=LASTING`）。

解析容错：字段缺失或取值非法 → `UNKNOWN` / `LASTING`。

### 4.2 MemoryWriteGate 增加 chatter 预筛

```java
public static boolean shouldAccept(EncodeResult encoded, float minImportance,
                                   boolean gateEnabled, boolean rejectChatter)
```

规则顺序：
1. `!gateEnabled` → 放行；
2. 无 LLM / 编码失败 → 放行（降级语义不变）；
3. `rejectChatter && kind == CHATTER` → 拒绝；
4. `importance < minImportance` → 拒绝。

保留原 3 参重载（`rejectChatter=true`）以免测试与调用点全部改写。

配置：`aether.memory.write-gate.reject-chatter: true`。

## 5. 维度二：冲突合并

### 5.1 relation 策略（新默认）

`MemoryConflictResolver` 新增 `relation` 策略，prompt 单次调用返回：

```json
{"relation":"duplicate|changes|contradicted|unrelated","content":"<合并后文本>"}
```

映射到 4 个动作：

| relation | action | 语义 |
|---|---|---|
| `duplicate` | `KEEP` | 已有记忆已覆盖，不写入 |
| `changes` | `MERGE` | 融合进旧记录（更新旧记录内容） |
| `contradicted` | `SUPERSEDE` | 旧记录标 `superseded=true`，新内容另起一条记录 |
| `unrelated` | `INSERT_NEW` | 不合并，走新建路径 |

prompt 强约束（照搬 graphiti 思路）：**不得仅凭时间先后推断矛盾，只有语义互斥才算 contradicted**。

降级：LLM 未装配或调用失败 → 回退 `concat`（保持现有降级行为）。
LLM 返回的四类之外的值（缺字段 / 幻觉标签）同样回退 `concat`，**不猜测语义** ——
若默认当 `changes` 处理，会把旧事实直接覆盖掉。

`Outcome` 扩展为 `(strategy, action, content, importance)`，新增
`enum Action { MERGE, SUPERSEDE, KEEP, INSERT_NEW }`。旧策略 `concat` / `new-wins` / `llm`
保留，均映射 `MERGE`。

配置默认值变更：`aether.memory.conflict.strategy: relation`。

### 5.2 DefaultMemoryFacade 分支

`remember()` 命中相似记忆后按 action 分派：

- `MERGE` → 更新命中记录（现行为）；
- `SUPERSEDE` → upsert 旧记录（`superseded=true`，内容不变），再插入新记录；
- `KEEP` → 返回旧记录，不写库；
- `INSERT_NEW` → 跳出合并循环，走新建。

### 5.3 召回过滤 superseded

以下位置统一加 `superseded = false`：

- `PgvectorVectorStore.buildCosineSearchSql`
- `PgvectorVectorStore.searchByRecency`
- `PgHybridSearchRepository.buildHybridSearchSql` 的 semantic / lexical 两个 CTE
- `PgMemoryDecayStore` 候选集

文件后端 `MemoryStore`：`upsert` 写入 `superseded` 字段，`parseMemoryRecord` 读取，
`search` 跳过 `superseded=true` 的记录（保持两端行为一致）。

**取代是单向的**：两个后端的 upsert 都用"旧值 OR 新值"合并 `superseded`
（PG `aether_memories.superseded OR EXCLUDED.superseded` / 文件后端读旧 JSON 后取或），
否则一次普通 upsert 就能把已失效记忆复活。

**未提供向量时保留旧向量**（PG `COALESCE(EXCLUDED.embedding, 旧值)` / 文件后端读旧 JSON）：
取代链与"无 EmbeddingModel"场景下写入方拿不到向量，直接覆盖会把历史向量冲成 NULL，
让这条记忆彻底退出语义召回。

## 6. 维度三：遗忘曲线归档

### 6.1 指数新近度

新近度由阶梯函数改为 `0.5 ^ (Δt / halfLifeDays)`，召回与归档两侧口径一致。

`PgMemoryDecayStore` SQL 按 durability 分半衰期：

```sql
0.5 * POWER(0.5, EXTRACT(EPOCH FROM (NOW() - last_accessed_at))
              / (CASE WHEN durability = 'momentary' THEN ? ELSE ? END * 86400.0))
+ 0.3 * LEAST(1.0, access_count / 10.0)
+ 0.2 * importance AS retention
```

`MemoryDecayStore.archiveStale` 签名增加 `momentaryHalfLifeDays`；
`MemoryDecayJob` 从配置透传；测试中的 3 个 fake 同步调整。

`RecallFlow.computeRecencyScore` 改为指数，半衰期来自 `MemoryProperties.Decay.halfLifeDays`
（默认 30 天）；`durability=momentary` 用 `momentaryHalfLifeDays`（默认 7 天）——
否则会出现"召回按 30 天算新鲜、归档按 7 天算过期"的口径分裂。

配置新增：`aether.memory.decay.momentary-half-life-days: 7`。

### 6.2 明确排除项

- **新记忆保护期**：写入门槛已保证新入库记忆 `importance >= 0.6`，
  其 retention 恒 > 0.2，保护期在本设计下是死代码。
- **Jaccard 0.9 零 LLM 兜底**：按设计决策，无 LLM 时回退 concat，不引入新判定路径。
- **文件后端衰减**：`MemoryDecayStore` 端口语义保持"仅 pgvector 生产后端"。
- **A-MEM evolution / MemoryOS 人格画像**：架构级，另立项。

## 7. 测试计划

| 测试文件 | 变更 | 关键断言 |
|---|---|---|
| `MemoryWriteGateTest` | 改 | chatter + 高分仍拒绝；非 chatter + 低分拒绝；无 LLM 放行 |
| `EncodingFlowTest` | 新增 | 解析 kind/durability；缺失/非法回退 UNKNOWN/LASTING |
| `MemoryConflictResolverTest` | 改 | 四种 relation → 四种 action 映射；无 LLM 回退 concat |
| `DefaultMemoryFacadeMergeTest` | 改 | contradicted → 旧记录 superseded=true 且新记录插入 |
| `MemoryDecayJobTest` | 改 | 适配新签名 |
| `MemoryLifecycleEvalTest` | 改 | 适配新签名 |
| `RecallFlowRecencyTest` | 新增 | 半衰期每 30 天减半；momentary 用 7 天半衰期；null 时间戳得 0 分 |
| `MemoryStoreSearchTest` | 改 | 普通 upsert 不复活 superseded、不丢旧向量 |
| `PgMemoryLifecycleIT` | 改 | momentary 比 lasting 归档更快；superseded 记录不召回 |

验证命令：

```bash
mvn -pl aether-domain test                    # 645 测试
mvn -pl aether-infrastructure -am test        # 47 测试
mvn verify -Pintegration                      # 需 Docker：PG/pgvector 集成测试
```

`AbstractPgIT` 的建表链必须包含 V6，否则 IT 容器里没有 kind/durability/superseded 三列，
所有记忆 IT 都会失败。

## 8. 影响面与风险

- **产品行为变更**：`conflict.strategy` 默认由 `concat` 改为 `relation`。
  矛盾记忆不再拼接，而是旧记录 `superseded` 失效。这是本设计的核心收益，
  也是唯一需要产品侧知晓的行为变化。
- **额外 LLM 调用**：每次冲突判定多一次 LLM 调用；LLM 不可用时回退 concat，不阻塞写入。
- **表迁移**：三列均有默认值且 `NOT NULL`，旧行迁移后语义等价于旧行为。
- **回滚**：把 `conflict.strategy` 改回 `concat`、`write-gate.reject-chatter` 设为 false
  即可退回旧行为；新增列可保留不读。
