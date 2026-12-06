package ru.evilraider.adguardsplit

import android.app.Application
import com.google.android.material.color.DynamicColors
import ru.evilraider.adguardsplit.util.NewAppNotifier

class SplitProxyApp : Application() {
    override fun onCreate() {
        super.onCreate()
        DynamicColors.applyToActivitiesIfAvailable(this)
        NewAppNotifier.ensureChannel(this)
    }
}
