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
