package ru.evilraider.adguardsplit.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.fragment.app.Fragment
import ru.evilraider.adguardsplit.BuildConfig
import ru.evilraider.adguardsplit.Constants
import ru.evilraider.adguardsplit.R
import ru.evilraider.adguardsplit.data.ConfigStore
import ru.evilraider.adguardsplit.databinding.ActivityMainBinding

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding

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

        ViewCompat.setOnApplyWindowInsetsListener(binding.toolbar) { v, insets ->
            val top = insets.getInsets(WindowInsetsCompat.Type.statusBars()).top
            v.setPadding(v.paddingLeft, top, v.paddingRight, v.paddingBottom)
            insets
        }

        binding.toolbar.subtitle = "v${BuildConfig.VERSION_NAME}"

        requestNotificationPermissionIfNeeded()
        ConfigStore.pushToAdGuard(this)

        binding.bottomNav.setOnItemSelectedListener { item ->
            when (item.itemId) {
                R.id.nav_apps -> {
                    showFragment(AppsFragment(), tag = "apps")
                    true
                }
                R.id.nav_settings -> {
                    showFragment(SettingsFragment(), tag = "settings")
                    true
                }
                else -> false
            }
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
                .replace(R.id.fragmentContainer, appsFrag, "apps")
                .commit()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val pkg = intent.getStringExtra(Constants.EXTRA_PACKAGE_NAME)
        if (!pkg.isNullOrBlank()) {
            binding.bottomNav.selectedItemId = R.id.nav_apps
            val frag = supportFragmentManager.findFragmentByTag("apps") as? AppsFragment
            frag?.applySearchFilter(pkg)
        }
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
}
