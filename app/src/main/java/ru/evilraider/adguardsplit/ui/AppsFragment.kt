package ru.evilraider.adguardsplit.ui

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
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

    private var pongReceiver: BroadcastReceiver? = null
    private var liveHookResponded: Boolean = false
    private var liveNetworkWire: String? = null
    private var liveHookEnabled: Boolean? = null
    private var liveHookMode: ModeOverride? = null
    private var liveAdGuardProxyState: Int = -1
    private var adGuardBypassedPackages: Set<String> = emptySet()

    private data class RawApp(
        val packageName: String,
        val label: String,
        val isSystem: Boolean
    )

    private enum class FilterMode {
        ALL, WIFI_VPN, MOBILE_BYPASS, ADGUARD_BYPASSED, SYSTEM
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

        binding.btnSysUidWifi.setOnClickListener {
            ConfigStore.update(requireContext()) { cfg ->
                cfg.copy(systemUidWifiVpn = !cfg.systemUidWifiVpn)
            }
            updateSystemUidRow(ConfigStore.load(requireContext()))
        }

        binding.btnSysUidMobile.setOnClickListener {
            ConfigStore.update(requireContext()) { cfg ->
                cfg.copy(systemUidMobileVpn = !cfg.systemUidMobileVpn)
            }
            updateSystemUidRow(ConfigStore.load(requireContext()))
        }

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
                R.id.chipAdGuardBypassed -> FilterMode.ADGUARD_BYPASSED
                R.id.chipSystem -> FilterMode.SYSTEM
                else -> FilterMode.ALL
            }
            refreshDisplayedList()
        }

        val initialQuery = arguments?.getString(Constants.EXTRA_PACKAGE_NAME)
        if (!initialQuery.isNullOrBlank()) {
            binding.searchEdit.setText(initialQuery)
        }

        val cfg = ConfigStore.load(requireContext())
        updateStatusBanner(cfg)
        updateSystemUidRow(cfg)
        loadInstalledApps()
    }

    override fun onStart() {
        super.onStart()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent?) {
                if (intent?.action != Constants.ACTION_PONG || _binding == null) return
                liveHookResponded = true
                liveNetworkWire = intent.getStringExtra(Constants.EXTRA_CURRENT_NETWORK)
                if (intent.hasExtra(Constants.EXTRA_HOOK_CONFIG_ENABLED)) {
                    liveHookEnabled = intent.getBooleanExtra(Constants.EXTRA_HOOK_CONFIG_ENABLED, true)
                }
                val modeWire = intent.getStringExtra(Constants.EXTRA_HOOK_MODE_OVERRIDE)
                if (!modeWire.isNullOrBlank()) {
                    liveHookMode = ModeOverride.fromWire(modeWire)
                }
                liveAdGuardProxyState = intent.getIntExtra(Constants.EXTRA_ADGUARD_PROXY_ENABLED, -1)
                val bypassedList = intent.getStringArrayListExtra(Constants.EXTRA_ADGUARD_BYPASSED_PACKAGES)
                val nextBypassed = bypassedList?.toSet() ?: emptySet()
                val bypassedChanged = nextBypassed != adGuardBypassedPackages
                adGuardBypassedPackages = nextBypassed

                val cfg = ConfigStore.load(requireContext())
                updateStatusBanner(cfg)
                if (bypassedChanged && allRawApps.isNotEmpty()) {
                    refreshDisplayedList()
                }
            }
        }
        pongReceiver = receiver
        val filter = IntentFilter(Constants.ACTION_PONG)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            requireContext().registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            requireContext().registerReceiver(receiver, filter)
        }
    }

    override fun onResume() {
        super.onResume()
        val cfg = ConfigStore.load(requireContext())
        updateStatusBanner(cfg)
        updateSystemUidRow(cfg)
        if (allRawApps.isNotEmpty()) {
            refreshDisplayedList()
        }
        // Query live status & TUN-bypassed packages directly from AdGuard's process
        ConfigStore.sendPingToAdGuard(requireContext())
    }

    override fun onStop() {
        super.onStop()
        pongReceiver?.let {
            try {
                requireContext().unregisterReceiver(it)
            } catch (_: Throwable) {
            }
        }
        pongReceiver = null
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
        updateSystemUidRow(cfg)

        val q = searchQuery.lowercase()
        val entries = allRawApps.asSequence()
            .filter { app ->
                val matchesFilter = when (activeFilter) {
                    FilterMode.ALL -> !app.isSystem
                    FilterMode.WIFI_VPN -> cfg.isProxiedOnWifi(app.packageName)
                    FilterMode.MOBILE_BYPASS -> !cfg.isProxiedOnMobile(app.packageName)
                    FilterMode.ADGUARD_BYPASSED -> app.packageName in adGuardBypassedPackages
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
                    mobileVpn = cfg.isProxiedOnMobile(app.packageName),
                    adGuardBypassed = app.packageName in adGuardBypassedPackages
                )
            }
            .toList()

        adapter.submitList(entries)
        binding.appsCountLabel.text = "Показано: ${entries.size} (цвет = через VPN)"
    }

    private fun updateSystemUidRow(cfg: SplitConfig) {
        val ctx = context ?: return
        val inactiveBg = ContextCompat.getColor(ctx, R.color.pill_inactive_bg)
        val inactiveText = ContextCompat.getColor(ctx, R.color.pill_inactive_text)
        val wifiActiveBg = ContextCompat.getColor(ctx, R.color.wifi_active)
        val mobileActiveBg = ContextCompat.getColor(ctx, R.color.mobile_active)

        binding.btnSysUidWifi.text = if (cfg.systemUidWifiVpn) "VPN" else "Прямо"
        binding.btnSysUidWifi.backgroundTintList = ColorStateList.valueOf(
            if (cfg.systemUidWifiVpn) wifiActiveBg else inactiveBg
        )
        binding.btnSysUidWifi.setTextColor(if (cfg.systemUidWifiVpn) Color.WHITE else inactiveText)

        binding.btnSysUidMobile.text = if (cfg.systemUidMobileVpn) "VPN" else "Прямо"
        binding.btnSysUidMobile.backgroundTintList = ColorStateList.valueOf(
            if (cfg.systemUidMobileVpn) mobileActiveBg else inactiveBg
        )
        binding.btnSysUidMobile.setTextColor(if (cfg.systemUidMobileVpn) Color.WHITE else inactiveText)
    }

    private fun updateStatusBanner(cfg: SplitConfig) {
        val ctx = context ?: return
        val active = ModuleStatus.isActive() || liveHookResponded

        val effectiveEnabled = liveHookEnabled ?: cfg.enabled
        val effectiveMode = liveHookMode ?: cfg.modeOverride
        val modeName = when {
            !effectiveEnabled -> "Выкл"
            effectiveMode == ModeOverride.AUTO -> "Списки"
            effectiveMode == ModeOverride.WIFI_ALL_VPN -> "Весь Wi-Fi → VPN"
            else -> "Вся моб. → прямо"
        }

        val netLabel = when (liveNetworkWire) {
            "wifi" -> "Wi-Fi"
            "mobile" -> "Моб."
            else -> null
        }

        val netPart = if (netLabel != null) " • $netLabel" else ""

        if (active) {
            binding.statusBanner.setCardBackgroundColor(
                ContextCompat.getColor(
                    ctx,
                    if (liveAdGuardProxyState == 0 || !effectiveEnabled) R.color.status_warn_bg else R.color.status_ok_bg
                )
            )
            binding.statusTitle.text =
                "${getString(R.string.status_module_active)} • $modeName$netPart"
            if (liveAdGuardProxyState == 0) {
                binding.statusSubtitle.text = "Прокси в AdGuard выключен — всё идёт напрямую"
                binding.statusSubtitle.visibility = View.VISIBLE
            } else {
                binding.statusSubtitle.visibility = View.GONE
            }
        } else {
            binding.statusBanner.setCardBackgroundColor(
                ContextCompat.getColor(ctx, R.color.status_warn_bg)
            )
            binding.statusTitle.text = getString(R.string.status_module_inactive)
            binding.statusSubtitle.visibility = View.GONE
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
