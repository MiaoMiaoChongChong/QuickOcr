package com.zcode.quickocr

import androidx.annotation.MainThread
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData

/**
 * 进程内存内的最近识别记录（最多保留 5 条，不落盘，遵循零留存隐私边界）。
 */
object OcrHistory {

    private const val MAX_ENTRIES = 5

    data class Entry(
        val id: Long,
        val lines: List<String>,
        val timestampMs: Long
    ) {
        fun preview(maxChars: Int = 42): String {
            val joined = lines.joinToString(" ").replace(Regex("\\s+"), " ").trim()
            return if (joined.length <= maxChars) joined else joined.take(maxChars) + "…"
        }
    }

    private val recent = MutableLiveData<List<Entry>>(emptyList())
    val entries: LiveData<List<Entry>> get() = recent
    private var nextId = 1L

    @MainThread
    fun add(lines: List<String>) {
        val previous = recent.value.orEmpty()
        if (lines.isEmpty() || previous.firstOrNull()?.lines == lines) return
        val entry = Entry(nextId++, lines.toList(), System.currentTimeMillis())
        recent.value = listOf(entry) + previous.take(MAX_ENTRIES - 1)
    }

    @MainThread
    fun clear() {
        recent.value = emptyList()
    }
}
