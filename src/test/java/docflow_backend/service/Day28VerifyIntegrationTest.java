package docflow_backend.service;

import docflow_backend.config.QdrantProperties;
import docflow_backend.mapper.DocumentChunkMapper;
import docflow_backend.model.DocumentChunk;
import io.qdrant.client.QdrantClient;
import io.qdrant.client.WithPayloadSelectorFactory;
import io.qdrant.client.WithVectorsSelectorFactory;
import io.qdrant.client.grpc.Collections.CollectionInfo;
import io.qdrant.client.grpc.Collections.Distance;
import io.qdrant.client.grpc.Collections.VectorParams;
import io.qdrant.client.grpc.Points.RetrievedPoint;
import io.qdrant.client.grpc.Points.ScrollPoints;
import io.qdrant.client.grpc.Points.ScrollResponse;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Day 28 最终核验（2026-11-21）：只读地把 Qdrant 生产 Collection（doc_chunks）
 * 里文档 6 的 3 个真实 Point 查回来，逐项对照"Day 28 七项检查清单"。
 *
 * 全程只读（scroll + count + 查 MySQL），不写、不删、不调百炼——
 * 跑多少次都不会改 Qdrant 或 MySQL 的数据。
 *
 * 七项清单与本测试方法的对应关系：
 *  1. Qdrant 正常运行   → 能连上、collectionExistsAsync 不抛异常（连接本身就是证据）；
 *  2. Collection 存在   → collectionExistsAsync(doc_chunks) == true；
 *  3. 维度与模型一致     → Collection 规格 size==1024 / distance==Cosine，
 *                         且每个 Point 的向量维度也是 1024（与 embedAndStore 实测维度对齐）；
 *  4. 已写入真实 Point   → documentId=6 的 Point 数 == 3；
 *  5. Point ID 关联 chunk→ Qdrant 的 Point ID 集合 == MySQL document_chunks 的 chunkId 集合；
 *  6. Payload 三字段     → 每个 Point 的 payload 都有 documentId/chunkId/chunkIndex 且值正确；
 *  7. 能查回 Point       → scroll 成功返回 3 个 Point（本测试跑通即证据）。
 *
 * 运行方式（docflow-backend 目录）：
 *   mvn.cmd test -Dtest=Day28VerifyIntegrationTest -DfailIfNoTests=false "-DexcludedGroups="
 */
@Tag("integration")
@SpringBootTest
class Day28VerifyIntegrationTest {

    private static final long DOCUMENT_ID = 6L;
    private static final int EXPECTED_POINTS = 3;
    private static final int EXPECTED_DIM = 1024;

    @Autowired
    private QdrantClient qdrantClient;

    @Autowired
    private QdrantProperties qdrantProperties;

    @Autowired
    private DocumentChunkMapper documentChunkMapper;

    @Test
    @DisplayName("Day 28 七项核验：scroll doc_chunks 回读 3 个真实 Point，逐项对照清单")
    void verifyDay28Checklist() throws Exception {
        String collection = qdrantProperties.getCollection();

        // ── 清单 1：Qdrant 正常运行（连接成功即通过）+ 清单 2：Collection 存在 ──
        boolean exists = qdrantClient.collectionExistsAsync(collection).get(10, TimeUnit.SECONDS);
        assertTrue(exists, "【清单2】生产 Collection " + collection + " 应已存在");

        // ── 清单 3：Collection 维度与距离度量与配置一致 ──
        CollectionInfo info = qdrantClient.getCollectionInfoAsync(collection).get(10, TimeUnit.SECONDS);
        VectorParams params = info.getConfig().getParams().getVectorsConfig().getParams();
        assertEquals(EXPECTED_DIM, params.getSize(),
                "【清单3】Collection 维度应为 1024");
        assertEquals(Distance.Cosine, params.getDistance(),
                "【清单3】距离度量应为 Cosine");
        System.out.printf(">>> [清单1/2/3] Qdrant 已连，Collection=%s 存在，size=%d, distance=%s%n",
                collection, params.getSize(), params.getDistance());

        // ── 清单 7：scroll 查回 Point（带 payload + 向量）──
        ScrollResponse resp = qdrantClient.scrollAsync(
                ScrollPoints.newBuilder()
                        .setCollectionName(collection)
                        .setLimit(100)
                        .setWithPayload(WithPayloadSelectorFactory.enable(true))
                        .setWithVectors(WithVectorsSelectorFactory.enable(true))
                        .build())
                .get(10, TimeUnit.SECONDS);
        List<RetrievedPoint> allPoints = resp.getResultList();
        assertFalse(allPoints.isEmpty(), "【清单7】scroll 应能查回 Point（当前空）");

        // 过滤出 documentId=6 的 Point
        List<RetrievedPoint> docPoints = allPoints.stream()
                .filter(p -> p.getPayloadMap().containsKey("documentId")
                        && p.getPayloadMap().get("documentId").getIntegerValue() == DOCUMENT_ID)
                .toList();

        // ── 清单 4：已写入真实 Point，数量正确 ──
        assertEquals(EXPECTED_POINTS, docPoints.size(),
                "【清单4】documentId=6 应恰好 " + EXPECTED_POINTS + " 个 Point");
        // 顺带核验：Collection 里没有别处来的杂散 Point（这个 Collection 是全新建的，
        // 只应有文档 6 的 3 个 Point。有杂散 Point 说明环境被污染过）
        assertEquals(allPoints.size(), docPoints.size(),
                "Collection 应只含文档 6 的 Point，无杂散数据（实际总数=" + allPoints.size() + "）");

        // ── 清单 5：Point ID 集合 == MySQL chunkId 集合 ──
        List<DocumentChunk> chunks = documentChunkMapper.findByDocumentId(DOCUMENT_ID);
        assertEquals(EXPECTED_POINTS, chunks.size(), "MySQL 里文档 6 应有 3 个 chunk");

        Set<Long> qdrantPointIds = new HashSet<>();
        Set<Long> mysqlChunkIds = new HashSet<>();
        for (RetrievedPoint p : docPoints) {
            qdrantPointIds.add(p.getId().getNum());
        }
        for (DocumentChunk c : chunks) {
            mysqlChunkIds.add(c.getId());
        }
        assertEquals(mysqlChunkIds, qdrantPointIds,
                "【清单5】Qdrant Point ID 集合应 == MySQL chunkId 集合");

        System.out.printf(">>> [清单4/5] Point 数=%d，Point ID 集合==MySQL chunkId 集合=%s%n",
                docPoints.size(), qdrantPointIds);

        // ── 清单 6：逐 Point 核验 payload 三字段 + 向量维度 + 模长≈1（Cosine 归一化）──
        for (RetrievedPoint p : docPoints) {
            long pointId = p.getId().getNum();
            long payloadDocId = p.getPayloadMap().get("documentId").getIntegerValue();
            long payloadChunkId = p.getPayloadMap().get("chunkId").getIntegerValue();
            long payloadChunkIndex = p.getPayloadMap().get("chunkIndex").getIntegerValue();
            int vectorDim = p.getVectors().getVector().getDense().getDataCount();

            // payload.documentId == 6
            assertEquals(DOCUMENT_ID, payloadDocId,
                    "【清单6】Point " + pointId + " 的 payload.documentId 应为 6");
            // payload.chunkId == Point ID（Day 28 的核心约定）
            assertEquals(pointId, payloadChunkId,
                    "【清单6】Point " + pointId + " 的 payload.chunkId 应等于 Point ID");
            // chunkIndex 在 MySQL 里能对上
            DocumentChunk match = chunks.stream()
                    .filter(c -> c.getId() == pointId)
                    .findFirst()
                    .orElseThrow(() -> new AssertionError(
                            "【清单5/6】Point " + pointId + " 在 MySQL 找不到对应 chunk"));
            assertEquals(match.getChunkIndex().longValue(), payloadChunkIndex,
                    "【清单6】Point " + pointId + " 的 chunkIndex 应与 MySQL 一致");
            // 向量维度 1024
            assertEquals(EXPECTED_DIM, vectorDim,
                    "【清单3】Point " + pointId + " 的向量维度应为 1024");
            // Cosine collection 会 L2 归一化，模长应≈1（Day 28 已知行为，用真实向量复核）
            double squaredSum = 0.0;
            for (int i = 0; i < vectorDim; i++) {
                float v = p.getVectors().getVector().getDense().getData(i);
                squaredSum += (double) v * v;
            }
            assertEquals(1.0, squaredSum, 1e-3,
                    "Point " + pointId + " 归一化后模长应≈1（Cosine 存储行为）");

            String preview = match.getContent()
                    .substring(0, Math.min(30, match.getContent().length()))
                    .replace('\n', ' ');
            System.out.printf("    Point id=%d | payload(documentId=%d, chunkId=%d, chunkIndex=%d) | "
                            + "vector dim=%d |模长≈%.4f | MySQL: chunkId=%d, %d字, \"%s...\"%n",
                    pointId, payloadDocId, payloadChunkId, payloadChunkIndex,
                    vectorDim, Math.sqrt(squaredSum), match.getId(), match.getCharCount(), preview);
        }

        System.out.printf(">>> [清单6] 全部 %d 个 Point 的 payload 三字段、向量维度、模长均核验通过。%n",
                docPoints.size());
        System.out.printf(">>> Day 28 七项清单全部通过：真实链路（MySQL→百炼→Qdrant）已端到端打通。%n");
    }
}
