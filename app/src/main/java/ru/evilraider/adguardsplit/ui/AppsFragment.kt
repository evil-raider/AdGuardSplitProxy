package ru.evilraider.adguardsplit.ui

import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ru.evilraider.adguardsplit.Constants
import ru.evilraider.adguardsplit.ModuleStatus
import ru.evilraider.adguardsplit.R
import ru.evilraider.adguardsplit.data.ConfigStore
import ru.evilraider.adguardsplit.data.ModeOverride
import ru.evilraider.adguardsplit.data.SplitConfig
import ru.evilraider.adguardsplit.databinding.FragmentAppsBinding

class AppsFragment : Fragment() {

    private var _binding: FragmentAppsBinding? = null
    private val binding get() = _binding!!

    private lateinit var adapter: AppsAdapter
    private var allRawApps: List<RawApp> = emptyList()
    private var searchQuery: String = ""
    private var activeFilter: FilterMode = FilterMode.ALL

    private data class RawApp(
        val packageName: String,
        val label: String,
        val isSystem: Boolean
    )

    private enum class FilterMode {
        ALL, WIFI_VPN, MOBILE_BYPASS, SYSTEM
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentAppsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        adapter = AppsAdapter(
            pm = requireContext().packageManager,
            scope = viewLifecycleOwner.lifecycleScope,
            onToggleWifi = { entry ->
                ConfigStore.update(requireContext()) { cfg ->
                    cfg.withWifiProxied(entry.packageName, !entry.wifiVpn)
                }
                refreshDisplayedList()
            },
            onToggleMobile = { entry ->
                ConfigStore.update(requireContext()) { cfg ->
                    cfg.withMobileProxied(entry.packageName, !entry.mobileVpn)
                }
                refreshDisplayedList()
            }
        )

        binding.appsRecycler.layoutManager = LinearLayoutManager(requireContext())
        binding.appsRecycler.adapter = adapter
        binding.appsRecycler.itemAnimator = null

        binding.searchEdit.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                searchQuery = s?.toString()?.trim().orEmpty()
                refreshDisplayedList()
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        binding.filterChipGroup.setOnCheckedStateChangeListener { _, checkedIds ->
            activeFilter = when (checkedIds.firstOrNull()) {
                R.id.chipWifiVpn -> FilterMode.WIFI_VPN
                R.id.chipMobileBypass -> FilterMode.MOBILE_BYPASS
                R.id.chipSystem -> FilterMode.SYSTEM
                else -> FilterMode.ALL
            }
            refreshDisplayedList()
        }

        val initialQuery = arguments?.getString(Constants.EXTRA_PACKAGE_NAME)
        if (!initialQuery.isNullOrBlank()) {
            binding.searchEdit.setText(initialQuery)
        }

        loadInstalledApps()
    }

    override fun onResume() {
        super.onResume()
        updateStatusBanner(ConfigStore.load(requireContext()))
        if (allRawApps.isNotEmpty()) {
            refreshDisplayedList()
        }
    }

    fun applySearchFilter(packageName: String) {
        if (_binding != null) {
            binding.searchEdit.setText(packageName)
        }
    }

    private fun loadInstalledApps() {
        binding.loadingProgress.visibility = View.VISIBLE
        viewLifecycleOwner.lifecycleScope.launch {
            val loaded = withContext(Dispatchers.IO) {
                val ctx = context ?: return@withContext emptyList<RawApp>()
                ConfigStore.ensureInitialized(ctx)
                val pm = ctx.packageManager
                val infos = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    pm.getInstalledApplications(PackageManager.ApplicationInfoFlags.of(0L))
                } else {
                    @Suppress("DEPRECATION")
                    pm.getInstalledApplications(0)
                }
                infos.asSequence()
                    .filter { it.packageName !in Constants.PROTECTED_DIRECT_PACKAGES }
                    .map { info ->
                        val isSys = (info.flags and ApplicationInfo.FLAG_SYSTEM) != 0 &&
                            (info.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) == 0
                        val label = try {
                            pm.getApplicationLabel(info).toString().ifBlank { info.packageName }
                        } catch (_: Throwable) {
                            info.packageName
                        }
                        RawApp(info.packageName, label, isSys)
                    }
                    .sortedWith(compareBy<RawApp> { it.isSystem }.thenBy(String.CASE_INSENSITIVE_ORDER) { it.label })
                    .toList()
            }
            if (_binding == null) return@launch
            allRawApps = loaded
            binding.loadingProgress.visibility = View.GONE
            refreshDisplayedList()
        }
    }

    private fun refreshDisplayedList() {
        val ctx = context ?: return
        val cfg = ConfigStore.load(ctx)
        updateStatusBanner(cfg)

        val q = searchQuery.lowercase()
        val entries = allRawApps.asSequence()
            .filter { app ->
                val matchesFilter = when (activeFilter) {
                    FilterMode.ALL -> !app.isSystem || q.isNotEmpty() ||
                        cfg.isProxiedOnWifi(app.packageName) || !cfg.isProxiedOnMobile(app.packageName)
                    FilterMode.WIFI_VPN -> cfg.isProxiedOnWifi(app.packageName)
                    FilterMode.MOBILE_BYPASS -> !cfg.isProxiedOnMobile(app.packageName)
                    FilterMode.SYSTEM -> app.isSystem
                }
                if (!matchesFilter) return@filter false
                if (q.isEmpty()) return@filter true
                app.label.lowercase().contains(q) || app.packageName.lowercase().contains(q)
            }
            .map { app ->
                AppEntry(
                    packageName = app.packageName,
                    label = app.label,
                    isSystem = app.isSystem,
                    wifiVpn = cfg.isProxiedOnWifi(app.packageName),
                    mobileVpn = cfg.isProxiedOnMobile(app.packageName)
                )
            }
            .toList()

        adapter.submitList(entries)
        binding.appsCountLabel.text = "Показано: ${entries.size} (цвет = через VPN)"
    }

    private fun updateStatusBanner(cfg: SplitConfig) {
        val ctx = context ?: return
        val active = ModuleStatus.isActive()
        val modeLabel = when {
            !cfg.enabled -> "Подмена выключена"
            cfg.modeOverride == ModeOverride.AUTO -> "Режим: Авто (Wi-Fi / Моб.)"
            cfg.modeOverride == ModeOverride.WIFI -> "Режим: Принудительно Wi-Fi"
            else -> "Режим: Принудительно Мобильная"
        }

        if (active) {
            binding.statusBanner.setCardBackgroundColor(
                ContextCompat.getColor(ctx, R.color.status_ok_bg)
            )
            binding.statusTitle.text = getString(R.string.status_module_active) + " • " + modeLabel
        } else {
            binding.statusBanner.setCardBackgroundColor(
                ContextCompat.getColor(ctx, R.color.status_warn_bg)
            )
            binding.statusTitle.text = getString(R.string.status_module_inactive)
        }

        binding.statusSubtitle.text =
            "Wi-Fi белый список (VPN): ${cfg.wifiWhitelist.size} • " +
                "Мобильная чёрный список (прямо): ${cfg.mobileBlacklist.size}"
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
