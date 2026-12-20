package ru.evilraider.adguardsplit.util

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * File-based rolling debug log writer stored in the app's external files directory
 * (`/sdcard/Android/data/ru.evilraider.adguardsplit/files/logs/`).
 *
 * - Starts a new file every 12 hours (`splitproxy-YYYY-MM-DD_00.log` and `_12.log`).
 * - Automatically deletes log files older than 7 days.
 */
object DebugLogWriter {

    private const val LOG_DIR_NAME = "logs"
    private const val FILE_PREFIX = "splitproxy-"
    private const val FILE_SUFFIX = ".log"
    private const val RETENTION_MS = 7L * 24L * 60L * 60L * 1000L
    private const val PRUNE_INTERVAL_MS = 60L * 60L * 1000L

    private val lock = Any()

    @Volatile
    private var lastPruneMs: Long = 0L

    fun getLogsDir(context: Context): File {
        val base = context.getExternalFilesDir(LOG_DIR_NAME) ?: File(context.filesDir, LOG_DIR_NAME)
        if (!base.exists()) {
            base.mkdirs()
        }
        return base
    }

    fun getDisplayPath(context: Context): String {
        val dir = getLogsDir(context)
        return dir.absolutePath.replace("/storage/emulated/0", "/sdcard")
    }

    fun currentFileName(nowMs: Long = System.currentTimeMillis()): String {
        val cal = Calendar.getInstance().apply { timeInMillis = nowMs }
        val dateStr = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(nowMs))
        val slot = if (cal.get(Calendar.HOUR_OF_DAY) < 12) "00" else "12"
        return "$FILE_PREFIX${dateStr}_$slot$FILE_SUFFIX"
    }

    fun appendLines(context: Context, lines: List<String>) {
        if (lines.isEmpty()) return
        synchronized(lock) {
            try {
                val now = System.currentTimeMillis()
                val dir = getLogsDir(context)
                if (now - lastPruneMs >= PRUNE_INTERVAL_MS) {
                    pruneOldFilesLocked(dir, now)
                    lastPruneMs = now
                }
                val file = File(dir, currentFileName(now))
                FileOutputStream(file, true).bufferedWriter(Charsets.UTF_8).use { writer ->
                    for (line in lines) {
                        writer.append(line)
                        writer.append('\n')
                    }
                }
            } catch (_: Throwable) {
            }
        }
    }

    fun getLatestLogFile(context: Context): File? = synchronized(lock) {
        val dir = getLogsDir(context)
        dir.listFiles { f ->
            f.isFile && f.name.startsWith(FILE_PREFIX) && f.name.endsWith(FILE_SUFFIX)
        }?.maxByOrNull { it.lastModified() }
    }

    fun getAllLogFiles(context: Context): List<File> = synchronized(lock) {
        val dir = getLogsDir(context)
        dir.listFiles { f ->
            f.isFile && f.name.startsWith(FILE_PREFIX) && f.name.endsWith(FILE_SUFFIX) && f.length() > 0L
        }?.sortedBy { it.name } ?: emptyList()
    }

    fun getStats(context: Context): Pair<Int, Long> = synchronized(lock) {
        val dir = getLogsDir(context)
        val files = dir.listFiles { f ->
            f.isFile && f.name.startsWith(FILE_PREFIX) && f.name.endsWith(FILE_SUFFIX)
        } ?: emptyArray()
        files.size to files.sumOf { it.length() }
    }

    fun clearAll(context: Context) = synchronized(lock) {
        val dir = getLogsDir(context)
        dir.listFiles { f ->
            f.isFile && f.name.startsWith(FILE_PREFIX) && f.name.endsWith(FILE_SUFFIX)
        }?.forEach { it.delete() }
    }

    private fun pruneOldFilesLocked(dir: File, nowMs: Long) {
        val cutoff = nowMs - RETENTION_MS
        dir.listFiles { f ->
            f.isFile && f.name.startsWith(FILE_PREFIX) && f.name.endsWith(FILE_SUFFIX)
        }?.forEach { file ->
            if (file.lastModified() in 1 until cutoff) {
                file.delete()
            }
        }
    }
}
