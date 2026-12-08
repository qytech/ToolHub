package com.qytech.toolhub.data

import android.content.Context
import android.os.Build
import android.os.DropBoxManager
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class TombstoneEntry(
    val fileName: String,
    val filePath: String,
    val timestampText: String,
    val timestampMillis: Long,
    val processName: String,
    val pid: String,
    val tid: String,
    val signalText: String,
    val faultAddr: String?,
    val topStackFrame: String?,
    val fullExcerpt: String,
)

data class AnrEntry(
    val tag: String,
    val timestampText: String,
    val timestampMillis: Long,
    val processName: String,
    val reason: String,
    val excerpt: String,
)

data class BootReasonInfo(
    val sysBootReason: String,
    val roBootReason: String,
    val isAbnormalReboot: Boolean,
    val pstoreAvailable: Boolean,
    val lastKernelExcerpt: String?,
)

data class CrashDiagnosticsSummary(
    val tombstones: List<TombstoneEntry> = emptyList(),
    val anrs: List<AnrEntry> = emptyList(),
    val bootReason: BootReasonInfo? = null,
    val totalIssuesCount: Int = 0,
)

object CrashDiagnosticsRepository {

    fun loadDiagnostics(context: Context): CrashDiagnosticsSummary {
        val tombstones = readTombstones(maxCount = 20)
        val anrs = readDropBoxAnrs(context, maxCount = 15)
        val boot = readBootReason()
        val total = tombstones.size + anrs.size + (if (boot.isAbnormalReboot) 1 else 0)

        return CrashDiagnosticsSummary(
            tombstones = tombstones,
            anrs = anrs,
            bootReason = boot,
            totalIssuesCount = total,
        )
    }

    fun readTombstones(
        tombstoneDir: File = File("/data/tombstones"),
        maxCount: Int = 20,
    ): List<TombstoneEntry> {
        val fileEntries = runCatching {
            if (!tombstoneDir.exists() || !tombstoneDir.canRead()) return@runCatching emptyList()

            val files = tombstoneDir.listFiles { f ->
                f.isFile && f.name.startsWith("tombstone_") && !f.name.endsWith(".pb")
            } ?: return@runCatching emptyList()

            files.sortedByDescending { it.lastModified() }
                .take(maxCount)
                .mapNotNull { parseTombstoneFile(it) }
        }.getOrDefault(emptyList())

        if (fileEntries.isNotEmpty() || tombstoneDir.path != "/data/tombstones") {
            return fileEntries
        }

        // 兜底：user 固件 /data/tombstones 不可读时，从 logcat crash 缓冲区解析崩溃记录
        return runCatching {
            val proc = ProcessBuilder("logcat", "-d", "-b", "crash", "-v", "threadtime")
                .redirectErrorStream(true)
                .start()
            val raw = proc.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            proc.waitFor()
            parseLogcatCrashOutput(raw, maxCount)
        }.getOrDefault(emptyList())
    }

    internal fun parseLogcatCrashOutput(raw: String, maxCount: Int = 20): List<TombstoneEntry> {
        if (raw.isBlank()) return emptyList()
        val headerRegex = Regex("""^(\d{2}-\d{2}\s+\d{2}:\d{2}:\d{2}(?:\.\d+)?)\s+(\d+)\s+(\d+)\s+[A-Z]\s+([^:]+):\s*(.*)$""")
        val pidProcRegex = Regex("""pid\s+(\d+)\s+\(([^)]+)\)""")
        val tidRegex = Regex("""tid\s+(\d+)""")
        val debugPidRegex = Regex("""pid:\s*(\d+),\s*tid:\s*(\d+).*?>>>\s*(.+?)\s*<<<""")
        val javaProcRegex = Regex("""Process:\s*([^,\s]+),\s*PID:\s*(\d+)""")

        val entries = mutableListOf<TombstoneEntry>()
        val blockLines = mutableListOf<String>()
        var blockTime = "-"
        var blockPid = "-"
        var blockTid = "-"
        var blockIsJava = false

        fun flushBlock() {
            if (blockLines.isEmpty()) return
            var processName = "unknown"
            var pid = blockPid
            var tid = blockTid
            var signalText = if (blockIsJava) "FATAL EXCEPTION" else "Native Crash"
            var faultAddr: String? = null
            var topStackFrame: String? = null

            for (msg in blockLines) {
                val trimmed = msg.trim()
                if (blockIsJava) {
                    val m = javaProcRegex.find(trimmed)
                    if (m != null) {
                        processName = m.groupValues[1].trim()
                        pid = m.groupValues[2].trim()
                        continue
                    }
                    if (signalText == "FATAL EXCEPTION" &&
                        !trimmed.startsWith("FATAL EXCEPTION") &&
                        !trimmed.startsWith("at ") &&
                        (trimmed.contains("Exception") || trimmed.contains("Error"))
                    ) {
                        signalText = trimmed
                    } else if (topStackFrame == null && trimmed.startsWith("at ")) {
                        topStackFrame = trimmed
                    }
                } else {
                    debugPidRegex.find(trimmed)?.let { m ->
                        pid = m.groupValues[1].trim()
                        tid = m.groupValues[2].trim()
                        processName = m.groupValues[3].trim()
                    }
                    pidProcRegex.find(trimmed)?.let { m ->
                        pid = m.groupValues[1].trim()
                        processName = m.groupValues[2].trim()
                    }
                    tidRegex.find(trimmed)?.let { m ->
                        tid = m.groupValues[1].trim()
                    }
                    if (trimmed.startsWith("Fatal signal ")) {
                        signalText = trimmed
                        if (trimmed.contains("fault addr")) {
                            faultAddr = trimmed.substringAfter("fault addr").trim()
                        }
                    } else if (trimmed.startsWith("signal ")) {
                        signalText = trimmed
                        if (trimmed.contains("fault addr")) {
                            faultAddr = trimmed.substringAfter("fault addr").trim()
                        }
                    } else if (topStackFrame == null && trimmed.startsWith("#")) {
                        topStackFrame = trimmed
                    }
                }
            }

            entries += TombstoneEntry(
                fileName = "logcat-crash",
                filePath = "logcat://crash",
                timestampText = blockTime,
                timestampMillis = 0L,
                processName = processName,
                pid = pid,
                tid = tid,
                signalText = signalText,
                faultAddr = faultAddr,
                topStackFrame = topStackFrame,
                fullExcerpt = blockLines.take(50).joinToString("\n"),
            )
            blockLines.clear()
        }

        for (rawLine in raw.lineSequence()) {
            val line = rawLine.trimEnd()
            if (line.isBlank() || line.startsWith("---------")) continue
            val m = headerRegex.matchEntire(line)
            if (m == null) {
                if (blockLines.isNotEmpty() && blockLines.size < 50) {
                    blockLines += line.trim()
                }
                continue
            }
            val time = m.groupValues[1]
            val linePid = m.groupValues[2]
            val lineTid = m.groupValues[3]
            val tag = m.groupValues[4].trim()
            val msg = m.groupValues[5]

            val isNewNative = msg.contains("Fatal signal ") || msg.contains("*** *** ***")
            val isNewJava = msg.startsWith("FATAL EXCEPTION:")
            if (isNewNative || isNewJava) {
                flushBlock()
                blockTime = time
                blockPid = linePid
                blockTid = lineTid
                blockIsJava = isNewJava
                blockLines += msg
            } else if (blockLines.isNotEmpty()) {
                val sameSource = (linePid == blockPid) &&
                    (tag == "AndroidRuntime" || tag == "DEBUG" || tag == "libc")
                if (sameSource && blockLines.size < 50) {
                    blockLines += msg
                } else {
                    flushBlock()
                }
            }
        }
        flushBlock()

        return entries.asReversed().take(maxCount)
    }

    private fun parseTombstoneFile(file: File): TombstoneEntry? = runCatching {
        val lines = file.bufferedReader().use { reader ->
            val list = mutableListOf<String>()
            var count = 0
            while (count < 80) {
                val line = reader.readLine() ?: break
                list.add(line)
                count++
            }
            list
        }

        if (lines.isEmpty()) return@runCatching null

        var processName = "unknown"
        var timestampText = formatMillis(file.lastModified())
        var pid = "-"
        var tid = "-"
        var signalText = "Native Crash"
        var faultAddr: String? = null
        val stackFrames = mutableListOf<String>()
        var inBacktrace = false

        for (line in lines) {
            val trimmed = line.trim()
            when {
                trimmed.startsWith("Timestamp:") -> {
                    timestampText = trimmed.substringAfter("Timestamp:").trim()
                }

                trimmed.startsWith("Cmdline:") -> {
                    processName = trimmed.substringAfter("Cmdline:").trim()
                }

                trimmed.startsWith("pid:") && trimmed.contains("name:") -> {
                    val pidPart = trimmed.substringAfter("pid:").substringBefore(",")
                    pid = pidPart.trim()
                    val tidPart = trimmed.substringAfter("tid:").substringBefore(",")
                    tid = tidPart.trim()
                    if (trimmed.contains(">>>") && trimmed.contains("<<<")) {
                        processName = trimmed.substringAfter(">>>").substringBefore("<<<").trim()
                    }
                }

                trimmed.startsWith("signal ") -> {
                    signalText = trimmed
                    if (trimmed.contains("fault addr")) {
                        faultAddr = trimmed.substringAfter("fault addr").trim()
                    }
                }

                trimmed.startsWith("backtrace:") -> {
                    inBacktrace = true
                }

                inBacktrace && trimmed.startsWith("#") -> {
                    if (stackFrames.size < 8) {
                        stackFrames.add(trimmed)
                    }
                }

                inBacktrace && (trimmed.startsWith("stack:") || trimmed.startsWith("memory near")) -> {
                    inBacktrace = false
                }
            }
        }

        val topFrame = stackFrames.firstOrNull()
        val fullExcerpt = lines.take(50).joinToString("\n")

        TombstoneEntry(
            fileName = file.name,
            filePath = file.absolutePath,
            timestampText = timestampText,
            timestampMillis = file.lastModified(),
            processName = processName,
            pid = pid,
            tid = tid,
            signalText = signalText,
            faultAddr = faultAddr,
            topStackFrame = topFrame,
            fullExcerpt = fullExcerpt,
        )
    }.getOrNull()

    fun readDropBoxAnrs(context: Context, maxCount: Int = 15): List<AnrEntry> {
        val anrList = mutableListOf<AnrEntry>()
        val tags = listOf(
            "system_app_anr",
            "data_app_anr",
            "system_server_anr",
            "system_app_crash",
            "data_app_crash",
            "system_server_crash",
        )

        runCatching {
            val dropbox = context.getSystemService(DropBoxManager::class.java) ?: return@runCatching
            for (tag in tags) {
                var msec = 0L
                var entry = dropbox.getNextEntry(tag, msec)
                while (entry != null && anrList.size < maxCount) {
                    val time = entry.timeMillis
                    val text = runCatching { entry.getText(12 * 1024) }.getOrNull().orEmpty()
                    entry.close()

                    if (text.isNotBlank()) {
                        var proc = "unknown"
                        var reason = tag
                        for (line in text.lines().take(20)) {
                            val trimmed = line.trim()
                            if (trimmed.startsWith("Process:") || trimmed.startsWith("Package:")) {
                                proc = trimmed.substringAfter(":").trim()
                            } else if (trimmed.startsWith("Reason:") || trimmed.startsWith("Subject:")) {
                                reason = trimmed.substringAfter(":").trim()
                            }
                        }
                        anrList.add(
                            AnrEntry(
                                tag = tag,
                                timestampText = formatMillis(time),
                                timestampMillis = time,
                                processName = proc,
                                reason = reason,
                                excerpt = text.lines().take(35).joinToString("\n"),
                            )
                        )
                    }
                    msec = time
                    entry = dropbox.getNextEntry(tag, msec)
                }
            }
        }

        // 兜底：缺少 READ_DROPBOX_DATA 权限时，通过 dumpsys dropbox --print 读取记录（仅需 DUMP 权限）
        if (anrList.isEmpty()) {
            for (tag in tags) {
                runCatching {
                    val proc = ProcessBuilder("dumpsys", "dropbox", "--print", tag)
                        .redirectErrorStream(true)
                        .start()
                    val raw = proc.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                    proc.waitFor()
                    anrList.addAll(parseDumpsysDropboxOutput(raw, maxCount))
                }
            }
        }

        // 辅助读取 /data/anr/ 目录文件
        runCatching {
            val anrDir = File("/data/anr")
            if (anrDir.exists() && anrDir.canRead()) {
                val files = anrDir.listFiles()
                    ?.filter { it.isFile && (it.name.startsWith("anr_") || it.name == "traces.txt") }
                files?.sortedByDescending { it.lastModified() }?.take(5)?.forEach { f ->
                    val lines =
                        runCatching { f.bufferedReader().use { it.readLines().take(25) } }.getOrNull()
                            ?: emptyList()
                    var proc = f.name
                    lines.firstOrNull { it.contains("Cmd line:") }?.let { line ->
                        proc = line.substringAfter("Cmd line:").trim()
                    }
                    anrList.add(
                        AnrEntry(
                            tag = "file_anr",
                            timestampText = formatMillis(f.lastModified()),
                            timestampMillis = f.lastModified(),
                            processName = proc,
                            reason = "ANR Trace (${f.name})",
                            excerpt = lines.joinToString("\n"),
                        )
                    )
                }
            }
        }

        return anrList.sortedByDescending { it.timestampMillis }.take(maxCount)
    }

    internal fun parseDumpsysDropboxOutput(raw: String, maxCount: Int = 15): List<AnrEntry> {
        if (raw.isBlank()) return emptyList()
        val entryHeaderRegex = Regex("""^(\d{4}-\d{2}-\d{2}\s+\d{2}:\d{2}:\d{2})\s+(\S+)\s+\(.*\)""")
        val dateFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)

        val entries = mutableListOf<AnrEntry>()
        val sections = raw.split(Regex("""(?m)^={10,}\s*$"""))
        for (section in sections) {
            val lines = section.lines().dropWhile { it.isBlank() }
            if (lines.isEmpty()) continue
            val headerMatch = entryHeaderRegex.matchEntire(lines.first().trim()) ?: continue
            val timestampText = headerMatch.groupValues[1]
            val tag = headerMatch.groupValues[2]
            val timestampMillis = runCatching {
                dateFormat.parse(timestampText)?.time ?: 0L
            }.getOrDefault(0L)

            val bodyLines = lines.drop(1)
            var processName: String? = null
            var packageName: String? = null
            var reason: String? = null
            var fallbackException: String? = null

            for (line in bodyLines.take(30)) {
                val trimmed = line.trim()
                when {
                    processName == null && trimmed.startsWith("Process:") -> {
                        processName = trimmed.substringAfter(":").trim()
                    }
                    packageName == null && trimmed.startsWith("Package:") -> {
                        packageName = trimmed.substringAfter(":").trim()
                    }
                    reason == null && (trimmed.startsWith("Reason:") || trimmed.startsWith("Subject:")) -> {
                        reason = trimmed.substringAfter(":").trim()
                    }
                    fallbackException == null && (
                        trimmed.contains("Exception:") ||
                            trimmed.contains("Error:") ||
                            trimmed.contains("Fatal signal")
                        ) -> {
                        fallbackException = trimmed
                    }
                }
            }

            entries += AnrEntry(
                tag = tag,
                timestampText = timestampText,
                timestampMillis = timestampMillis,
                processName = processName ?: packageName ?: "unknown",
                reason = reason ?: fallbackException ?: tag,
                excerpt = bodyLines.take(35).joinToString("\n").trim(),
            )
        }
        return entries.sortedByDescending { it.timestampMillis }.take(maxCount)
    }

    @Volatile
    private var cachedBootReason: BootReasonInfo? = null

    fun readBootReason(): BootReasonInfo {
        cachedBootReason?.let { return it }
        val sysReason = SystemPropertiesHelper.get("sys.boot.reason", "-")
        val roReason = SystemPropertiesHelper.get("ro.boot.bootreason", "-")

        val abnormalKeywords =
            listOf("panic", "watchdog", "kernel", "hw_reset", "oops", "wdog", "bl_error")
        val isAbnormal = abnormalKeywords.any {
            sysReason.contains(it, ignoreCase = true) || roReason.contains(it, ignoreCase = true)
        }

        // 读取 pstore ramoops 崩溃前内核日志
        val pstoreFile = listOf(
            File("/sys/fs/pstore/console-ramoops-0"),
            File("/sys/fs/pstore/console-ramoops"),
            File("/proc/last_kmsg"),
        ).firstOrNull { it.exists() && it.canRead() }

        var kernelExcerpt: String? = null
        if (pstoreFile != null) {
            kernelExcerpt = runCatching {
                val full = pstoreFile.readText()
                val lines = full.lines()
                lines.takeLast(40).joinToString("\n")
            }.getOrNull()
        }

        val info = BootReasonInfo(
            sysBootReason = sysReason,
            roBootReason = roReason,
            isAbnormalReboot = isAbnormal,
            pstoreAvailable = pstoreFile != null,
            lastKernelExcerpt = kernelExcerpt,
        )
        cachedBootReason = info
        return info
    }

    fun exportDiagnosticsReport(
        context: Context,
        summary: CrashDiagnosticsSummary
    ): SavedReportResult {
        val dateStr = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val fileName = "CrashDump_${Build.MODEL}_$dateStr.txt"

        val sb = StringBuilder()
        sb.appendLine("=====================================================")
        sb.appendLine("       ToolHub 系统异常与崩溃回溯报告 (Crash Dump)")
        sb.appendLine("=====================================================")
        sb.appendLine(
            "导出时间: ${
                SimpleDateFormat(
                    "yyyy-MM-dd HH:mm:ss",
                    Locale.getDefault()
                ).format(Date())
            }"
        )
        sb.appendLine("设备型号: ${Build.MODEL} (${Build.MANUFACTURER})")
        sb.appendLine("固件版本: Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}, Build ${Build.DISPLAY})")
        sb.appendLine(
            "SoC 平台: ${
                SystemPropertiesHelper.get(
                    "ro.board.platform",
                    Build.HARDWARE
                )
            }"
        )
        sb.appendLine("开机原因: sys.boot.reason=${summary.bootReason?.sysBootReason} · ro.boot.bootreason=${summary.bootReason?.roBootReason}")
        sb.appendLine("异常状态: ${if (summary.bootReason?.isAbnormalReboot == true) "⚠ 存在异常死机/看门狗重启记录" else "✓ 正常重启/开机"}")
        sb.appendLine("统计数据: Native 崩溃 (Tombstone): ${summary.tombstones.size} 条 · ANR 无响应: ${summary.anrs.size} 条")
        sb.appendLine()

        sb.appendLine("-----------------------------------------------------")
        sb.appendLine("【一、Native 崩溃记录 (Tombstones)】")
        sb.appendLine("-----------------------------------------------------")
        if (summary.tombstones.isEmpty()) {
            sb.appendLine("未检测到 /data/tombstones 崩溃记录。")
        } else {
            summary.tombstones.forEachIndexed { i, t ->
                sb.appendLine("[$i] ${t.fileName} · ${t.timestampText}")
                sb.appendLine("    进程: ${t.processName} (PID: ${t.pid}, TID: ${t.tid})")
                sb.appendLine("    信号: ${t.signalText}")
                if (!t.topStackFrame.isNullOrBlank()) {
                    sb.appendLine("    栈顶: ${t.topStackFrame}")
                }
                sb.appendLine("    --- 崩溃现场摘要 ---")
                sb.appendLine(t.fullExcerpt)
                sb.appendLine()
            }
        }

        sb.appendLine("-----------------------------------------------------")
        sb.appendLine("【二、应用无响应记录 (ANR & Crash Traces)】")
        sb.appendLine("-----------------------------------------------------")
        if (summary.anrs.isEmpty()) {
            sb.appendLine("未检测到系统 ANR 异常记录。")
        } else {
            summary.anrs.forEachIndexed { i, a ->
                sb.appendLine("[$i] [${a.tag}] 进程: ${a.processName} · 时间: ${a.timestampText}")
                sb.appendLine("    原因: ${a.reason}")
                sb.appendLine(a.excerpt)
                sb.appendLine()
            }
        }

        sb.appendLine("-----------------------------------------------------")
        sb.appendLine("【三、重启前内核日志 (Kernel Ramoops / Panic Log)】")
        sb.appendLine("-----------------------------------------------------")
        if (!summary.bootReason?.lastKernelExcerpt.isNullOrBlank()) {
            sb.appendLine(summary.bootReason.lastKernelExcerpt)
        } else {
            sb.appendLine("未检测到 /sys/fs/pstore/console-ramoops 日志缓存。")
        }
        sb.appendLine("=====================================================")

        return ReportStorageManager.saveReport(context, fileName, sb.toString())
    }

    private fun formatMillis(millis: Long): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date(millis))
}
