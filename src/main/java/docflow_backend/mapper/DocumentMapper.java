package docflow_backend.mapper;

import docflow_backend.model.Document;
import org.apache.ibatis.annotations.*;

import java.util.List;

@Mapper
public interface DocumentMapper {

    @Insert("""
        INSERT INTO documents (
            title, file_type, storage_key, original_filename, file_size, status
        )
        VALUES (
            #{title}, #{fileType}, #{storageKey}, #{originalFilename}, #{fileSize}, #{status}
        )
        """)
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int insert(Document document);

    @Select("""
        SELECT id, title, file_type, storage_key, original_filename, file_size, status, created_at
        FROM documents
        WHERE id = #{id}
        """)
    Document findById(Long id);

    @Select("""
        SELECT id, title, file_type, storage_key, original_filename, file_size, status, created_at
        FROM documents
        ORDER BY id DESC
        """)
    List<Document> findAll();

    @Select("""
        SELECT id, title, file_type, storage_key, original_filename, file_size, status, created_at
        FROM documents
        ORDER BY id DESC
        LIMIT #{size} OFFSET #{offset}
        """)
    List<Document> findPage(
            @Param("size") int size,
            @Param("offset") long offset);

    @Select("SELECT COUNT(*) FROM documents")
    long count();

    @Delete("""
    DELETE FROM documents
    WHERE id = #{id}
    """)
    int deleteById(@Param("id") Long id);



    @Update("""
    UPDATE documents
    SET title = #{title},
        file_type = #{fileType}
    WHERE id = #{id}
    """)
    int updateById(
            @Param("id") Long id,
            @Param("title") String title,
            @Param("fileType") String fileType
    );

    /**
     * Day 32：只更新处理状态这一列（入库时的 UPLOADED → CHUNK_FAILED / EMBED_FAILED / VECTORIZED）。
     *
     * 为什么不开"全字段 update"复用：一条龙流程只改状态这一个字段，
     * 沿用 updateById 会要求把 title/fileType 原样传回去——多余参数既容易传错
     * （并发改标题会被旧值覆盖），也让 SQL 的意图变模糊。只改一列就只写一列。
     *
     * 返回影响行数（0 = 文档不存在，由调用方判断；IngestionService 不强校验，
     * 因为调用时文档一定刚 insert 成功过）。
     */
    @Update("""
    UPDATE documents
    SET status = #{status}
    WHERE id = #{id}
    """)
    int updateStatus(
            @Param("id") Long id,
            @Param("status") String status
    );
}
