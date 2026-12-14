package ru.evilraider.adguardsplit.xposed

import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodReplacement
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import ru.evilraider.adguardsplit.Constants

class XposedInit : IXposedHookLoadPackage {

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        when (lpparam.packageName) {
            Constants.MODULE_PACKAGE -> {
                try {
                    XposedHelpers.findAndHookMethod(
                        "ru.evilraider.adguardsplit.ModuleStatus",
                        lpparam.classLoader,
                        "isActive",
                        XC_MethodReplacement.returnConstant(true)
                    )
                } catch (t: Throwable) {
                    XposedBridge.log("[AdGuardSplitProxy] Failed to hook ModuleStatus: $t")
                }
            }

            Constants.ADGUARD_PACKAGE -> {
                AdGuardHook.init(lpparam)
            }

            Constants.FLCLASH_PACKAGE -> {
                FlClashHook.init(lpparam)
            }
        }
    }
}
