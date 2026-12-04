package com.quizhelper.knowledge

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/** 一份导入的资料。 */
data class KnowledgeDoc(
    val id: Long,
    val title: String,
    val source: String,
    val byteSize: Int,
    val chunkCount: Int,
    val enabled: Boolean,
    val addedAt: Long
)

/** 资料切分后的一个片段，携带所属资料标题便于引用展示。 */
data class KnowledgeChunk(
    val id: Long,
    val docId: Long,
    val docTitle: String,
    val seq: Int,
    val text: String,
    val preview: String
)

/**
 * 知识库存储。
 *
 * 只用两张表：documents / chunks。倒排索引不落库，启动时从 chunks 重建到内存，
 * 这样增删资料后无需维护两套一致性。
 */
class KnowledgeDb(context: Context) :
    SQLiteOpenHelper(context.applicationContext, DB_NAME, null, DB_VERSION) {

    override fun onConfigure(db: SQLiteDatabase) {
        // 必须每个连接都开，否则 ON DELETE CASCADE 不生效
        db.setForeignKeyConstraintsEnabled(true)
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE documents (
              id INTEGER PRIMARY KEY AUTOINCREMENT,
              title TEXT NOT NULL,
              source TEXT,
              byte_size INTEGER DEFAULT 0,
              chunk_count INTEGER DEFAULT 0,
              enabled INTEGER DEFAULT 1,
              added_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE chunks (
              id INTEGER PRIMARY KEY AUTOINCREMENT,
              doc_id INTEGER NOT NULL,
              seq INTEGER NOT NULL,
              text TEXT NOT NULL,
              preview TEXT,
              FOREIGN KEY(doc_id) REFERENCES documents(id) ON DELETE CASCADE
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX idx_chunks_doc ON chunks(doc_id)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // P1 为首个版本，暂无迁移逻辑
    }

    /** 单事务写入资料与全部片段，返回资料 id。 */
    fun insertDocument(title: String, source: String, byteSize: Int, chunks: List<String>): Long {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val docId = db.insertOrThrow("documents", null, ContentValues().apply {
                put("title", title)
                put("source", source)
                put("byte_size", byteSize)
                put("chunk_count", chunks.size)
                put("enabled", 1)
                put("added_at", System.currentTimeMillis())
            })
            chunks.forEachIndexed { index, text ->
                db.insertOrThrow("chunks", null, ContentValues().apply {
                    put("doc_id", docId)
                    put("seq", index + 1)
                    put("text", text)
                    put("preview", text.take(40).replace('\n', ' '))
                })
            }
            db.setTransactionSuccessful()
            return docId
        } finally {
            db.endTransaction()
        }
    }

    fun listDocuments(): List<KnowledgeDoc> {
        val out = ArrayList<KnowledgeDoc>()
        readableDatabase.query(
            "documents", null, null, null, null, null, "added_at DESC"
        ).use { c ->
            while (c.moveToNext()) {
                out.add(
                    KnowledgeDoc(
                        id = c.getLong(c.getColumnIndexOrThrow("id")),
                        title = c.getString(c.getColumnIndexOrThrow("title")) ?: "",
                        source = c.getString(c.getColumnIndexOrThrow("source")) ?: "",
                        byteSize = c.getInt(c.getColumnIndexOrThrow("byte_size")),
                        chunkCount = c.getInt(c.getColumnIndexOrThrow("chunk_count")),
                        enabled = c.getInt(c.getColumnIndexOrThrow("enabled")) == 1,
                        addedAt = c.getLong(c.getColumnIndexOrThrow("added_at"))
                    )
                )
            }
        }
        return out
    }

    /** 只为「启用」的资料取片段，停用的资料不参与检索。 */
    fun allEnabledChunks(): List<KnowledgeChunk> {
        val sql = """
            SELECT c.id, c.doc_id, c.seq, c.text, c.preview, d.title
            FROM chunks c JOIN documents d ON d.id = c.doc_id
            WHERE d.enabled = 1
            ORDER BY c.doc_id, c.seq
        """.trimIndent()
        val out = ArrayList<KnowledgeChunk>()
        readableDatabase.rawQuery(sql, null).use { c ->
            while (c.moveToNext()) {
                out.add(
                    KnowledgeChunk(
                        id = c.getLong(0),
                        docId = c.getLong(1),
                        seq = c.getInt(2),
                        text = c.getString(3) ?: "",
                        preview = c.getString(4) ?: "",
                        docTitle = c.getString(5) ?: ""
                    )
                )
            }
        }
        return out
    }

    fun deleteDocument(id: Long) {
        writableDatabase.delete("documents", "id = ?", arrayOf(id.toString()))
    }

    fun setEnabled(id: Long, enabled: Boolean) {
        writableDatabase.update(
            "documents",
            ContentValues().apply { put("enabled", if (enabled) 1 else 0) },
            "id = ?",
            arrayOf(id.toString())
        )
    }

    fun clearAll() {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("chunks", null, null)
            db.delete("documents", null, null)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun docCount(): Int = scalar("SELECT COUNT(*) FROM documents")

    fun enabledDocCount(): Int = scalar("SELECT COUNT(*) FROM documents WHERE enabled = 1")

    fun totalChunkCount(): Int = scalar("SELECT COUNT(*) FROM chunks")

    private fun scalar(sql: String): Int {
        readableDatabase.rawQuery(sql, null).use { c ->
            return if (c.moveToFirst()) c.getInt(0) else 0
        }
    }

    companion object {
        private const val DB_NAME = "quiz_knowledge.db"
        private const val DB_VERSION = 1
    }
}
