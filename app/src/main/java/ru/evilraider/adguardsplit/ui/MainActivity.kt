package ru.evilraider.adguardsplit.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.widget.ImageViewCompat
import androidx.fragment.app.Fragment
import ru.evilraider.adguardsplit.Constants
import ru.evilraider.adguardsplit.R
import ru.evilraider.adguardsplit.data.ConfigStore
import ru.evilraider.adguardsplit.databinding.ActivityMainBinding

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var selectedTab: String = TAB_APPS

    private val notifPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ -> }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val isNight = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        WindowCompat.getInsetsController(window, window.decorView).isAppearanceLightStatusBars = !isNight

        ViewCompat.setOnApplyWindowInsetsListener(binding.rootContainer) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            binding.fragmentContainer.setPadding(bars.left, bars.top, bars.right, 0)
            binding.compactBottomBar.setPadding(bars.left, 0, bars.right, bars.bottom)
            insets
        }

        requestNotificationPermissionIfNeeded()
        ConfigStore.pushToAdGuard(this)

        binding.tabApps.setOnClickListener {
            selectTab(TAB_APPS)
        }
        binding.tabSettings.setOnClickListener {
            selectTab(TAB_SETTINGS)
        }

        if (savedInstanceState == null) {
            val targetPkg = intent?.getStringExtra(Constants.EXTRA_PACKAGE_NAME)
            val appsFrag = AppsFragment().apply {
                if (!targetPkg.isNullOrBlank()) {
                    arguments = Bundle().apply {
                        putString(Constants.EXTRA_PACKAGE_NAME, targetPkg)
                    }
                }
            }
            supportFragmentManager.beginTransaction()
                .replace(R.id.fragmentContainer, appsFrag, TAB_APPS)
                .commit()
            selectedTab = TAB_APPS
        } else {
            selectedTab = savedInstanceState.getString(STATE_TAB, TAB_APPS)
        }
        updateTabVisuals()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_TAB, selectedTab)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val pkg = intent.getStringExtra(Constants.EXTRA_PACKAGE_NAME)
        if (!pkg.isNullOrBlank()) {
            selectTab(TAB_APPS)
            val frag = supportFragmentManager.findFragmentByTag(TAB_APPS) as? AppsFragment
            frag?.applySearchFilter(pkg)
        }
    }

    private fun selectTab(tag: String) {
        selectedTab = tag
        updateTabVisuals()
        val fragment: Fragment = when (tag) {
            TAB_SETTINGS -> SettingsFragment()
            else -> AppsFragment()
        }
        showFragment(fragment, tag)
    }

    private fun updateTabVisuals() {
        val activeColor = ContextCompat.getColor(this, R.color.seed_primary)
        val inactiveColor = ContextCompat.getColor(this, R.color.pill_inactive_text)

        val appsSelected = selectedTab == TAB_APPS
        val appsColor = if (appsSelected) activeColor else inactiveColor
        val settingsColor = if (!appsSelected) activeColor else inactiveColor

        ImageViewCompat.setImageTintList(binding.tabAppsIcon, ColorStateList.valueOf(appsColor))
        binding.tabAppsLabel.setTextColor(appsColor)
        binding.tabApps.alpha = if (appsSelected) 1.0f else 0.72f

        ImageViewCompat.setImageTintList(binding.tabSettingsIcon, ColorStateList.valueOf(settingsColor))
        binding.tabSettingsLabel.setTextColor(settingsColor)
        binding.tabSettings.alpha = if (!appsSelected) 1.0f else 0.72f
    }

    private fun showFragment(fragment: Fragment, tag: String) {
        val current = supportFragmentManager.findFragmentByTag(tag)
        if (current != null && current.isVisible) return
        supportFragmentManager.beginTransaction()
            .replace(R.id.fragmentContainer, fragment, tag)
            .commit()
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    companion object {
        private const val TAB_APPS = "apps"
        private const val TAB_SETTINGS = "settings"
        private const val STATE_TAB = "selected_tab"
    }
}
