package docflow_backend.dto;

/**
 * Day 32：POST /api/documents/upload 的新响应——"一条龙处理到哪一步了"的回执。
 *
 * 与 UploadResponse（Day 15，只到"文件保存 + 元数据入库"）的关系：
 * 上传接口从 Day 32 起接上了分块和向量化，回执也要如实交代整条链的结局。
 * UploadResponse 本身不动（upload() 内部还在用它当中间产物），对外换成本类。
 *
 * 字段取舍（每个字段都回答用户关心的一个问题）：
 * - documentId：这篇文档的编号，后续检索/问答/排查都靠它；
 * - originalFilename / size：与 UploadResponse 口径一致，客户端展示用；
 * - chunkCount：分块落 MySQL 的块数（0 = 没切出来或没走到这步）；
 * - storedPoints：实际写入 Qdrant 的向量数（Day 28 约定：要么全成、要么 0，
 *   出现中间值说明设计被破坏）；
 * - status：处理到哪一步（VECTORIZED / CHUNK_FAILED / EMBED_FAILED），
 *   与 documents.status 列同值，客户端和数据库看到的结论一致；
 * - message：人话版结局，失败时带原因（安全类异常的原文，内部错误只给通用提示）。
 *
 * 刻意不返回 storageKey：Day 15 的老响应返回它是因为当时那是全部产出；
 * 现在客户端关心的是"能不能检索到"，storageKey 属于内部细节，不再外泄。
 */
public record IngestionResponse(
        Long documentId,
        String originalFilename,
        long size,
        int chunkCount,
        int storedPoints,
        String status,
        String message
) {
}
