package ru.evilraider.adguardsplit

object Constants {
    const val ADGUARD_PACKAGE = "com.adguard.android"
    const val ADGUARD_DNS_PSEUDO_PACKAGE = "com.adguard.dns"
    const val FLCLASH_PACKAGE = "com.follow.clash"
    const val MODULE_PACKAGE = "ru.evilraider.adguardsplit"

    const val PREFS_NAME = "split_proxy_prefs"
    const val KEY_CONFIG_JSON = "config_json"

    const val PROVIDER_AUTHORITY = "ru.evilraider.adguardsplit.provider"
    const val FILE_PROVIDER_AUTHORITY = "ru.evilraider.adguardsplit.fileprovider"
    const val PROVIDER_METHOD_GET_CONFIG = "get_config"
    const val PROVIDER_METHOD_APPEND_LOGS = "append_logs"
    const val TEST_PACKAGE_NAME = "com.example.testapp"

    // Module -> AdGuard / FlClash hooks
    const val ACTION_CONFIG_UPDATED = "ru.evilraider.adguardsplit.ACTION_CONFIG_UPDATED"
    const val ACTION_PING = "ru.evilraider.adguardsplit.ACTION_PING"
    const val ACTION_SET_ADGUARD_PROXY_STATE =
        "ru.evilraider.adguardsplit.ACTION_SET_ADGUARD_PROXY_STATE"

    // AdGuard hook <-> FlClash hook
    const val ACTION_FLCLASH_RECOVER = "ru.evilraider.adguardsplit.ACTION_FLCLASH_RECOVER"
    const val ACTION_FLCLASH_USER_STATE = "ru.evilraider.adguardsplit.ACTION_FLCLASH_USER_STATE"
    const val EXTRA_RECOVER_ACTION = "recover_action"
    const val EXTRA_RECOVER_REASON = "recover_reason"
    const val EXTRA_USER_STOPPED = "user_stopped"
    const val RECOVER_ACTION_START = "start"

    // AdGuard hook -> Module
    const val ACTION_PONG = "ru.evilraider.adguardsplit.ACTION_PONG"
    const val ACTION_PACKAGE_INSTALLED_FROM_HOOK =
        "ru.evilraider.adguardsplit.ACTION_PACKAGE_INSTALLED_FROM_HOOK"
    const val ACTION_PACKAGE_REMOVED_FROM_HOOK =
        "ru.evilraider.adguardsplit.ACTION_PACKAGE_REMOVED_FROM_HOOK"
    const val ACTION_PERSIST_TASKER_OVERRIDE =
        "ru.evilraider.adguardsplit.ACTION_PERSIST_TASKER_OVERRIDE"

    // Tasker / External -> Module or AdGuard AutomationReceiver
    const val ACTION_SET_MODE = "ru.evilraider.adguardsplit.SET_MODE"
    const val ACTION_SYNC = "ru.evilraider.adguardsplit.SYNC"
    const val AUTOMATION_ACTION_SPLIT_MODE = "split_mode"

    // Notification buttons
    const val ACTION_NOTIF_MOBILE_ONLY = "ru.evilraider.adguardsplit.NOTIF_MOBILE_ONLY"
    const val ACTION_NOTIF_BOTH = "ru.evilraider.adguardsplit.NOTIF_BOTH"

    // Extras
    const val EXTRA_CONFIG_JSON = "config_json"
    const val EXTRA_MODE = "mode"
    const val EXTRA_PROXY = "proxy"
    const val EXTRA_PACKAGE_NAME = "package_name"
    const val EXTRA_NOTIFICATION_ID = "notification_id"
    const val EXTRA_HOOK_ACTIVE = "hook_active"
    const val EXTRA_CURRENT_NETWORK = "current_network"
    const val EXTRA_PATCHED_COUNT = "patched_count"
    const val EXTRA_LAST_PROXY_SWITCH = "last_proxy_switch"
    const val EXTRA_LAST_PROXY_ERROR = "last_proxy_error"
    const val EXTRA_ADGUARD_PROXY_NAMES = "adguard_proxy_names"
    const val EXTRA_EFFECTIVE_MODE = "effective_mode"
    const val EXTRA_ADGUARD_PROXY_ENABLED = "adguard_proxy_enabled"
    const val EXTRA_ADGUARD_BYPASSED_PACKAGES = "adguard_bypassed_packages"
    const val EXTRA_HOOK_CONFIG_ENABLED = "hook_config_enabled"
    const val EXTRA_HOOK_MODE_OVERRIDE = "hook_mode_override"
    const val EXTRA_LOG_LINES = "log_lines"

    const val NOTIF_CHANNEL_NEW_APPS = "new_apps_quarantine"

    /** Packages that must never be forced through outbound proxy to prevent loops. */
    val PROTECTED_DIRECT_PACKAGES = setOf(
        ADGUARD_PACKAGE,
        ADGUARD_DNS_PSEUDO_PACKAGE,
        MODULE_PACKAGE
    )

    /**
     * IMS / VoWiFi / ePDG / IWLAN services that must always bypass outbound proxy
     * (forced direct on both Wi-Fi and Mobile, even under WIFI_ALL_VPN).
     */
    val ALWAYS_DIRECT_VOWIFI_PACKAGES = setOf(
        "com.android.phone",
        "org.codeaurora.ims",
        "vendor.qti.iwlan",
        "com.qualcomm.qti.cne",
        "com.qti.phone"
    )

    /**
     * Package-name prefixes of telephony / IMS / Qualcomm IWLAN components. Packages matching these
     * are excluded from AdGuard's TUN at the kernel routing level (not only from the userspace proxy),
     * so IKE/ESP and IMS signalling never enter tun0. Matched dynamically against installed packages,
     * so no IPs and no per-device package lists are hardcoded.
     */
    val TUN_BYPASS_TELEPHONY_PREFIXES = listOf(
        "com.android.phone",
        "com.android.ims",
        "com.android.ons",
        "com.android.cellbroadcast",
        "com.android.imsserviceentitlement",
        "com.android.carrierconfig",
        "org.codeaurora.",
        "com.qualcomm.qti.",
        "com.qualcomm.qcrilmsgtunnel",
        "vendor.qti.",
        "com.qti.",
        "com.shannon.",
        "com.mediatek.ims",
        "com.mediatek.op",
        "com.sec.imsservice",
        "com.samsung.android.ims"
    )
}
