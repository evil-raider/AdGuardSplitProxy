package ru.evilraider.adguardsplit

/**
 * Self-check hook target. XposedInit hooks [isActive] in our own process
 * so the UI reliably knows whether LSPosed is loaded for this module.
 */
object ModuleStatus {
    @JvmStatic
    fun isActive(): Boolean = false
}
