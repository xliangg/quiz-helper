# 答题助手 quiz_helper · P1 + P2 + P3 代码文档

> 文档版本：0.2.0（P3）  
> 生成时间：2026-12-04 22:55  
> 编译状态：`./gradlew assembleDebug` BUILD SUCCESSFUL  
> 设计文档：[RAG-DESIGN.md](./RAG-DESIGN.md)
>
> 文件名沿用 P1+P2 时期的历史命名，内容已包含 P3。

## 0. 文档说明

本文档收录 **P1（知识库数据层 + 管理页 + 文本导入）**、**P2（检索 + 提示词注入 + 引用展示）**
与 **P3（卡片查资料重答 + 长按悬浮球）** 的全部代码，均为工程中的真实文件，不是伪代码。

第 5 节中的 `OverlayController`、`CaptureCoordinator`、设置页等文件是 **P2 时期快照**，
标题下均标注了提示；P3 改过的文件以第 6.6 节为准。

阅读建议：

1. 先看第 1 节的数据流和第 2 节的表结构，理解「离线建库 / 在线检索」的分工；
2. P1 关注 `Chunker`（切分质量直接决定检索效果）与 `KnowledgeDb`（事务与级联删除）；
3. P2 关注 `Retriever` 的两道收敛（分数阈值、总长上限）与 `QuizClient` 的降级策略；
4. P3 只看第 6 节：手势状态机、截图缓存的三条约束、按钮的显示条件；
5. 第 7 节有完整的构建、安装与验证步骤。

---

## 1. 总体架构

```
【P1 离线建库】
  txt / md 文件 ─┐
  粘贴文本 ──────┼─→ TextImporter ─→ Chunker ─→ KnowledgeDb(SQLite) ─→ Bm25Index(内存)
  相册/拍照(P4) ─┘   编码探测        题库/文本      两表 + 事务          倒排 + BM25

【P2 在线答题】
  点悬浮球
     ↓ 隐藏悬浮窗后截屏（MediaProjection）
  整屏截图
     ↓
  ① 读题：VisionGateway.extractQuestion（非流式，max_tokens=300）
     ↓ question 文本
  ② 检索：Retriever.retrieve（BM25 top-k，score≥0.15，总长≤1600 字）
     ↓ List<Reference>（带 1..N 编号）
  ③ 作答：VisionGateway.buildKnowledgePrompt（资料 + 作答要求）
     ↓ 视觉模型
  {answer, explanation, cite[], confidence}
     ↓
  答案卡片：答案 + 解析 + 「依据 ①《xx》第N段」→ 点击展开原文
```

P2 的三处兜底：

| 失败点 | 行为 |
|---|---|
| 读题失败（超时/解析失败） | 忽略异常，`query` 为空，直接走纯看图作答 |
| 检索无命中（top-1 < 0.15） | 不注入任何资料，走纯看图作答，卡片不显示依据 |
| 模型返回的 cite 越界 | 只保留 1..N 范围内的编号，其余丢弃，不会显示不存在的出处 |

---

## 2. 数据模型

```sql
CREATE TABLE documents (
  id          INTEGER PRIMARY KEY AUTOINCREMENT,
  title       TEXT NOT NULL,           -- 显示名，默认取文件名
  source      TEXT,                    -- file / paste / image
  byte_size   INTEGER DEFAULT 0,
  chunk_count INTEGER DEFAULT 0,
  enabled     INTEGER DEFAULT 1,       -- 单份资料可临时停用
  added_at    INTEGER NOT NULL
);

CREATE TABLE chunks (
  id      INTEGER PRIMARY KEY AUTOINCREMENT,
  doc_id  INTEGER NOT NULL,
  seq     INTEGER NOT NULL,            -- 第几段，用于「第 N 段」
  text    TEXT NOT NULL,
  preview TEXT,                        -- 首 40 字
  FOREIGN KEY(doc_id) REFERENCES documents(id) ON DELETE CASCADE
);
CREATE INDEX idx_chunks_doc ON chunks(doc_id);
```

两个容易踩的点：

1. **外键级联必须在每个连接上开启**（`onConfigure` 里 `setForeignKeyConstraintsEnabled(true)`），
   否则删除 documents 不会带走 chunks，索引里会残留孤儿片段。
2. **倒排索引不落库**，启动时从 `chunks` 重建。这样增删资料只需重建一次，
   不存在「库与索引不一致」的第二套状态。

---

## 3. P1：知识库（建库）

### 3.1 新增文件

| 文件 | 行数 | 作用 |
|---|---|---|
| `app/src/main/java/com/quizhelper/knowledge/KnowledgeDb.kt` | 193 | SQLiteOpenHelper：documents / chunks 两张表，单事务写入、外键级联删除、只取启用资料。 |
| `app/src/main/java/com/quizhelper/knowledge/Chunker.kt` | 201 | 切分器：自动判别题库/长文本，题库按题号切块，文本按段落聚合 + 80 字重叠。 |
| `app/src/main/java/com/quizhelper/knowledge/Bm25Index.kt` | 110 | 内存倒排索引：中文 2-gram + ASCII 整词，BM25（k1=1.2, b=0.75），返回归一化分数。 |
| `app/src/main/java/com/quizhelper/knowledge/KnowledgeRepository.kt` | 117 | 知识库门面：持有 DB 与索引，导入/删除/启停后自动重建，向上暴露 search()。 |
| `app/src/main/java/com/quizhelper/knowledge/TextImporter.kt` | 81 | 文本读取：Uri 读取、UTF-8/UTF-16/GBK 探测、8MB 上限。 |
| `app/src/main/java/com/quizhelper/ui/KnowledgeActivity.kt` | 296 | 知识库页面：统计、列表、导入（文件/粘贴）、启停、删除、清空。 |
| `app/src/main/res/layout/activity_knowledge.xml` | 136 | 知识库页布局：头部、统计、隐私提示、列表、空状态、清空入口。 |
| `app/src/main/res/layout/item_knowledge_doc.xml` | 52 | 资料列表项：标题、元信息、启用开关、删除。 |
| `app/src/main/res/layout/dialog_import_text.xml` | 42 | 粘贴文本弹窗：标题 + 多行内容。 |
| `app/src/main/res/drawable/bg_doc_item.xml` | 6 | 列表项白色圆角背景。 |

### 3.2 完整代码

### `app/src/main/java/com/quizhelper/knowledge/KnowledgeDb.kt`
> SQLiteOpenHelper：documents / chunks 两张表，单事务写入、外键级联删除、只取启用资料。

```kotlin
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
```

### `app/src/main/java/com/quizhelper/knowledge/Chunker.kt`
> 切分器：自动判别题库/长文本，题库按题号切块，文本按段落聚合 + 80 字重叠。

```kotlin
package com.quizhelper.knowledge

/**
 * 文本切分器。
 *
 * 两种模式自动判别：
 * - [Mode.QA]    题库：识别「1. /（1） / 一、」等题号，按题目边界切块，使一块内包含
 *                题干、选项、答案与解析。命中检索时模型能直接看到标准答案。
 * - [Mode.PROSE] 讲义/教材：按段落聚合到目标长度，再按句子二次切分并保留重叠。
 */
object Chunker {

    enum class Mode(val label: String) {
        QA("题库"),
        PROSE("文本")
    }

    data class Chunk(val seq: Int, val text: String, val preview: String)

    data class Result(val chunks: List<Chunk>, val mode: Mode)

    /** 单块目标字数。 */
    const val DEFAULT_MAX_CHARS = 500

    /** 相邻块重叠字数，避免答案被切断在边界。 */
    const val DEFAULT_OVERLAP = 80

    /** 内存索引的硬上限，超过会导致启动重建过慢、内存占用过高。 */
    const val MAX_CHUNKS = 3000

    private val QA_MARKERS = listOf(
        "【答案】", "答案：", "答案:", "正确答案", "参考答案", "【解析】", "解析：", "解析:"
    )

    /** 行首题号：1. / 1、 / 1) / 1） / （1） / (1) / 一、 */
    private val QUESTION_START = Regex(
        "(?m)^[ \\t]*(?:\\d{1,3}[.、)）]|[（(]\\d{1,3}[)）]|[一二三四五六七八九十]{1,3}、)"
    )

    private val PARAGRAPH_BREAK = Regex("\\n\\s*\\n")

    private val SENTENCE_BREAK = Regex("(?<=[。！？；!?;\\n])")

    /**
     * 判别是否为题库资料。
     *
     * 先看答案/解析标记的数量；标记不足时，再要求「大量题号 + 至少一个答案标记」，
     * 避免把带编号的目录误判成题库。
     */
    fun detectQaMode(text: String): Boolean {
        val markerHits = QA_MARKERS.sumOf { countOf(text, it) }
        if (markerHits >= 3) return true
        val questionStarts = QUESTION_START.findAll(text).count()
        return questionStarts >= 8 && markerHits >= 1
    }

    fun split(
        raw: String,
        maxChars: Int = DEFAULT_MAX_CHARS,
        overlap: Int = DEFAULT_OVERLAP
    ): Result {
        val text = raw.replace("\r\n", "\n").replace('\r', '\n').trim()
        if (text.isEmpty()) return Result(emptyList(), Mode.PROSE)

        val qa = detectQaMode(text)
        val blocks = if (qa) {
            splitByQuestion(text, maxChars, overlap)
        } else {
            splitByParagraph(text, maxChars, overlap)
        }

        val chunks = ArrayList<Chunk>(blocks.size)
        var seq = 0
        for (block in blocks) {
            val t = block.trim()
            if (t.length < 2) continue
            seq++
            chunks.add(Chunk(seq, t, t.take(40).replace('\n', ' ')))
            if (chunks.size >= MAX_CHUNKS) break
        }
        return Result(chunks, if (qa) Mode.QA else Mode.PROSE)
    }

    // ---------- 题库模式 ----------

    private fun splitByQuestion(text: String, maxChars: Int, overlap: Int): List<String> {
        val matches = QUESTION_START.findAll(text).toList()
        if (matches.size < 3) return splitByParagraph(text, maxChars, overlap)

        val out = ArrayList<String>()

        // 首个题号之前的内容（标题、说明）单独成块
        val firstStart = matches.first().range.first
        if (firstStart > 0) {
            val head = text.substring(0, firstStart).trim()
            if (head.length >= 20) out.add(head)
        }

        for ((i, m) in matches.withIndex()) {
            val start = m.range.first
            val end = if (i + 1 < matches.size) matches[i + 1].range.first else text.length
            val block = text.substring(start, end).trim()
            if (block.isEmpty()) continue
            if (block.length <= maxChars * 6 / 5) {
                out.add(block)
            } else {
                out.addAll(splitLong(block, maxChars, overlap))
            }
        }
        return out
    }

    // ---------- 长文本模式 ----------

    private fun splitByParagraph(text: String, maxChars: Int, overlap: Int): List<String> {
        val paragraphs = text.split(PARAGRAPH_BREAK)
            .map { it.trim() }
            .filter { it.isNotEmpty() }

        val out = ArrayList<String>()
        val buffer = StringBuilder()

        for (p in paragraphs) {
            if (p.length > maxChars) {
                if (buffer.isNotEmpty()) {
                    out.add(buffer.toString().trim())
                    buffer.clear()
                }
                out.addAll(splitLong(p, maxChars, overlap))
                continue
            }
            if (buffer.isNotEmpty() && buffer.length + 1 + p.length > maxChars) {
                val prev = buffer.toString()
                out.add(prev.trim())
                buffer.clear()
                val tail = tailOverlap(prev, overlap)
                if (tail.isNotEmpty()) buffer.append(tail).append('\n')
            }
            if (buffer.isNotEmpty()) buffer.append('\n')
            buffer.append(p)
        }
        if (buffer.isNotBlank()) out.add(buffer.toString().trim())
        return out
    }

    /** 单段超长时按句子切，仍超长再按字数硬切（带重叠）。 */
    private fun splitLong(block: String, maxChars: Int, overlap: Int): List<String> {
        val out = ArrayList<String>()
        val sentences = block.split(SENTENCE_BREAK)
            .map { it.trim() }
            .filter { it.isNotEmpty() }

        var buffer = StringBuilder()

        for (s in sentences) {
            if (s.length > maxChars) {
                if (buffer.isNotEmpty()) {
                    out.add(buffer.toString().trim())
                    buffer = StringBuilder()
                }
                var i = 0
                while (i < s.length) {
                    val end = minOf(i + maxChars, s.length)
                    out.add(s.substring(i, end))
                    if (end >= s.length) break
                    i = maxOf(end - overlap, i + 1)
                }
                continue
            }
            if (buffer.isNotEmpty() && buffer.length + s.length > maxChars) {
                val prev = buffer.toString()
                out.add(prev.trim())
                buffer = StringBuilder()
                val tail = tailOverlap(prev, overlap)
                if (tail.isNotEmpty()) buffer.append(tail)
            }
            buffer.append(s)
        }
        if (buffer.isNotBlank()) out.add(buffer.toString().trim())
        return out
    }

    /** 取末尾重叠部分，尽量从一个完整句子开始，避免半句开头。 */
    private fun tailOverlap(s: String, overlap: Int): String {
        if (overlap <= 0) return ""
        if (s.length <= overlap) return s
        val tail = s.takeLast(overlap)
        val cut = tail.indexOfFirst { it == '。' || it == '！' || it == '？' || it == '；' || it == '\n' }
        return if (cut in 0 until tail.length - 1) tail.substring(cut + 1) else tail
    }

    private fun countOf(haystack: String, needle: String): Int {
        var index = haystack.indexOf(needle)
        var count = 0
        while (index >= 0) {
            count++
            index = haystack.indexOf(needle, index + needle.length)
        }
        return count
    }
}
```

### `app/src/main/java/com/quizhelper/knowledge/Bm25Index.kt`
> 内存倒排索引：中文 2-gram + ASCII 整词，BM25（k1=1.2, b=0.75），返回归一化分数。

```kotlin
package com.quizhelper.knowledge

import kotlin.math.ln

/**
 * 内存倒排索引 + BM25 打分。
 *
 * 中文按 2-gram 切分（「牛顿第一定律」→ 牛顿/顿第/第一/一定/定律），连续英文字母与
 * 数字整体作为一个 token。这样不需要分词词典，专有名词、公式名、数值也能命中。
 *
 * 构建一次的成本与片段数线性相关，3000 段约几百毫秒，只在导入/启停资料后重建。
 */
class Bm25Index(val chunks: List<KnowledgeChunk>) {

    /** score 为归一化到 0~1 的分数，可直接用于「资料是否相关」的阈值判断。 */
    data class Hit(val chunk: KnowledgeChunk, val score: Double, val rawScore: Double)

    private class Posting(val doc: Int, val tf: Int)

    private val postings = HashMap<String, ArrayList<Posting>>()
    private val docFreq = HashMap<String, Int>()
    private val lengths = IntArray(chunks.size)
    private val avgLength: Double

    init {
        var total = 0
        chunks.forEachIndexed { index, chunk ->
            val tokens = tokenize(chunk.text)
            lengths[index] = tokens.size
            total += tokens.size

            val tf = HashMap<String, Int>()
            for (t in tokens) tf[t] = (tf[t] ?: 0) + 1
            for ((token, count) in tf) {
                postings.getOrPut(token) { ArrayList() }.add(Posting(index, count))
                docFreq[token] = (docFreq[token] ?: 0) + 1
            }
        }
        avgLength = if (chunks.isEmpty()) 0.0 else total.toDouble() / chunks.size
    }

    fun search(query: String, topK: Int = 4): List<Hit> {
        if (chunks.isEmpty() || query.isBlank() || topK <= 0) return emptyList()

        val queryTokens = tokenize(query).toSet()
        if (queryTokens.isEmpty()) return emptyList()

        val scores = HashMap<Int, Double>()
        for (token in queryTokens) {
            val list = postings[token] ?: continue
            val df = docFreq[token] ?: list.size
            val idf = ln(1.0 + (chunks.size - df + 0.5) / (df + 0.5))
            for (p in list) {
                val lenNorm = 1 - B + B * (lengths[p.doc].toDouble() / (if (avgLength > 0) avgLength else 1.0))
                val score = idf * (p.tf * (K1 + 1)) / (p.tf + K1 * lenNorm)
                scores[p.doc] = (scores[p.doc] ?: 0.0) + score
            }
        }
        if (scores.isEmpty()) return emptyList()

        val top = scores.entries
            .sortedByDescending { it.value }
            .take(topK)
        val max = top.first().value

        return top.map {
            Hit(
                chunk = chunks[it.key],
                score = if (max > 0) it.value / max else 0.0,
                rawScore = it.value
            )
        }
    }

    companion object {
        private const val K1 = 1.2
        private const val B = 0.75

        fun tokenize(text: String): List<String> {
            val out = ArrayList<String>()
            val lower = text.lowercase()
            val ascii = StringBuilder()

            var i = 0
            while (i < lower.length) {
                val ch = lower[i]
                if (ch.code < 128 && ch.isLetterOrDigit()) {
                    ascii.append(ch)
                } else {
                    if (ascii.isNotEmpty()) {
                        out.add(ascii.toString())
                        ascii.clear()
                    }
                    if (ch.code in 0x4E00..0x9FFF) {
                        val next = if (i + 1 < lower.length) lower[i + 1] else ' '
                        if (next.code in 0x4E00..0x9FFF) {
                            out.add(lower.substring(i, i + 2))
                        } else {
                            // 句末单字也保留，否则「力」「功」这类短查询完全检不到
                            out.add(ch.toString())
                        }
                    }
                }
                i++
            }
            if (ascii.isNotEmpty()) out.add(ascii.toString())
            return out
        }
    }
}
```

### `app/src/main/java/com/quizhelper/knowledge/KnowledgeRepository.kt`
> 知识库门面：持有 DB 与索引，导入/删除/启停后自动重建，向上暴露 search()。

```kotlin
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
```

### `app/src/main/java/com/quizhelper/knowledge/TextImporter.kt`
> 文本读取：Uri 读取、UTF-8/UTF-16/GBK 探测、8MB 上限。

```kotlin
package com.quizhelper.knowledge

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

/** 读取 txt / md 等纯文本文件，做编码探测（UTF-8 / UTF-16 / GBK）。 */
object TextImporter {

    private const val MAX_BYTES = 8 * 1024 * 1024

    fun displayName(context: Context, uri: Uri): String? {
        context.contentResolver
            .query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (index >= 0) {
                        val name = cursor.getString(index)
                        if (!name.isNullOrBlank()) return name
                    }
                }
            }
        return uri.lastPathSegment
    }

    @Throws(IOException::class)
    fun readText(context: Context, uri: Uri): String {
        val bytes = context.contentResolver.openInputStream(uri)?.use { input ->
            val buffer = ByteArray(MAX_BYTES + 1)
            var total = 0
            while (total < buffer.size) {
                val read = input.read(buffer, total, buffer.size - total)
                if (read <= 0) break
                total += read
            }
            buffer.copyOf(total)
        } ?: throw IOException("无法打开文件")

        if (bytes.size > MAX_BYTES) {
            throw IOException("文件超过 8MB，请拆分后再导入")
        }
        if (bytes.isEmpty()) throw IOException("文件为空")

        return decode(bytes)
    }

    fun decode(bytes: ByteArray): String {
        if (bytes.isEmpty()) return ""

        // UTF-8 BOM
        if (bytes.size >= 3 &&
            bytes[0] == 0xEF.toByte() &&
            bytes[1] == 0xBB.toByte() &&
            bytes[2] == 0xBF.toByte()
        ) {
            return String(bytes, 3, bytes.size - 3, Charsets.UTF_8)
        }
        // UTF-16 LE BOM
        if (bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) {
            return String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE)
        }

        // 严格按 UTF-8 解，失败则回退 GBK（国内大量 txt 是 GBK）
        val utf8 = runCatching {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString()
        }.getOrNull()
        if (utf8 != null) return utf8

        return runCatching { String(bytes, Charset.forName("GBK")) }
            .getOrDefault(String(bytes, Charsets.ISO_8859_1))
    }
}
```

### `app/src/main/java/com/quizhelper/ui/KnowledgeActivity.kt`
> 知识库页面：统计、列表、导入（文件/粘贴）、启停、删除、清空。

```kotlin
package com.quizhelper.ui

import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.quizhelper.databinding.ActivityKnowledgeBinding
import com.quizhelper.databinding.DialogImportTextBinding
import com.quizhelper.databinding.ItemKnowledgeDocBinding
import com.quizhelper.knowledge.KnowledgeDoc
import com.quizhelper.knowledge.KnowledgeRepository
import com.quizhelper.knowledge.TextImporter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 知识库管理页（P1）。
 *
 * 能力：导入 txt/md 文件、粘贴文本、查看统计、单份启停、删除、清空。
 * 检索与答题链路在 P2 接入，这里只负责把资料切好、存好、索引建好。
 */
class KnowledgeActivity : AppCompatActivity() {

    private lateinit var binding: ActivityKnowledgeBinding
    private lateinit var adapter: DocAdapter
    private var busyDialog: AlertDialog? = null

    private val openDocument =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) importFromUri(uri)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        KnowledgeRepository.init(applicationContext)

        binding = ActivityKnowledgeBinding.inflate(layoutInflater)
        setContentView(binding.root)

        adapter = DocAdapter(
            onToggle = { doc, enabled -> setEnabled(doc, enabled) },
            onDelete = { doc -> confirmDelete(doc) }
        )
        binding.rvDocs.layoutManager = LinearLayoutManager(this)
        binding.rvDocs.adapter = adapter

        binding.tvBack.setOnClickListener { finish() }
        binding.btnImport.setOnClickListener { showImportChooser() }
        binding.btnImportEmpty.setOnClickListener { showImportChooser() }
        binding.tvClearAll.setOnClickListener { confirmClearAll() }

        refresh()
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    // ---------- 列表 ----------

    private fun refresh() {
        lifecycleScope.launch {
            val snapshot = withContext(Dispatchers.IO) {
                KnowledgeRepository.stats() to KnowledgeRepository.documents()
            }
            val stats = snapshot.first
            val docs = snapshot.second

            adapter.submit(docs)
            binding.tvStats.text =
                "${stats.docs} 份资料 · ${stats.chunks} 段 · 启用 ${stats.enabledDocs} 份"

            val empty = docs.isEmpty()
            binding.emptyView.visibility = if (empty) View.VISIBLE else View.GONE
            binding.rvDocs.visibility = if (empty) View.GONE else View.VISIBLE
            binding.tvClearAll.visibility = if (empty) View.GONE else View.VISIBLE
        }
    }

    private fun setEnabled(doc: KnowledgeDoc, enabled: Boolean) {
        lifecycleScope.launch {
            withContext(Dispatchers.IO) { KnowledgeRepository.setEnabled(doc.id, enabled) }
            refresh()
        }
    }

    private fun confirmDelete(doc: KnowledgeDoc) {
        MaterialAlertDialogBuilder(this)
            .setTitle("删除资料")
            .setMessage("确定删除《${doc.title}》及其 ${doc.chunkCount} 个片段？此操作不可恢复。")
            .setPositiveButton("删除") { _, _ ->
                lifecycleScope.launch {
                    withContext(Dispatchers.IO) { KnowledgeRepository.delete(doc.id) }
                    toast("已删除《${doc.title}》")
                    refresh()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun confirmClearAll() {
        MaterialAlertDialogBuilder(this)
            .setTitle("清空全部资料")
            .setMessage("将删除知识库中的全部资料与索引，不可恢复。")
            .setPositiveButton("清空") { _, _ ->
                lifecycleScope.launch {
                    withContext(Dispatchers.IO) { KnowledgeRepository.clearAll() }
                    toast("知识库已清空")
                    refresh()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    // ---------- 导入 ----------

    private fun showImportChooser() {
        val items = arrayOf("选择 txt / md 文件", "粘贴文本")
        MaterialAlertDialogBuilder(this)
            .setTitle("导入参考资料")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> openDocument.launch(
                        arrayOf("text/*", "application/octet-stream", "application/x-markdown")
                    )
                    1 -> showPasteDialog()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showPasteDialog() {
        val dialogBinding = DialogImportTextBinding.inflate(layoutInflater)
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle("粘贴文本")
            .setView(dialogBinding.root)
            .setPositiveButton("导入", null)
            .setNegativeButton("取消", null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val content = dialogBinding.etContent.text?.toString().orEmpty()
                if (content.isBlank()) {
                    dialogBinding.tilContent.error = "内容不能为空"
                    return@setOnClickListener
                }
                val title = dialogBinding.etTitle.text?.toString().orEmpty()
                    .trim()
                    .ifBlank { "粘贴文本" }
                dialog.dismiss()
                doImport(title, content, "paste")
            }
        }
        dialog.show()
    }

    private fun importFromUri(uri: Uri) {
        lifecycleScope.launch {
            showBusy("正在读取并切分…")
            val outcome = withContext(Dispatchers.IO) {
                runCatching {
                    val displayName = TextImporter.displayName(this@KnowledgeActivity, uri)
                    val title = displayName
                        ?.substringBeforeLast('.')
                        ?.ifBlank { "未命名资料" }
                        ?: "未命名资料"
                    val text = TextImporter.readText(this@KnowledgeActivity, uri)
                    KnowledgeRepository.import(title, text, "file")
                }
            }
            hideBusy()
            outcome.onSuccess { result ->
                toast(result.message)
                if (result.ok) refresh()
            }.onFailure { e ->
                toast("导入失败：${e.message ?: "未知错误"}")
            }
        }
    }

    private fun doImport(title: String, text: String, source: String) {
        lifecycleScope.launch {
            showBusy("正在切分并建立索引…")
            val outcome = withContext(Dispatchers.IO) {
                runCatching { KnowledgeRepository.import(title, text, source) }
            }
            hideBusy()
            outcome.onSuccess { result ->
                toast(result.message)
                if (result.ok) refresh()
            }.onFailure { e ->
                toast("导入失败：${e.message ?: "未知错误"}")
            }
        }
    }

    // ---------- 杂项 ----------

    private fun showBusy(message: String) {
        hideBusy()
        busyDialog = MaterialAlertDialogBuilder(this)
            .setMessage(message)
            .setCancelable(false)
            .show()
    }

    private fun hideBusy() {
        busyDialog?.dismiss()
        busyDialog = null
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    override fun onDestroy() {
        hideBusy()
        super.onDestroy()
    }

    // ---------- 适配器 ----------

    private class DocAdapter(
        private val onToggle: (KnowledgeDoc, Boolean) -> Unit,
        private val onDelete: (KnowledgeDoc) -> Unit
    ) : RecyclerView.Adapter<DocAdapter.VH>() {

        private val items = ArrayList<KnowledgeDoc>()

        fun submit(list: List<KnowledgeDoc>) {
            items.clear()
            items.addAll(list)
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val binding = ItemKnowledgeDocBinding.inflate(
                LayoutInflater.from(parent.context), parent, false
            )
            return VH(binding)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            holder.bind(items[position])
        }

        inner class VH(private val binding: ItemKnowledgeDocBinding) :
            RecyclerView.ViewHolder(binding.root) {

            fun bind(doc: KnowledgeDoc) {
                binding.tvTitle.text = doc.title
                binding.tvMeta.text =
                    "${doc.chunkCount} 段 · ${formatSize(doc.byteSize)} · ${sourceLabel(doc.source)}"

                binding.swEnabled.setOnCheckedChangeListener(null)
                binding.swEnabled.isChecked = doc.enabled
                binding.swEnabled.setOnCheckedChangeListener { _, checked ->
                    onToggle(doc, checked)
                }
                binding.btnDelete.setOnClickListener { onDelete(doc) }

                binding.root.alpha = if (doc.enabled) 1f else 0.55f
            }
        }
    }
}

private fun formatSize(bytes: Int): String = when {
    bytes >= 1024 * 1024 -> String.format("%.1fMB", bytes / 1024.0 / 1024.0)
    bytes >= 1024 -> "${bytes / 1024}KB"
    else -> "${bytes}B"
}

private fun sourceLabel(source: String): String = when (source) {
    "file" -> "文件"
    "paste" -> "粘贴"
    "image" -> "图片"
    else -> "其他"
}
```

### `app/src/main/res/layout/activity_knowledge.xml`
> 知识库页布局：头部、统计、隐私提示、列表、空状态、清空入口。

```xml
<?xml version="1.0" encoding="utf-8"?>
<LinearLayout xmlns:android="http://schemas.android.com/apk/res/android"
    android:layout_width="match_parent"
    android:layout_height="match_parent"
    android:background="#F6F7FB"
    android:fitsSystemWindows="true"
    android:orientation="vertical">

    <LinearLayout
        android:layout_width="match_parent"
        android:layout_height="wrap_content"
        android:gravity="center_vertical"
        android:paddingStart="16dp"
        android:paddingTop="18dp"
        android:paddingEnd="16dp"
        android:paddingBottom="6dp">

        <TextView
            android:id="@+id/tvBack"
            android:layout_width="wrap_content"
            android:layout_height="wrap_content"
            android:padding="8dp"
            android:text="‹ 返回"
            android:textColor="#444444"
            android:textSize="16sp" />

        <TextView
            android:layout_width="0dp"
            android:layout_height="wrap_content"
            android:layout_marginStart="4dp"
            android:layout_weight="1"
            android:text="参考资料"
            android:textColor="#1A1A1A"
            android:textSize="21sp"
            android:textStyle="bold" />

        <Button
            android:id="@+id/btnImport"
            android:layout_width="wrap_content"
            android:layout_height="40dp"
            android:insetTop="0dp"
            android:insetBottom="0dp"
            android:minWidth="0dp"
            android:paddingStart="18dp"
            android:paddingEnd="18dp"
            android:text="+ 导入"
            android:textSize="14sp" />
    </LinearLayout>

    <TextView
        android:id="@+id/tvStats"
        android:layout_width="match_parent"
        android:layout_height="wrap_content"
        android:paddingStart="20dp"
        android:paddingTop="4dp"
        android:paddingEnd="20dp"
        android:text="0 份资料 · 0 段"
        android:textColor="#333333"
        android:textSize="14sp" />

    <TextView
        android:id="@+id/tvPrivacy"
        android:layout_width="match_parent"
        android:layout_height="wrap_content"
        android:paddingStart="20dp"
        android:paddingTop="6dp"
        android:paddingEnd="20dp"
        android:paddingBottom="8dp"
        android:text="资料仅保存在本机；答题时命中的片段会随请求发送给模型服务商。"
        android:textColor="#8A8A8A"
        android:textSize="12sp" />

    <FrameLayout
        android:layout_width="match_parent"
        android:layout_height="0dp"
        android:layout_weight="1">

        <androidx.recyclerview.widget.RecyclerView
            android:id="@+id/rvDocs"
            android:layout_width="match_parent"
            android:layout_height="match_parent"
            android:clipToPadding="false"
            android:paddingStart="14dp"
            android:paddingTop="4dp"
            android:paddingEnd="14dp"
            android:paddingBottom="14dp" />

        <LinearLayout
            android:id="@+id/emptyView"
            android:layout_width="match_parent"
            android:layout_height="match_parent"
            android:gravity="center"
            android:orientation="vertical"
            android:padding="32dp"
            android:visibility="gone">

            <TextView
                android:layout_width="wrap_content"
                android:layout_height="wrap_content"
                android:text="还没有参考资料"
                android:textColor="#666666"
                android:textSize="16sp" />

            <TextView
                android:layout_width="match_parent"
                android:layout_height="wrap_content"
                android:layout_marginTop="8dp"
                android:gravity="center"
                android:text="导入 txt / md 文件，或直接粘贴讲义、题库"
                android:textColor="#999999"
                android:textSize="13sp" />

            <Button
                android:id="@+id/btnImportEmpty"
                android:layout_width="wrap_content"
                android:layout_height="42dp"
                android:layout_marginTop="18dp"
                android:insetTop="0dp"
                android:insetBottom="0dp"
                android:text="导入资料" />
        </LinearLayout>
    </FrameLayout>

    <TextView
        android:id="@+id/tvClearAll"
        android:layout_width="match_parent"
        android:layout_height="wrap_content"
        android:gravity="center"
        android:paddingTop="12dp"
        android:paddingBottom="18dp"
        android:text="清空全部资料"
        android:textColor="#B3261E"
        android:textSize="13sp"
        android:visibility="gone" />

</LinearLayout>
```

### `app/src/main/res/layout/item_knowledge_doc.xml`
> 资料列表项：标题、元信息、启用开关、删除。

```xml
<?xml version="1.0" encoding="utf-8"?>
<LinearLayout xmlns:android="http://schemas.android.com/apk/res/android"
    android:layout_width="match_parent"
    android:layout_height="wrap_content"
    android:layout_marginBottom="10dp"
    android:background="@drawable/bg_doc_item"
    android:gravity="center_vertical"
    android:orientation="horizontal"
    android:padding="14dp">

    <LinearLayout
        android:layout_width="0dp"
        android:layout_height="wrap_content"
        android:layout_weight="1"
        android:orientation="vertical">

        <TextView
            android:id="@+id/tvTitle"
            android:layout_width="match_parent"
            android:layout_height="wrap_content"
            android:ellipsize="end"
            android:maxLines="2"
            android:textColor="#1A1A1A"
            android:textSize="15sp"
            android:textStyle="bold" />

        <TextView
            android:id="@+id/tvMeta"
            android:layout_width="match_parent"
            android:layout_height="wrap_content"
            android:layout_marginTop="4dp"
            android:textColor="#8A8A8A"
            android:textSize="12sp" />
    </LinearLayout>

    <androidx.appcompat.widget.SwitchCompat
        android:id="@+id/swEnabled"
        android:layout_width="wrap_content"
        android:layout_height="wrap_content"
        android:layout_marginStart="8dp" />

    <TextView
        android:id="@+id/btnDelete"
        android:layout_width="wrap_content"
        android:layout_height="wrap_content"
        android:layout_marginStart="2dp"
        android:padding="8dp"
        android:text="删除"
        android:textColor="#B3261E"
        android:textSize="13sp" />

</LinearLayout>
```

### `app/src/main/res/layout/dialog_import_text.xml`
> 粘贴文本弹窗：标题 + 多行内容。

```xml
<?xml version="1.0" encoding="utf-8"?>
<LinearLayout xmlns:android="http://schemas.android.com/apk/res/android"
    android:layout_width="match_parent"
    android:layout_height="wrap_content"
    android:orientation="vertical"
    android:paddingStart="20dp"
    android:paddingTop="8dp"
    android:paddingEnd="20dp"
    android:paddingBottom="4dp">

    <com.google.android.material.textfield.TextInputLayout
        android:id="@+id/tilTitle"
        android:layout_width="match_parent"
        android:layout_height="wrap_content"
        android:hint="标题（可留空）">

        <com.google.android.material.textfield.TextInputEditText
            android:id="@+id/etTitle"
            android:layout_width="match_parent"
            android:layout_height="wrap_content"
            android:inputType="text"
            android:maxLines="1" />
    </com.google.android.material.textfield.TextInputLayout>

    <com.google.android.material.textfield.TextInputLayout
        android:id="@+id/tilContent"
        android:layout_width="match_parent"
        android:layout_height="wrap_content"
        android:layout_marginTop="12dp"
        android:hint="粘贴讲义或题库内容">

        <com.google.android.material.textfield.TextInputEditText
            android:id="@+id/etContent"
            android:layout_width="match_parent"
            android:layout_height="wrap_content"
            android:gravity="top|start"
            android:inputType="textMultiLine"
            android:maxLines="10"
            android:minLines="8" />
    </com.google.android.material.textfield.TextInputLayout>

</LinearLayout>
```

### `app/src/main/res/drawable/bg_doc_item.xml`
> 列表项白色圆角背景。

```xml
<?xml version="1.0" encoding="utf-8"?>
<shape xmlns:android="http://schemas.android.com/apk/res/android"
    android:shape="rectangle">
    <solid android:color="#FFFFFF" />
    <corners android:radius="14dp" />
</shape>
```

---

## 4. P1：集成改动

### `app/src/main/java/com/quizhelper/QuizApp.kt`
> 启动时初始化知识库并从 SQLite 重建内存索引。

```kotlin
package com.quizhelper

import android.app.Application
import com.quizhelper.core.Prefs
import com.quizhelper.knowledge.KnowledgeRepository
import com.quizhelper.overlay.OverlayController

class QuizApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Prefs.init(this)
        OverlayController.init(this)
        // 启动时从 SQLite 重建内存倒排索引，避免每次答题再等
        KnowledgeRepository.init(this)
    }
}
```

### `app/src/main/java/com/quizhelper/ui/MainActivity.kt`
> 首页新增「参考资料（知识库）」入口。

```kotlin
package com.quizhelper.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import androidx.appcompat.app.AppCompatActivity
import com.quizhelper.R
import com.quizhelper.core.Prefs
import com.quizhelper.databinding.ActivityMainBinding
import com.quizhelper.overlay.OverlayController

class MainActivity : AppCompatActivity() {
    private lateinit var binding: ActivityMainBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.btnToggleBall.setOnClickListener { toggleBall() }
        binding.btnOpenSettings.setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        binding.btnKnowledge.setOnClickListener {
            startActivity(Intent(this, KnowledgeActivity::class.java))
        }
        updatePermissionUI()
    }

    override fun onResume() {
        super.onResume()
        updatePermissionUI()
        Prefs.overlayGranted = OverlayController.canDrawOverlays()
    }

    private fun updatePermissionUI() {
        val canOverlay = OverlayController.canDrawOverlays()
        binding.tvOverlayStatus.text =
            if (canOverlay) "悬浮窗权限：已授权" else "悬浮窗权限：未授权（点此开启）"
        binding.tvOverlayStatus.setOnClickListener {
            if (!canOverlay) openOverlaySettings()
        }
        binding.tvCaptureStatus.text =
            if (Prefs.captureGranted) "截屏权限：已授权" else "截屏权限：启动悬浮球后首次点球时授权"

        binding.btnToggleBall.setText(
            if (OverlayController.isBallShown()) R.string.stop_ball else R.string.start_ball
        )
    }

    private fun toggleBall() {
        if (!OverlayController.canDrawOverlays()) {
            openOverlaySettings()
            return
        }
        if (OverlayController.isBallShown()) {
            OverlayController.hideBall()
            binding.btnToggleBall.setText(R.string.start_ball)
        } else {
            OverlayController.showBall()
            binding.btnToggleBall.setText(R.string.stop_ball)
        }
    }

    private fun openOverlaySettings() {
        val intent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:$packageName")
        )
        startActivity(intent)
    }
}
```

### `app/src/main/res/layout/activity_main.xml`
> 首页增加知识库按钮。

```xml
<?xml version="1.0" encoding="utf-8"?>
<LinearLayout xmlns:android="http://schemas.android.com/apk/res/android"
    android:orientation="vertical"
    android:padding="24dp"
    android:layout_width="match_parent"
    android:layout_height="match_parent">

    <TextView
        android:id="@+id/tvTitle"
        android:text="@string/app_name"
        android:textSize="22sp"
        android:textStyle="bold"
        android:textColor="#222222"
        android:layout_width="wrap_content"
        android:layout_height="wrap_content" />

    <TextView
        android:id="@+id/tvCompliance"
        android:text="本工具仅用于辅助学习：识别题目并给出答案提示，不自动代答、不参与任何违规考试。"
        android:textSize="13sp"
        android:textColor="#B3261E"
        android:layout_marginTop="12dp"
        android:layout_width="match_parent"
        android:layout_height="wrap_content" />

    <TextView
        android:id="@+id/tvOverlayStatus"
        android:text="悬浮窗权限：未授权"
        android:textSize="15sp"
        android:layout_marginTop="28dp"
        android:layout_width="match_parent"
        android:layout_height="wrap_content" />

    <TextView
        android:id="@+id/tvCaptureStatus"
        android:text="截屏权限：启动悬浮球后首次点球时授权"
        android:textSize="15sp"
        android:layout_marginTop="8dp"
        android:layout_width="match_parent"
        android:layout_height="wrap_content" />

    <Button
        android:id="@+id/btnToggleBall"
        android:text="@string/start_ball"
        android:layout_marginTop="28dp"
        android:layout_width="match_parent"
        android:layout_height="wrap_content" />

    <Button
        android:id="@+id/btnOpenSettings"
        android:text="@string/open_settings"
        android:layout_marginTop="12dp"
        android:layout_width="match_parent"
        android:layout_height="wrap_content" />

    <Button
        android:id="@+id/btnKnowledge"
        android:text="@string/open_knowledge"
        android:layout_marginTop="12dp"
        android:layout_width="match_parent"
        android:layout_height="wrap_content" />

</LinearLayout>
```

### `app/src/main/res/values/strings.xml`
> 新增知识库入口文案。

```xml
<resources>
    <string name="app_name">答题助手</string>
    <string name="start_ball">启动悬浮球</string>
    <string name="stop_ball">停止悬浮球</string>
    <string name="open_settings">设置（模型 / 密钥）</string>
    <string name="open_knowledge">参考资料（知识库）</string>
</resources>
```

### `app/src/main/AndroidManifest.xml`
> 注册 KnowledgeActivity（adjustResize 便于粘贴长文本）。

```xml
<?xml version="1.0" encoding="utf-8"?>
<manifest xmlns:android="http://schemas.android.com/apk/res/android"
    xmlns:tools="http://schemas.android.com/tools">

    <uses-permission android:name="android.permission.INTERNET" />
    <uses-permission android:name="android.permission.SYSTEM_ALERT_WINDOW" />
    <uses-permission android:name="android.permission.FOREGROUND_SERVICE" />
    <uses-permission android:name="android.permission.FOREGROUND_SERVICE_MEDIA_PROJECTION" />
    <uses-permission android:name="android.permission.POST_NOTIFICATIONS" />
    <uses-permission android:name="android.permission.VIBRATE" />

    <application
        android:name=".QuizApp"
        android:allowBackup="false"
        android:icon="@drawable/ic_launcher"
        android:label="@string/app_name"
        android:supportsRtl="true"
        android:theme="@style/Theme.QuizHelper"
        tools:targetApi="34">

        <activity
            android:name=".ui.MainActivity"
            android:exported="true"
            android:theme="@style/Theme.QuizHelper">
            <intent-filter>
                <action android:name="android.intent.action.MAIN" />
                <category android:name="android.intent.category.LAUNCHER" />
            </intent-filter>
        </activity>

        <activity
            android:name=".ui.SettingsActivity"
            android:exported="false"
            android:theme="@style/Theme.QuizHelper" />

        <activity
            android:name=".ui.KnowledgeActivity"
            android:exported="false"
            android:theme="@style/Theme.QuizHelper"
            android:windowSoftInputMode="adjustResize" />

        <activity
            android:name=".capture.CapturePermissionActivity"
            android:exported="false"
            android:theme="@style/Theme.QuizHelper.Transparent"
            android:excludeFromRecents="true"
            android:taskAffinity="" />

        <service
            android:name=".capture.CaptureService"
            android:exported="false"
            android:foregroundServiceType="mediaProjection" />

    </application>

</manifest>
```

### `app/build.gradle.kts`
> 新增 androidx.recyclerview 依赖。

```kotlin
import java.io.FileInputStream
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// 正式签名配置从 keystore.properties 读取（该文件已被 .gitignore 忽略）。
// 文件缺失时自动降级：release 使用 debug 签名，保证他人 clone 后仍可构建。
val keystorePropsFile = rootProject.file("keystore.properties")
val keystoreProps = Properties().apply {
    if (keystorePropsFile.exists()) {
        FileInputStream(keystorePropsFile).use { load(it) }
    }
}
val hasReleaseKey = keystorePropsFile.exists() &&
    !keystoreProps.getProperty("storeFile").isNullOrBlank()

android {
    namespace = "com.quizhelper"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.quizhelper"
        minSdk = 30
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        ndk {
            abiFilters.add("arm64-v8a")
        }
        vectorDrawables {
            useSupportLibrary = true
        }
    }

    signingConfigs {
        if (hasReleaseKey) {
            create("release") {
                storeFile = file(keystoreProps.getProperty("storeFile"))
                storePassword = keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias")
                keyPassword = keystoreProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            isShrinkResources = false
            if (hasReleaseKey) {
                signingConfig = signingConfigs.getByName("release")
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        viewBinding = true
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.4")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.8.4")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.google.code.gson:gson:2.11.0")
    implementation("androidx.security:security-crypto:1.0.0")
}
```

---

## 5. P2：检索增强

### 5.1 检索层

`Retriever` 做两道收敛，避免「检索到无关内容反而污染答案」：

- **分数阈值 0.15**：top-1 归一化分数低于阈值时，一条都不注入；
- **总长 1600 字**：按分数从高到低累加，超出预算就截断，单条最多 500 字。

编号 `no` 从 1 开始连续分配，模型返回的 `cite` 直接对应这组编号。

### 5.2 提示词组装

资料放在**用户消息**而不是 system：

```
你是答题助手。用户会发来一张题目截图，以及若干来自其知识库的参考资料。

【参考资料】（可能与本图相关，也可能无关）
[1] 《高中物理必修一》第 12 段
物体在不受外力时保持静止或匀速直线运动……

【作答要求】
1. 先读图，确定题目与选项。
2. 若参考资料与本题相关，必须优先依据参考资料作答；资料与你的记忆冲突时，以资料为准。
3. 若参考资料无关或不足，忽略它，按你自己的知识作答，不要编造引用。
4. 只引用真正用到的片段编号。

返回 JSON：{"answer":"...","explanation":"不超过80字","cite":[1,3],"confidence":"high|medium|low"}
```

### 5.3 编排与降级

```
config() 校验 Key / Base / Model
   ↓
读题（非流式，300 tokens）──失败──→ question = ""
   ↓
Retriever.retrieve(question, topK) ──未命中──→ 用原 sysPrompt 作答
   ↓ 命中
buildKnowledgePrompt(refs) → 流式作答（thinking disabled）
   ↓
过滤 cite（只保留 1..N）→ 卡片
```

### `app/src/main/java/com/quizhelper/knowledge/Retriever.kt`
> 检索门面：top-k、分数阈值 0.15、单条 500 字、总计 1600 字上限，产出带编号的 Reference。

```kotlin
package com.quizhelper.knowledge

/**
 * 送入 prompt 的一条参考资料。
 *
 * [no] 是给模型看的编号（从 1 开始），模型返回的 cite 就是这组编号；
 * [seq] 是片段在原资料中的段号，用于给用户展示「第 N 段」。
 */
data class Reference(
    val no: Int,
    val docTitle: String,
    val seq: Int,
    val text: String,
    val score: Double
)

/**
 * 检索门面：从内存 BM25 索引取 top-k，再做两道收敛。
 *
 * 1) 分数阈值：top-1 归一化分数低于 [MIN_SCORE] 视为「资料无覆盖」，一条都不注入。
 *    这一步很关键，否则无关资料会污染答案。
 * 2) 总长上限：全部片段合计不超过 [MAX_TOTAL_CHARS]，避免 prompt 过长拖慢生成。
 */
object Retriever {

    const val MIN_SCORE = 0.15

    /** 参考资料总字数上限，约 2200 token。 */
    const val MAX_TOTAL_CHARS = 1600

    /** 单条片段上限，防止题库长题独占预算。 */
    private const val MAX_CHARS_PER_REF = 500

    fun retrieve(query: String, topK: Int = 4): List<Reference> {
        if (query.isBlank()) return emptyList()

        val hits = KnowledgeRepository.search(query, topK.coerceIn(1, 8))
            .filter { it.score >= MIN_SCORE }
        if (hits.isEmpty()) return emptyList()

        val out = ArrayList<Reference>(hits.size)
        var total = 0
        for (hit in hits) {
            val full = hit.chunk.text
            val text = if (full.length > MAX_CHARS_PER_REF) {
                full.take(MAX_CHARS_PER_REF) + "…"
            } else {
                full
            }
            if (out.isNotEmpty() && total + text.length > MAX_TOTAL_CHARS) break
            total += text.length
            out.add(
                Reference(
                    no = out.size + 1,
                    docTitle = hit.chunk.docTitle,
                    seq = hit.chunk.seq,
                    text = text,
                    score = hit.score
                )
            )
        }
        return out
    }
}
```

### `app/src/main/java/com/quizhelper/ai/VisionGateway.kt`
> 提示词组装与解析：读题提示词、带资料提示词、cite/confidence 容错解析。

````kotlin
package com.quizhelper.ai

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.quizhelper.knowledge.Reference
import org.json.JSONArray
import org.json.JSONObject

/**
 * 组装 OpenAI 兼容的视觉请求，并解析模型返回。
 *
 * 关键参数：
 * - thinking=disabled：豆包 seed 系列默认会走深度思考，思考链很慢；
 *   看图答题属简单任务，关闭后延迟通常下降一个量级。
 * - stream=true：流式返回，首字更早到，也能在等待时反馈「已接收 N 字」。
 */
object VisionGateway {
    private val gson = Gson()

    /** 读题专用提示词：只要题干与选项，不要答案。 */
    const val EXTRACT_PROMPT =
        "请只提取图片中的题目文字（题干和选项），去掉页码、时间、状态栏、按钮等无关文字。" +
            "不要作答。必须且只返回一个 JSON 对象：{\"question\":\"题目文字\"}。" +
            "不要输出任何额外文字或 markdown 代码块。"

    fun buildRequestBody(
        model: String,
        dataUri: String,
        prompt: String,
        disableThinking: Boolean = true,
        stream: Boolean = true,
        maxTokens: Int = 500
    ): String {
        val content = listOf(
            mapOf("type" to "image_url", "image_url" to mapOf("url" to dataUri)),
            mapOf("type" to "text", "text" to prompt)
        )
        val req = mutableMapOf<String, Any>(
            "model" to model,
            "messages" to listOf(
                mapOf("role" to "user", "content" to content)
            ),
            "max_tokens" to maxTokens,
            "temperature" to 0.2,
            "stream" to stream,
            "response_format" to mapOf("type" to "json_object")
        )
        if (disableThinking) {
            req["thinking"] = mapOf("type" to "disabled")
        }
        return gson.toJson(req)
    }

    /**
     * 带资料作答的提示词。
     *
     * 资料放在用户消息里（而不是 system），便于后续替换或裁剪；
     * 编号与 [Reference.no] 一致，模型的 cite 直接对应这组编号。
     */
    fun buildKnowledgePrompt(references: List<Reference>): String {
        val sb = StringBuilder()
        sb.append("你是答题助手。用户会发来一张题目截图，以及若干来自其知识库的参考资料。\n\n")

        sb.append("【参考资料】（可能与本图相关，也可能无关）\n")
        for (ref in references) {
            sb.append('[').append(ref.no).append("] 《").append(ref.docTitle).append('》')
            if (ref.seq > 0) sb.append("第 ").append(ref.seq).append(" 段")
            sb.append('\n').append(ref.text).append("\n\n")
        }

        sb.append("【作答要求】\n")
        sb.append("1. 先读图，确定题目与选项。\n")
        sb.append("2. 若参考资料与本题相关，必须优先依据参考资料作答；资料与你的记忆冲突时，以资料为准。\n")
        sb.append("3. 若参考资料无关或不足，忽略它，按你自己的知识作答，不要编造引用。\n")
        sb.append("4. 只引用真正用到的片段编号。\n\n")

        sb.append("必须且只返回一个 JSON 对象：")
        sb.append("{\"answer\":\"答案\",\"explanation\":\"解析（不超过80字）\",")
        sb.append("\"cite\":[1,3],\"confidence\":\"high|medium|low\"}。\n")
        sb.append("answer 只写答案本身（选项字母或填空结果），不要复述题目；")
        sb.append("cite 填真正用到的资料编号，没用到就给空数组 []；")
        sb.append("confidence 表示你对该答案的把握。")
        sb.append("不要输出任何额外文字、markdown 代码块或思考过程。")
        return sb.toString()
    }

    data class Answer(
        val answer: String,
        val explanation: String,
        val cites: List<Int> = emptyList(),
        val confidence: String = ""
    )

    /** 解析非流式的完整响应体。 */
    fun parseAnswer(body: String): Answer {
        return try {
            val root = gson.fromJson(body, JsonObject::class.java)
            val choices = root.getAsJsonArray("choices")
            val message = choices.get(0).asJsonObject.getAsJsonObject("message")
            val content = message.get("content").asString
            parseContent(content)
        } catch (e: Exception) {
            Answer("", "模型返回无法解析：${e.message}")
        }
    }

    /** 解析流式拼接后的正文（通常就是 JSON 文本）。 */
    fun parseContent(content: String): Answer {
        val text = extractJsonObject(content) ?: content.trim()
        return try {
            val obj = JSONObject(text)
            Answer(
                answer = obj.optString("answer", ""),
                explanation = obj.optString("explanation", ""),
                cites = parseCites(obj.optJSONArray("cite")),
                confidence = obj.optString("confidence", "")
            )
        } catch (e: Exception) {
            // 模型没按 JSON 返回时，把正文当答案，至少不至于空手
            Answer(content.trim(), "")
        }
    }

    /** 从读题响应中取出题干；JSON 解析失败时退回正文。 */
    fun parseQuestion(body: String): String {
        val content = try {
            val root = gson.fromJson(body, JsonObject::class.java)
            root.getAsJsonArray("choices")
                .get(0).asJsonObject
                .getAsJsonObject("message")
                .get("content").asString
        } catch (e: Exception) {
            return ""
        }

        val json = extractJsonObject(content)
        if (json != null) {
            val question = runCatching { JSONObject(json).optString("question", "") }
                .getOrDefault("")
            if (question.isNotBlank()) return question.trim()
        }
        return content.trim().take(1200)
    }

    /** 取出正文里的 JSON 对象，顺带剥掉 ```json 围栏。 */
    private fun extractJsonObject(content: String): String? {
        var text = content.trim()
        if (text.startsWith("```")) {
            text = text.substringAfter("```").substringAfter("\n")
            text = text.substringBeforeLast("```").trim()
        }
        val start = text.indexOf('{')
        val end = text.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        return text.substring(start, end + 1)
    }

    /** cite 兼容 [1,3] 与 ["1","3"] 两种写法，非法项丢弃。 */
    private fun parseCites(array: JSONArray?): List<Int> {
        if (array == null) return emptyList()
        val out = ArrayList<Int>(array.length())
        for (i in 0 until array.length()) {
            val value = when (val item = array.opt(i)) {
                is Number -> item.toInt()
                is String -> item.trim().toIntOrNull() ?: 0
                else -> 0
            }
            if (value > 0) out.add(value)
        }
        return out.distinct()
    }
}
````

### `app/src/main/java/com/quizhelper/ai/QuizClient.kt`
> 三阶段编排：读题 → 检索 → 带资料作答；失败自动退化为纯看图。

```kotlin
package com.quizhelper.ai

import android.util.Log
import com.quizhelper.core.Prefs
import com.quizhelper.knowledge.Reference
import com.quizhelper.knowledge.Retriever
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/**
 * 答题客户端：读取配置 -> 组装请求 -> 调用视觉网关 -> 解析答案。
 *
 * 两条路径：
 * - [solve]：纯看图作答（原快速流程）。
 * - [solveWithKnowledge]：先读题拿查询词，再检索知识库，最后带资料作答（P2）。
 *
 * 速度优化：关闭深度思考、流式输出、max_tokens 收敛。
 */
object QuizClient {
    private const val TAG = "QuizClient"

    class QuizException(val kind: Kind, message: String) : Exception(message) {
        enum class Kind { NO_KEY, CONFIG, HTTP, NETWORK, TIMEOUT, PARSE }
    }

    data class Result(
        val answer: String,
        val explanation: String,
        val references: List<Reference> = emptyList(),
        val confidence: String = "",
        val usedKnowledge: Boolean = false
    )

    /** 带资料答题的三个阶段，用于状态胶囊文案。 */
    enum class Stage { EXTRACTING, SEARCHING, ANSWERING }

    private data class Config(
        val url: String,
        val headers: Map<String, String>,
        val model: String,
        val disableThinking: Boolean
    )

    fun solve(dataUri: String, onProgress: (Int) -> Unit = {}): Result {
        val config = config()
        val answer = requestAnswer(config, dataUri, Prefs.sysPrompt, 500, onProgress)
        return finish(answer)
    }

    /**
     * 带知识库作答。
     *
     * 读题失败不阻塞：退化为无查询词，直接走纯看图作答；
     * 检索未命中（分数低于阈值）同样退化为纯看图作答，只是标为 usedKnowledge=true。
     */
    fun solveWithKnowledge(
        dataUri: String,
        onStage: (Stage, String) -> Unit = { _, _ -> },
        onProgress: (Int) -> Unit = {}
    ): Result {
        val config = config()

        onStage(Stage.EXTRACTING, "正在读题…")
        val question = runCatching { extractQuestion(config, dataUri) }
            .onFailure { Log.w(TAG, "extract question failed: ${it.message}") }
            .getOrDefault("")

        onStage(Stage.SEARCHING, "正在检索资料…")
        val references = if (question.isBlank()) {
            emptyList()
        } else {
            Retriever.retrieve(question, Prefs.ragTopK)
        }

        val prompt = if (references.isEmpty()) {
            Prefs.sysPrompt
        } else {
            VisionGateway.buildKnowledgePrompt(references)
        }
        onStage(
            Stage.ANSWERING,
            if (references.isEmpty()) "未命中资料，直接作答…"
            else "已检索 ${references.size} 段，正在作答…"
        )

        val answer = requestAnswer(
            config = config,
            dataUri = dataUri,
            prompt = prompt,
            maxTokens = if (references.isEmpty()) 500 else 700,
            onProgress = onProgress
        )

        val cited = references.filterIndexed { index, _ ->
            (index + 1) in answer.cites
        }
        return finish(answer, cited, usedKnowledge = true)
    }

    private fun config(): Config {
        val key = Prefs.apiKey
        if (key.isBlank()) {
            throw QuizException(QuizException.Kind.NO_KEY, "未配置 API Key，请到设置页填写")
        }
        val preset = ProviderPresets.get(Prefs.provider)
        val base = Prefs.baseUrl.ifBlank { preset?.baseUrl ?: "" }
        val model = Prefs.modelName.ifBlank { preset?.model ?: "" }
        if (base.isBlank() || model.isBlank()) {
            throw QuizException(QuizException.Kind.CONFIG, "模型或接口地址未配置，请到设置页检查")
        }
        return Config(
            url = "$base/chat/completions",
            headers = mapOf(
                "Content-Type" to "application/json",
                "Authorization" to "Bearer $key"
            ),
            model = model,
            disableThinking = !Prefs.thinkingEnabled
        )
    }

    /** 读题：一次轻量非流式调用，只要题干文字。 */
    private fun extractQuestion(config: Config, dataUri: String): String {
        val body = VisionGateway.buildRequestBody(
            model = config.model,
            dataUri = dataUri,
            prompt = VisionGateway.EXTRACT_PROMPT,
            disableThinking = config.disableThinking,
            stream = false,
            maxTokens = 300
        )
        val response = HttpJson.post(config.url, config.headers, body)
        return VisionGateway.parseQuestion(response)
    }

    private fun requestAnswer(
        config: Config,
        dataUri: String,
        prompt: String,
        maxTokens: Int,
        onProgress: (Int) -> Unit
    ): VisionGateway.Answer {
        val start = System.currentTimeMillis()
        Log.d(
            TAG,
            "request model=${config.model}, prompt=${prompt.length}字, " +
                "image=${dataUri.length / 1024}KB, thinking=${!config.disableThinking}, stream=true"
        )

        val content: String = try {
            val streamed = requestStream(
                config, dataUri, prompt, maxTokens, config.disableThinking, onProgress
            )
            if (streamed.isBlank()) {
                // 服务端未按流式返回（例如忽略 stream），退回非流式再取一次
                Log.d(TAG, "empty stream, fallback to non-stream")
                val body = VisionGateway.buildRequestBody(
                    config.model, dataUri, prompt, config.disableThinking, false, maxTokens
                )
                val full = HttpJson.post(config.url, config.headers, body)
                Log.d(TAG, "non-stream done in ${System.currentTimeMillis() - start}ms")
                return VisionGateway.parseAnswer(full)
            }
            streamed
        } catch (e: HttpJson.ApiException) {
            // 个别模型不支持 thinking 字段：去掉再试一次
            if (e.code == 400 && config.disableThinking && e.body.contains("thinking", true)) {
                Log.w(TAG, "model rejects thinking param, retry without it")
                try {
                    requestStream(config, dataUri, prompt, maxTokens, false, onProgress)
                } catch (e2: HttpJson.ApiException) {
                    throw mapApi(e2)
                } catch (e2: Exception) {
                    throw mapNetwork(e2)
                }
            } else {
                throw mapApi(e)
            }
        } catch (e: Exception) {
            throw mapNetwork(e)
        }

        Log.d(TAG, "response in ${System.currentTimeMillis() - start}ms, ${content.length} chars")
        return VisionGateway.parseContent(content)
    }

    private fun requestStream(
        config: Config,
        dataUri: String,
        prompt: String,
        maxTokens: Int,
        disableThinking: Boolean,
        onProgress: (Int) -> Unit
    ): String {
        val body = VisionGateway.buildRequestBody(
            config.model, dataUri, prompt, disableThinking, true, maxTokens
        )
        return HttpJson.postStream(config.url, config.headers, body, onProgress)
    }

    private fun finish(
        answer: VisionGateway.Answer,
        references: List<Reference> = emptyList(),
        usedKnowledge: Boolean = false
    ): Result {
        if (answer.answer.isBlank() && answer.explanation.isBlank()) {
            throw QuizException(QuizException.Kind.PARSE, "模型未返回有效答案，请检查提示词或模型设置")
        }
        return Result(
            answer = answer.answer,
            explanation = answer.explanation,
            references = references,
            confidence = answer.confidence,
            usedKnowledge = usedKnowledge
        )
    }

    private fun mapApi(e: HttpJson.ApiException): QuizException {
        val msg = when (e.code) {
            401, 403 -> "API Key 错误或无权限（HTTP ${e.code}）"
            404 -> "模型名或接口地址错误（HTTP ${e.code}）"
            413 -> "图片过大被服务器拒绝（HTTP 413），请在设置里调低截图边长"
            429 -> "请求过于频繁或被限流（HTTP ${e.code}）"
            else -> "请求失败（HTTP ${e.code}）：${e.body.take(120)}"
        }
        return QuizException(QuizException.Kind.HTTP, msg)
    }

    private fun mapNetwork(e: Exception): QuizException {
        return when (e) {
            is SocketTimeoutException, is InterruptedIOException ->
                QuizException(QuizException.Kind.TIMEOUT, "请求超时：模型 120 秒内未返回，请稍后重试或调低截图边长")
            is UnknownHostException ->
                QuizException(QuizException.Kind.NETWORK, "网络不可用：无法解析服务器地址，请检查网络")
            is ConnectException ->
                QuizException(QuizException.Kind.NETWORK, "无法连接服务器，请检查网络或接口地址")
            else ->
                QuizException(QuizException.Kind.NETWORK, "网络错误：${e.message}")
        }
    }
}
```

### 5.4 卡片引用与流程

### `app/src/main/java/com/quizhelper/overlay/OverlayController.kt`
> ⚠️ 这是 P2 时期快照，P3 对此文件有改动；最新完整代码见第 6.6 节。
> 答案卡片新增依据行与可展开原文；复制内容包含依据。

```kotlin
package com.quizhelper.overlay

import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.net.Uri
import android.provider.Settings
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import com.quizhelper.R
import com.quizhelper.capture.CaptureCoordinator
import com.quizhelper.core.Prefs
import com.quizhelper.databinding.OverlayAnswerCardBinding
import com.quizhelper.databinding.OverlayBallBinding
import com.quizhelper.databinding.OverlayStatusBinding
import com.quizhelper.knowledge.Reference

/**
 * 通过 WindowManager 管理悬浮球与答案卡片。
 * 悬浮球可拖动；点击触发截题；答案卡片只展示与复制，不回填。
 */
object OverlayController {

    private lateinit var context: Context
    private lateinit var wm: WindowManager

    private lateinit var ballBinding: OverlayBallBinding
    private var ballParams: WindowManager.LayoutParams? = null
    private var ballShown = false

    private var cardBinding: OverlayAnswerCardBinding? = null
    private var cardParams: WindowManager.LayoutParams? = null
    private var cardShown = false

    /** 上次拖动后的卡片位置，-1 表示未拖动过（用默认下方位置）。 */
    private var lastCardX = -1
    private var lastCardY = -1

    private var statusBinding: OverlayStatusBinding? = null
    private var statusShown = false

    fun init(ctx: Context) {
        context = ContextThemeWrapper(ctx.applicationContext, R.style.Theme_QuizHelper)
        wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    }

    fun canDrawOverlays(): Boolean = Settings.canDrawOverlays(context)

    fun isBallShown(): Boolean = ballShown

    fun showBall() {
        if (ballShown) return
        if (!canDrawOverlays()) {
            requestOverlayPermission()
            return
        }
        ballBinding = OverlayBallBinding.inflate(LayoutInflater.from(context))
        ballParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = 0
            y = 220
        }
        ballBinding.root.setOnTouchListener(BallTouchListener())
        ballBinding.root.setOnClickListener { CaptureCoordinator.requestCapture(context) }
        wm.addView(ballBinding.root, ballParams)
        ballShown = true
    }

    fun hideBall() {
        if (ballShown) {
            try {
                wm.removeView(ballBinding.root)
            } catch (_: Exception) {
            }
            ballShown = false
        }
    }

    fun showAnswerCard(
        answer: String,
        explanation: String,
        footer: String = "",
        references: List<Reference> = emptyList()
    ) {
        hideStatus()
        dismissCard()
        val binding = OverlayAnswerCardBinding.inflate(LayoutInflater.from(context))
        cardBinding = binding
        binding.tvTitle.text = if (footer.isBlank()) "⠿ 答题结果" else "⠿ 答题结果 · $footer"
        binding.tvAnswer.text = answer.ifBlank { "（未识别到答案）" }
        binding.tvExplanation.text = explanation.ifBlank { "（无解析）" }

        // 依据出处：一行摘要，点一下展开原文，便于用户核对
        val showCites = references.isNotEmpty() && Prefs.ragShowCites
        if (showCites) {
            binding.tvCites.visibility = View.VISIBLE
            binding.tvCites.text = "依据 " + references.joinToString("   ") {
                "${circleNo(it.no)}《${it.docTitle}》第${it.seq}段"
            }
            binding.tvCites.setOnClickListener {
                val detail = binding.svCiteDetail
                if (detail.visibility == View.VISIBLE) {
                    detail.visibility = View.GONE
                } else {
                    binding.tvCiteDetail.text = references.joinToString("\n\n") { ref ->
                        "[${ref.no}] 《${ref.docTitle}》第 ${ref.seq} 段" +
                            "（相关度 ${(ref.score * 100).toInt()}%）\n${ref.text}"
                    }
                    detail.visibility = View.VISIBLE
                }
            }
        }

        binding.btnCopy.visibility = View.VISIBLE
        binding.btnCopy.setOnClickListener {
            val citeText = if (showCites) {
                "\n\n依据：" + references.joinToString("；") { "《${it.docTitle}》第${it.seq}段" }
            } else {
                ""
            }
            copyText("$answer\n$explanation$citeText")
        }
        binding.btnClose.setOnClickListener { dismissCard() }

        val dm = context.resources.displayMetrics
        val cardWidth = (dm.widthPixels * 0.9).toInt()
        cardParams = WindowManager.LayoutParams(
            cardWidth,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            // 默认落在屏幕下半部，避免挡住上方的长题干；拖动过则沿用上次位置
            x = if (lastCardX >= 0) lastCardX else (dm.widthPixels - cardWidth) / 2
            y = if (lastCardY >= 0) lastCardY else (dm.heightPixels * 0.56f).toInt()
        }
        // 标题与答案区都可拖动（不占用按钮和滚动区域）
        val drag = CardDragListener()
        binding.tvTitle.setOnTouchListener(drag)
        binding.tvAnswer.setOnTouchListener(drag)

        wm.addView(binding.root, cardParams)
        cardShown = true
        // 首次布局后把卡片夹进屏幕内，避免超出底部
        binding.root.post {
            val params = cardParams ?: return@post
            if (!cardShown) return@post
            val h = binding.root.height
            if (h > 0) {
                params.x = params.x.coerceIn(0, (dm.widthPixels - binding.root.width).coerceAtLeast(0))
                params.y = params.y.coerceIn(0, (dm.heightPixels - h - dp(12)).coerceAtLeast(0))
                lastCardX = params.x
                lastCardY = params.y
                try {
                    wm.updateViewLayout(binding.root, params)
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun dp(v: Int): Int = (v * context.resources.displayMetrics.density).toInt()

    /** 1 -> ①，用于卡片上的依据编号。 */
    private fun circleNo(n: Int): String {
        val marks = "①②③④⑤⑥⑦⑧"
        return if (n in 1..marks.length) marks[n - 1].toString() else "[$n]"
    }

    /** 按住卡片标题/答案区域拖动，位置会被记住，下次直接出现在同一处。 */
    private class CardDragListener : View.OnTouchListener {
        private var startX = 0
        private var startY = 0
        private var downRawX = 0f
        private var downRawY = 0f

        override fun onTouch(v: View, event: MotionEvent): Boolean {
            val params = OverlayController.cardParams ?: return false
            val root = OverlayController.cardBinding?.root ?: return false
            val dm = OverlayController.context.resources.displayMetrics
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    startX = params.x
                    startY = params.y
                    downRawX = event.rawX
                    downRawY = event.rawY
                    root.alpha = 0.9f
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    val maxX = (dm.widthPixels - root.width).coerceAtLeast(0)
                    val maxY = (dm.heightPixels - root.height - 24).coerceAtLeast(0)
                    params.x = (startX + (event.rawX - downRawX).toInt()).coerceIn(0, maxX)
                    params.y = (startY + (event.rawY - downRawY).toInt()).coerceIn(0, maxY)
                    try {
                        OverlayController.wm.updateViewLayout(root, params)
                    } catch (_: Exception) {
                    }
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    root.alpha = 1f
                    OverlayController.lastCardX = params.x
                    OverlayController.lastCardY = params.y
                    return true
                }
            }
            return false
        }
    }

    /**
     * 顶部居中的小型状态胶囊，用于「已截图 / 已发送 / 查询中」这类轻量反馈。
     * 不可点击、不抢焦点，不遮挡用户操作。
     */
    fun showStatus(text: String) {
        if (!canDrawOverlays()) return
        if (statusShown) {
            updateStatus(text)
            return
        }
        val binding = OverlayStatusBinding.inflate(LayoutInflater.from(context))
        binding.tvStatus.text = text
        binding.tvStatus.maxWidth = (context.resources.displayMetrics.widthPixels * 0.78).toInt()
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = 120
        }
        try {
            wm.addView(binding.root, params)
            statusBinding = binding
            statusShown = true
        } catch (_: Exception) {
        }
    }

    /** 更新状态胶囊文案（如计时）。 */
    fun updateStatus(text: String) {
        if (!statusShown) {
            showStatus(text)
            return
        }
        statusBinding?.tvStatus?.text = text
    }

    fun hideStatus() {
        if (!statusShown) return
        try {
            statusBinding?.root?.let { wm.removeView(it) }
        } catch (_: Exception) {
        }
        statusShown = false
        statusBinding = null
    }

    fun showError(msg: String) {
        hideStatus()
        showAnswerCard("出错了", msg)
    }

    fun dismissCard() {
        if (cardShown && cardBinding != null) {
            try {
                wm.removeView(cardBinding!!.root)
            } catch (_: Exception) {
            }
            cardShown = false
            cardBinding = null
        }
    }

    fun copyText(text: String) {
        try {
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            cm.setPrimaryClip(android.content.ClipData.newPlainText("quiz_answer", text))
            Toast.makeText(context, "已复制", Toast.LENGTH_SHORT).show()
        } catch (_: Exception) {
        }
    }

    private fun requestOverlayPermission() {
        val intent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:${context.packageName}")
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
        Toast.makeText(context, "请授予「显示在其他应用上层」权限", Toast.LENGTH_LONG).show()
    }

    private class BallTouchListener : View.OnTouchListener {
        private var initialX = 0
        private var initialY = 0
        private var initialTouchX = 0f
        private var initialTouchY = 0f
        private var moved = false

        override fun onTouch(v: View, event: MotionEvent): Boolean {
            val params = OverlayController.ballParams ?: return false
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    moved = false
                    return false
                }
                MotionEvent.ACTION_MOVE -> {
                    params.x = initialX + (event.rawX - initialTouchX).toInt()
                    params.y = initialY + (event.rawY - initialTouchY).toInt()
                    try {
                        OverlayController.wm.updateViewLayout(v, params)
                    } catch (_: Exception) {
                    }
                    if (kotlin.math.abs(event.rawX - initialTouchX) > 8 ||
                        kotlin.math.abs(event.rawY - initialTouchY) > 8
                    ) moved = true
                    return true
                }
                MotionEvent.ACTION_UP -> return moved
            }
            return false
        }
    }
}
```

### `app/src/main/res/layout/overlay_answer_card.xml`
> ⚠️ 这是 P2 时期快照，P3 对此文件有改动；最新完整代码见第 6.6 节。
> 卡片布局新增 tvCites / svCiteDetail。

```xml
<?xml version="1.0" encoding="utf-8"?>
<com.google.android.material.card.MaterialCardView
    xmlns:android="http://schemas.android.com/apk/res/android"
    xmlns:app="http://schemas.android.com/apk/res-auto"
    android:layout_width="match_parent"
    android:layout_height="wrap_content"
    app:cardCornerRadius="16dp"
    app:cardElevation="8dp"
    app:cardBackgroundColor="#FFFFFF">

    <LinearLayout
        android:orientation="vertical"
        android:padding="16dp"
        android:layout_width="match_parent"
        android:layout_height="wrap_content">

        <TextView
            android:id="@+id/tvTitle"
            android:text="答题结果"
            android:textSize="15sp"
            android:textStyle="bold"
            android:textColor="#666666"
            android:layout_width="wrap_content"
            android:layout_height="wrap_content" />

        <TextView
            android:id="@+id/tvAnswer"
            android:textSize="19sp"
            android:textStyle="bold"
            android:textColor="#6750A4"
            android:layout_marginTop="8dp"
            android:layout_width="match_parent"
            android:layout_height="wrap_content" />

        <ScrollView
            android:layout_marginTop="8dp"
            android:layout_width="match_parent"
            android:layout_height="150dp">

            <TextView
                android:id="@+id/tvExplanation"
                android:textSize="14sp"
                android:textColor="#333333"
                android:layout_width="match_parent"
                android:layout_height="wrap_content" />
        </ScrollView>

        <TextView
            android:id="@+id/tvCites"
            android:layout_width="match_parent"
            android:layout_height="wrap_content"
            android:layout_marginTop="8dp"
            android:background="#F3EFFA"
            android:padding="8dp"
            android:textColor="#5B4B8A"
            android:textSize="12sp"
            android:visibility="gone" />

        <ScrollView
            android:id="@+id/svCiteDetail"
            android:layout_width="match_parent"
            android:layout_height="130dp"
            android:layout_marginTop="6dp"
            android:background="#FAF8FE"
            android:padding="8dp"
            android:visibility="gone">

            <TextView
                android:id="@+id/tvCiteDetail"
                android:layout_width="match_parent"
                android:layout_height="wrap_content"
                android:textColor="#666666"
                android:textSize="12sp" />
        </ScrollView>

        <LinearLayout
            android:orientation="horizontal"
            android:layout_marginTop="12dp"
            android:layout_width="match_parent"
            android:layout_height="wrap_content">

            <Button
                android:id="@+id/btnCopy"
                android:text="复制"
                android:layout_width="0dp"
                android:layout_height="wrap_content"
                android:layout_weight="1" />

            <Button
                android:id="@+id/btnClose"
                android:text="关闭"
                android:layout_marginStart="8dp"
                android:layout_width="0dp"
                android:layout_height="wrap_content"
                android:layout_weight="1" />
        </LinearLayout>
    </LinearLayout>
</com.google.android.material.card.MaterialCardView>
```

### `app/src/main/java/com/quizhelper/capture/CaptureCoordinator.kt`
> ⚠️ 这是 P2 时期快照。P3 已重构（截图缓存 / `lookupAgain` / `forceKnowledge`），以第 6.6 节为准。
>
> 按「总是带资料」开关分流；状态胶囊显示读题/检索/作答阶段。

```kotlin
package com.quizhelper.capture

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import com.quizhelper.ai.QuizClient
import com.quizhelper.core.Prefs
import com.quizhelper.knowledge.KnowledgeRepository
import com.quizhelper.overlay.OverlayController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * 串联一次答题流程：点球 -> 隐藏自身 -> 截帧 -> 发视觉模型 -> 显示答案卡片。
 *
 * 全程通过顶部小胶囊反馈：已截图 xxKB -> 正在发送 -> 等待模型返回（Ns）。
 * 截屏期间不能显示任何悬浮窗，否则会被截进画面，所以第一帧提示出现在截图完成之后。
 */
object CaptureCoordinator {

    private val scope = CoroutineScope(Dispatchers.Main)
    private val running = AtomicBoolean(false)

    /** 悬浮球点击入口。 */
    fun requestCapture(context: Context) {
        buzz(context)
        if (ScreenCaptureManager.isReady()) {
            runCapture(context)
        } else {
            val intent = Intent(context, CapturePermissionActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }
    }

    /** 执行截帧 + AI 作答 + 展示。 */
    fun runCapture(context: Context) {
        if (!running.compareAndSet(false, true)) return
        // 先清掉悬浮窗，避免把自己截进画面
        OverlayController.dismissCard()
        OverlayController.hideStatus()
        OverlayController.hideBall()
        scope.launch {
            var ticker: kotlinx.coroutines.Job? = null
            try {
                val shot = withContext(Dispatchers.IO) {
                    ScreenCaptureManager.captureToDataUri()
                }
                if (shot == null) {
                    OverlayController.showError("当前页面不支持截屏（可能受保护）或截屏失败")
                    return@launch
                }

                val kb = (shot.jpegBytes / 1024).coerceAtLeast(1)
                val useKnowledge = Prefs.ragAlways && KnowledgeRepository.hasEnabledData()
                OverlayController.showStatus(
                    if (useKnowledge) {
                        "已截图 ${kb}KB，正在读题…"
                    } else {
                        "已截图 ${kb}KB（${shot.width}×${shot.height}），正在发送…"
                    }
                )

                val started = System.currentTimeMillis()
                val received = AtomicInteger(0)
                val stageText = AtomicReference("")
                ticker = launch {
                    var seconds = 0
                    while (isActive) {
                        delay(1000)
                        seconds++
                        val chars = received.get()
                        val stage = stageText.get()
                        OverlayController.updateStatus(
                            when {
                                chars > 0 -> "模型正在作答（已接收 ${chars} 字 · ${seconds}s）"
                                stage.isNotEmpty() -> "$stage（${seconds}s）"
                                seconds <= 1 -> "已发送请求，等待模型返回（${seconds}s）"
                                else -> "等待模型返回（${seconds}s）"
                            }
                        )
                    }
                }

                val result = withContext(Dispatchers.IO) {
                    if (useKnowledge) {
                        // 读题 -> 检索 -> 带资料作答；任一前置失败都会退化为纯看图
                        QuizClient.solveWithKnowledge(
                            dataUri = shot.dataUri,
                            onStage = { _, text -> stageText.set(text) },
                            onProgress = { total -> received.set(total) }
                        )
                    } else {
                        QuizClient.solve(shot.dataUri) { total -> received.set(total) }
                    }
                }
                ticker.cancel()
                OverlayController.hideStatus()
                val seconds = (System.currentTimeMillis() - started) / 1000.0
                OverlayController.showAnswerCard(
                    result.answer,
                    result.explanation,
                    String.format("%.1fs", seconds),
                    result.references
                )
            } catch (e: QuizClient.QuizException) {
                OverlayController.showError(e.message ?: "出错了")
            } catch (e: Exception) {
                OverlayController.showError("出错了：${e.message}")
            } finally {
                ticker?.cancel()
                running.set(false)
                OverlayController.showBall()
            }
        }
    }

    /** 点击时给一点触觉反馈，让用户确认点到了。 */
    private fun buzz(context: Context) {
        try {
            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val manager =
                    context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
                manager.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            }
            if (!vibrator.hasVibrator()) return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vibrator.vibrate(
                    VibrationEffect.createOneShot(18, VibrationEffect.DEFAULT_AMPLITUDE)
                )
            } else {
                @Suppress("DEPRECATION")
                vibrator.vibrate(18)
            }
        } catch (_: Exception) {
        }
    }
}
```

### `app/src/main/java/com/quizhelper/ui/SettingsActivity.kt`
> ⚠️ 这是 P2 时期快照，P3 对此文件有改动；最新完整代码见第 6.6 节。
> 设置页新增参考资料分组：总是带资料、显示依据、片段数、管理/清空知识库。

```kotlin
package com.quizhelper.ui

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Bundle
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.quizhelper.R
import com.quizhelper.ai.ProviderPresets
import com.quizhelper.ai.QuizClient
import com.quizhelper.core.Prefs
import com.quizhelper.databinding.ActivitySettingsBinding
import com.quizhelper.knowledge.KnowledgeRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class SettingsActivity : AppCompatActivity() {
    private lateinit var binding: ActivitySettingsBinding
    private val scope = CoroutineScope(Dispatchers.Main)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        setupProviderSpinner()
        applyPrefsToUi()

        binding.spinnerProvider.onItemSelectedListener =
            object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(
                    parent: AdapterView<*>?, view: View?, pos: Int, id: Long
                ) = onProviderSelected(pos)

                override fun onNothingSelected(parent: AdapterView<*>?) {}
            }

        binding.btnSave.setOnClickListener { save() }
        binding.btnTest.setOnClickListener { testConnection() }
        binding.btnClear.setOnClickListener { confirmClear() }
        binding.btnEye.setOnClickListener { toggleEye() }
        binding.btnManageKnowledge.setOnClickListener {
            startActivity(Intent(this, KnowledgeActivity::class.java))
        }
        binding.btnClearKnowledge.setOnClickListener { confirmClearKnowledge() }
    }

    override fun onResume() {
        super.onResume()
        updateKbStats()
    }

    private fun setupProviderSpinner() {
        val adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_item,
            ProviderPresets.ALL.map { it.label }
        )
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        binding.spinnerProvider.adapter = adapter
    }

    private fun applyPrefsToUi() {
        val idx = ProviderPresets.ALL.indexOfFirst { it.id == Prefs.provider }.coerceAtLeast(0)
        binding.spinnerProvider.setSelection(idx)
        binding.etApiKey.setText(Prefs.apiKey)
        binding.etBaseUrl.setText(Prefs.baseUrl)
        binding.etModel.setText(Prefs.modelName)
        binding.etSysPrompt.setText(Prefs.sysPrompt)
        binding.etMaxEdge.setText(Prefs.maxEdge.toString())
        binding.etQuality.setText(Prefs.jpegQuality.toString())
        binding.cbThinking.isChecked = Prefs.thinkingEnabled
        binding.cbRagAlways.isChecked = Prefs.ragAlways
        binding.cbRagCites.isChecked = Prefs.ragShowCites
        binding.etRagTopK.setText(Prefs.ragTopK.toString())
        onProviderSelected(idx)
        updateKeyHint()
        updateKbStats()
    }

    private fun onProviderSelected(pos: Int) {
        val preset = ProviderPresets.ALL[pos]
        val isCustom = preset.id == "custom"
        binding.chkCustom.isChecked = isCustom
        binding.layoutCustom.visibility = if (isCustom) View.VISIBLE else View.GONE
        if (!isCustom) {
            if (binding.etBaseUrl.text.isNullOrBlank()) binding.etBaseUrl.setText(preset.baseUrl)
            if (binding.etModel.text.isNullOrBlank()) binding.etModel.setText(preset.model)
        }
    }

    private fun save() {
        val pos = binding.spinnerProvider.selectedItemPosition
        val preset = ProviderPresets.ALL[pos]
        Prefs.provider = preset.id
        Prefs.apiKey = binding.etApiKey.text.toString().trim()
        Prefs.baseUrl = binding.etBaseUrl.text.toString().trim()
        Prefs.modelName = binding.etModel.text.toString().trim()
        Prefs.sysPrompt = binding.etSysPrompt.text.toString().trim()
        Prefs.maxEdge = binding.etMaxEdge.text.toString().toIntOrNull() ?: 1280
        Prefs.jpegQuality =
            binding.etQuality.text.toString().toIntOrNull()?.coerceIn(50, 95) ?: 80
        Prefs.thinkingEnabled = binding.cbThinking.isChecked
        Prefs.ragAlways = binding.cbRagAlways.isChecked
        Prefs.ragShowCites = binding.cbRagCites.isChecked
        Prefs.ragTopK = binding.etRagTopK.text.toString().toIntOrNull() ?: 4
        updateKeyHint()
        Toast.makeText(this, "已保存", Toast.LENGTH_SHORT).show()
    }

    private fun updateKbStats() {
        scope.launch {
            val stats = withContext(Dispatchers.IO) { KnowledgeRepository.stats() }
            binding.tvKbStats.text =
                "知识库：${stats.docs} 份资料 · ${stats.chunks} 段 · 启用 ${stats.enabledDocs} 份"
        }
    }

    private fun confirmClearKnowledge() {
        AlertDialog.Builder(this)
            .setTitle("清空知识库")
            .setMessage("将删除全部参考资料与索引，不可恢复。确定？")
            .setPositiveButton("清空") { _, _ ->
                scope.launch {
                    withContext(Dispatchers.IO) { KnowledgeRepository.clearAll() }
                    updateKbStats()
                    Toast.makeText(this@SettingsActivity, "知识库已清空", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun testConnection() {
        val bmp = makeSampleBitmap()
        val dataUri = bitmapToDataUri(bmp, 80)
        binding.tvTestResult.text = "测试中…"
        scope.launch {
            val start = System.currentTimeMillis()
            try {
                val result = withContext(Dispatchers.IO) { QuizClient.solve(dataUri) }
                val seconds = (System.currentTimeMillis() - start) / 1000.0
                binding.tvTestResult.text =
                    "成功（耗时 ${String.format("%.1f", seconds)}s）｜答案：${result.answer}\n解析：${result.explanation}"
            } catch (e: QuizClient.QuizException) {
                val seconds = (System.currentTimeMillis() - start) / 1000.0
                binding.tvTestResult.text = "失败（${String.format("%.1f", seconds)}s）：${e.message}"
            } catch (e: Exception) {
                binding.tvTestResult.text = "失败：${e.message}"
            }
        }
    }

    private fun confirmClear() {
        AlertDialog.Builder(this)
            .setTitle("清除配置")
            .setMessage("将清除 API Key 与所有设置并恢复默认，确定？")
            .setPositiveButton("清除") { _, _ ->
                Prefs.clearAll()
                applyPrefsToUi()
                Toast.makeText(this, "已清除", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun toggleEye() {
        val isPassword = (binding.etApiKey.inputType
                and android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD) != 0
        binding.etApiKey.inputType = if (isPassword)
            android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        else
            android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        binding.etApiKey.setSelection(binding.etApiKey.text?.length ?: 0)
    }

    private fun updateKeyHint() {
        val len = Prefs.apiKeyLength()
        binding.tvKeyHint.text = if (len > 0) "已设置（共 $len 位）" else "未设置"
    }

    private fun makeSampleBitmap(): Bitmap {
        val bmp = Bitmap.createBitmap(400, 200, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(Color.WHITE)
        val p = Paint().apply { color = Color.BLACK; textSize = 28f }
        c.drawText("示例题目：1 + 1 = ?", 20f, 80f, p)
        c.drawText("A.1   B.2   C.3", 20f, 130f, p)
        return bmp
    }

    private fun bitmapToDataUri(bmp: Bitmap, quality: Int): String {
        val out = java.io.ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, quality, out)
        return "data:image/jpeg;base64," +
            android.util.Base64.encodeToString(out.toByteArray(), android.util.Base64.NO_WRAP)
    }
}
```

### `app/src/main/res/layout/activity_settings.xml`
> ⚠️ 这是 P2 时期快照，P3 对此文件有改动；最新完整代码见第 6.6 节。
> 设置页新增参考资料区域。

```xml
<?xml version="1.0" encoding="utf-8"?>
<ScrollView xmlns:android="http://schemas.android.com/apk/res/android"
    android:layout_width="match_parent"
    android:layout_height="match_parent">

    <LinearLayout
        android:orientation="vertical"
        android:padding="16dp"
        android:layout_width="match_parent"
        android:layout_height="wrap_content">

        <TextView
            android:text="模型配置"
            android:textSize="16sp"
            android:textStyle="bold"
            android:layout_marginBottom="8dp"
            android:layout_width="wrap_content"
            android:layout_height="wrap_content" />

        <Spinner
            android:id="@+id/spinnerProvider"
            android:layout_width="match_parent"
            android:layout_height="wrap_content" />

        <CheckBox
            android:id="@+id/chkCustom"
            android:text="自定义端点（展开 Base URL / Model）"
            android:layout_marginTop="4dp"
            android:layout_width="match_parent"
            android:layout_height="wrap_content" />

        <LinearLayout
            android:id="@+id/layoutCustom"
            android:orientation="vertical"
            android:visibility="gone"
            android:layout_marginTop="8dp"
            android:layout_width="match_parent"
            android:layout_height="wrap_content">

            <EditText
                android:id="@+id/etBaseUrl"
                android:hint="Base URL（如 https://ark.cn-beijing.volces.com/api/v3）"
                android:inputType="textUri"
                android:layout_width="match_parent"
                android:layout_height="wrap_content" />

            <EditText
                android:id="@+id/etModel"
                android:hint="Model 名称"
                android:layout_marginTop="8dp"
                android:layout_width="match_parent"
                android:layout_height="wrap_content" />
        </LinearLayout>

        <com.google.android.material.textfield.TextInputLayout
            android:hint="API Key（仅存于本机加密存储）"
            android:layout_marginTop="12dp"
            android:layout_width="match_parent"
            android:layout_height="wrap_content">

            <com.google.android.material.textfield.TextInputEditText
                android:id="@+id/etApiKey"
                android:inputType="textPassword"
                android:layout_width="match_parent"
                android:layout_height="wrap_content" />
        </com.google.android.material.textfield.TextInputLayout>

        <LinearLayout
            android:orientation="horizontal"
            android:layout_width="match_parent"
            android:layout_height="wrap_content">

            <Button
                android:id="@+id/btnEye"
                android:text="显示/隐藏 Key"
                android:layout_width="wrap_content"
                android:layout_height="wrap_content" />

            <TextView
                android:id="@+id/tvKeyHint"
                android:text="未设置"
                android:layout_gravity="center_vertical"
                android:layout_marginStart="12dp"
                android:layout_width="wrap_content"
                android:layout_height="wrap_content" />
        </LinearLayout>

        <TextView
            android:text="答题行为（高级）"
            android:textSize="16sp"
            android:textStyle="bold"
            android:layout_marginTop="20dp"
            android:layout_marginBottom="8dp"
            android:layout_width="wrap_content"
            android:layout_height="wrap_content" />

        <EditText
            android:id="@+id/etSysPrompt"
            android:hint="System Prompt"
            android:gravity="top"
            android:minLines="3"
            android:layout_width="match_parent"
            android:layout_height="wrap_content" />

        <LinearLayout
            android:orientation="horizontal"
            android:layout_marginTop="8dp"
            android:layout_width="match_parent"
            android:layout_height="wrap_content">

            <EditText
                android:id="@+id/etMaxEdge"
                android:hint="截图最长边(px)"
                android:inputType="number"
                android:layout_weight="1"
                android:layout_width="0dp"
                android:layout_height="wrap_content" />

            <EditText
                android:id="@+id/etQuality"
                android:hint="JPEG质量(50-95)"
                android:inputType="number"
                android:layout_marginStart="12dp"
                android:layout_weight="1"
                android:layout_width="0dp"
                android:layout_height="wrap_content" />
        </LinearLayout>

        <CheckBox
            android:id="@+id/cbThinking"
            android:text="深度思考（更准但明显更慢，建议关闭）"
            android:layout_marginTop="8dp"
            android:layout_width="wrap_content"
            android:layout_height="wrap_content" />

        <TextView
            android:text="参考资料（知识库）"
            android:textSize="16sp"
            android:textStyle="bold"
            android:layout_marginTop="20dp"
            android:layout_marginBottom="8dp"
            android:layout_width="wrap_content"
            android:layout_height="wrap_content" />

        <CheckBox
            android:id="@+id/cbRagAlways"
            android:text="总是带资料（先读题再检索，约慢 2~3 秒）"
            android:layout_width="match_parent"
            android:layout_height="wrap_content" />

        <CheckBox
            android:id="@+id/cbRagCites"
            android:text="答案卡片显示依据出处"
            android:layout_width="match_parent"
            android:layout_height="wrap_content" />

        <EditText
            android:id="@+id/etRagTopK"
            android:hint="检索片段数（1-8，默认 4）"
            android:inputType="number"
            android:layout_width="match_parent"
            android:layout_height="wrap_content" />

        <TextView
            android:id="@+id/tvKbStats"
            android:text="知识库：0 份资料 · 0 段"
            android:textSize="13sp"
            android:layout_marginTop="6dp"
            android:layout_width="match_parent"
            android:layout_height="wrap_content" />

        <Button
            android:id="@+id/btnManageKnowledge"
            android:text="管理知识库"
            android:layout_marginTop="8dp"
            android:layout_width="match_parent"
            android:layout_height="wrap_content" />

        <Button
            android:id="@+id/btnClearKnowledge"
            android:text="清空知识库"
            android:layout_width="match_parent"
            android:layout_height="wrap_content" />

        <TextView
            android:text="连通测试"
            android:textSize="16sp"
            android:textStyle="bold"
            android:layout_marginTop="20dp"
            android:layout_marginBottom="8dp"
            android:layout_width="wrap_content"
            android:layout_height="wrap_content" />

        <Button
            android:id="@+id/btnTest"
            android:text="测试连接（发送内置示例题图）"
            android:layout_width="match_parent"
            android:layout_height="wrap_content" />

        <TextView
            android:id="@+id/tvTestResult"
            android:text="结果将显示在这里"
            android:textSize="13sp"
            android:layout_marginTop="8dp"
            android:layout_width="match_parent"
            android:layout_height="wrap_content" />

        <Button
            android:id="@+id/btnSave"
            android:text="保存配置"
            android:layout_marginTop="20dp"
            android:layout_width="match_parent"
            android:layout_height="wrap_content" />

        <Button
            android:id="@+id/btnClear"
            android:text="清除密钥与配置"
            android:layout_marginTop="8dp"
            android:layout_width="match_parent"
            android:layout_height="wrap_content" />

        <TextView
            android:id="@+id/tvCompliance"
            android:text="合规声明：本工具仅用于辅助学习，不自动代答、不参与任何违规考试；截图与答题内容仅在本地与你所选模型之间传输，密钥仅存于本机。"
            android:textSize="12sp"
            android:textColor="#B3261E"
            android:layout_marginTop="24dp"
            android:layout_width="match_parent"
            android:layout_height="wrap_content" />

    </LinearLayout>
</ScrollView>
```

### `app/src/main/java/com/quizhelper/core/Prefs.kt`
> 新增 RAG 配置项：ragAlways / ragLongPress / ragTopK / ragShowCites。

```kotlin
package com.quizhelper.core

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKeys

/**
 * 配置与密钥存储。
 * 密钥仅存于本机 EncryptedSharedPreferences，绝不打印明文到日志。
 */
object Prefs {
    private const val FILE_NAME = "quiz_prefs"
    private lateinit var sp: SharedPreferences

    fun init(context: Context) {
        if (::sp.isInitialized) return
        val app = context.applicationContext
        sp = try {
            val masterKeyAlias = MasterKeys.getOrCreate(MasterKeys.AES256_GCM_SPEC)
            EncryptedSharedPreferences.create(
                FILE_NAME,
                masterKeyAlias,
                app,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
        } catch (e: Exception) {
            // 极少数设备 Keystore 异常时回退到普通私有存储，保证可用
            app.getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE)
        }
    }

    var provider: String
        get() = sp.getString(KEY_PROVIDER, "doubao") ?: "doubao"
        set(v) = sp.edit().putString(KEY_PROVIDER, v).apply()

    var apiKey: String
        get() = sp.getString(KEY_API_KEY, "") ?: ""
        set(v) = sp.edit().putString(KEY_API_KEY, v).apply()

    var baseUrl: String
        get() = sp.getString(KEY_BASE_URL, "") ?: ""
        set(v) = sp.edit().putString(KEY_BASE_URL, v).apply()

    var modelName: String
        get() = sp.getString(KEY_MODEL, "") ?: ""
        set(v) = sp.edit().putString(KEY_MODEL, v).apply()

    var sysPrompt: String
        get() {
            val v = sp.getString(KEY_SYS_PROMPT, DEFAULT_SYS_PROMPT) ?: DEFAULT_SYS_PROMPT
            // 老版本存过冗长的旧默认提示词，自动升级为更省 token 的新版
            return if (v == LEGACY_SYS_PROMPT) DEFAULT_SYS_PROMPT else v
        }
        set(v) = sp.edit().putString(KEY_SYS_PROMPT, v).apply()

    /** 是否开启深度思考。默认关闭：看图答题不需要推理链，开着会慢一个量级。 */
    var thinkingEnabled: Boolean
        get() = sp.getBoolean(KEY_THINKING, false)
        set(v) = sp.edit().putBoolean(KEY_THINKING, v).apply()

    /** 点球时是否总是带资料检索（P3 使用，默认关：先给快答案，需要时再查）。 */
    var ragAlways: Boolean
        get() = sp.getBoolean(KEY_RAG_ALWAYS, false)
        set(v) = sp.edit().putBoolean(KEY_RAG_ALWAYS, v).apply()

    /** 长按悬浮球是否走带资料流程（P3 使用）。 */
    var ragLongPress: Boolean
        get() = sp.getBoolean(KEY_RAG_LONG_PRESS, true)
        set(v) = sp.edit().putBoolean(KEY_RAG_LONG_PRESS, v).apply()

    /** 检索返回的片段数，1~8。 */
    var ragTopK: Int
        get() = sp.getInt(KEY_RAG_TOP_K, 4).coerceIn(1, 8)
        set(v) = sp.edit().putInt(KEY_RAG_TOP_K, v.coerceIn(1, 8)).apply()

    /** 答案卡片是否展示「依据出处」。 */
    var ragShowCites: Boolean
        get() = sp.getBoolean(KEY_RAG_SHOW_CITES, true)
        set(v) = sp.edit().putBoolean(KEY_RAG_SHOW_CITES, v).apply()

    var maxEdge: Int
        get() = sp.getInt(KEY_MAX_EDGE, 1280)
        set(v) = sp.edit().putInt(KEY_MAX_EDGE, v).apply()

    var jpegQuality: Int
        get() = sp.getInt(KEY_JPEG_QUALITY, 80)
        set(v) = sp.edit().putInt(KEY_JPEG_QUALITY, v).apply()

    var ballEnabled: Boolean
        get() = sp.getBoolean(KEY_BALL_ENABLED, true)
        set(v) = sp.edit().putBoolean(KEY_BALL_ENABLED, v).apply()

    var overlayGranted: Boolean
        get() = sp.getBoolean(KEY_OVERLAY_GRANTED, false)
        set(v) = sp.edit().putBoolean(KEY_OVERLAY_GRANTED, v).apply()

    var captureGranted: Boolean
        get() = sp.getBoolean(KEY_CAPTURE_GRANTED, false)
        set(v) = sp.edit().putBoolean(KEY_CAPTURE_GRANTED, v).apply()

    fun apiKeyLength(): Int = apiKey.length

    fun clearAll() = sp.edit().clear().apply()

    private const val KEY_PROVIDER = "provider"
    private const val KEY_API_KEY = "api_key"
    private const val KEY_BASE_URL = "base_url"
    private const val KEY_MODEL = "model_name"
    private const val KEY_SYS_PROMPT = "sys_prompt"
    private const val KEY_MAX_EDGE = "max_edge"
    private const val KEY_JPEG_QUALITY = "jpeg_quality"
    private const val KEY_BALL_ENABLED = "ball_enabled"
    private const val KEY_OVERLAY_GRANTED = "overlay_granted"
    private const val KEY_CAPTURE_GRANTED = "capture_granted"
    private const val KEY_THINKING = "thinking_enabled"
    private const val KEY_RAG_ALWAYS = "rag_always"
    private const val KEY_RAG_LONG_PRESS = "rag_long_press"
    private const val KEY_RAG_TOP_K = "rag_top_k"
    private const val KEY_RAG_SHOW_CITES = "rag_show_cites"

    const val DEFAULT_SYS_PROMPT =
        "你是答题助手。用户会发来一张题目截图，请阅读题目与选项，给出最可能的答案，并用简洁中文解析。" +
            "必须且只返回一个 JSON 对象，格式：{\"answer\":\"答案\",\"explanation\":\"解析（不超过80字）\"}。" +
            "answer 只写答案本身（选项字母或填空结果），不要复述题目；解析只讲关键理由。" +
            "不要输出任何额外文字、markdown 代码块或思考过程。"

    /** v1 的默认提示词，用于自动迁移。 */
    private const val LEGACY_SYS_PROMPT =
        "你是答题助手。用户会发来一张题目截图，请阅读图片中的题目与选项，给出最可能的答案，" +
            "并用简洁中文做简要解析。必须且只返回一个 JSON 对象，格式：" +
            "{\"answer\":\"你的答案\",\"explanation\":\"简要解析\"}。" +
            "不要输出任何额外文字、markdown 代码块或解释。"
}
```

---

## 6. P3：卡片重答与长按悬浮球

### 6.1 为什么要两条触发路径

P2 把「要不要查资料」做成了设置里的全局开关：开了每次都慢 2~3 秒，不开就永远用不上。
但真实答题时这是一个**逐题决策**：简单的计算题不需要资料，教材原题却必须核对。

P3 把决策放回操作本身，提供三个档位：

| 手势 | 行为 | 典型耗时 | 适用场景 |
|---|---|---|---|
| 点球（<400ms，位移 <10dp） | 按设置决定；默认纯看图 | 3~6s | 大多数题，先要一个快答案 |
| 长按球 400ms（位移 <10dp） | 强制「读题 → 检索 → 带资料作答」 | 6~10s | 一眼看出是教材/题库原题 |
| 卡片「查资料重答」 | **复用本次截图**，强制带资料重答 | 5~8s | 快答已出但不确定，想核对资料 |

三者最终都走 `CaptureCoordinator.startFlow`，差别只有两个布尔量：

- `needCapture`：要不要重新截屏（点球/长按为 true，卡片重答为 false）；
- `forceKnowledge`：要不要强制检索（长按/重答为 true，点球看设置）。

卡片重答的关键是**不重新截屏**：题目还在屏幕上，但用户可能已经滚动；复用同一帧既保证问的是同一道题，
也省掉一次 150ms 截帧与悬浮窗隐藏/恢复的闪烁。

```
【点球】
OverlayController.BallTouchListener.UP
  → CaptureCoordinator.requestCapture(forceKnowledge=false)
  → startFlow(needCapture=true)
  → ScreenCaptureManager.captureToDataUri() → lastShot 缓存
  → useKnowledge = Prefs.ragAlways && 有资料
  → 卡片（onLookup = 有资料 ? lookupAgain : null）

【长按】
DOWN → postDelayed(400ms)
  → 触发：requestCapture(forceKnowledge=true)，球隐藏，重新截屏
  → useKnowledge = true（知识库为空则提示并退化为纯看图）

【卡片重答】
btnLookup.onClick → dismissCard()
  → CaptureCoordinator.lookupAgain()
  → 校验 lastShot 存在且未过期、知识库有启用资料
  → startFlow(needCapture=false, forceKnowledge=true)   // 不再截屏
```

### 6.2 手势状态机

P2 的实现是 `setOnClickListener` + `setOnTouchListener` 混用：`onTouch` 在 DOWN 返回 false、
MOVE/UP 返回 true。能跑，但事件归属很绕，再加长按必然打架。P3 把三种手势收进同一个状态机：

```
ACTION_DOWN
  │ 记录起点；handler.postDelayed(longPressTask, 400ms)
  │
  ├── 400ms 到点，仍按住且未移动 ──► 长按触发
  │       longFired = true
  │       Prefs.ragLongPress ? requestCapture(forceKnowledge=true) : 忽略
  │       球被隐藏，后续 UP 不再触发点击
  │
  ├── ACTION_MOVE 位移 ≥ 10dp ──► moved = true
  │       removeCallbacks(longPressTask)      // 取消长按
  │       跟随手指 updateViewLayout           // 拖动
  │
  ├── ACTION_UP 且 !moved && !longFired ──► 点击
  │       requestCapture(forceKnowledge=false)
  │
  └── ACTION_CANCEL / UP ──► removeCallbacks(longPressTask) 清理定时器
```

两个容易忽略的点：

1. **DOWN 必须返回 true**。返回 false 时后续事件虽仍会送来，但 View 可能把 DOWN 当成点击序列的开始，
   与长按定时器产生竞争；返回 true 表示「这个手势我全权处理」，UP 里自己判定点击。
2. **长按触发后不能再拖动**。此时球已 `hideBall()`，继续 `updateViewLayout` 会抛
   `IllegalArgumentException`（View 不在 WindowManager 中），代码里用 `!longFired` 挡住，
   并且 `updateViewLayout` 外层仍有 try/catch 兜底。

### 6.3 截图缓存的三条约束

`lookupAgain()` 能成立的前提是「上一次的截图还在」。缓存实现刻意做得很窄：

| 约束 | 实现 | 原因 |
|---|---|---|
| 只在内存 | `@Volatile var lastShot`，不写文件、不进 SharedPreferences | 截图含用户屏幕内容，落盘会留下隐私副本 |
| 10 分钟过期 | `SHOT_TTL_MS = 10 * 60 * 1000L` | 超过这个时间，用户大概率已经翻页，拿旧帧重答会答错题 |
| 只留一帧 | 新截图直接覆盖，不做队列 | 内存恒定 200~400KB，不需要清理逻辑 |

过期或为空时不是静默失败，而是弹一张错误卡片：

- `截图已过期，请重新点球截题后再查资料`
- `知识库还没有启用中的资料，请先到设置里导入`

### 6.4 按钮的显示条件

`showAnswerCard(..., onLookup)` 的 `onLookup` 为 null 时不显示按钮（布局里默认 `gone`）：

| 场景 | 是否显示 | 理由 |
|---|---|---|
| 知识库有启用资料，作答成功 | 显示 | 重答有意义 |
| 知识库为空 | 隐藏 | 点了必然提示「没有资料」，不如不给 |
| 出错卡片（超时/401/截图失败） | 隐藏 | 没有可复用的成功截图；且错误卡片由 `showError` 构造，不传 `onLookup` |
| 知识库资料全部被停用 | 隐藏 | `hasEnabledData()` 为 false |

点击顺序是**先 `dismissCard()` 再回调**：旧答案必须先消失，否则新请求的状态胶囊会和旧卡片同屏，
用户分不清哪张是新的。若此时上一次请求仍在跑，`startFlow` 的 `AtomicBoolean` 会直接拒绝，
不会产生并发请求。

### 6.5 改动清单

| 文件 | 行数 | 改动 |
|---|---|---|
| `overlay/OverlayController.kt` | 407 | 卡片新增 `onLookup` 参数与按钮绑定；重写 `BallTouchListener` 为点击/长按/拖动三态状态机；新增 `LONG_PRESS_MS`、`TOUCH_SLOP_DP`。 |
| `capture/CaptureCoordinator.kt` | 222 | 新增 `lastShot` 缓存与 10 分钟 TTL；抽出 `startFlow(needCapture, forceKnowledge)`；新增 `lookupAgain()`；`requestCapture` 支持 `forceKnowledge`；恢复 `runCapture` 供授权回调使用。 |
| `res/layout/overlay_answer_card.xml` | 108 | 新增 `btnLookup`（整行、默认 gone），按钮行上移。 |
| `ui/SettingsActivity.kt` | 210 | 读写 `cbRagLongPress`。 |
| `res/layout/activity_settings.xml` | 238 | 参考资料区新增「长按悬浮球 0.4 秒 = 带资料重答」开关。 |
| `core/Prefs.kt` | 135 | 无需新增字段：`ragLongPress` 在 P1 已预留，P3 只是接上 UI 与手势。 |

### 6.6 完整代码

### `app/src/main/java/com/quizhelper/overlay/OverlayController.kt`
> 悬浮球手势状态机 + 卡片按钮绑定。

```kotlin
package com.quizhelper.overlay

import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import com.quizhelper.R
import com.quizhelper.capture.CaptureCoordinator
import com.quizhelper.core.Prefs
import com.quizhelper.databinding.OverlayAnswerCardBinding
import com.quizhelper.databinding.OverlayBallBinding
import com.quizhelper.databinding.OverlayStatusBinding
import com.quizhelper.knowledge.Reference

/**
 * 通过 WindowManager 管理悬浮球与答案卡片。
 * 悬浮球可拖动；点击触发截题；长按 400ms 直接走「带资料重答」；答案卡片只展示与复制，不回填。
 */
object OverlayController {

    /** 长按判定时长：太短会与点击冲突，太长手感变差。 */
    private const val LONG_PRESS_MS = 400L

    /** 位移超过这个距离（dp）就算拖动，取消长按与点击。 */
    private const val TOUCH_SLOP_DP = 10

    private lateinit var context: Context
    private lateinit var wm: WindowManager

    private lateinit var ballBinding: OverlayBallBinding
    private var ballParams: WindowManager.LayoutParams? = null
    private var ballShown = false

    private var cardBinding: OverlayAnswerCardBinding? = null
    private var cardParams: WindowManager.LayoutParams? = null
    private var cardShown = false

    /** 上次拖动后的卡片位置，-1 表示未拖动过（用默认下方位置）。 */
    private var lastCardX = -1
    private var lastCardY = -1

    private var statusBinding: OverlayStatusBinding? = null
    private var statusShown = false

    fun init(ctx: Context) {
        context = ContextThemeWrapper(ctx.applicationContext, R.style.Theme_QuizHelper)
        wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    }

    fun canDrawOverlays(): Boolean = Settings.canDrawOverlays(context)

    fun isBallShown(): Boolean = ballShown

    fun showBall() {
        if (ballShown) return
        if (!canDrawOverlays()) {
            requestOverlayPermission()
            return
        }
        ballBinding = OverlayBallBinding.inflate(LayoutInflater.from(context))
        ballParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = 0
            y = 220
        }
        ballBinding.root.setOnTouchListener(BallTouchListener())
        wm.addView(ballBinding.root, ballParams)
        ballShown = true
    }

    fun hideBall() {
        if (ballShown) {
            try {
                wm.removeView(ballBinding.root)
            } catch (_: Exception) {
            }
            ballShown = false
        }
    }

    /**
     * 展示答案卡片。
     *
     * @param onLookup 非空时显示「查资料重答」按钮；点击后回调（复用上一次截图重新检索作答）。
     *                 出错卡片不传此参数，避免用户在无截图时点到一个必然失败的按钮。
     */
    fun showAnswerCard(
        answer: String,
        explanation: String,
        footer: String = "",
        references: List<Reference> = emptyList(),
        onLookup: (() -> Unit)? = null
    ) {
        hideStatus()
        dismissCard()
        val binding = OverlayAnswerCardBinding.inflate(LayoutInflater.from(context))
        cardBinding = binding
        binding.tvTitle.text = if (footer.isBlank()) "⠿ 答题结果" else "⠿ 答题结果 · $footer"
        binding.tvAnswer.text = answer.ifBlank { "（未识别到答案）" }
        binding.tvExplanation.text = explanation.ifBlank { "（无解析）" }

        // 依据出处：一行摘要，点一下展开原文，便于用户核对
        val showCites = references.isNotEmpty() && Prefs.ragShowCites
        if (showCites) {
            binding.tvCites.visibility = View.VISIBLE
            binding.tvCites.text = "依据 " + references.joinToString("   ") {
                "${circleNo(it.no)}《${it.docTitle}》第${it.seq}段"
            }
            binding.tvCites.setOnClickListener {
                val detail = binding.svCiteDetail
                if (detail.visibility == View.VISIBLE) {
                    detail.visibility = View.GONE
                } else {
                    binding.tvCiteDetail.text = references.joinToString("\n\n") { ref ->
                        "[${ref.no}] 《${ref.docTitle}》第 ${ref.seq} 段" +
                            "（相关度 ${(ref.score * 100).toInt()}%）\n${ref.text}"
                    }
                    detail.visibility = View.VISIBLE
                }
            }
        }

        // 查资料重答：复用本次截图，跳过重新截屏，直接走「读题 → 检索 → 作答」
        binding.btnLookup.visibility = if (onLookup != null) View.VISIBLE else View.GONE
        binding.btnLookup.setOnClickListener {
            dismissCard()
            onLookup?.invoke()
        }

        binding.btnCopy.visibility = View.VISIBLE
        binding.btnCopy.setOnClickListener {
            val citeText = if (showCites) {
                "\n\n依据：" + references.joinToString("；") { "《${it.docTitle}》第${it.seq}段" }
            } else {
                ""
            }
            copyText("$answer\n$explanation$citeText")
        }
        binding.btnClose.setOnClickListener { dismissCard() }

        val dm = context.resources.displayMetrics
        val cardWidth = (dm.widthPixels * 0.9).toInt()
        cardParams = WindowManager.LayoutParams(
            cardWidth,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            // 默认落在屏幕下半部，避免挡住上方的长题干；拖动过则沿用上次位置
            x = if (lastCardX >= 0) lastCardX else (dm.widthPixels - cardWidth) / 2
            y = if (lastCardY >= 0) lastCardY else (dm.heightPixels * 0.56f).toInt()
        }
        // 标题与答案区都可拖动（不占用按钮和滚动区域）
        val drag = CardDragListener()
        binding.tvTitle.setOnTouchListener(drag)
        binding.tvAnswer.setOnTouchListener(drag)

        wm.addView(binding.root, cardParams)
        cardShown = true
        // 首次布局后把卡片夹进屏幕内，避免超出底部
        binding.root.post {
            val params = cardParams ?: return@post
            if (!cardShown) return@post
            val h = binding.root.height
            if (h > 0) {
                params.x = params.x.coerceIn(0, (dm.widthPixels - binding.root.width).coerceAtLeast(0))
                params.y = params.y.coerceIn(0, (dm.heightPixels - h - dp(12)).coerceAtLeast(0))
                lastCardX = params.x
                lastCardY = params.y
                try {
                    wm.updateViewLayout(binding.root, params)
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun dp(v: Int): Int = (v * context.resources.displayMetrics.density).toInt()

    /** 1 -> ①，用于卡片上的依据编号。 */
    private fun circleNo(n: Int): String {
        val marks = "①②③④⑤⑥⑦⑧"
        return if (n in 1..marks.length) marks[n - 1].toString() else "[$n]"
    }

    /** 按住卡片标题/答案区域拖动，位置会被记住，下次直接出现在同一处。 */
    private class CardDragListener : View.OnTouchListener {
        private var startX = 0
        private var startY = 0
        private var downRawX = 0f
        private var downRawY = 0f

        override fun onTouch(v: View, event: MotionEvent): Boolean {
            val params = OverlayController.cardParams ?: return false
            val root = OverlayController.cardBinding?.root ?: return false
            val dm = OverlayController.context.resources.displayMetrics
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    startX = params.x
                    startY = params.y
                    downRawX = event.rawX
                    downRawY = event.rawY
                    root.alpha = 0.9f
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    val maxX = (dm.widthPixels - root.width).coerceAtLeast(0)
                    val maxY = (dm.heightPixels - root.height - 24).coerceAtLeast(0)
                    params.x = (startX + (event.rawX - downRawX).toInt()).coerceIn(0, maxX)
                    params.y = (startY + (event.rawY - downRawY).toInt()).coerceIn(0, maxY)
                    try {
                        OverlayController.wm.updateViewLayout(root, params)
                    } catch (_: Exception) {
                    }
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    root.alpha = 1f
                    OverlayController.lastCardX = params.x
                    OverlayController.lastCardY = params.y
                    return true
                }
            }
            return false
        }
    }

    /**
     * 顶部居中的小型状态胶囊，用于「已截图 / 已发送 / 查询中」这类轻量反馈。
     * 不可点击、不抢焦点，不遮挡用户操作。
     */
    fun showStatus(text: String) {
        if (!canDrawOverlays()) return
        if (statusShown) {
            updateStatus(text)
            return
        }
        val binding = OverlayStatusBinding.inflate(LayoutInflater.from(context))
        binding.tvStatus.text = text
        binding.tvStatus.maxWidth = (context.resources.displayMetrics.widthPixels * 0.78).toInt()
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = 120
        }
        try {
            wm.addView(binding.root, params)
            statusBinding = binding
            statusShown = true
        } catch (_: Exception) {
        }
    }

    /** 更新状态胶囊文案（如计时）。 */
    fun updateStatus(text: String) {
        if (!statusShown) {
            showStatus(text)
            return
        }
        statusBinding?.tvStatus?.text = text
    }

    fun hideStatus() {
        if (!statusShown) return
        try {
            statusBinding?.root?.let { wm.removeView(it) }
        } catch (_: Exception) {
        }
        statusShown = false
        statusBinding = null
    }

    fun showError(msg: String) {
        hideStatus()
        showAnswerCard("出错了", msg)
    }

    fun dismissCard() {
        if (cardShown && cardBinding != null) {
            try {
                wm.removeView(cardBinding!!.root)
            } catch (_: Exception) {
            }
            cardShown = false
            cardBinding = null
        }
    }

    fun copyText(text: String) {
        try {
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            cm.setPrimaryClip(android.content.ClipData.newPlainText("quiz_answer", text))
            Toast.makeText(context, "已复制", Toast.LENGTH_SHORT).show()
        } catch (_: Exception) {
        }
    }

    private fun requestOverlayPermission() {
        val intent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:${context.packageName}")
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
        Toast.makeText(context, "请授予「显示在其他应用上层」权限", Toast.LENGTH_LONG).show()
    }

    /**
     * 悬浮球手势：
     * - 位移 < 10dp 且抬起 → 点击（普通截图作答）；
     * - 按住 400ms 且位移 < 10dp → 长按（强制带资料重答，可在设置里关闭）；
     * - 位移 ≥ 10dp → 拖动，取消长按与点击。
     *
     * 这三个手势共用一套状态，避免 OnClickListener 与 OnTouchListener 互相抢事件。
     */
    private class BallTouchListener : View.OnTouchListener {
        private val handler = Handler(Looper.getMainLooper())
        private var initialX = 0
        private var initialY = 0
        private var initialTouchX = 0f
        private var initialTouchY = 0f
        private var moved = false
        private var longFired = false
        private val slopPx =
            TOUCH_SLOP_DP * OverlayController.context.resources.displayMetrics.density

        private val longPressTask = Runnable {
            longFired = true
            if (Prefs.ragLongPress) {
                // 复用当前屏幕内容重新截一帧，并强制走检索流程
                CaptureCoordinator.requestCapture(
                    OverlayController.context,
                    forceKnowledge = true
                )
            }
        }

        override fun onTouch(v: View, event: MotionEvent): Boolean {
            val params = OverlayController.ballParams ?: return false
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    moved = false
                    longFired = false
                    handler.postDelayed(longPressTask, LONG_PRESS_MS)
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - initialTouchX
                    val dy = event.rawY - initialTouchY
                    if (!moved && (kotlin.math.abs(dx) > slopPx || kotlin.math.abs(dy) > slopPx)) {
                        moved = true
                        handler.removeCallbacks(longPressTask)
                    }
                    // 长按已触发时球已被隐藏，不再跟随手指
                    if (!longFired) {
                        params.x = initialX + dx.toInt()
                        params.y = initialY + dy.toInt()
                        try {
                            OverlayController.wm.updateViewLayout(v, params)
                        } catch (_: Exception) {
                        }
                    }
                    return true
                }
                MotionEvent.ACTION_UP -> {
                    handler.removeCallbacks(longPressTask)
                    if (!moved && !longFired) {
                        CaptureCoordinator.requestCapture(OverlayController.context)
                    }
                    return true
                }
                MotionEvent.ACTION_CANCEL -> {
                    handler.removeCallbacks(longPressTask)
                    return true
                }
            }
            return false
        }
    }
}
```

### `app/src/main/res/layout/overlay_answer_card.xml`
> 答案卡片：新增 btnLookup。

```xml
<?xml version="1.0" encoding="utf-8"?>
<com.google.android.material.card.MaterialCardView
    xmlns:android="http://schemas.android.com/apk/res/android"
    xmlns:app="http://schemas.android.com/apk/res-auto"
    android:layout_width="match_parent"
    android:layout_height="wrap_content"
    app:cardCornerRadius="16dp"
    app:cardElevation="8dp"
    app:cardBackgroundColor="#FFFFFF">

    <LinearLayout
        android:orientation="vertical"
        android:padding="16dp"
        android:layout_width="match_parent"
        android:layout_height="wrap_content">

        <TextView
            android:id="@+id/tvTitle"
            android:text="答题结果"
            android:textSize="15sp"
            android:textStyle="bold"
            android:textColor="#666666"
            android:layout_width="wrap_content"
            android:layout_height="wrap_content" />

        <TextView
            android:id="@+id/tvAnswer"
            android:textSize="19sp"
            android:textStyle="bold"
            android:textColor="#6750A4"
            android:layout_marginTop="8dp"
            android:layout_width="match_parent"
            android:layout_height="wrap_content" />

        <ScrollView
            android:layout_marginTop="8dp"
            android:layout_width="match_parent"
            android:layout_height="150dp">

            <TextView
                android:id="@+id/tvExplanation"
                android:textSize="14sp"
                android:textColor="#333333"
                android:layout_width="match_parent"
                android:layout_height="wrap_content" />
        </ScrollView>

        <TextView
            android:id="@+id/tvCites"
            android:layout_width="match_parent"
            android:layout_height="wrap_content"
            android:layout_marginTop="8dp"
            android:background="#F3EFFA"
            android:padding="8dp"
            android:textColor="#5B4B8A"
            android:textSize="12sp"
            android:visibility="gone" />

        <ScrollView
            android:id="@+id/svCiteDetail"
            android:layout_width="match_parent"
            android:layout_height="130dp"
            android:layout_marginTop="6dp"
            android:background="#FAF8FE"
            android:padding="8dp"
            android:visibility="gone">

            <TextView
                android:id="@+id/tvCiteDetail"
                android:layout_width="match_parent"
                android:layout_height="wrap_content"
                android:textColor="#666666"
                android:textSize="12sp" />
        </ScrollView>

        <Button
            android:id="@+id/btnLookup"
            android:text="查资料重答（复用本次截图）"
            android:textSize="13sp"
            android:minHeight="40dp"
            android:layout_marginTop="10dp"
            android:visibility="gone"
            android:layout_width="match_parent"
            android:layout_height="wrap_content" />

        <LinearLayout
            android:orientation="horizontal"
            android:layout_marginTop="8dp"
            android:layout_width="match_parent"
            android:layout_height="wrap_content">

            <Button
                android:id="@+id/btnCopy"
                android:text="复制"
                android:layout_width="0dp"
                android:layout_height="wrap_content"
                android:layout_weight="1" />

            <Button
                android:id="@+id/btnClose"
                android:text="关闭"
                android:layout_marginStart="8dp"
                android:layout_width="0dp"
                android:layout_height="wrap_content"
                android:layout_weight="1" />
        </LinearLayout>
    </LinearLayout>
</com.google.android.material.card.MaterialCardView>
```

### `app/src/main/java/com/quizhelper/capture/CaptureCoordinator.kt`
> 截图缓存 + 统一流程 + lookupAgain。

```kotlin
package com.quizhelper.capture

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.widget.Toast
import com.quizhelper.ai.QuizClient
import com.quizhelper.core.Prefs
import com.quizhelper.knowledge.KnowledgeRepository
import com.quizhelper.overlay.OverlayController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * 串联一次答题流程：点球 -> 隐藏自身 -> 截帧 -> 发视觉模型 -> 显示答案卡片。
 *
 * P3 新增两条入口：
 * - 长按球：`requestCapture(forceKnowledge = true)`，仍然重新截屏，但强制走检索；
 * - 卡片「查资料重答」：`lookupAgain()`，直接复用上一次截图，不重新截屏。
 *
 * 全程通过顶部小胶囊反馈：已截图 xxKB -> 正在读题/检索 -> 等待模型返回（Ns）。
 * 截屏期间不能显示任何悬浮窗，否则会被截进画面，所以第一帧提示出现在截图完成之后。
 */
object CaptureCoordinator {

    private val scope = CoroutineScope(Dispatchers.Main)
    private val running = AtomicBoolean(false)

    /**
     * 最近一次截图，仅内存缓存（约 200~400KB），供「查资料重答」复用。
     * 不落盘：截图含用户屏幕内容，避免留下隐私副本。
     */
    @Volatile
    private var lastShot: ScreenCaptureManager.Shot? = null

    @Volatile
    private var lastShotAt = 0L

    /** 缓存有效期：超过 10 分钟视为过期，避免拿着早已翻页的旧题重答。 */
    private const val SHOT_TTL_MS = 10 * 60 * 1000L

    /**
     * 悬浮球点击 / 长按入口。
     *
     * @param forceKnowledge 长按触发时为 true：即使没开「总是带资料」，也强制检索一次。
     */
    fun requestCapture(context: Context, forceKnowledge: Boolean = false) {
        if (running.get()) {
            // 重答/长按都可能在上一次请求未结束时被触发，给一句明确反馈而不是静默丢弃
            Toast.makeText(context, "正在处理上一次请求，请稍候", Toast.LENGTH_SHORT).show()
            return
        }
        buzz(context)
        if (ScreenCaptureManager.isReady()) {
            runCapture(context, forceKnowledge)
        } else {
            val intent = Intent(context, CapturePermissionActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }
    }

    /**
     * 授权完成后执行一次「截屏 + 作答」。
     * 由 [CapturePermissionActivity]（授权回调）与 [CaptureService]（前台服务启动）调用。
     */
    fun runCapture(context: Context, forceKnowledge: Boolean = false) {
        startFlow(context, needCapture = true, forceKnowledge = forceKnowledge)
    }

    /**
     * 卡片「查资料重答」：复用上一次截图，跳过截屏，直接读题 + 检索 + 作答。
     * 缓存失效或知识库为空时给出明确提示，不静默失败。
     */
    fun lookupAgain(context: Context) {
        val shot = lastShot
        if (shot == null || System.currentTimeMillis() - lastShotAt > SHOT_TTL_MS) {
            OverlayController.showError("截图已过期，请重新点球截题后再查资料")
            return
        }
        if (!KnowledgeRepository.hasEnabledData()) {
            OverlayController.showError("知识库还没有启用中的资料，请先到设置里导入")
            return
        }
        startFlow(context, needCapture = false, forceKnowledge = true)
    }

    /**
     * 统一流程。
     *
     * @param needCapture true 时重新截屏（点球/长按）；false 时复用 [lastShot]（卡片重答）。
     */
    private fun startFlow(context: Context, needCapture: Boolean, forceKnowledge: Boolean) {
        if (!running.compareAndSet(false, true)) return
        // 先清掉悬浮窗，避免把自己截进画面
        OverlayController.dismissCard()
        OverlayController.hideStatus()
        if (needCapture) OverlayController.hideBall()

        scope.launch {
            var ticker: Job? = null
            try {
                val shot = if (needCapture) {
                    withContext(Dispatchers.IO) {
                        ScreenCaptureManager.captureToDataUri()
                    }?.also {
                        lastShot = it
                        lastShotAt = System.currentTimeMillis()
                    }
                } else {
                    lastShot
                }
                if (shot == null) {
                    OverlayController.showError("当前页面不支持截屏（可能受保护）或截屏失败")
                    return@launch
                }

                val kb = (shot.jpegBytes / 1024).coerceAtLeast(1)
                val hasData = KnowledgeRepository.hasEnabledData()
                val useKnowledge = (forceKnowledge || Prefs.ragAlways) && hasData

                OverlayController.showStatus(
                    when {
                        useKnowledge -> "已截图 ${kb}KB，正在读题…"
                        forceKnowledge -> "知识库为空，已截图 ${kb}KB，直接作答…"
                        else -> "已截图 ${kb}KB（${shot.width}×${shot.height}），正在发送…"
                    }
                )

                val started = System.currentTimeMillis()
                val received = AtomicInteger(0)
                val stageText = AtomicReference("")
                ticker = launch {
                    var seconds = 0
                    while (isActive) {
                        delay(1000)
                        seconds++
                        val chars = received.get()
                        val stage = stageText.get()
                        OverlayController.updateStatus(
                            when {
                                chars > 0 -> "模型正在作答（已接收 ${chars} 字 · ${seconds}s）"
                                stage.isNotEmpty() -> "$stage（${seconds}s）"
                                seconds <= 1 -> "已发送请求，等待模型返回（${seconds}s）"
                                else -> "等待模型返回（${seconds}s）"
                            }
                        )
                    }
                }

                val result = withContext(Dispatchers.IO) {
                    if (useKnowledge) {
                        // 读题 -> 检索 -> 带资料作答；任一前置失败都会退化为纯看图
                        QuizClient.solveWithKnowledge(
                            dataUri = shot.dataUri,
                            onStage = { _, text -> stageText.set(text) },
                            onProgress = { total -> received.set(total) }
                        )
                    } else {
                        QuizClient.solve(shot.dataUri) { total -> received.set(total) }
                    }
                }
                ticker.cancel()
                OverlayController.hideStatus()
                val seconds = (System.currentTimeMillis() - started) / 1000.0

                // 只有知识库有资料时才给「查资料重答」按钮，否则点了必然失败
                OverlayController.showAnswerCard(
                    answer = result.answer,
                    explanation = result.explanation,
                    footer = String.format("%.1fs", seconds),
                    references = result.references,
                    onLookup = if (hasData) ({ lookupAgain(context) }) else null
                )
            } catch (e: QuizClient.QuizException) {
                OverlayController.showError(e.message ?: "出错了")
            } catch (e: Exception) {
                OverlayController.showError("出错了：${e.message}")
            } finally {
                ticker?.cancel()
                running.set(false)
                OverlayController.showBall()
            }
        }
    }

    /** 点击时给一点触觉反馈，让用户确认点到了。 */
    private fun buzz(context: Context) {
        try {
            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val manager =
                    context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
                manager.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            }
            if (!vibrator.hasVibrator()) return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vibrator.vibrate(
                    VibrationEffect.createOneShot(18, VibrationEffect.DEFAULT_AMPLITUDE)
                )
            } else {
                @Suppress("DEPRECATION")
                vibrator.vibrate(18)
            }
        } catch (_: Exception) {
        }
    }
}
```

### `app/src/main/java/com/quizhelper/ui/SettingsActivity.kt`
> 设置页读写长按开关。

```kotlin
package com.quizhelper.ui

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Bundle
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.quizhelper.R
import com.quizhelper.ai.ProviderPresets
import com.quizhelper.ai.QuizClient
import com.quizhelper.core.Prefs
import com.quizhelper.databinding.ActivitySettingsBinding
import com.quizhelper.knowledge.KnowledgeRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class SettingsActivity : AppCompatActivity() {
    private lateinit var binding: ActivitySettingsBinding
    private val scope = CoroutineScope(Dispatchers.Main)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        setupProviderSpinner()
        applyPrefsToUi()

        binding.spinnerProvider.onItemSelectedListener =
            object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(
                    parent: AdapterView<*>?, view: View?, pos: Int, id: Long
                ) = onProviderSelected(pos)

                override fun onNothingSelected(parent: AdapterView<*>?) {}
            }

        binding.btnSave.setOnClickListener { save() }
        binding.btnTest.setOnClickListener { testConnection() }
        binding.btnClear.setOnClickListener { confirmClear() }
        binding.btnEye.setOnClickListener { toggleEye() }
        binding.btnManageKnowledge.setOnClickListener {
            startActivity(Intent(this, KnowledgeActivity::class.java))
        }
        binding.btnClearKnowledge.setOnClickListener { confirmClearKnowledge() }
    }

    override fun onResume() {
        super.onResume()
        updateKbStats()
    }

    private fun setupProviderSpinner() {
        val adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_item,
            ProviderPresets.ALL.map { it.label }
        )
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        binding.spinnerProvider.adapter = adapter
    }

    private fun applyPrefsToUi() {
        val idx = ProviderPresets.ALL.indexOfFirst { it.id == Prefs.provider }.coerceAtLeast(0)
        binding.spinnerProvider.setSelection(idx)
        binding.etApiKey.setText(Prefs.apiKey)
        binding.etBaseUrl.setText(Prefs.baseUrl)
        binding.etModel.setText(Prefs.modelName)
        binding.etSysPrompt.setText(Prefs.sysPrompt)
        binding.etMaxEdge.setText(Prefs.maxEdge.toString())
        binding.etQuality.setText(Prefs.jpegQuality.toString())
        binding.cbThinking.isChecked = Prefs.thinkingEnabled
        binding.cbRagAlways.isChecked = Prefs.ragAlways
        binding.cbRagLongPress.isChecked = Prefs.ragLongPress
        binding.cbRagCites.isChecked = Prefs.ragShowCites
        binding.etRagTopK.setText(Prefs.ragTopK.toString())
        onProviderSelected(idx)
        updateKeyHint()
        updateKbStats()
    }

    private fun onProviderSelected(pos: Int) {
        val preset = ProviderPresets.ALL[pos]
        val isCustom = preset.id == "custom"
        binding.chkCustom.isChecked = isCustom
        binding.layoutCustom.visibility = if (isCustom) View.VISIBLE else View.GONE
        if (!isCustom) {
            if (binding.etBaseUrl.text.isNullOrBlank()) binding.etBaseUrl.setText(preset.baseUrl)
            if (binding.etModel.text.isNullOrBlank()) binding.etModel.setText(preset.model)
        }
    }

    private fun save() {
        val pos = binding.spinnerProvider.selectedItemPosition
        val preset = ProviderPresets.ALL[pos]
        Prefs.provider = preset.id
        Prefs.apiKey = binding.etApiKey.text.toString().trim()
        Prefs.baseUrl = binding.etBaseUrl.text.toString().trim()
        Prefs.modelName = binding.etModel.text.toString().trim()
        Prefs.sysPrompt = binding.etSysPrompt.text.toString().trim()
        Prefs.maxEdge = binding.etMaxEdge.text.toString().toIntOrNull() ?: 1280
        Prefs.jpegQuality =
            binding.etQuality.text.toString().toIntOrNull()?.coerceIn(50, 95) ?: 80
        Prefs.thinkingEnabled = binding.cbThinking.isChecked
        Prefs.ragAlways = binding.cbRagAlways.isChecked
        Prefs.ragLongPress = binding.cbRagLongPress.isChecked
        Prefs.ragShowCites = binding.cbRagCites.isChecked
        Prefs.ragTopK = binding.etRagTopK.text.toString().toIntOrNull() ?: 4
        updateKeyHint()
        Toast.makeText(this, "已保存", Toast.LENGTH_SHORT).show()
    }

    private fun updateKbStats() {
        scope.launch {
            val stats = withContext(Dispatchers.IO) { KnowledgeRepository.stats() }
            binding.tvKbStats.text =
                "知识库：${stats.docs} 份资料 · ${stats.chunks} 段 · 启用 ${stats.enabledDocs} 份"
        }
    }

    private fun confirmClearKnowledge() {
        AlertDialog.Builder(this)
            .setTitle("清空知识库")
            .setMessage("将删除全部参考资料与索引，不可恢复。确定？")
            .setPositiveButton("清空") { _, _ ->
                scope.launch {
                    withContext(Dispatchers.IO) { KnowledgeRepository.clearAll() }
                    updateKbStats()
                    Toast.makeText(this@SettingsActivity, "知识库已清空", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun testConnection() {
        val bmp = makeSampleBitmap()
        val dataUri = bitmapToDataUri(bmp, 80)
        binding.tvTestResult.text = "测试中…"
        scope.launch {
            val start = System.currentTimeMillis()
            try {
                val result = withContext(Dispatchers.IO) { QuizClient.solve(dataUri) }
                val seconds = (System.currentTimeMillis() - start) / 1000.0
                binding.tvTestResult.text =
                    "成功（耗时 ${String.format("%.1f", seconds)}s）｜答案：${result.answer}\n解析：${result.explanation}"
            } catch (e: QuizClient.QuizException) {
                val seconds = (System.currentTimeMillis() - start) / 1000.0
                binding.tvTestResult.text = "失败（${String.format("%.1f", seconds)}s）：${e.message}"
            } catch (e: Exception) {
                binding.tvTestResult.text = "失败：${e.message}"
            }
        }
    }

    private fun confirmClear() {
        AlertDialog.Builder(this)
            .setTitle("清除配置")
            .setMessage("将清除 API Key 与所有设置并恢复默认，确定？")
            .setPositiveButton("清除") { _, _ ->
                Prefs.clearAll()
                applyPrefsToUi()
                Toast.makeText(this, "已清除", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun toggleEye() {
        val isPassword = (binding.etApiKey.inputType
                and android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD) != 0
        binding.etApiKey.inputType = if (isPassword)
            android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        else
            android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        binding.etApiKey.setSelection(binding.etApiKey.text?.length ?: 0)
    }

    private fun updateKeyHint() {
        val len = Prefs.apiKeyLength()
        binding.tvKeyHint.text = if (len > 0) "已设置（共 $len 位）" else "未设置"
    }

    private fun makeSampleBitmap(): Bitmap {
        val bmp = Bitmap.createBitmap(400, 200, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(Color.WHITE)
        val p = Paint().apply { color = Color.BLACK; textSize = 28f }
        c.drawText("示例题目：1 + 1 = ?", 20f, 80f, p)
        c.drawText("A.1   B.2   C.3", 20f, 130f, p)
        return bmp
    }

    private fun bitmapToDataUri(bmp: Bitmap, quality: Int): String {
        val out = java.io.ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, quality, out)
        return "data:image/jpeg;base64," +
            android.util.Base64.encodeToString(out.toByteArray(), android.util.Base64.NO_WRAP)
    }
}
```

### `app/src/main/res/layout/activity_settings.xml`
> 设置页新增长按开关。

```xml
<?xml version="1.0" encoding="utf-8"?>
<ScrollView xmlns:android="http://schemas.android.com/apk/res/android"
    android:layout_width="match_parent"
    android:layout_height="match_parent">

    <LinearLayout
        android:orientation="vertical"
        android:padding="16dp"
        android:layout_width="match_parent"
        android:layout_height="wrap_content">

        <TextView
            android:text="模型配置"
            android:textSize="16sp"
            android:textStyle="bold"
            android:layout_marginBottom="8dp"
            android:layout_width="wrap_content"
            android:layout_height="wrap_content" />

        <Spinner
            android:id="@+id/spinnerProvider"
            android:layout_width="match_parent"
            android:layout_height="wrap_content" />

        <CheckBox
            android:id="@+id/chkCustom"
            android:text="自定义端点（展开 Base URL / Model）"
            android:layout_marginTop="4dp"
            android:layout_width="match_parent"
            android:layout_height="wrap_content" />

        <LinearLayout
            android:id="@+id/layoutCustom"
            android:orientation="vertical"
            android:visibility="gone"
            android:layout_marginTop="8dp"
            android:layout_width="match_parent"
            android:layout_height="wrap_content">

            <EditText
                android:id="@+id/etBaseUrl"
                android:hint="Base URL（如 https://ark.cn-beijing.volces.com/api/v3）"
                android:inputType="textUri"
                android:layout_width="match_parent"
                android:layout_height="wrap_content" />

            <EditText
                android:id="@+id/etModel"
                android:hint="Model 名称"
                android:layout_marginTop="8dp"
                android:layout_width="match_parent"
                android:layout_height="wrap_content" />
        </LinearLayout>

        <com.google.android.material.textfield.TextInputLayout
            android:hint="API Key（仅存于本机加密存储）"
            android:layout_marginTop="12dp"
            android:layout_width="match_parent"
            android:layout_height="wrap_content">

            <com.google.android.material.textfield.TextInputEditText
                android:id="@+id/etApiKey"
                android:inputType="textPassword"
                android:layout_width="match_parent"
                android:layout_height="wrap_content" />
        </com.google.android.material.textfield.TextInputLayout>

        <LinearLayout
            android:orientation="horizontal"
            android:layout_width="match_parent"
            android:layout_height="wrap_content">

            <Button
                android:id="@+id/btnEye"
                android:text="显示/隐藏 Key"
                android:layout_width="wrap_content"
                android:layout_height="wrap_content" />

            <TextView
                android:id="@+id/tvKeyHint"
                android:text="未设置"
                android:layout_gravity="center_vertical"
                android:layout_marginStart="12dp"
                android:layout_width="wrap_content"
                android:layout_height="wrap_content" />
        </LinearLayout>

        <TextView
            android:text="答题行为（高级）"
            android:textSize="16sp"
            android:textStyle="bold"
            android:layout_marginTop="20dp"
            android:layout_marginBottom="8dp"
            android:layout_width="wrap_content"
            android:layout_height="wrap_content" />

        <EditText
            android:id="@+id/etSysPrompt"
            android:hint="System Prompt"
            android:gravity="top"
            android:minLines="3"
            android:layout_width="match_parent"
            android:layout_height="wrap_content" />

        <LinearLayout
            android:orientation="horizontal"
            android:layout_marginTop="8dp"
            android:layout_width="match_parent"
            android:layout_height="wrap_content">

            <EditText
                android:id="@+id/etMaxEdge"
                android:hint="截图最长边(px)"
                android:inputType="number"
                android:layout_weight="1"
                android:layout_width="0dp"
                android:layout_height="wrap_content" />

            <EditText
                android:id="@+id/etQuality"
                android:hint="JPEG质量(50-95)"
                android:inputType="number"
                android:layout_marginStart="12dp"
                android:layout_weight="1"
                android:layout_width="0dp"
                android:layout_height="wrap_content" />
        </LinearLayout>

        <CheckBox
            android:id="@+id/cbThinking"
            android:text="深度思考（更准但明显更慢，建议关闭）"
            android:layout_marginTop="8dp"
            android:layout_width="wrap_content"
            android:layout_height="wrap_content" />

        <TextView
            android:text="参考资料（知识库）"
            android:textSize="16sp"
            android:textStyle="bold"
            android:layout_marginTop="20dp"
            android:layout_marginBottom="8dp"
            android:layout_width="wrap_content"
            android:layout_height="wrap_content" />

        <CheckBox
            android:id="@+id/cbRagAlways"
            android:text="总是带资料（先读题再检索，约慢 2~3 秒）"
            android:layout_width="match_parent"
            android:layout_height="wrap_content" />

        <CheckBox
            android:id="@+id/cbRagLongPress"
            android:text="长按悬浮球 0.4 秒 = 带资料重答（平时点球保持快速）"
            android:layout_width="match_parent"
            android:layout_height="wrap_content" />

        <CheckBox
            android:id="@+id/cbRagCites"
            android:text="答案卡片显示依据出处"
            android:layout_width="match_parent"
            android:layout_height="wrap_content" />

        <EditText
            android:id="@+id/etRagTopK"
            android:hint="检索片段数（1-8，默认 4）"
            android:inputType="number"
            android:layout_width="match_parent"
            android:layout_height="wrap_content" />

        <TextView
            android:id="@+id/tvKbStats"
            android:text="知识库：0 份资料 · 0 段"
            android:textSize="13sp"
            android:layout_marginTop="6dp"
            android:layout_width="match_parent"
            android:layout_height="wrap_content" />

        <Button
            android:id="@+id/btnManageKnowledge"
            android:text="管理知识库"
            android:layout_marginTop="8dp"
            android:layout_width="match_parent"
            android:layout_height="wrap_content" />

        <Button
            android:id="@+id/btnClearKnowledge"
            android:text="清空知识库"
            android:layout_width="match_parent"
            android:layout_height="wrap_content" />

        <TextView
            android:text="连通测试"
            android:textSize="16sp"
            android:textStyle="bold"
            android:layout_marginTop="20dp"
            android:layout_marginBottom="8dp"
            android:layout_width="wrap_content"
            android:layout_height="wrap_content" />

        <Button
            android:id="@+id/btnTest"
            android:text="测试连接（发送内置示例题图）"
            android:layout_width="match_parent"
            android:layout_height="wrap_content" />

        <TextView
            android:id="@+id/tvTestResult"
            android:text="结果将显示在这里"
            android:textSize="13sp"
            android:layout_marginTop="8dp"
            android:layout_width="match_parent"
            android:layout_height="wrap_content" />

        <Button
            android:id="@+id/btnSave"
            android:text="保存配置"
            android:layout_marginTop="20dp"
            android:layout_width="match_parent"
            android:layout_height="wrap_content" />

        <Button
            android:id="@+id/btnClear"
            android:text="清除密钥与配置"
            android:layout_marginTop="8dp"
            android:layout_width="match_parent"
            android:layout_height="wrap_content" />

        <TextView
            android:id="@+id/tvCompliance"
            android:text="合规声明：本工具仅用于辅助学习，不自动代答、不参与任何违规考试；截图与答题内容仅在本地与你所选模型之间传输，密钥仅存于本机。"
            android:textSize="12sp"
            android:textColor="#B3261E"
            android:layout_marginTop="24dp"
            android:layout_width="match_parent"
            android:layout_height="wrap_content" />

    </LinearLayout>
</ScrollView>
```

### `app/src/main/java/com/quizhelper/core/Prefs.kt`
> ragLongPress 早已预留，此处仅附全文备查。

```kotlin
package com.quizhelper.core

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKeys

/**
 * 配置与密钥存储。
 * 密钥仅存于本机 EncryptedSharedPreferences，绝不打印明文到日志。
 */
object Prefs {
    private const val FILE_NAME = "quiz_prefs"
    private lateinit var sp: SharedPreferences

    fun init(context: Context) {
        if (::sp.isInitialized) return
        val app = context.applicationContext
        sp = try {
            val masterKeyAlias = MasterKeys.getOrCreate(MasterKeys.AES256_GCM_SPEC)
            EncryptedSharedPreferences.create(
                FILE_NAME,
                masterKeyAlias,
                app,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
        } catch (e: Exception) {
            // 极少数设备 Keystore 异常时回退到普通私有存储，保证可用
            app.getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE)
        }
    }

    var provider: String
        get() = sp.getString(KEY_PROVIDER, "doubao") ?: "doubao"
        set(v) = sp.edit().putString(KEY_PROVIDER, v).apply()

    var apiKey: String
        get() = sp.getString(KEY_API_KEY, "") ?: ""
        set(v) = sp.edit().putString(KEY_API_KEY, v).apply()

    var baseUrl: String
        get() = sp.getString(KEY_BASE_URL, "") ?: ""
        set(v) = sp.edit().putString(KEY_BASE_URL, v).apply()

    var modelName: String
        get() = sp.getString(KEY_MODEL, "") ?: ""
        set(v) = sp.edit().putString(KEY_MODEL, v).apply()

    var sysPrompt: String
        get() {
            val v = sp.getString(KEY_SYS_PROMPT, DEFAULT_SYS_PROMPT) ?: DEFAULT_SYS_PROMPT
            // 老版本存过冗长的旧默认提示词，自动升级为更省 token 的新版
            return if (v == LEGACY_SYS_PROMPT) DEFAULT_SYS_PROMPT else v
        }
        set(v) = sp.edit().putString(KEY_SYS_PROMPT, v).apply()

    /** 是否开启深度思考。默认关闭：看图答题不需要推理链，开着会慢一个量级。 */
    var thinkingEnabled: Boolean
        get() = sp.getBoolean(KEY_THINKING, false)
        set(v) = sp.edit().putBoolean(KEY_THINKING, v).apply()

    /** 点球时是否总是带资料检索（默认关：先给快答案，需要时再查）。 */
    var ragAlways: Boolean
        get() = sp.getBoolean(KEY_RAG_ALWAYS, false)
        set(v) = sp.edit().putBoolean(KEY_RAG_ALWAYS, v).apply()

    /** 长按悬浮球是否走带资料流程（默认开）。 */
    var ragLongPress: Boolean
        get() = sp.getBoolean(KEY_RAG_LONG_PRESS, true)
        set(v) = sp.edit().putBoolean(KEY_RAG_LONG_PRESS, v).apply()

    /** 检索返回的片段数，1~8。 */
    var ragTopK: Int
        get() = sp.getInt(KEY_RAG_TOP_K, 4).coerceIn(1, 8)
        set(v) = sp.edit().putInt(KEY_RAG_TOP_K, v.coerceIn(1, 8)).apply()

    /** 答案卡片是否展示「依据出处」。 */
    var ragShowCites: Boolean
        get() = sp.getBoolean(KEY_RAG_SHOW_CITES, true)
        set(v) = sp.edit().putBoolean(KEY_RAG_SHOW_CITES, v).apply()

    var maxEdge: Int
        get() = sp.getInt(KEY_MAX_EDGE, 1280)
        set(v) = sp.edit().putInt(KEY_MAX_EDGE, v).apply()

    var jpegQuality: Int
        get() = sp.getInt(KEY_JPEG_QUALITY, 80)
        set(v) = sp.edit().putInt(KEY_JPEG_QUALITY, v).apply()

    var ballEnabled: Boolean
        get() = sp.getBoolean(KEY_BALL_ENABLED, true)
        set(v) = sp.edit().putBoolean(KEY_BALL_ENABLED, v).apply()

    var overlayGranted: Boolean
        get() = sp.getBoolean(KEY_OVERLAY_GRANTED, false)
        set(v) = sp.edit().putBoolean(KEY_OVERLAY_GRANTED, v).apply()

    var captureGranted: Boolean
        get() = sp.getBoolean(KEY_CAPTURE_GRANTED, false)
        set(v) = sp.edit().putBoolean(KEY_CAPTURE_GRANTED, v).apply()

    fun apiKeyLength(): Int = apiKey.length

    fun clearAll() = sp.edit().clear().apply()

    private const val KEY_PROVIDER = "provider"
    private const val KEY_API_KEY = "api_key"
    private const val KEY_BASE_URL = "base_url"
    private const val KEY_MODEL = "model_name"
    private const val KEY_SYS_PROMPT = "sys_prompt"
    private const val KEY_MAX_EDGE = "max_edge"
    private const val KEY_JPEG_QUALITY = "jpeg_quality"
    private const val KEY_BALL_ENABLED = "ball_enabled"
    private const val KEY_OVERLAY_GRANTED = "overlay_granted"
    private const val KEY_CAPTURE_GRANTED = "capture_granted"
    private const val KEY_THINKING = "thinking_enabled"
    private const val KEY_RAG_ALWAYS = "rag_always"
    private const val KEY_RAG_LONG_PRESS = "rag_long_press"
    private const val KEY_RAG_TOP_K = "rag_top_k"
    private const val KEY_RAG_SHOW_CITES = "rag_show_cites"

    const val DEFAULT_SYS_PROMPT =
        "你是答题助手。用户会发来一张题目截图，请阅读题目与选项，给出最可能的答案，并用简洁中文解析。" +
            "必须且只返回一个 JSON 对象，格式：{\"answer\":\"答案\",\"explanation\":\"解析（不超过80字）\"}。" +
            "answer 只写答案本身（选项字母或填空结果），不要复述题目；解析只讲关键理由。" +
            "不要输出任何额外文字、markdown 代码块或思考过程。"

    /** v1 的默认提示词，用于自动迁移。 */
    private const val LEGACY_SYS_PROMPT =
        "你是答题助手。用户会发来一张题目截图，请阅读图片中的题目与选项，给出最可能的答案，" +
            "并用简洁中文做简要解析。必须且只返回一个 JSON 对象，格式：" +
            "{\"answer\":\"你的答案\",\"explanation\":\"简要解析\"}。" +
            "不要输出任何额外文字、markdown 代码块或解释。"
}
```

### 6.7 验证清单（P3 新增）

| # | 操作 | 预期 |
|---|---|---|
| 1 | 知识库有资料，点球 | 快答卡片底部出现「查资料重答（复用本次截图）」 |
| 2 | 点「查资料重答」 | 卡片立即关闭，胶囊显示「正在读题 → 正在检索 → 已检索 N 段，正在作答」，随后新卡片带依据 |
| 3 | 重答过程中观察日志 | 只有一次截图记录；没有第二次 `captureToDataUri` |
| 4 | 长按球 400ms 后松手 | 振动一次，直接进入「正在读题」，不再走纯看图 |
| 5 | 按住球拖 3cm 再松手 | 球移动到位，不触发答题（`moved` 取消长按与点击） |
| 6 | 长按 300ms 就松手 | 按普通点击处理（未到 400ms） |
| 7 | 设置里关掉长按开关 | 长按 400ms 无反应，点球正常 |
| 8 | 知识库清空后点球 | 卡片没有「查资料重答」按钮 |
| 9 | 清空后长按球 | 胶囊提示「知识库为空…直接作答」，仍能出答案 |
| 10 | 出答案后等 11 分钟再点重答 | 提示「截图已过期」，不发起请求 |
| 11 | 重答进行中再点球 | Toast「正在处理上一次请求」，不会发出第二个请求 |

### 6.8 排错

| 现象 | 原因 | 处理 |
|---|---|---|
| 长按没反应 | 设置里 `cbRagLongPress` 被关 | 打开「长按悬浮球 0.4 秒」 |
| 长按变成了拖动 | 手指在 400ms 内移动超过 10dp | 按住不动；或调大 `TOUCH_SLOP_DP` |
| 点按钮提示「截图已过期」 | 距上次截图超过 10 分钟 | 重新点球截题 |
| 点按钮提示「没有启用中的资料」 | 资料被全部停用或已删除 | 到知识库页启用/导入 |
| 重答出来还是同一道旧题 | 缓存的是上一帧，用户已翻页 | 关掉卡片重新点球 |
| 长按后球消失但没出卡片 | 截屏失败或模型报错 | 看胶囊/错误卡片提示；`adb logcat -s QuizCapture QuizClient` |

---

## 7. 构建、安装与验证

### 7.1 构建

```bash
# 必须用 JDK 17 或 21（Android Studio 自带 JDK 25 会让 Kotlin 1.9 报版本号错误）
export JAVA_HOME="/c/Program Files/Java/jdk-21"
export PATH="$JAVA_HOME/bin:$PATH"

cd /c/Users/xlian/WorkBuddy/quiz_helper
./gradlew assembleDebug
```

产物：`app/build/outputs/apk/debug/app-debug.apk`

### 7.2 安装

```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

### 7.3 验证清单

| # | 操作 | 预期 |
|---|---|---|
| 1 | 首页 → 参考资料 → 导入题库 txt | 提示「N 段（题库模式）」 |
| 2 | 导入 GBK 编码 txt | 中文不乱码 |
| 3 | 关闭某份资料的开关 | 统计行「启用」数减 1，段数不变 |
| 4 | 杀掉 App 重开 | 资料仍在（SQLite 持久化） |
| 5 | 设置 → 勾选「总是带资料」→ 保存 | 状态栏显示知识库统计 |
| 6 | 打开答题 App 点球 | 胶囊依次显示：已截图 → 正在读题 → 正在检索 → 已检索 N 段，正在作答 |
| 7 | 答案卡片 | 底部出现「依据 ①《xx》第N段」，点击展开原文 |
| 8 | 取消「总是带资料」再点球 | 恢复快速流程，无读题/检索阶段 |
| 9 | 清空知识库后点球 | 不显示依据，正常作答 |
| 10 | 受保护页面（FLAG_SECURE）点球 | 提示「不支持截屏」，不崩溃 |

### 7.4 日志

```bash
adb logcat -s QuizCapture QuizClient
```

可看到截图体积、prompt 字数、模型名与耗时。

### 7.5 发布记录

| 版本 | 日期 | 内容 | 产物 |
|---|---|---|---|
| v0.1.0 | 2026-12-04 | 首个公开版：悬浮球截屏问答、设置页、正式签名 | `quiz-helper-v0.1.0.apk`（12.1 MB） |
| v0.2.0 | 2026-12-04 | P1+P2 知识库检索、P3 卡片重答与长按球；本文档同步到 P3 | `quiz-helper-v0.2.0.apk`（12.2 MB） |

- 仓库：<https://github.com/xliangg/quiz-helper>
- 标签：`v0.2.0` → 提交 `ee463eb`（feat: v0.2.0 知识库检索 + 卡片重答与长按悬浮球）
- Release：<https://github.com/xliangg/quiz-helper/releases/tag/v0.2.0>
- 正式包使用 `keystore.properties` 指向的证书（CN=xliangg），v2 签名；覆盖安装必须与旧版同签名

---

## 8. 已知限制与后续计划

### 8.1 当前限制

1. **多一次读题调用**：带资料路径比原流程多 1.5~3 秒，成本约 0.002 元/题。
2. **题干抽取失败即降级**：不会阻塞答题，但那一题不会用资料。
3. **重复导入不合并**：同一文件导两次会得到两份资料。
4. **片段上限 3000**：超过会拒绝导入，避免内存索引过大。
5. **引用只做编号映射**：模型若给出错误但合法的编号，无法自动证伪，只能靠用户点开原文核对。
6. **启动重建索引在主线程**：3000 段约几百毫秒，资料多时需挪到后台。
7. **重答用的是旧帧**：缓存 10 分钟内有效，如果用户在等待期间翻页，重答仍会针对上一道题；
   此时请关掉卡片重新点球。
8. **长按判定的边界**：400ms 内位移超过 10dp 才取消长按，手指轻微抖动仍会触发；
   球的触摸区域约 56dp，实测容错足够，但贴膜/湿手时可能需要按住不动。
9. **重答不能换模型**：复用同一套配置，想换模型需到设置里改后重新点球。

### 8.2 后续计划（P4）

- 读题时同时抽取 keywords，做「题干 + 关键词」双路检索合并去重；
- 按「截图 hash + 资料版本号」做 5 分钟结果缓存，连点同一题不再重复请求；
- 拍照/相册导入（OCR 入库），替代纯文本导入；
- 题库批量管理（按科目分组、按文档批量启停）。
