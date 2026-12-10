package com.geniex.demo

import android.util.Log
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale

/** 进程内日志缓冲：App 事件 + API 请求都写这里，界面可实时查看。 */
object LogBus {
    private const val TAG = "GenieX"
    private const val MAX = 600
    private val lines = ArrayDeque<String>()
    private val fmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    @Synchronized
    fun add(tag: String, message: String) {
        val line = "${fmt.format(Date())} [$tag] $message"
        lines.addLast(line)
        while (lines.size > MAX) lines.removeFirst()
        Log.i(TAG, line)
    }

    @Synchronized
    fun snapshot(): String = lines.joinToString("\n")

    @Synchronized
    fun clear() = lines.clear()
}
