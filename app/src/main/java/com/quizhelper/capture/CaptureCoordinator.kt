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
