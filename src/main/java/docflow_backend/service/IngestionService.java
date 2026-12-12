package docflow_backend.service;

import docflow_backend.dto.DocumentChunkResponse;
import docflow_backend.dto.IngestionResponse;
import docflow_backend.dto.UploadResponse;
import docflow_backend.dto.VectorizationResult;
import docflow_backend.exception.DocumentNotFoundException;
import docflow_backend.exception.DocumentParseException;
import docflow_backend.mapper.DocumentMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

/**
 * Day 32：文档入库编排 Service——"上传一条龙"的总指挥。
 *
 * 为什么独立成类而不塞进 DocumentService（沿用 Day 28/29 的取舍，原因更硬）：
 * 1. 循环依赖：VectorizationService 的构造器已经依赖 DocumentService（借 findById
 *    拿 404 语义）。若反过来让 DocumentService 依赖 VectorizationService，就成
 *    A 依赖 B、B 又依赖 A——Spring 启动直接报错。新建本类站在两者之上编排，
 *    DocumentService 和 VectorizationService 一行都不用动；
 * 2. 职责：入库一条龙不是"文档 CRUD"，是独立的业务线；
 * 3. 已验收的 Day 16/24/28 行为零回归风险——本类只是按顺序调用它们。
 *
 * 编排三步（全部复用，零重复实现）：
 * 1. documentService.upload(file)：Day 16 的校验 → 落盘 → 元数据入库；
 * 2. documentService.chunkAndSave(id)：Day 24 的解析 → 清洗 → 分块 → MySQL；
 * 3. vectorizationService.embedAndStore(id)：Day 28 的逐块向量化 → 整批写 Qdrant。
 *
 * 失败语义（Day 32 用户确认的设计）：
 * - 第 1 步失败：原样抛出。空文件 400、落盘失败 500、入库失败补偿后 500，
 *   与 Day 16 的语义完全一致——文档都没建成，谈不上"处理到一半"需要标记；
 * - 第 2 步失败（损坏/加密/扫描件等）：上传本身是成功的，文档和文件保留
 *   （它们是排障证据，不回滚），status=CHUNK_FAILED，返回 201 + 失败原因；
 * - 第 3 步失败（百炼限流/Qdrant 掉线等）：chunks 已在 MySQL 是有效数据，
 *   status=EMBED_FAILED，返回 201 + 原因。Qdrant 由 Day 28 既有策略保证
 *   "有失败块整批不写"，不会出现半批脏数据；修复后重新处理即自愈
 *   （storeDocumentVectors 先删后写，幂等）。
 */
@Service
public class IngestionService {

    private static final Logger log = LoggerFactory.getLogger(IngestionService.class);

    /** 全链成功：文件、chunks、向量全部就位，文档可被语义检索。 */
    static final String STATUS_VECTORIZED = "VECTORIZED";

    /** 解析/分块失败：文件和元数据在，chunks 没有。 */
    static final String STATUS_CHUNK_FAILED = "CHUNK_FAILED";

    /** 向量化失败：文件、元数据、chunks 都在，Qdrant 里没有这篇文档的向量。 */
    static final String STATUS_EMBED_FAILED = "EMBED_FAILED";

    private final DocumentService documentService;
    private final VectorizationService vectorizationService;
    private final DocumentMapper documentMapper;

    public IngestionService(DocumentService documentService,
                            VectorizationService vectorizationService,
                            DocumentMapper documentMapper) {
        this.documentService = documentService;
        this.vectorizationService = vectorizationService;
        this.documentMapper = documentMapper;
    }

    /**
     * 上传一条龙：上传 → 分块 → 向量化，一次调用走完整条链（同步执行）。
     *
     * 为什么同步：文件上限 10 MB / 300 页、块数有限，整条链毫秒级到秒级；
     * 异步需要后台线程池 + 查询任务状态的接口，超出当前项目阶段（不做过度设计）。
     *
     * 为什么返回 201 而不是 4xx/5xx（当后两步失败时）：HTTP 状态码描述的是
     * "上传这件事"的结局——文件已保存、元数据已入库，上传确实成功了；
     * 后两步的成败由 status 字段如实交代。客户端读一个字段就能分流展示，
     * 比让 201/422/500 三种状态码混杂"部分成功"的语义更直白。
     */
    public IngestionResponse uploadAndProcess(MultipartFile file) {
        // 第 1 步：复用 Day 16。失败原样向外抛（400/500 通道不变），
        // 此时文档不存在，没有状态需要标记。
        UploadResponse upload = documentService.upload(file);
        Long id = upload.id();

        // 第 2 步：复用 Day 24（内部自带 @Transactional，先删后插幂等）。
        DocumentChunkResponse chunk;
        try {
            chunk = documentService.chunkAndSave(id);
        } catch (RuntimeException e) {
            return failAfterUpload(id, upload, 0, STATUS_CHUNK_FAILED, "解析分块", e);
        }

        // 第 3 步：复用 Day 28（任一块失败则整批不落 Qdrant）。
        VectorizationResult vector;
        try {
            vector = vectorizationService.embedAndStore(id);
        } catch (RuntimeException e) {
            // 走到这里说明 chunkAndSave 已成功：chunks 是真实产出，如实带出块数。
            return failAfterUpload(id, upload, chunk.totalChunks(), STATUS_EMBED_FAILED, "向量化", e);
        }

        // 百炼单块失败在 embedAndStore 内部被逐块捕获（不抛异常，见 failures 明细）：
        // 有失败块 → 整批未写 Qdrant，chunks 留在 MySQL，修复后重新处理即可。
        if (vector.failedCount() > 0) {
            markStatus(id, STATUS_EMBED_FAILED);
            log.warn("文档 {} 上传并分块成功，但 {}/{} 块向量化失败，本次未写入 Qdrant：{}",
                    id, vector.failedCount(), vector.totalChunks(), vector.failures());
            return new IngestionResponse(id, upload.originalFilename(), upload.size(),
                    chunk.totalChunks(), 0, STATUS_EMBED_FAILED,
                    "上传成功，分块完成（" + chunk.totalChunks() + " 块），但 "
                            + vector.failedCount() + " 块向量化失败，本次未写入 Qdrant");
        }

        markStatus(id, STATUS_VECTORIZED);
        return new IngestionResponse(id, upload.originalFilename(), upload.size(),
                chunk.totalChunks(), vector.storedPoints(), STATUS_VECTORIZED,
                "上传成功：文件已保存、已分块入库，" + vector.storedPoints() + " 个向量已写入 Qdrant");
    }

    /**
     * 第 2/3 步失败后的统一收尾：标记状态 + 如实回执。
     *
     * message 的分寸（与 GlobalExceptionHandler 的 5xx 纪律一致）：
     * - DocumentParseException / IllegalArgumentException / DocumentNotFoundException
     *   的 message 本来就是写给客户端看的安全文案，可以原样放进 201 的 message；
     * - 其余异常（数据库连接、Qdrant gRPC 细节等）的 message 可能带内部信息，
     *   只写日志，响应用通用提示，绝不泄露。
     */
    private IngestionResponse failAfterUpload(Long id,
                                              UploadResponse upload,
                                              int chunkCount,
                                              String status,
                                              String stage,
                                              RuntimeException e) {
        markStatus(id, status);

        boolean safeMessage = e instanceof DocumentParseException
                || e instanceof IllegalArgumentException
                || e instanceof DocumentNotFoundException;
        if (safeMessage) {
            log.warn("文档 {} 上传成功，但{}失败：{}", id, stage, e.getMessage());
            return new IngestionResponse(id, upload.originalFilename(), upload.size(),
                    chunkCount, 0, status,
                    "上传成功，但" + stage + "失败：" + e.getMessage());
        }

        log.error("文档 {} 上传成功，但{}出现内部错误", id, stage, e);
        return new IngestionResponse(id, upload.originalFilename(), upload.size(),
                chunkCount, 0, status,
                "上传成功，但" + stage + "失败：服务器内部错误，请稍后重新处理");
    }

    /**
     * 更新 documents.status。它是"锦上添花"的元数据，不是业务结果的必要组成
     * （响应本身已如实交代结局），所以更新失败只记日志、不让整次处理翻车——
     * 否则会出现"文件/chunks/向量全部写成功，却因一条 UPDATE 失败返回 500"的怪事。
     */
    private void markStatus(Long id, String status) {
        try {
            documentMapper.updateStatus(id, status);
        } catch (RuntimeException e) {
            log.error("文档状态更新失败（不影响已完成的处理结果）：id={}, status={}", id, status, e);
        }
    }
}
