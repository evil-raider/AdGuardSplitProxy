package ru.evilraider.adguardsplit.ui

import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.FileProvider
import androidx.fragment.app.Fragment
import ru.evilraider.adguardsplit.BuildConfig
import ru.evilraider.adguardsplit.Constants
import ru.evilraider.adguardsplit.R
import ru.evilraider.adguardsplit.data.ConfigStore
import ru.evilraider.adguardsplit.data.ModeOverride
import ru.evilraider.adguardsplit.data.SplitConfig
import ru.evilraider.adguardsplit.data.TunBypassMode
import ru.evilraider.adguardsplit.databinding.FragmentSettingsBinding
import ru.evilraider.adguardsplit.util.DebugLogWriter
import ru.evilraider.adguardsplit.util.LogExporter
import ru.evilraider.adguardsplit.util.NewAppNotifier
import kotlin.concurrent.thread

class SettingsFragment : Fragment() {

    private var _binding: FragmentSettingsBinding? = null
    private val binding get() = _binding!!

    private var pongReceiver: BroadcastReceiver? = null
    private var suppressListeners = false
    private val mainHandler = Handler(Looper.getMainLooper())
    private var pingTimeoutRunnable: Runnable? = null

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
            val imported = SplitConfig.fromJsonStrict(raw)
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

        binding.versionFooterText.text = "AdGuard Split Proxy v${BuildConfig.VERSION_NAME}"

        val taskerCheatSheet = """
            Action:  ${Constants.ACTION_SET_MODE}
            Package: ${Constants.MODULE_PACKAGE}
            Target:  Broadcast Receiver
            Extra 1: mode:auto   (или wifi_all_vpn / mobile_all_direct / off)
            Extra 2: proxy:FlClash-WiFi   (опционально)
        """.trimIndent()
        binding.taskerInfoText.text = taskerCheatSheet

        bindConfig(ConfigStore.load(requireContext()))
        updateDebugLogInfo()

        binding.switchEnabled.setOnCheckedChangeListener { _, isChecked ->
            if (suppressListeners) return@setOnCheckedChangeListener
            ConfigStore.update(requireContext()) { it.copy(enabled = isChecked) }
        }

        binding.switchAdGuardProxy.setOnCheckedChangeListener { _, isChecked ->
            if (suppressListeners) return@setOnCheckedChangeListener
            binding.adGuardProxyStateText.text =
                if (isChecked) "Включаю прокси в AdGuard…" else "Выключаю прокси в AdGuard…"
            ConfigStore.sendAdGuardProxyStateToAdGuard(requireContext(), isChecked)
        }

        binding.modeToggleGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (suppressListeners || !isChecked) return@addOnButtonCheckedListener
            val nextMode = when (checkedId) {
                R.id.btnModeWifi -> ModeOverride.WIFI_ALL_VPN
                R.id.btnModeMobile -> ModeOverride.MOBILE_ALL_DIRECT
                else -> ModeOverride.AUTO
            }
            ConfigStore.update(requireContext()) { it.copy(modeOverride = nextMode) }
            updateModeDescription(nextMode)
        }

        binding.switchQuarantine.setOnCheckedChangeListener { _, isChecked ->
            if (suppressListeners) return@setOnCheckedChangeListener
            ConfigStore.update(requireContext()) { it.copy(quarantineNewApps = isChecked) }
        }

        binding.btnTestNotification.setOnClickListener {
            NewAppNotifier.showNewAppNotification(
                requireContext(),
                packageName = Constants.TEST_PACKAGE_NAME,
                customLabel = "Тестовое приложение"
            )
        }

        binding.switchAutoProxy.setOnCheckedChangeListener { _, isChecked ->
            if (suppressListeners) return@setOnCheckedChangeListener
            val wifiProxy = binding.editWifiProxy.text?.toString()?.trim().orEmpty()
            val mobileProxy = binding.editMobileProxy.text?.toString()?.trim().orEmpty()
            ConfigStore.update(requireContext()) {
                it.copy(
                    autoSwitchProxy = isChecked,
                    wifiProxyName = wifiProxy,
                    mobileProxyName = mobileProxy
                )
            }
        }

        binding.editWifiProxy.setOnItemClickListener { _, _, _, _ ->
            saveProxyInputsIfChanged(showToast = false)
        }
        binding.editMobileProxy.setOnItemClickListener { _, _, _, _ ->
            saveProxyInputsIfChanged(showToast = false)
        }

        binding.btnSaveProxies.setOnClickListener {
            saveProxyInputsIfChanged(showToast = true, forcePush = true)
        }

        binding.switchDebugLogging.setOnCheckedChangeListener { _, isChecked ->
            if (suppressListeners) return@setOnCheckedChangeListener
            ConfigStore.update(requireContext()) { it.copy(debugLogging = isChecked) }
            updateDebugLogInfo()
        }

        binding.btnShareAllLogs.setOnClickListener {
            shareLogs(LogExporter.ExportMode.ALL)
        }

        binding.btnShareLog.setOnClickListener {
            shareLogs(LogExporter.ExportMode.SPLIT)
        }

        binding.btnShareMihomoLog.setOnClickListener {
            shareLogs(LogExporter.ExportMode.MIHOMO)
        }

        binding.btnClearLogs.setOnClickListener {
            DebugLogWriter.clearAll(requireContext())
            updateDebugLogInfo()
            Toast.makeText(requireContext(), "Логи очищены", Toast.LENGTH_SHORT).show()
        }

        binding.switchRedirectAdGuardUi.setOnCheckedChangeListener { _, isChecked ->
            if (suppressListeners) return@setOnCheckedChangeListener
            ConfigStore.update(requireContext()) { it.copy(redirectAdGuardProxyAppsScreen = isChecked) }
        }

        binding.switchFlClashWatchdog.setOnCheckedChangeListener { _, isChecked ->
            if (suppressListeners) return@setOnCheckedChangeListener
            ConfigStore.update(requireContext()) { it.copy(flClashWatchdog = isChecked) }
        }

        binding.tunBypassToggleGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (suppressListeners || !isChecked) return@addOnButtonCheckedListener
            val nextBypass = when (checkedId) {
                R.id.btnTunBypassOff -> TunBypassMode.OFF
                R.id.btnTunBypassAllSystem -> TunBypassMode.ALL_SYSTEM
                else -> TunBypassMode.TELEPHONY
            }
            ConfigStore.update(requireContext()) { it.copy(tunBypassMode = nextBypass) }
            updateTunBypassDescription(nextBypass)
        }

        binding.btnPingHook.setOnClickListener {
            binding.hookDiagText.text = "Отправлен запрос в процесс AdGuard…"
            schedulePingTimeout()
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
                cancelPingTimeout()

                val net = intent.getStringExtra(Constants.EXTRA_CURRENT_NETWORK) ?: "?"
                val eff = intent.getStringExtra(Constants.EXTRA_EFFECTIVE_MODE) ?: "?"
                val patched = intent.getIntExtra(Constants.EXTRA_PATCHED_COUNT, 0)
                val lastProxy = intent.getStringExtra(Constants.EXTRA_LAST_PROXY_SWITCH).orEmpty()
                val lastProxyErr = intent.getStringExtra(Constants.EXTRA_LAST_PROXY_ERROR).orEmpty()
                val proxyNames = intent.getStringArrayListExtra(Constants.EXTRA_ADGUARD_PROXY_NAMES)
                val proxyState = intent.getIntExtra(Constants.EXTRA_ADGUARD_PROXY_ENABLED, -1)
                val bypassedCount =
                    intent.getStringArrayListExtra(Constants.EXTRA_ADGUARD_BYPASSED_PACKAGES)?.size ?: 0

                if (!proxyNames.isNullOrEmpty()) {
                    val adapterWifi = ArrayAdapter(
                        requireContext(),
                        android.R.layout.simple_dropdown_item_1line,
                        proxyNames
                    )
                    val adapterMobile = ArrayAdapter(
                        requireContext(),
                        android.R.layout.simple_dropdown_item_1line,
                        proxyNames
                    )
                    binding.editWifiProxy.setAdapter(adapterWifi)
                    binding.editMobileProxy.setAdapter(adapterMobile)
                }

                val proxyStateLabel = when (proxyState) {
                    1 -> "ВКЛ"
                    0 -> "ВЫКЛ"
                    else -> "неизвестно"
                }
                if (proxyState == 0 || proxyState == 1) {
                    suppressListeners = true
                    try {
                        binding.switchAdGuardProxy.isChecked = proxyState == 1
                    } finally {
                        suppressListeners = false
                    }
                    binding.adGuardProxyStateText.text =
                        "Сейчас в AdGuard: $proxyStateLabel. Дублирует тумблер «Прокси» внутри AdGuard (если выключить — всё идёт напрямую)."
                    binding.adGuardProxyOffHint.visibility =
                        if (proxyState == 0) View.VISIBLE else View.GONE
                }

                val proxyInfo = if (lastProxy.isNotBlank()) "\nПоследний прокси: $lastProxy" else ""
                val errInfo = if (lastProxyErr.isNotBlank()) "\n⚠ Ошибка прокси: $lastProxyErr" else ""
                binding.hookDiagText.text =
                    "Связь с AdGuard установлена!\n" +
                        "Сеть: $net • Правило: $eff\n" +
                        "Прокси в AdGuard: $proxyStateLabel • Пропатчено: $patched • Исключено в TUN: $bypassedCount$proxyInfo$errInfo"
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
        updateDebugLogInfo()
        ConfigStore.sendPingToAdGuard(requireContext())
    }

    override fun onPause() {
        super.onPause()
        saveProxyInputsIfChanged(showToast = false)
    }

    override fun onStop() {
        super.onStop()
        cancelPingTimeout()
        pongReceiver?.let {
            try {
                requireContext().unregisterReceiver(it)
            } catch (_: Throwable) {
            }
        }
        pongReceiver = null
    }

    private fun saveProxyInputsIfChanged(showToast: Boolean, forcePush: Boolean = false) {
        val ctx = context ?: return
        val wifiProxy = binding.editWifiProxy.text?.toString()?.trim().orEmpty()
        val mobileProxy = binding.editMobileProxy.text?.toString()?.trim().orEmpty()
        val current = ConfigStore.load(ctx)
        if (forcePush || wifiProxy != current.wifiProxyName || mobileProxy != current.mobileProxyName) {
            ConfigStore.update(ctx) {
                it.copy(wifiProxyName = wifiProxy, mobileProxyName = mobileProxy)
            }
            if (showToast) {
                Toast.makeText(ctx, "Имена прокси сохранены и отправлены в AdGuard", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun schedulePingTimeout() {
        cancelPingTimeout()
        val r = Runnable {
            if (_binding == null) return@Runnable
            binding.hookDiagText.text =
                "Нет ответа от AdGuard — проверьте, что AdGuard запущен и модуль включён в LSPosed."
        }
        pingTimeoutRunnable = r
        mainHandler.postDelayed(r, 2000L)
    }

    private fun cancelPingTimeout() {
        pingTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        pingTimeoutRunnable = null
    }

    private fun shareLogs(mode: LogExporter.ExportMode) {
        val ctx = context ?: return
        val appCtx = ctx.applicationContext
        setShareButtonsEnabled(false)
        Toast.makeText(ctx, "Сбор архива логов…", Toast.LENGTH_SHORT).show()
        thread(name = "ExportLogs-${mode.wireName}") {
            val result = LogExporter.export(appCtx, mode)
            mainHandler.post {
                val safeCtx = context ?: return@post
                setShareButtonsEnabled(true)
                val archive = result.archive
                if (archive == null) {
                    val reason = result.mihomoError?.let { " ($it)" }.orEmpty()
                    Toast.makeText(
                        safeCtx,
                        "Файлы логов пока пустые$reason",
                        Toast.LENGTH_LONG
                    ).show()
                    return@post
                }
                if (result.mihomoError != null && mode == LogExporter.ExportMode.ALL) {
                    Toast.makeText(
                        safeCtx,
                        "Логи mihomo не добавлены: ${result.mihomoError}",
                        Toast.LENGTH_LONG
                    ).show()
                }
                try {
                    val title = when (mode) {
                        LogExporter.ExportMode.ALL -> "Поделиться всеми логами"
                        LogExporter.ExportMode.SPLIT -> "Поделиться логами Split Proxy"
                        LogExporter.ExportMode.MIHOMO -> "Поделиться логами mihomo"
                    }
                    val chooser = LogExporter.buildShareIntent(safeCtx, archive, title)
                    startActivity(chooser)
                } catch (t: Throwable) {
                    Toast.makeText(
                        safeCtx,
                        "Ошибка отправки лога: ${t.message}",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
    }

    private fun setShareButtonsEnabled(enabled: Boolean) {
        val b = _binding ?: return
        b.btnShareAllLogs.isEnabled = enabled
        b.btnShareLog.isEnabled = enabled
        b.btnShareMihomoLog.isEnabled = enabled
    }

    private fun updateDebugLogInfo() {
        val ctx = context ?: return
        val path = DebugLogWriter.getDisplayPath(ctx)
        val (count, bytes) = DebugLogWriter.getStats(ctx)
        val kb = (bytes + 1023L) / 1024L
        binding.debugLogInfoText.text =
            "Папка Split: $path\n" +
                "Файлов Split: $count (${kb} КБ). Хранение 7 дней; для выгрузки mihomo нужен разовый root-доступ в KernelSU."
    }

    private fun updateModeDescription(mode: ModeOverride) {
        binding.modeDescText.text = when (mode) {
            ModeOverride.AUTO ->
                "По спискам: на Wi-Fi — белый список (только отмеченные через VPN), на мобильной — чёрный (всё через VPN, кроме исключений)."
            ModeOverride.WIFI_ALL_VPN ->
                "Весь Wi-Fi идёт через VPN. На мобильной сети продолжает работать обычный чёрный список."
            ModeOverride.MOBILE_ALL_DIRECT ->
                "Вся мобильная сеть идёт напрямую без VPN. На Wi-Fi продолжает работать обычный белый список."
        }
    }

    private fun updateTunBypassDescription(mode: TunBypassMode) {
        binding.tunBypassDescText.text = when (mode) {
            TunBypassMode.OFF ->
                "Отключено: хук не меняет TUN AdGuard, root-скрипт снимает правила pref 12500."
            TunBypassMode.TELEPHONY ->
                "Пакеты телефонии/IMS/IWLAN исключаются из tun0 (после перезапуска VPN AdGuard). Root-скрипт напрямую читает этот режим и пускает мимо tun0 только IKE/ESP (UDP 500/4500, ESP) от UID 0–999."
            TunBypassMode.ALL_SYSTEM ->
                "Пакеты телефонии/IMS/IWLAN исключаются из tun0 (после перезапуска VPN AdGuard). Root-скрипт напрямую читает этот режим и пускает мимо tun0 весь трафик UID 0–999 без фильтра по портам (работает даже без ipproto/dport)."
        }
    }

    private fun bindConfig(cfg: SplitConfig) {
        suppressListeners = true
        try {
            binding.switchEnabled.isChecked = cfg.enabled
            val modeBtn = when (cfg.modeOverride) {
                ModeOverride.WIFI_ALL_VPN -> R.id.btnModeWifi
                ModeOverride.MOBILE_ALL_DIRECT -> R.id.btnModeMobile
                ModeOverride.AUTO -> R.id.btnModeAuto
            }
            binding.modeToggleGroup.check(modeBtn)
            updateModeDescription(cfg.modeOverride)
            binding.switchQuarantine.isChecked = cfg.quarantineNewApps
            binding.switchAutoProxy.isChecked = cfg.autoSwitchProxy
            binding.editWifiProxy.setText(cfg.wifiProxyName, false)
            binding.editMobileProxy.setText(cfg.mobileProxyName, false)
            binding.switchDebugLogging.isChecked = cfg.debugLogging
            binding.switchRedirectAdGuardUi.isChecked = cfg.redirectAdGuardProxyAppsScreen
            binding.switchFlClashWatchdog.isChecked = cfg.flClashWatchdog
            val bypassBtn = when (cfg.tunBypassMode) {
                TunBypassMode.OFF -> R.id.btnTunBypassOff
                TunBypassMode.ALL_SYSTEM -> R.id.btnTunBypassAllSystem
                TunBypassMode.TELEPHONY -> R.id.btnTunBypassTelephony
            }
            binding.tunBypassToggleGroup.check(bypassBtn)
            updateTunBypassDescription(cfg.tunBypassMode)
        } finally {
            suppressListeners = false
        }
    }

    override fun onDestroyView() {
        cancelPingTimeout()
        super.onDestroyView()
        _binding = null
    }
}
