package ru.evilraider.adguardsplit.data

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import ru.evilraider.adguardsplit.Constants

/**
 * Lightweight read-only ContentProvider that lets the Xposed hook inside AdGuard
 * reliably pull the current configuration on cold start even if XSharedPreferences
 * is unavailable on a given ROM / LSPosed variant.
 */
class ConfigProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        val ctx = context ?: return null
        if (method == Constants.PROVIDER_METHOD_GET_CONFIG) {
            val config = ConfigStore.load(ctx)
            return Bundle().apply {
                putString(
                    Constants.EXTRA_CONFIG_JSON,
                    config.toJson(includeKnownPackages = false)
                )
            }
        }
        return null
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
