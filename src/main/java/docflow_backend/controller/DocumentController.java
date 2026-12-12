package docflow_backend.controller;

import docflow_backend.dto.DocumentChunkResponse;
import docflow_backend.dto.DocumentContentResponse;
import docflow_backend.dto.DocumentDownload;
import docflow_backend.dto.DocumentRequest;
import docflow_backend.dto.DocumentPageResponse;
import docflow_backend.dto.IngestionResponse;
import docflow_backend.dto.UploadCheckResponse;
import docflow_backend.model.Document;
import docflow_backend.service.DocumentService;
import docflow_backend.service.IngestionService;
import jakarta.validation.Valid;
import org.springframework.core.io.Resource;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.MediaTypeFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * Day 10 之后，Controller 里不再出现任何"查不到就手写 404"的分支：
 * - 文档不存在：Service 抛 DocumentNotFoundException，GlobalExceptionHandler 统一返回 404；
 * - 参数校验失败：@Valid 触发 MethodArgumentNotValidException，统一返回 400；
 * - 其他意外：统一返回 500（不泄露内部信息）。
 * Controller 因此只剩"接收请求 + 调用业务 + 包装成功响应"三件事。
 */
@RestController
@RequestMapping("/api/documents")
public class DocumentController {

    private final DocumentService documentService;
    private final IngestionService ingestionService;

    public DocumentController(DocumentService documentService,
                              IngestionService ingestionService) {
        this.documentService = documentService;
        this.ingestionService = ingestionService;
    }

    @PostMapping
    public ResponseEntity<Map<String, Object>> create(
            @Valid @RequestBody DocumentRequest request) {

        Document document = toDocument(request);
        Long id = documentService.create(document);

        return ResponseEntity.status(HttpStatus.CREATED)
                .body(Map.of(
                        "message", "created",
                        "id", id
                ));
    }

    /**
     * Day 13：基础文件上传验证接口。
     *
     * 和 create() 的关键区别：请求不是 JSON，而是 multipart/form-data（表单），
     * 所以参数上没有 @RequestBody，改用 @RequestParam("file") 从表单里取名为 file 的文件字段。
     * MultipartFile 就是 Spring 给这个字段的包装：文件名、大小、Content-Type、内容流都在里面。
     *
     * Controller 依旧只做三件事：接收请求 → 调用业务 → 包装成功响应。
     * 所有"什么样的文件算合法"的判断都在 DocumentService 里，
     * 失败时抛 IllegalArgumentException，由 GlobalExceptionHandler 统一翻译成 400。
     */
    @PostMapping("/upload-check")
    public ResponseEntity<UploadCheckResponse> uploadCheck(
            @RequestParam("file") MultipartFile file) {

        UploadCheckResponse result = documentService.checkUploadedFile(file);

        return ResponseEntity.ok(result);
    }

    /**
     * Day 16 建立上传接口；Day 32 起接上"一条龙"：上传成功后自动完成
     * 解析 → 清洗 → 分块 → MySQL → 向量化 → Qdrant，不再需要手动调
     * POST /{id}/chunks（老接口保留，语义不变，重复调用依然幂等）。
     *
     * 编排全部在 IngestionService（业务不进 Controller 的老规矩不变）：
     * - 第 1 步（校验/落盘/元数据）失败 → 400/500，与 Day 16 语义完全一致；
     * - 第 2/3 步失败 → 仍返回 201（上传本身成功了），status 字段如实交代
     *   CHUNK_FAILED / EMBED_FAILED，失败原因在 message——客户端一个字段分流。
     *
     * 响应换成 IngestionResponse：多带 chunkCount / storedPoints / status，
     * 让用户一眼看到"这篇文档处理到哪一步、能不能被检索到"。
     */
    @PostMapping("/upload")
    public ResponseEntity<IngestionResponse> upload(
            @RequestParam("file") MultipartFile file) {

        return ResponseEntity.status(HttpStatus.CREATED)
                .body(ingestionService.uploadAndProcess(file));
    }

    /**
     * Day 17：文件下载，和 upload() 是一对镜像——upload 收文件，download 发文件。
     *
     * 返回类型必须是 ResponseEntity<Resource>，响应体只能装文件的原始字节：
     * - 响应体 = Resource（文件内容本身，由 Tomcat 边读边发，不进内存堆）；
     * - 响应头负责"教浏览器怎么对待这坨字节"：
     *   Content-Type 说明"是什么"（如 application/pdf）；
     *   Content-Disposition: attachment 说明"存下来，别当网页显示"，并带上原始文件名。
     *
     * 两个"来源选择"：
     * - Content-Type 不用数据库的 file_type（大写的"PDF"是我们自己的显示分类，
     *   不是浏览器认识的 MIME 类型），而是按 originalFilename 的扩展名查
     *   Spring 内置 MIME 表（MediaTypeFactory，随 jar 走，任何机器结果一致），
     *   查不到兜底为 application/octet-stream（浏览器对它的标准反应就是下载）；
     * - 文件名不碰磁盘路径：originalFilename 只进响应头给浏览器看，
     *   磁盘定位早在 Service 里由 storageKey 完成了。
     *
     * 路由说明：/{id} 只匹配一段路径（/15），/{id}/download 是两段（/15/download），
     * Spring 按段数精确匹配，互不干扰。
     *
     * 失败路径全部交给既有机制：文档不存在或文件丢失 → Service 抛
     * DocumentNotFoundException → GlobalExceptionHandler → 404，本方法零分支。
     */
    @GetMapping("/{id}/download")
    public ResponseEntity<Resource> download(@PathVariable Long id) {
        DocumentDownload download = documentService.download(id);

        MediaType contentType = MediaTypeFactory
                .getMediaType(download.originalFilename())
                .orElse(MediaType.APPLICATION_OCTET_STREAM);

        // filename(name, charset) 重载：ASCII 名字输出 filename="report.pdf"，
        // 中文名字（如 季度报告.pdf）自动按 RFC 5987 编码成 filename*=UTF-8''...，
        // 浏览器都认识。手工拼这个头容易拼错引号和编码，交给构造器。
        ContentDisposition disposition = ContentDisposition
                .attachment()
                .filename(download.originalFilename(), StandardCharsets.UTF_8)
                .build();

        return ResponseEntity.ok()
                .contentType(contentType)
                .header(HttpHeaders.CONTENT_DISPOSITION, disposition.toString())
                .body(download.resource());
    }

    /**
     * Day 19：读取文档内容（目前仅支持 Markdown）。
     *
     * 和 download() 是一对"内容"兄弟，分工不同：
     * - download 把文件当字节流搬运（Content-Disposition 触发浏览器保存）；
     * - 这里把文件内容读成文本放进 JSON，客户端（如前端渲染器）拿到即可用，
     *   响应自然就是 200 + JSON，无需设置任何特殊响应头。
     *
     * 返回类型是 record DTO：Jackson 自动把 id / originalFilename / content /
     * characterCount 序列化成 JSON 字段，storageKey 等内部细节不会出现。
     *
     * 失败路径与全项目一致：文档不存在或文件丢失 → 404；类型不支持 → 400；
     * 存储故障 → 500。全部由 GlobalExceptionHandler 翻译，本方法零分支。
     */
    @GetMapping("/{id}/content")
    public DocumentContentResponse readContent(@PathVariable Long id) {
        return documentService.readContent(id);
    }

    /**
     * Day 24：触发文档分块并保存——"为 RAG 备料"的入口。
     *
     * 为什么开新接口而不塞进 GET /{id}/content：
     * - GET 的语义是"读"，读一万次也不该改数据库；分块落库是"写"，
     *   塞进 GET 等于把缓存写穿透进读接口，违反最小意外原则；
     * - 客户端可能想先把文档全部读一遍，再决定对哪些做分块——
     *   读和备料是两个动作，就该是两个按钮；
     * - readContent 对外行为零变化，老客户端完全无感。
     *
     * POST /{id}/chunks 用路径表达"对哪篇文档做什么"，幂等性由 Service 的
     * "先删后插"保证：重复调用得到同一套块，不会越积越多。
     *
     * 失败路径全走既有通道：文档不存在/文件丢 → 404；类型不支持 → 400；
     * 解析失败 → 422；落库失败 → 500。本方法零分支。
     */
    @PostMapping("/{id}/chunks")
    public ResponseEntity<DocumentChunkResponse> chunk(@PathVariable Long id) {
        DocumentChunkResponse response = documentService.chunkAndSave(id);

        // 201 Created：这次调用确实"创建"了一批块资源（upload 同款语义）。
        return ResponseEntity.status(HttpStatus.CREATED).body(response);
    }

    @GetMapping
    public DocumentPageResponse findAll(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "10") int size) {

        return documentService.findPage(page, size);
    }

    @GetMapping("/{id}")
    public Document findById(
            @PathVariable Long id) {

        return documentService.findById(id);
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Map<String, Object>> delete(@PathVariable Long id) {
        documentService.delete(id);

        return ResponseEntity.ok(
                Map.of("message", "deleted", "id", id)
        );
    }

    @PutMapping("/{id}")
    public ResponseEntity<Map<String, Object>> update(
            @PathVariable Long id,
            @Valid @RequestBody DocumentRequest request) {

        documentService.update(id, toDocument(request));

        return ResponseEntity.ok(
                Map.of("message", "updated", "id", id)
        );
    }

    /**
     * 把请求 DTO 转换为业务层使用的 Document 实体。
     * 只搬 title 和 fileType，id、status、createdAt 始终由服务端掌控。
     */
    private Document toDocument(DocumentRequest request) {
        Document document = new Document();
        document.setTitle(request.getTitle());
        document.setFileType(request.getFileType());
        return document;
    }
}
