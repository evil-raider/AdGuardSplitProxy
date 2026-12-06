package ru.evilraider.adguardsplit.ui

import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.fragment.app.Fragment
import ru.evilraider.adguardsplit.Constants
import ru.evilraider.adguardsplit.R
import ru.evilraider.adguardsplit.data.ConfigStore
import ru.evilraider.adguardsplit.data.ModeOverride
import ru.evilraider.adguardsplit.data.SplitConfig
import ru.evilraider.adguardsplit.data.SystemUidPolicy
import ru.evilraider.adguardsplit.databinding.FragmentSettingsBinding
import ru.evilraider.adguardsplit.util.NewAppNotifier

class SettingsFragment : Fragment() {

    private var _binding: FragmentSettingsBinding? = null
    private val binding get() = _binding!!

    private var pongReceiver: BroadcastReceiver? = null
    private var suppressListeners = false

    private val exportLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        val ctx = context ?: return@registerForActivityResult
        if (uri == null) return@registerForActivityResult
        try {
            val json = ConfigStore.load(ctx).toJson(includeKnownPackages = false)
            ctx.contentResolver.openOutputStream(uri)?.use { out ->
                out.write(json.toByteArray(Charsets.UTF_8))
            }
            Toast.makeText(ctx, R.string.toast_exported, Toast.LENGTH_SHORT).show()
        } catch (_: Throwable) {
            Toast.makeText(ctx, R.string.toast_import_error, Toast.LENGTH_SHORT).show()
        }
    }

    private val importLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        val ctx = context ?: return@registerForActivityResult
        if (uri == null) return@registerForActivityResult
        try {
            val raw = ctx.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
            if (raw.isNullOrBlank()) throw IllegalArgumentException("Empty file")
            val imported = SplitConfig.fromJson(raw)
            val existingKnown = ConfigStore.load(ctx).knownPackages
            ConfigStore.save(
                ctx,
                imported.copy(
                    knownPackages = existingKnown + imported.knownPackages,
                    initialized = true
                )
            )
            bindConfig(ConfigStore.load(ctx))
            Toast.makeText(ctx, R.string.toast_imported, Toast.LENGTH_SHORT).show()
        } catch (_: Throwable) {
            Toast.makeText(ctx, R.string.toast_import_error, Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentSettingsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        val taskerCheatSheet = """
            Action:  ${Constants.ACTION_SET_MODE}
            Package: ${Constants.MODULE_PACKAGE}
            Target:  Broadcast Receiver
            Extra 1: mode:auto   (или wifi / mobile / off)
            Extra 2: proxy:FlClash-WiFi   (опционально)
        """.trimIndent()
        binding.taskerInfoText.text = taskerCheatSheet

        bindConfig(ConfigStore.load(requireContext()))

        binding.switchEnabled.setOnCheckedChangeListener { _, isChecked ->
            if (suppressListeners) return@setOnCheckedChangeListener
            ConfigStore.update(requireContext()) { it.copy(enabled = isChecked) }
        }

        binding.modeToggleGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (suppressListeners || !isChecked) return@addOnButtonCheckedListener
            val nextMode = when (checkedId) {
                R.id.btnModeWifi -> ModeOverride.WIFI
                R.id.btnModeMobile -> ModeOverride.MOBILE
                else -> ModeOverride.AUTO
            }
            ConfigStore.update(requireContext()) { it.copy(modeOverride = nextMode) }
        }

        binding.switchQuarantine.setOnCheckedChangeListener { _, isChecked ->
            if (suppressListeners) return@setOnCheckedChangeListener
            ConfigStore.update(requireContext()) { it.copy(quarantineNewApps = isChecked) }
        }

        binding.btnTestNotification.setOnClickListener {
            NewAppNotifier.showNewAppNotification(
                requireContext(),
                packageName = "com.example.testapp",
                customLabel = "Тестовое приложение"
            )
        }

        binding.switchAutoProxy.setOnCheckedChangeListener { _, isChecked ->
            if (suppressListeners) return@setOnCheckedChangeListener
            ConfigStore.update(requireContext()) { it.copy(autoSwitchProxy = isChecked) }
        }

        binding.btnSaveProxies.setOnClickListener {
            val wifiProxy = binding.editWifiProxy.text?.toString()?.trim().orEmpty()
            val mobileProxy = binding.editMobileProxy.text?.toString()?.trim().orEmpty()
            ConfigStore.update(requireContext()) {
                it.copy(wifiProxyName = wifiProxy, mobileProxyName = mobileProxy)
            }
            Toast.makeText(requireContext(), "Имена прокси сохранены и отправлены в AdGuard", Toast.LENGTH_SHORT).show()
        }

        binding.switchRedirectAdGuardUi.setOnCheckedChangeListener { _, isChecked ->
            if (suppressListeners) return@setOnCheckedChangeListener
            ConfigStore.update(requireContext()) { it.copy(redirectAdGuardProxyAppsScreen = isChecked) }
        }

        binding.radioSystemUid.setOnCheckedChangeListener { _, checkedId ->
            if (suppressListeners) return@setOnCheckedChangeListener
            val policy = when (checkedId) {
                R.id.rbSysAlwaysBypass -> SystemUidPolicy.ALWAYS_BYPASS
                R.id.rbSysAdGuardDefault -> SystemUidPolicy.ADGUARD_DEFAULT
                else -> SystemUidPolicy.BYPASS_ON_WIFI
            }
            ConfigStore.update(requireContext()) { it.copy(systemUidPolicy = policy) }
        }

        binding.btnPingHook.setOnClickListener {
            binding.hookDiagText.text = "Отправлен запрос в процесс AdGuard…"
            ConfigStore.pushToAdGuard(requireContext())
            ConfigStore.sendPingToAdGuard(requireContext())
        }

        binding.btnCopyTasker.setOnClickListener {
            val cm = requireContext().getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("Tasker Intent", taskerCheatSheet))
            Toast.makeText(requireContext(), R.string.toast_copied, Toast.LENGTH_SHORT).show()
        }

        binding.btnExport.setOnClickListener {
            exportLauncher.launch("adguard-split-proxy-backup.json")
        }

        binding.btnImport.setOnClickListener {
            importLauncher.launch(arrayOf("application/json", "text/plain", "*/*"))
        }
    }

    override fun onStart() {
        super.onStart()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent?) {
                if (intent?.action != Constants.ACTION_PONG || _binding == null) return
                val net = intent.getStringExtra(Constants.EXTRA_CURRENT_NETWORK) ?: "?"
                val eff = intent.getStringExtra(Constants.EXTRA_EFFECTIVE_MODE) ?: "?"
                val patched = intent.getIntExtra(Constants.EXTRA_PATCHED_COUNT, 0)
                val lastProxy = intent.getStringExtra(Constants.EXTRA_LAST_PROXY_SWITCH).orEmpty()
                val proxyInfo = if (lastProxy.isNotBlank()) "\nПоследний прокси: $lastProxy" else ""
                binding.hookDiagText.text =
                    "Связь с AdGuard установлена!\n" +
                        "Обнаруженная сеть: $net • Активный профиль: $eff\n" +
                        "Пропатчено PermissionsChecker: $patched$proxyInfo"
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

    private fun bindConfig(cfg: SplitConfig) {
        suppressListeners = true
        try {
            binding.switchEnabled.isChecked = cfg.enabled
            val modeBtn = when (cfg.modeOverride) {
                ModeOverride.WIFI -> R.id.btnModeWifi
                ModeOverride.MOBILE -> R.id.btnModeMobile
                ModeOverride.AUTO -> R.id.btnModeAuto
            }
            binding.modeToggleGroup.check(modeBtn)
            binding.switchQuarantine.isChecked = cfg.quarantineNewApps
            binding.switchAutoProxy.isChecked = cfg.autoSwitchProxy
            binding.editWifiProxy.setText(cfg.wifiProxyName)
            binding.editMobileProxy.setText(cfg.mobileProxyName)
            binding.switchRedirectAdGuardUi.isChecked = cfg.redirectAdGuardProxyAppsScreen

            val sysRadio = when (cfg.systemUidPolicy) {
                SystemUidPolicy.ALWAYS_BYPASS -> R.id.rbSysAlwaysBypass
                SystemUidPolicy.ADGUARD_DEFAULT -> R.id.rbSysAdGuardDefault
                SystemUidPolicy.BYPASS_ON_WIFI -> R.id.rbSysBypassWifi
            }
            binding.radioSystemUid.check(sysRadio)
        } finally {
            suppressListeners = false
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
