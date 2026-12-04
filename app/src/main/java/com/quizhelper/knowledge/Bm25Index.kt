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
