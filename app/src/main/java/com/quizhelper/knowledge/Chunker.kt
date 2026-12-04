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
