package cn.zcj.aether.domain.agent.service.memory;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class MemoryStoreSearchTest {

    private Path tempDir;
    private MemoryStore store;

    @BeforeEach
    void setUp() throws Exception {
        tempDir = Files.createTempDirectory("mem-search-test");
        store = new MemoryStore();
        ReflectionTestUtils.setField(store, "configuredMemoryDir", tempDir.toString());
    }

    private MemoryRecord record(String id, String content) {
        return MemoryRecord.builder()
            .id(id)
            .content(content)
            .scope(MemoryScope.global())
            .importance(0.5f)
            .source("test")
            .build();
    }

    @Test
    void searchRanksByCosineSimilarity() {
        store.upsert("match", new float[]{0.99f, 0.1f, 0f}, record("match", "最相关内容")).join();
        store.upsert("orthogonal", new float[]{0f, 1f, 0f}, record("orthogonal", "无关内容")).join();

        List<MemorySearchResult> results = store.search(new float[]{1f, 0f, 0f}, 2, List.of(MemoryScope.global())).join();

        assertEquals(2, results.size());
        assertEquals("match", results.get(0).getRecord().getId());
        assertTrue(results.get(0).getScore() > results.get(1).getScore());
    }

    @Test
    void searchSkipsNullEmbedding() {
        store.upsert("no-vec", null, record("no-vec", "无向量")).join();
        store.upsert("has-vec", new float[]{1f, 0f, 0f}, record("has-vec", "有向量")).join();

        List<MemorySearchResult> results = store.search(new float[]{1f, 0f, 0f}, 10, List.of(MemoryScope.global())).join();

        assertEquals(1, results.size());
        assertEquals("has-vec", results.get(0).getRecord().getId());
    }

    @Test
    void searchSkipsSupersededRecords() {
        store.upsert("old", new float[]{1f, 0f, 0f}, MemoryRecord.builder()
            .id("old").content("用户的编辑器是 IntelliJ IDEA").scope(MemoryScope.global())
            .importance(0.8f).source("test").superseded(true).build()).join();
        store.upsert("new", new float[]{1f, 0f, 0f}, MemoryRecord.builder()
            .id("new").content("用户的编辑器已换成 VSCode").scope(MemoryScope.global())
            .importance(0.8f).source("test").build()).join();

        List<MemorySearchResult> results = store.search(
            new float[]{1f, 0f, 0f}, 10, List.of(MemoryScope.global())).join();

        assertEquals(1, results.size(), "被取代记忆不应出现在文件后端召回中");
        assertEquals("new", results.get(0).getRecord().getId());
    }

    @Test
    void supersededAndLifecycleFieldsRoundTrip() {
        store.upsert("rt", new float[]{1f, 0f, 0f}, MemoryRecord.builder()
            .id("rt").content("临时状态").scope(MemoryScope.global()).importance(0.7f)
            .source("test").kind(MemoryRecord.Kind.CHANGES)
            .durability(MemoryRecord.Durability.MOMENTARY).superseded(true).build()).join();

        // 用无效查询向量走时间排序回退分支也能拿到记录 —— 但 superseded 会被过滤，
        // 因此这里直接读文件验证落盘字段
        try {
            Path file = Files.walk(tempDir).filter(p -> p.toString().endsWith("rt.json"))
                .findFirst().orElseThrow();
            String json = Files.readString(file);
            assertTrue(json.contains("\"kind\":\"changes\""));
            assertTrue(json.contains("\"durability\":\"momentary\""));
            assertTrue(json.contains("\"superseded\":true"));
        } catch (Exception e) {
            fail("读取记忆文件失败: " + e.getMessage());
        }
    }

    @Test
    void plainUpsertDoesNotReviveSupersededOrDropEmbedding() {
        store.upsert("m", new float[]{1f, 0f, 0f}, MemoryRecord.builder()
            .id("m").content("旧事实").scope(MemoryScope.global()).importance(0.5f)
            .source("test").superseded(true).build()).join();

        // 普通 upsert：不带向量、superseded=false —— 两者都必须保持旧值
        store.upsert("m", null, MemoryRecord.builder()
            .id("m").content("旧事实").scope(MemoryScope.global()).importance(0.5f)
            .source("test").build()).join();

        try {
            Path file = Files.walk(tempDir).filter(p -> p.toString().endsWith("m.json"))
                .findFirst().orElseThrow();
            String json = Files.readString(file);
            assertTrue(json.contains("\"superseded\":true"), "取代标记单向：普通 upsert 不得复活已失效记忆");
            assertFalse(json.contains("\"embedding\":\"null\""), "未提供向量时应保留旧向量");
        } catch (Exception e) {
            fail("读取记忆文件失败: " + e.getMessage());
        }
    }

    @Test
    void backfillFindsAndUpdatesMissingEmbeddings() {
        store.upsert("missing", null, record("missing", "无向量")).join();
        store.upsert("present", new float[]{1f, 0f, 0f}, record("present", "有向量")).join();

        List<MemoryRecord> missing = store.findMissingEmbeddings(10).join();
        assertEquals(1, missing.size());
        assertEquals("missing", missing.get(0).getId());

        store.updateEmbedding("missing", new float[]{1f, 0f, 0f}).join();
        List<MemoryRecord> after = store.findMissingEmbeddings(10).join();
        assertTrue(after.isEmpty());
    }
}
