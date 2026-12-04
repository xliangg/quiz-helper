package com.quizhelper.knowledge

import android.content.Context

/**
 * 知识库门面：持有 DB 与内存索引，向 UI / 检索层暴露统一接口。
 *
 * 所有写操作（导入、删除、启停）完成后都会重建索引，保证检索结果与资料状态一致。
 * 重建在调用线程完成，UI 层需放在 Dispatchers.IO 上。
 */
object KnowledgeRepository {

    data class Stats(val docs: Int, val enabledDocs: Int, val chunks: Int)

    data class ImportResult(
        val ok: Boolean,
        val message: String,
        val docId: Long = -1L,
        val chunks: Int = 0
    )

    private var db: KnowledgeDb? = null

    @Volatile
    private var index: Bm25Index? = null

    private val lock = Any()

    fun init(context: Context) {
        if (db != null) return
        synchronized(lock) {
            if (db != null) return
            val opened = KnowledgeDb(context.applicationContext)
            db = opened
            index = Bm25Index(opened.allEnabledChunks())
        }
    }

    private fun requireDb(): KnowledgeDb =
        db ?: throw IllegalStateException("KnowledgeRepository 未初始化")

    fun stats(): Stats {
        val d = requireDb()
        return Stats(d.docCount(), d.enabledDocCount(), d.totalChunkCount())
    }

    fun documents(): List<KnowledgeDoc> = requireDb().listDocuments()

    /** 已启用资料的总片段数；为 0 时不应展示「查资料重答」。 */
    fun enabledChunkCount(): Int = index?.chunks?.size ?: 0

    fun hasEnabledData(): Boolean = enabledChunkCount() > 0

    fun import(title: String, text: String, source: String): ImportResult {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return ImportResult(false, "内容为空")

        val split = Chunker.split(trimmed)
        if (split.chunks.isEmpty()) return ImportResult(false, "没有可用的文本片段")

        val d = requireDb()
        val existing = d.totalChunkCount()
        if (existing + split.chunks.size > Chunker.MAX_CHUNKS) {
            return ImportResult(
                false,
                "片段总数将超过 ${Chunker.MAX_CHUNKS} 段，请拆分资料后再导入"
            )
        }

        val safeTitle = title.trim().ifBlank { "未命名资料" }
        val docId = d.insertDocument(
            title = safeTitle,
            source = source,
            byteSize = trimmed.toByteArray(Charsets.UTF_8).size,
            chunks = split.chunks.map { it.text }
        )
        rebuild()
        return ImportResult(
            ok = true,
            message = "已导入《$safeTitle》：${split.chunks.size} 段（${split.mode.label}模式）",
            docId = docId,
            chunks = split.chunks.size
        )
    }

    fun delete(docId: Long) {
        requireDb().deleteDocument(docId)
        rebuild()
    }

    fun setEnabled(docId: Long, enabled: Boolean) {
        requireDb().setEnabled(docId, enabled)
        rebuild()
    }

    fun clearAll() {
        requireDb().clearAll()
        rebuild()
    }

    fun rebuild() {
        val d = requireDb()
        index = Bm25Index(d.allEnabledChunks())
    }

    /** P2 使用；P1 已可调用以便先验证检索质量。 */
    fun search(query: String, topK: Int = 4): List<Bm25Index.Hit> =
        index?.search(query, topK) ?: emptyList()

    fun close() {
        synchronized(lock) {
            db?.close()
            db = null
            index = null
        }
    }
}
