package ru.evilraider.adguardsplit.ui

import android.app.Activity
import android.os.Bundle
import android.widget.Toast
import ru.evilraider.adguardsplit.util.LogExporter
import kotlin.concurrent.thread

/**
 * Translucent helper activity invoked by mihomo KSU module WebUI (`am start`)
 * to pack all mihomo (or combined) logs into a `.zip` and open the native Android share sheet
 * without writing to a hardcoded public folder.
 */
class ShareLogsActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val mode = LogExporter.ExportMode.fromWire(intent?.getStringExtra(EXTRA_SHARE_MODE))
        thread(name = "ShareLogsActivity") {
            val result = LogExporter.export(applicationContext, mode)
            runOnUiThread {
                val archive = result.archive
                if (archive == null) {
                    val reason = result.mihomoError?.let { " ($it)" }.orEmpty()
                    Toast.makeText(
                        this,
                        "Файлы логов не найдены$reason",
                        Toast.LENGTH_LONG
                    ).show()
                } else {
                    if (result.mihomoError != null && mode == LogExporter.ExportMode.ALL) {
                        Toast.makeText(
                            this,
                            "Логи mihomo не добавлены: ${result.mihomoError}",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                    try {
                        val chooser = LogExporter.buildShareIntent(
                            this,
                            archive,
                            "Поделиться архивом логов"
                        )
                        startActivity(chooser)
                    } catch (t: Throwable) {
                        Toast.makeText(
                            this,
                            "Ошибка отправки архива: ${t.message}",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
                finish()
            }
        }
    }

    companion object {
        const val EXTRA_SHARE_MODE = "share_mode"
    }
}
