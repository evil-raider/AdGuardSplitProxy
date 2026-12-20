package ru.evilraider.adguardsplit.util

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import ru.evilraider.adguardsplit.Constants
import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Packs AdGuardSplitProxy logs (all retained 7-day files) and/or mihomo KSU module logs
 * (read via KernelSU/Magisk root `su`) into a single standard `.zip` archive in `cacheDir/exports/`
 * and builds an Android share sheet Intent via [FileProvider].
 */
object LogExporter {

    private const val EXPORTS_DIR_NAME = "exports"
    private const val EXPORT_MAX_AGE_MS = 60L * 60L * 1000L
    private const val MIHOMO_CTL = "/data/adb/modules/mihomo_proxy/bin/ctl.sh"
    private const val MIHOMO_RUN_DIR = "/data/adb/mihomo-proxy/run"

    enum class ExportMode(val wireName: String, val filePrefix: String) {
        ALL("all", "splitproxy-mihomo-logs"),
        SPLIT("split", "splitproxy-logs"),
        MIHOMO("mihomo", "mihomo-logs");

        companion object {
            fun fromWire(value: String?): ExportMode = when (value?.trim()?.lowercase(Locale.US)) {
                "split" -> SPLIT
                "mihomo" -> MIHOMO
                else -> ALL
            }
        }
    }

    data class ExportResult(
        val archive: File?,
        val splitCount: Int,
        val mihomoCount: Int,
        val mihomoError: String? = null
    )

    fun export(context: Context, mode: ExportMode): ExportResult {
        val exportDir = File(context.cacheDir, EXPORTS_DIR_NAME).apply { mkdirs() }
        pruneOldExports(exportDir)

        val stamp = SimpleDateFormat("yyyy-MM-dd_HHmmss", Locale.US).format(Date())
        val outFile = File(exportDir, "${mode.filePrefix}-$stamp.zip")

        val splitFiles = if (mode == ExportMode.SPLIT || mode == ExportMode.ALL) {
            DebugLogWriter.getAllLogFiles(context)
        } else {
            emptyList()
        }

        var mihomoPaths: List<String> = emptyList()
        var mihomoError: String? = null
        if (mode == ExportMode.MIHOMO || mode == ExportMode.ALL) {
            val res = listMihomoLogFilesViaRoot()
            mihomoPaths = res.first
            mihomoError = res.second
        }

        var addedSplit = 0
        var addedMihomo = 0

        ZipOutputStream(FileOutputStream(outFile)).use { zos ->
            val buf = ByteArray(8192)
            for (file in splitFiles) {
                val entryName = if (mode == ExportMode.ALL) "splitproxy/${file.name}" else file.name
                try {
                    zos.putNextEntry(ZipEntry(entryName))
                    FileInputStream(file).use { fis ->
                        while (true) {
                            val n = fis.read(buf)
                            if (n <= 0) break
                            zos.write(buf, 0, n)
                        }
                    }
                    zos.closeEntry()
                    addedSplit++
                } catch (_: Throwable) {
                }
            }

            for (remotePath in mihomoPaths) {
                val name = remotePath.substringAfterLast('/')
                if (name.isBlank()) continue
                val entryName = if (mode == ExportMode.ALL) "mihomo/$name" else name
                if (copyRemoteFileToZip(remotePath, entryName, zos, buf)) {
                    addedMihomo++
                }
            }
        }

        if (addedSplit == 0 && addedMihomo == 0) {
            outFile.delete()
            return ExportResult(
                archive = null,
                splitCount = 0,
                mihomoCount = 0,
                mihomoError = mihomoError
            )
        }

        return ExportResult(
            archive = outFile,
            splitCount = addedSplit,
            mihomoCount = addedMihomo,
            mihomoError = mihomoError
        )
    }

    fun buildShareIntent(context: Context, archive: File, title: String): Intent {
        val uri = FileProvider.getUriForFile(context, Constants.FILE_PROVIDER_AUTHORITY, archive)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "application/zip"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, archive.name)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return Intent.createChooser(send, title)
    }

    private fun listMihomoLogFilesViaRoot(): Pair<List<String>, String?> {
        val script = buildString {
            append("if [ -x \"$MIHOMO_CTL\" ]; then ")
            append("sh \"$MIHOMO_CTL\" logs-list 2>/dev/null; ")
            append("else ")
            append("for f in \"$MIHOMO_RUN_DIR/logs\"/*.log \"$MIHOMO_RUN_DIR/mihomo.log\" \"$MIHOMO_RUN_DIR/mihomo.log.old\" \"$MIHOMO_RUN_DIR/watchdog.log\" \"$MIHOMO_RUN_DIR/watchdog.log.old\"; do ")
            append("[ -f \"\$f\" ] && echo \"\$f\"; ")
            append("done; ")
            append("fi")
        }
        return try {
            val proc = ProcessBuilder("su", "-c", script).start()
            val lines = ArrayList<String>()
            BufferedReader(InputStreamReader(proc.inputStream, Charsets.UTF_8)).use { br ->
                while (true) {
                    val line = br.readLine() ?: break
                    val trimmed = line.trim()
                    if (trimmed.startsWith("/")) {
                        lines.add(trimmed)
                    }
                }
            }
            val stderr = proc.errorStream.bufferedReader(Charsets.UTF_8).readText().trim()
            val finished = proc.waitFor(10, TimeUnit.SECONDS)
            if (!finished) {
                proc.destroyForcibly()
                return emptyList<String>() to "таймаут su"
            }
            val rc = proc.exitValue()
            if (rc != 0 && lines.isEmpty()) {
                val msg = if (stderr.isNotBlank()) stderr else "нет root-доступа (rc=$rc)"
                return emptyList<String>() to msg
            }
            lines.distinct() to null
        } catch (t: Throwable) {
            emptyList<String>() to (t.message ?: "su недоступен")
        }
    }

    private fun copyRemoteFileToZip(
        remotePath: String,
        entryName: String,
        zos: ZipOutputStream,
        buf: ByteArray
    ): Boolean {
        val escaped = remotePath.replace("'", "'\\''")
        return try {
            val proc = ProcessBuilder("su", "-c", "cat '$escaped'").start()
            zos.putNextEntry(ZipEntry(entryName))
            var wroteAny = false
            proc.inputStream.use { ins ->
                while (true) {
                    val n = ins.read(buf)
                    if (n <= 0) break
                    zos.write(buf, 0, n)
                    wroteAny = true
                }
            }
            zos.closeEntry()
            val finished = proc.waitFor(20, TimeUnit.SECONDS)
            if (!finished) {
                proc.destroyForcibly()
                return false
            }
            proc.exitValue() == 0 && wroteAny
        } catch (_: Throwable) {
            try {
                zos.closeEntry()
            } catch (_: Throwable) {
            }
            false
        }
    }

    private fun pruneOldExports(dir: File) {
        val cutoff = System.currentTimeMillis() - EXPORT_MAX_AGE_MS
        dir.listFiles { f -> f.isFile && f.name.endsWith(".zip") }?.forEach { file ->
            if (file.lastModified() in 1 until cutoff) {
                file.delete()
            }
        }
    }
}
