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
