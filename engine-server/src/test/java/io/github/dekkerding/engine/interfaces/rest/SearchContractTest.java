package io.github.dekkerding.engine.interfaces.rest;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.dekkerding.engine.application.EmbeddingProviderRegistry;
import io.github.dekkerding.engine.application.SearchApplicationService;
import io.github.dekkerding.engine.domain.model.engine.EngineStatus;
import io.github.dekkerding.engine.domain.model.resource.VectorableResource;
import io.github.dekkerding.engine.domain.model.vector.Embedding;
import io.github.dekkerding.engine.domain.model.vector.EmbeddingModality;
import io.github.dekkerding.engine.domain.repository.DocumentRepository;
import io.github.dekkerding.engine.domain.repository.EngineStatusQuery;
import io.github.dekkerding.engine.infrastructure.fulltext.LuceneFullTextIndex;
import io.github.dekkerding.engine.infrastructure.persistence.DatabaseMigrator;
import io.github.dekkerding.engine.infrastructure.persistence.SqliteConnectionManager;
import io.github.dekkerding.engine.infrastructure.persistence.SqliteDocumentRepository;
import io.github.dekkerding.engine.infrastructure.persistence.SqliteImageAssetRepository;
import io.github.dekkerding.engine.infrastructure.persistence.SqliteVectorStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 检索契约测试 —— agentic-rag-bridge 任务的 REST 层验收：
 * ① tenantId 契约位：缺省/null → 检索正常（缺省 default）；显式空白 → 400；
 * 命名租户 → 透传成功（暂不参与过滤，仅保持契约位语义）。
 * ② 既有契约不回归（空查询/未知模态仍 400）。
 * ③ 检索专用健康探针 GET /api/search/health：200 + {"ok": true}（进程与主链路就绪）。
 *
 * <p>装配与 DedupTest/ModalityRoutingTest 同款：假 provider + 真实 SQLite/Lucene；
 * 无 CLIP/无重排器（文本模态不消费）；缓存关闭（每次都走真实校验路径）。
 */
class SearchContractTest {

    @TempDir
    Path tempDir;

    private static class StubTextProvider implements io.github.dekkerding.engine.domain.repository.EmbeddingProvider {
        @Override
        public EmbeddingModality modality() { return EmbeddingModality.TEXT; }

        @Override
        public String modelKey() { return "stub-text-model"; }

        @Override
        public int dimension() { return 4; }

        @Override
        public List<Embedding> embedBatch(List<? extends VectorableResource> resources) {
            List<Embedding> result = new ArrayList<>();
            for (VectorableResource resource : resources) {
                float[] vector = new float[4];
                vector[resource.asText().length() % 4] = 1f;
                result.add(new Embedding(vector, "stub-text-model", false));
            }
            return result;
        }
    }

    private SqliteConnectionManager connectionManager;
    private LuceneFullTextIndex fullTextIndex;
    private DocumentRepository documentRepository;
    private SearchApplicationService search;
    private MockMvc mockMvc;
    private final ObjectMapper json = new ObjectMapper();
    private StubTextProvider provider;

    @BeforeEach
    void 装配() {
        connectionManager = new SqliteConnectionManager(tempDir.resolve("test.db").toString());
        new DatabaseMigrator(connectionManager, "text-embedding-zh").migrate();
        documentRepository = new SqliteDocumentRepository(connectionManager);
        SqliteVectorStore vectorStore = new SqliteVectorStore(connectionManager);
        vectorStore.preload();
        fullTextIndex = new LuceneFullTextIndex(tempDir.resolve("lucene").toString());

        provider = new StubTextProvider();
        EngineStatusQuery engineStatus = () -> new EngineStatus(
                true, false, "stub-channel",
                Arrays.asList("stub-text-model"), 4, null);

        search = new SearchApplicationService(
                new EmbeddingProviderRegistry(Arrays.asList(provider)),
                vectorStore,
                fullTextIndex,
                documentRepository,
                new SqliteImageAssetRepository(connectionManager),
                Optional.of(engineStatus),
                Optional.empty(),
                Optional.empty(),
                10, 50, 60, 0.0, 0.25,
                0.40, true, 20,
                false, 1000, "5m");

        mockMvc = MockMvcBuilders.standaloneSetup(new SearchController(search))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    @AfterEach
    void 收尾() {
        fullTextIndex.shutdown();
    }

    private String utf8Body(MvcResult result) throws Exception {
        return new String(result.getResponse().getContentAsByteArray(), StandardCharsets.UTF_8);
    }

    // ---------- 1.x tenantId 契约位 ----------

    @Test
    void tenantId缺省_检索正常返回() throws Exception {
        MvcResult mvc = mockMvc.perform(post("/api/search")
                .contentType("application/json")
                .content("{\"query\":\"红塔\"}"))
                .andExpect(status().isOk()).andReturn();
        JsonNode body = json.readTree(utf8Body(mvc));
        assertEquals(0, body.get("code").intValue(), "缺省 tenantId 不应破坏成功信封");
        assertTrue(body.has("data"), "成功响应必须携带 data 段");
    }

    @Test
    void tenantId显式空白_拒绝400() throws Exception {
        MvcResult mvc = mockMvc.perform(post("/api/search")
                .contentType("application/json")
                .content("{\"query\":\"红塔\",\"tenantId\":\"   \"}"))
                .andExpect(status().isBadRequest()).andReturn();
        JsonNode body = json.readTree(utf8Body(mvc));
        assertEquals(1000, body.get("code").intValue(), "空白 tenantId 属参数段错误");
        assertTrue(body.get("message").asText().contains("tenantId"),
                "错误信息必须指名 tenantId，实际: " + body.get("message").asText());
    }

    @Test
    void tenantId命名租户_透传成功() throws Exception {
        MvcResult mvc = mockMvc.perform(post("/api/search")
                .contentType("application/json")
                .content("{\"query\":\"红塔\",\"tenantId\":\"acme\"}"))
                .andExpect(status().isOk()).andReturn();
        JsonNode body = json.readTree(utf8Body(mvc));
        assertEquals(0, body.get("code").intValue(), "命名租户应透传成功（契约位语义，暂不参与过滤）");
    }

    @Test
    void tenantId全角空白_拒绝400() throws Exception {
        MvcResult mvc = mockMvc.perform(post("/api/search")
                .contentType("application/json")
                .content("{\"query\":\"红塔\",\"tenantId\":\" 　 \"}"))
                .andExpect(status().isBadRequest()).andReturn();
        JsonNode body = json.readTree(utf8Body(mvc));
        assertEquals(1000, body.get("code").intValue());
    }

    // ---------- 既有契约不回归 ----------

    @Test
    void 空查询_仍拒绝400() throws Exception {
        mockMvc.perform(post("/api/search")
                .contentType("application/json")
                .content("{\"query\":\"  \"}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void 未知模态_仍拒绝400() throws Exception {
        mockMvc.perform(post("/api/search")
                .contentType("application/json")
                .content("{\"query\":\"红塔\",\"modality\":\"video\"}"))
                .andExpect(status().isBadRequest());
    }

    // ---------- 2.x 检索健康探针 ----------

    @Test
    void 检索健康探针_主链路就绪返回OK() throws Exception {
        MvcResult mvc = mockMvc.perform(get("/api/search/health"))
                .andExpect(status().isOk()).andReturn();
        JsonNode body = json.readTree(utf8Body(mvc));
        assertEquals(0, body.get("code").intValue(), "健康探针成功信封");
        assertTrue(body.get("data").get("ok").booleanValue(),
                "TEXT 编码器已装配 → 主链路就绪 → data.ok=true");
    }
}