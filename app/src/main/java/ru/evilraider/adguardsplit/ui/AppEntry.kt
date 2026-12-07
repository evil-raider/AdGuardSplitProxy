package ru.evilraider.adguardsplit.ui

data class AppEntry(
    val packageName: String,
    val label: String,
    val isSystem: Boolean,
    val wifiVpn: Boolean,
    val mobileVpn: Boolean,
    val adGuardBypassed: Boolean = false
)
