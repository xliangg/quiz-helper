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
