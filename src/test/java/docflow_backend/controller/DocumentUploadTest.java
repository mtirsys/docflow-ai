package docflow_backend.controller;

import docflow_backend.dto.DocumentChunkResponse;
import docflow_backend.dto.IngestionResponse;
import docflow_backend.dto.UploadResponse;
import docflow_backend.dto.VectorizationResult;
import docflow_backend.exception.DocumentParseException;
import docflow_backend.exception.GlobalExceptionHandler;
import docflow_backend.mapper.DocumentMapper;
import docflow_backend.service.DocumentService;
import docflow_backend.service.IngestionService;
import docflow_backend.service.VectorizationService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Day 32：POST /api/documents/upload 的 HTTP 契约测试。
 *
 * 与 Day 15 版的区别（Day 32 起 upload 换成"一条龙"）：
 * - 旧版测的是"文件落盘 + 元数据入库"，那时 upload() 只干这两件事；
 * - 现在 upload() 委托给 IngestionService.uploadAndProcess()，一条龙走完
 *   解析 → 分块 → MySQL → 向量化 → Qdrant，响应也换成 IngestionResponse。
 *
 * 分层与职责（不重复造轮子）：
 * - 本类只测"HTTP 层把文件交给谁、怎么翻译结局"——所以 mock 掉 IngestionService
 *   （边界外的邻居），按剧本返回三种结局，断言状态码 + IngestionResponse 字段；
 * - "文件真的落盘""分块真的入库""向量真的写进 Qdrant"这些是 DocumentService /
 *   VectorizationService 既有测试的职责，本类不重复；
 * - IngestionService 内部的编排顺序、失败分支、状态流转，由
 *   IngestionServiceTest（真实 IngestionService + mock 下层）单独覆盖。
 */
class DocumentUploadTest {

    private MockMvc mockMvc;
    private IngestionService ingestionService;

    @BeforeEach
    void setUp() {
        ingestionService = mock(IngestionService.class);
        mockMvc = MockMvcBuilders
                .standaloneSetup(new DocumentController(
                        mock(DocumentService.class), ingestionService))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    @Test
    @DisplayName("一条龙成功：201 + VECTORIZED，chunkCount 与 storedPoints 一致")
    void uploadSuccessReturnsVectorized() throws Exception {
        byte[] content = "%PDF-1.4 fake".getBytes();
        given(ingestionService.uploadAndProcess(any()))
                .willReturn(new IngestionResponse(101L, "季度报告.pdf", content.length,
                        5, 5, "VECTORIZED", "上传成功"));

        mockMvc.perform(multipart("/api/documents/upload")
                        .file(new MockMultipartFile("file", "季度报告.pdf", "application/pdf", content)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.documentId").value(101))
                .andExpect(jsonPath("$.originalFilename").value("季度报告.pdf"))
                .andExpect(jsonPath("$.chunkCount").value(5))
                .andExpect(jsonPath("$.storedPoints").value(5))
                .andExpect(jsonPath("$.status").value("VECTORIZED"))
                .andExpect(jsonPath("$.message").value("上传成功"));

        verify(ingestionService).uploadAndProcess(any());
    }

    @Test
    @DisplayName("解析失败：仍是 201（上传本身成功），status=CHUNK_FAILED 且 chunkCount=0")
    void uploadParseFailureReturnsChunkFailed() throws Exception {
        byte[] content = "broken".getBytes();
        given(ingestionService.uploadAndProcess(any()))
                .willReturn(new IngestionResponse(102L, "坏.pdf", content.length,
                        0, 0, "CHUNK_FAILED", "上传成功，但解析分块失败"));

        mockMvc.perform(multipart("/api/documents/upload")
                        .file(new MockMultipartFile("file", "坏.pdf", "application/pdf", content)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("CHUNK_FAILED"))
                .andExpect(jsonPath("$.chunkCount").value(0))
                .andExpect(jsonPath("$.storedPoints").value(0));
    }

    @Test
    @DisplayName("向量化失败：201 + EMBED_FAILED，chunkCount 有值但 storedPoints=0")
    void uploadEmbedFailureReturnsEmbedFailed() throws Exception {
        byte[] content = "fine".getBytes();
        given(ingestionService.uploadAndProcess(any()))
                .willReturn(new IngestionResponse(103L, "好.pdf", content.length,
                        4, 0, "EMBED_FAILED", "上传成功，分块完成，但向量化失败"));

        mockMvc.perform(multipart("/api/documents/upload")
                        .file(new MockMultipartFile("file", "好.pdf", "application/pdf", content)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("EMBED_FAILED"))
                .andExpect(jsonPath("$.chunkCount").value(4))
                .andExpect(jsonPath("$.storedPoints").value(0));
    }
}
