package docflow_backend.service;

import docflow_backend.dto.DocumentChunkResponse;
import docflow_backend.dto.EmbeddingBatchResult;
import docflow_backend.dto.IngestionResponse;
import docflow_backend.dto.UploadResponse;
import docflow_backend.dto.VectorizationResult;
import docflow_backend.exception.DocumentParseException;
import docflow_backend.mapper.DocumentMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockMultipartFile;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * Day 32：IngestionService 的编排单元测试——"上传一条龙"的总指挥。
 *
 * 装配：真实 IngestionService + mock 的下层 DocumentService / VectorizationService /
 * DocumentMapper。被测对象是编排顺序和失败分支，所以下层全部 mock（它们自己的
 * 逻辑有各自的测试在覆盖，这里不重复）。
 *
 * 覆盖的编排契约（对照 IngestionService.uploadAndProcess 的实现）：
 * 1. 全链成功：三步按序各调一次，status=VECTORIZED，回执如实回传块数/向量数；
 * 2. 分块失败：DocumentService.chunkAndSave 抛异常 → status=CHUNK_FAILED，
 *    chunkCount=0，且 VectorizationService 绝不被调用（短路，不烧 API 额度）；
 * 3. 向量化失败（抛异常）：embedAndStore 抛异常 → status=EMBED_FAILED，
 *    块数如实回传但 storedPoints=0；
 * 4. 向量化部分失败（不抛异常，failedCount>0）：与 3 同结局，但走的是
 *    "failures 明细"分支而不是异常分支。
 *
 * 三个状态字符串取自 IngestionService 的包级常量（同包测试可直接引用），
 * 避免测试里硬编码魔法字符串——常量改一处、测试跟着对。
 */
class IngestionServiceTest {

    private DocumentService documentService;
    private VectorizationService vectorizationService;
    private DocumentMapper documentMapper;
    private IngestionService ingestionService;

    private static final long DOC_ID = 101L;
    private static final int CHUNKS = 5;

    @BeforeEach
    void setUp() {
        documentService = mock(DocumentService.class);
        vectorizationService = mock(VectorizationService.class);
        documentMapper = mock(DocumentMapper.class);
        ingestionService = new IngestionService(documentService, vectorizationService, documentMapper);
    }

    /** 造一个最小 MultipartFile：upload 只把它转手交给 mock，内容无关紧要。 */
    private MockMultipartFile file() {
        return new MockMultipartFile("file", "report.pdf", "application/pdf", "x".getBytes());
    }

    /** 造一个"上传成功"的 UploadResponse，供各场景复用。 */
    private UploadResponse uploaded() {
        return new UploadResponse(DOC_ID, "报告.pdf", 1234L, "application/pdf",
                "uuid.pdf", true, "上传成功");
    }

    private DocumentChunkResponse chunksOk() {
        return new DocumentChunkResponse(DOC_ID, CHUNKS, 999L);
    }

    private VectorizationResult vectorsOk() {
        return new VectorizationResult(DOC_ID, CHUNKS, CHUNKS, 0, CHUNKS, 1024, List.of());
    }

    @Test
    @DisplayName("全链成功：按 upload → chunkAndSave → embedAndStore 顺序各调一次，状态 VECTORIZED 并落库")
    void fullPipelineSuccess() {
        given(documentService.upload(any())).willReturn(uploaded());
        given(documentService.chunkAndSave(DOC_ID)).willReturn(chunksOk());
        given(vectorizationService.embedAndStore(DOC_ID)).willReturn(vectorsOk());

        IngestionResponse result = ingestionService.uploadAndProcess(file());

        assertEquals(DOC_ID, result.documentId());
        assertEquals(CHUNKS, result.chunkCount());
        assertEquals(CHUNKS, result.storedPoints());
        assertEquals(IngestionService.STATUS_VECTORIZED, result.status());

        // 编排顺序：三步各恰好一次（verify 顺序用 InOrder 更严，这里只验"都发生过"）
        verify(documentService).upload(any());
        verify(documentService).chunkAndSave(DOC_ID);
        verify(vectorizationService).embedAndStore(DOC_ID);

        // 最终状态写入数据库
        verify(documentMapper).updateStatus(DOC_ID, IngestionService.STATUS_VECTORIZED);
    }

    @Test
    @DisplayName("分块失败：chunkAndSave 抛异常 → CHUNK_FAILED，chunkCount=0，且绝不调向量化")
    void chunkFailureShortCircuits() {
        given(documentService.upload(any())).willReturn(uploaded());
        given(documentService.chunkAndSave(DOC_ID))
                .willThrow(new DocumentParseException("PDF 无文字层，无法提取文本"));

        IngestionResponse result = ingestionService.uploadAndProcess(file());

        assertEquals(0, result.chunkCount());
        assertEquals(0, result.storedPoints());
        assertEquals(IngestionService.STATUS_CHUNK_FAILED, result.status());
        // 解析失败是"安全文案"，原因应透传给客户端
        org.junit.jupiter.api.Assertions.assertTrue(
                result.message().contains("无文字层"), "解析失败原因应出现在回执里");

        // 短路：向量化绝不发生，避免白烧百炼额度
        verify(vectorizationService, never()).embedAndStore(anyLong());
        verify(documentMapper).updateStatus(DOC_ID, IngestionService.STATUS_CHUNK_FAILED);
    }

    @Test
    @DisplayName("向量化抛异常：chunks 已入库是有效数据 → EMBED_FAILED，块数如实但 storedPoints=0")
    void embedThrowsException() {
        given(documentService.upload(any())).willReturn(uploaded());
        given(documentService.chunkAndSave(DOC_ID)).willReturn(chunksOk());
        given(vectorizationService.embedAndStore(DOC_ID))
                .willThrow(new RuntimeException("Qdrant 连接超时"));

        IngestionResponse result = ingestionService.uploadAndProcess(file());

        assertEquals(CHUNKS, result.chunkCount(), "分块已成功，块数必须如实回传");
        assertEquals(0, result.storedPoints());
        assertEquals(IngestionService.STATUS_EMBED_FAILED, result.status());

        verify(documentMapper).updateStatus(DOC_ID, IngestionService.STATUS_EMBED_FAILED);
    }

    @Test
    @DisplayName("向量化部分失败（不抛异常）：failedCount>0 → EMBED_FAILED，storedPoints=0")
    void embedPartialFailure() {
        given(documentService.upload(any())).willReturn(uploaded());
        given(documentService.chunkAndSave(DOC_ID)).willReturn(chunksOk());
        // 2 块失败：embedAndStore 内部不抛异常，而是把失败记进 failures 明细
        VectorizationResult partial = new VectorizationResult(
                DOC_ID, CHUNKS, 3, 2, 0, 1024,
                List.of(
                        new EmbeddingBatchResult.ChunkEmbeddingFailure(0, "超时"),
                        new EmbeddingBatchResult.ChunkEmbeddingFailure(4, "限流")));
        given(vectorizationService.embedAndStore(DOC_ID)).willReturn(partial);

        IngestionResponse result = ingestionService.uploadAndProcess(file());

        assertEquals(CHUNKS, result.chunkCount());
        assertEquals(0, result.storedPoints());
        assertEquals(IngestionService.STATUS_EMBED_FAILED, result.status());
        // 回执应交代"有 2 块没成"
        org.junit.jupiter.api.Assertions.assertTrue(result.message().contains("2"),
                "回执应说明有 2 块向量化失败");

        verify(documentMapper).updateStatus(DOC_ID, IngestionService.STATUS_EMBED_FAILED);
    }

    @Test
    @DisplayName("第 1 步上传就失败：异常原样上抛，不标记状态、不碰分块与向量化")
    void uploadFailurePropagates() {
        given(documentService.upload(any()))
                .willThrow(new IllegalArgumentException("不支持的文件类型"));

        org.junit.jupiter.api.Assertions.assertThrows(
                IllegalArgumentException.class,
                () -> ingestionService.uploadAndProcess(file()));

        // 上传都没成功，后续任何步骤都不该发生
        verify(documentService, never()).chunkAndSave(anyLong());
        verify(vectorizationService, never()).embedAndStore(anyLong());
        verify(documentMapper, never()).updateStatus(anyLong(), any());
    }

}
