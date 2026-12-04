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
