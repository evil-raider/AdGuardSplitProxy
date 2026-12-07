package ru.evilraider.adguardsplit.ui

import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.util.LruCache
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ru.evilraider.adguardsplit.R
import ru.evilraider.adguardsplit.databinding.ItemAppRowBinding

class AppsAdapter(
    private val pm: PackageManager,
    private val scope: CoroutineScope,
    private val onToggleWifi: (AppEntry) -> Unit,
    private val onToggleMobile: (AppEntry) -> Unit
) : ListAdapter<AppEntry, AppsAdapter.ViewHolder>(Diff) {

    private val iconCache = LruCache<String, Drawable>(120)

    object Diff : DiffUtil.ItemCallback<AppEntry>() {
        override fun areItemsTheSame(oldItem: AppEntry, newItem: AppEntry): Boolean =
            oldItem.packageName == newItem.packageName

        override fun areContentsTheSame(oldItem: AppEntry, newItem: AppEntry): Boolean =
            oldItem == newItem
    }

    inner class ViewHolder(val binding: ItemAppRowBinding) : RecyclerView.ViewHolder(binding.root) {
        var boundPackage: String? = null
        var iconJob: Job? = null
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val binding = ItemAppRowBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return ViewHolder(binding)
    }

    override fun onViewRecycled(holder: ViewHolder) {
        super.onViewRecycled(holder)
        holder.iconJob?.cancel()
        holder.iconJob = null
        holder.boundPackage = null
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val item = getItem(position)
        val b = holder.binding
        val ctx = b.root.context

        holder.iconJob?.cancel()
        holder.iconJob = null
        holder.boundPackage = item.packageName
        b.appName.text = item.label
        b.appPackage.text = item.packageName
        b.appBypassWarn.visibility = if (item.adGuardBypassed) View.VISIBLE else View.GONE

        val cached = iconCache.get(item.packageName)
        if (cached != null) {
            b.appIcon.setImageDrawable(cached)
        } else {
            b.appIcon.setImageDrawable(null)
            holder.iconJob = scope.launch(Dispatchers.IO) {
                val drawable = try {
                    pm.getApplicationIcon(item.packageName)
                } catch (_: Throwable) {
                    null
                }
                if (drawable != null) {
                    iconCache.put(item.packageName, drawable)
                    withContext(Dispatchers.Main) {
                        if (holder.boundPackage == item.packageName) {
                            b.appIcon.setImageDrawable(drawable)
                        }
                    }
                }
            }
        }

        val inactiveBg = ContextCompat.getColor(ctx, R.color.pill_inactive_bg)
        val inactiveText = ContextCompat.getColor(ctx, R.color.pill_inactive_text)
        val wifiActiveBg = ContextCompat.getColor(ctx, R.color.wifi_active)
        val mobileActiveBg = ContextCompat.getColor(ctx, R.color.mobile_active)

        val btnAlpha = if (item.adGuardBypassed) 0.48f else 1.0f

        b.btnWifi.text = if (item.wifiVpn) "VPN" else "Прямо"
        b.btnWifi.backgroundTintList = ColorStateList.valueOf(
            if (item.wifiVpn) wifiActiveBg else inactiveBg
        )
        b.btnWifi.setTextColor(if (item.wifiVpn) Color.WHITE else inactiveText)
        b.btnWifi.alpha = btnAlpha

        b.btnMobile.text = if (item.mobileVpn) "VPN" else "Прямо"
        b.btnMobile.backgroundTintList = ColorStateList.valueOf(
            if (item.mobileVpn) mobileActiveBg else inactiveBg
        )
        b.btnMobile.setTextColor(if (item.mobileVpn) Color.WHITE else inactiveText)
        b.btnMobile.alpha = btnAlpha

        b.btnWifi.setOnClickListener { onToggleWifi(item) }
        b.btnMobile.setOnClickListener { onToggleMobile(item) }
    }
}
