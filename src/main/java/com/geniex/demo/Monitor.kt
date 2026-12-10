package com.geniex.demo

import java.io.File
import java.util.Locale

/**
 * Reads SoC telemetry from /proc and /sys. Everything is best effort: unknown
 * nodes simply render as N/A so the dialog still works on locked-down ROMs.
 */
object Monitor {

    private var lastCpuTotal = 0L
    private var lastCpuIdle = 0L

    private fun read(path: String): String? =
        runCatching { File(path).readText().trim() }.getOrNull()

    private fun cpuLoad(): Int {
        val line = read("/proc/stat")?.lineSequence()?.firstOrNull { it.startsWith("cpu ") } ?: return -1
        val parts = line.split(Regex("\\s+")).drop(1).mapNotNull { it.toLongOrNull() }
        if (parts.size < 4) return -1
        val idle = parts[3] + (parts.getOrNull(4) ?: 0)
        val total = parts.sum()
        val dTotal = total - lastCpuTotal
        val dIdle = idle - lastCpuIdle
        lastCpuTotal = total
        lastCpuIdle = idle
        if (dTotal <= 0) return -1
        return (((dTotal - dIdle) * 100) / dTotal).toInt()
    }

    private fun cpuFreq(): String {
        var sum = 0L
        var count = 0
        var max = 0L
        for (i in 0 until Runtime.getRuntime().availableProcessors()) {
            val f = read("/sys/devices/system/cpu/cpu$i/cpufreq/scaling_cur_freq")?.toLongOrNull() ?: continue
            sum += f
            count++
            if (f > max) max = f
        }
        if (count == 0) return "N/A"
        return "平均 ${sum / count / 1000} MHz / 最高 ${max / 1000} MHz"
    }

    private fun gpu(): String {
        val clk = read("/sys/class/kgsl/kgsl-3d0/gpuclk")?.toLongOrNull()
            ?: read("/sys/class/kgsl/kgsl-3d0/devfreq/cur_freq")?.toLongOrNull()
        val busy = read("/sys/class/kgsl/kgsl-3d0/gpu_busy_percentage")
            ?: read("/sys/class/kgsl/kgsl-3d0/devfreq/gpu_load")
        val freq = if (clk != null) "${clk / 1_000_000} MHz" else "N/A"
        return if (busy.isNullOrBlank()) freq else "$freq / 负载 ${busy.trim('%')}%"
    }

    /**
     * Hexagon NPU 在 Android 上通过 fastrpc 暴露状态：
     * /sys/kernel/fastrpc/nsp1000/{name,status,pids_remote_sessions}
     * 频率节点通常被 SELinux 限制，所以这里展示“在线/使用中 + 会话 PID”。
     */
    private fun npu(): String {
        val base = File("/sys/kernel/fastrpc")
        val nodes = runCatching { base.listFiles()?.filter { it.isDirectory } }.getOrNull() ?: emptyList()
        for (node in nodes) {
            val name = read("${node.absolutePath}/name") ?: continue
            val legacy = read("${node.absolutePath}/legacy_name") ?: ""
            if (!name.contains("nsp", true) && !legacy.contains("cdsp", true)) continue
            val status = read("${node.absolutePath}/status") ?: "?"
            val pids = read("${node.absolutePath}/pids_remote_sessions") ?: ""
            val busy = pids.isNotBlank()
            val label = if (legacy.isNotBlank()) "$name($legacy)" else name
            return if (busy) "$label 使用中 · 会话 PID: $pids" else "$label 在线 · 空闲 (status=$status)"
        }
        return "N/A（系统未暴露 fastrpc 节点）"
    }

    private fun memory(): String {
        val info = read("/proc/meminfo") ?: return "N/A"
        fun kb(key: String): Long =
            Regex("$key:\\s+(\\d+)").find(info)?.groupValues?.get(1)?.toLongOrNull() ?: 0
        val total = kb("MemTotal")
        val available = kb("MemAvailable")
        if (total <= 0) return "N/A"
        return "已用 ${(total - available) / 1024 / 1024}G / 共 ${total / 1024 / 1024}G"
    }

    private fun temperatures(): String {
        val zones = File("/sys/class/thermal").listFiles()
            ?.filter { it.name.startsWith("thermal_zone") } ?: return "N/A"
        val items = ArrayList<String>()
        for (zone in zones) {
            val type = read("${zone.absolutePath}/type") ?: continue
            val raw = read("${zone.absolutePath}/temp")?.toLongOrNull() ?: continue
            val celsius = if (raw > 1000) raw / 1000.0 else raw.toDouble()
            if (celsius < 5 || celsius > 120) continue
            val interesting = type.contains("cpu", true) || type.contains("gpu", true) ||
                type.contains("npu", true) || type.contains("battery", true) ||
                type.contains("soc", true) || type.contains("board", true)
            if (!interesting) continue
            items.add(String.format(Locale.US, "%s %.1f°C", type.take(18), celsius))
            if (items.size >= 6) break
        }
        return if (items.isEmpty()) "N/A" else items.joinToString("\n")
    }

    /** One snapshot for the monitor dialog. */
    fun snapshot(): String {
        val load = cpuLoad()
        return buildString {
            append("CPU 频率：").append(cpuFreq()).append('\n')
            append("CPU 负载：").append(if (load >= 0) "$load%" else "N/A").append("\n\n")
            append("GPU：").append(gpu()).append('\n')
            append("NPU：").append(npu()).append("\n\n")
            append("内存：").append(memory()).append("\n\n")
            append("温度：\n").append(temperatures())
        }
    }
}
