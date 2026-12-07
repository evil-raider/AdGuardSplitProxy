package ru.evilraider.adguardsplit.data

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import ru.evilraider.adguardsplit.Constants
import ru.evilraider.adguardsplit.util.DebugLogWriter

/**
 * Lightweight ContentProvider that lets the Xposed hook inside AdGuard:
 * 1) Pull current config on cold start even if XSharedPreferences is unavailable.
 * 2) Flush rolling debug log batches onto disk in our app's external files directory.
 */
class ConfigProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        val ctx = context ?: return null
        return when (method) {
            Constants.PROVIDER_METHOD_GET_CONFIG -> {
                val config = ConfigStore.load(ctx)
                Bundle().apply {
                    putString(
                        Constants.EXTRA_CONFIG_JSON,
                        config.toJson(includeKnownPackages = false)
                    )
                }
            }

            Constants.PROVIDER_METHOD_APPEND_LOGS -> {
                val lines = extras?.getStringArrayList(Constants.EXTRA_LOG_LINES)
                if (!lines.isNullOrEmpty()) {
                    DebugLogWriter.appendLines(ctx, lines)
                }
                Bundle.EMPTY
            }

            else -> null
        }
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?
    ): Int = 0
}
