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
