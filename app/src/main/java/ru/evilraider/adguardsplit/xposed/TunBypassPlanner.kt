package ru.evilraider.adguardsplit.xposed

import ru.evilraider.adguardsplit.Constants

/**
 * Pure logic (unit-testable) deciding which installed packages must be excluded from AdGuard's TUN
 * so telephony/IMS/IWLAN daemons keep their direct path (needed for VoWiFi IKE/ESP).
 */
object TunBypassPlanner {

    fun select(
        installedPackages: Collection<String>,
        alreadyDisallowed: Set<String> = emptySet(),
        protectedPackages: Set<String> = Constants.PROTECTED_DIRECT_PACKAGES,
        prefixes: List<String> = Constants.TUN_BYPASS_TELEPHONY_PREFIXES
    ): Set<String> {
        val result = LinkedHashSet<String>()
        for (pkg in Constants.ALWAYS_DIRECT_VOWIFI_PACKAGES) {
            if (pkg in installedPackages) result.add(pkg)
        }
        for (pkg in installedPackages) {
            if (pkg in protectedPackages) continue
            if (prefixes.any { matches(pkg, it) }) result.add(pkg)
        }
        result.removeAll(alreadyDisallowed)
        return result
    }

    /** A prefix ending with '.' matches any sub-package; otherwise exact or dotted-child match. */
    internal fun matches(pkg: String, prefix: String): Boolean =
        if (prefix.endsWith(".")) pkg.startsWith(prefix)
        else pkg == prefix || pkg.startsWith("$prefix.")
}
