package io.rustray.app

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.TypedValue
import android.view.Menu
import android.view.View
import android.view.ViewGroup
import android.widget.CompoundButton
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import android.app.DatePickerDialog
import android.net.Uri
import android.provider.OpenableColumns
import android.text.method.LinkMovementMethod
import android.widget.CheckBox
import android.widget.FrameLayout
import android.widget.ImageView
import android.view.Gravity
import android.widget.LinearLayout
import androidx.core.content.FileProvider
import androidx.core.text.HtmlCompat
import com.google.android.material.textfield.TextInputEditText
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.PopupMenu
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.bottomnavigation.BottomNavigationView

class MainActivity : AppCompatActivity() {
    private lateinit var store: ProfileStore
    private lateinit var groupStore: ProfileGroupStore
    private lateinit var adapter: ProfileAdapter

    private lateinit var toolbar: MaterialToolbar
    private lateinit var bottomNavigation: BottomNavigationView
    private lateinit var pageHome: View
    private lateinit var pageServers: View
    private lateinit var pageUsage: View
    private lateinit var pageLogs: View
    private lateinit var pageMore: View
    private lateinit var tvLogs: TextView
    private lateinit var logsEmptyState: LinearLayout
    private lateinit var tvProfileCount: TextView
    private lateinit var groupsContainer: LinearLayout
    private lateinit var btnAddGroup: MaterialButton
    private lateinit var statusDot: View
    private lateinit var tvStatus: TextView
    private lateinit var tvDuration: TextView
    private lateinit var tvError: TextView
    private lateinit var tvUpRate: TextView
    private lateinit var tvUpTotal: TextView
    private lateinit var tvDownRate: TextView
    private lateinit var tvDownTotal: TextView
    private lateinit var tvConnections: TextView
    private lateinit var btnConnect: MaterialButton
    private lateinit var recycler: RecyclerView
    private lateinit var emptyState: View
    private lateinit var tvEmptyTitle: TextView
    private lateinit var tvEmptySubtitle: TextView
    private lateinit var tvEmptyFiltered: TextView

    private enum class ProfileSort { RECENTLY_ADDED, NAME_ASC, NAME_DESC, PROTOCOL, PING }
    private enum class ProfileStatus { ALL, EXPIRED, LOCKED }

    private var selected: Profile? = null
    private var activeGroupId: String = ProfileGroupStore.DEFAULT_ID
    private var cachedProfiles: List<Profile> = emptyList()
    private var profileSort = ProfileSort.RECENTLY_ADDED
    private var gridView = false
    private var protocolFilter: Protocol? = null
    private var profileStatus = ProfileStatus.ALL
    private var toolbarIconColor = Color.WHITE
    private var pendingStartId: String? = null
    private var notificationAsked = false
    private var clipboardFirstTap = true
    private var pendingPingStart: (() -> Unit)? = null

    private var lastUpTotal = -1L
    private var lastDownTotal = -1L
    private var lastSampleAt = 0L
    private var lastPhase = VpnPhase.STOPPED
    private var appliedAccentIndex = -2
    private var appliedAccentEnabled = false

    private val handler = Handler(Looper.getMainLooper())
    private val ticker = object : Runnable {
        override fun run() {
            refreshUi()
            syncPingResults()
            handler.postDelayed(this, 1000)
        }
    }

    private val consentLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val id = pendingStartId
        if (result.resultCode == RESULT_OK && id != null) {
            requestNotificationThenStart(id)
        } else {
            pendingStartId = null
            toast("VPN permission was not granted")
        }
    }

    private val scannerLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            val text = result.data?.getStringExtra(ScannerActivity.EXTRA_SCAN_RESULT).orEmpty()
            val link = extractShareLink(text)
            if (link == null) toast(getString(R.string.toast_qr_no_link)) else importLink(link)
        }
    }

    private val openRrLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) importRrFromUri(uri)
    }

    private val notificationLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) {
        startPendingVpn()
    }

    private val pingNotificationLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) {
        val action = pendingPingStart
        pendingPingStart = null
        action?.invoke()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        AppearancePrefs.applyMode(this)
        appliedAccentIndex = AppearancePrefs.storedAccentIndex(this)
        appliedAccentEnabled = AppearancePrefs.accentEnabled(this)
        val savedLang = SettingsStore(this).load().language.tag
        if (AppCompatDelegate.getApplicationLocales().isEmpty) {
            AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags(savedLang))
        }
        super.onCreate(savedInstanceState)
        profileSort = runCatching {
            ProfileSort.valueOf(
                getPreferences(MODE_PRIVATE).getString(KEY_PROFILE_SORT, ProfileSort.RECENTLY_ADDED.name)
                    ?: ProfileSort.RECENTLY_ADDED.name,
            )
        }.getOrDefault(ProfileSort.RECENTLY_ADDED)
        gridView = getPreferences(MODE_PRIVATE).getBoolean(KEY_GRID_VIEW, false)
        clipboardFirstTap = savedInstanceState == null
        getSharedPreferences(PREFS_CLIPBOARD_IMPORT, MODE_PRIVATE).edit()
            .remove("last_imported_clipboard_hash")
            .apply()
        pendingStartId = savedInstanceState?.getString(STATE_PENDING_START_ID)
        VpnState.init(this)
        EventLog.init(this)
        EventLog.removeTag("PING")
        writeStartupInfoOnce()
        VpnState.syncFromDisk(this)
        setContentView(R.layout.activity_main)
        AppearanceStyler.apply(findViewById(android.R.id.content), this)
        store = ProfileStore(this)
        groupStore = ProfileGroupStore(this)
        activeGroupId = groupStore.selectedId()

        bindViews()
        applyInsets()

        adapter = ProfileAdapter(
            onSelect = { profile -> selectProfile(profile) },
            onEdit = { profile -> openEditor(profile) },
            onShare = { profile -> showExportRrDialog(profile) },
            onDelete = { profile -> confirmDelete(profile) },
        )
        recycler.layoutManager = if (gridView) {
            androidx.recyclerview.widget.GridLayoutManager(this, 2)
        } else {
            LinearLayoutManager(this)
        }
        recycler.adapter = adapter
        btnAddGroup.setOnClickListener { showAddGroupDialog() }

        setupUsagePage()
        setupLogsPage()
        setupMorePage()
        toolbar.inflateMenu(R.menu.main)
        setupBottomNavigation()
        applyMainAppearance()
        AppearancePrefs.applySystemBars(this)
        toolbar.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.action_add_profile -> { showAddProfileMenu(); true }
                R.id.action_import_file -> { openRrLauncher.launch(arrayOf("*/*")); true }
                R.id.action_import_qr -> { launchScanner(); true }
                R.id.action_clipboard_import -> { handleClipboardImportClick(); true }
                R.id.action_more -> { showMainOverflow(); true }
                R.id.action_logs_copy -> {
                    val logs = buildLogsText()
                    if (logs.isBlank()) {
                        toast(getString(R.string.no_logs_to_copy))
                    } else {
                        getSystemService(ClipboardManager::class.java)?.setPrimaryClip(
                            ClipData.newPlainText("RustRay logs", logs),
                        )
                        toast(getString(R.string.logs_copied))
                    }
                    true
                }
                R.id.action_logs_clear -> {
                    EventLog.clear()
                    refreshLogsDisplay()
                    toast(getString(R.string.logs_cleared))
                    true
                }
                else -> false
            }
        }
        btnConnect.setOnClickListener { onConnectClicked() }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_PENDING_START_ID, pendingStartId)
    }

    private fun bindViews() {
        toolbar = findViewById(R.id.toolbar)
        bottomNavigation = findViewById(R.id.bottomNavigation)
        pageHome = findViewById(R.id.pageHome)
        pageServers = findViewById(R.id.pageServers)
        pageUsage = findViewById(R.id.pageUsage)
        pageLogs = findViewById(R.id.pageLogs)
        pageMore = findViewById(R.id.pageMore)
        tvProfileCount = findViewById(R.id.tvProfileCount)
        groupsContainer = findViewById(R.id.groupsContainer)
        btnAddGroup = findViewById(R.id.btnAddGroup)
        statusDot = findViewById(R.id.statusDot)
        tvStatus = findViewById(R.id.tvStatus)
        tvDuration = findViewById(R.id.tvDuration)
        tvError = findViewById(R.id.tvError)
        tvUpRate = findViewById(R.id.tvUpRate)
        tvUpTotal = findViewById(R.id.tvUpTotal)
        tvDownRate = findViewById(R.id.tvDownRate)
        tvDownTotal = findViewById(R.id.tvDownTotal)
        tvConnections = findViewById(R.id.tvConnections)
        btnConnect = findViewById(R.id.btnConnect)
        recycler = findViewById(R.id.recyclerProfiles)
        emptyState = findViewById(R.id.emptyState)
        tvEmptyTitle = findViewById(R.id.tvEmptyTitle)
        tvEmptySubtitle = findViewById(R.id.tvEmptySubtitle)
        tvEmptyFiltered = findViewById(R.id.tvEmptyFiltered)
    }

    private fun applyMainAppearance() {
        val accent = AppearancePrefs.accentColor(this)
        val hasAccent = AppearancePrefs.hasActiveAccent(this)
        val appBar = findViewById<com.google.android.material.appbar.AppBarLayout>(R.id.appbar)
        val headerBackground = com.google.android.material.color.MaterialColors.getColor(
            this,
            android.R.attr.colorBackground,
            ContextCompat.getColor(this, R.color.bg),
        )

        val headerMiddle = blendWithBackground(accent, headerBackground, 0.58f)
        appBar.setBackgroundColor(Color.TRANSPARENT)
        appBar.background = if (hasAccent) {
            GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(accent, headerMiddle, headerBackground),
            )
        } else {
            android.graphics.drawable.ColorDrawable(headerBackground)
        }
        toolbar.setBackgroundColor(Color.TRANSPARENT)

        val statusBarBackground = if (hasAccent) accent else headerBackground
        window.statusBarColor = statusBarBackground
        androidx.core.view.WindowCompat.getInsetsController(window, window.decorView)
            .isAppearanceLightStatusBars =
            AppearancePrefs.contrastForeground(statusBarBackground) == Color.BLACK

        toolbarIconColor = if (hasAccent) {
            AppearancePrefs.contrastForeground(headerMiddle)
        } else {
            ContextCompat.getColor(this, R.color.text)
        }
        toolbar.navigationIcon?.mutate()?.setTint(toolbarIconColor)
        findViewById<View>(R.id.cardStatus).elevation = 8f * resources.displayMetrics.density
        val readableAccent = AppearancePrefs.accessibleAccent(this, statusCardColor())
        tvUpRate.setTextColor(readableAccent)
        tvDownRate.setTextColor(readableAccent)
        for (index in 0 until toolbar.menu.size()) {
            toolbar.menu.getItem(index).icon?.mutate()?.setTint(toolbarIconColor)
        }
        toolbar.overflowIcon?.mutate()?.setTint(toolbarIconColor)
        updateFilterIcon()
    }

    private fun statusCardColor(): Int {
        val card = findViewById<com.google.android.material.card.MaterialCardView>(R.id.cardStatus)
        return com.google.android.material.elevation.ElevationOverlayProvider(this)
            .compositeOverlayWithThemeSurfaceColorIfNeeded(card.cardElevation)
    }

    private fun blendWithBackground(color: Int, background: Int, fraction: Float): Int {
        val inverse = 1f - fraction
        return Color.rgb(
            (Color.red(color) * inverse + Color.red(background) * fraction).toInt(),
            (Color.green(color) * inverse + Color.green(background) * fraction).toInt(),
            (Color.blue(color) * inverse + Color.blue(background) * fraction).toInt(),
        )
    }

    private fun applyInsets() {
        val root = findViewById<View>(R.id.root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
            )
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
    }

    private fun setupBottomNavigation() {
        bottomNavigation.setOnItemSelectedListener { item ->
            showPage(item.itemId)
            true
        }
        bottomNavigation.selectedItemId = R.id.nav_connect
        showPage(R.id.nav_connect)
    }

    private fun showPage(pageId: Int) {
        pageHome.visibility = if (pageId == R.id.nav_connect) View.VISIBLE else View.GONE
        pageServers.visibility = if (pageId == R.id.nav_servers) View.VISIBLE else View.GONE
        pageLogs.visibility = if (pageId == R.id.nav_logs) View.VISIBLE else View.GONE
        pageUsage.visibility = if (pageId == R.id.nav_usage) View.VISIBLE else View.GONE
        pageMore.visibility = if (pageId == R.id.nav_more) View.VISIBLE else View.GONE
        if (pageId == R.id.nav_logs) refreshLogsDisplay()
        toolbar.title = when (pageId) {
            R.id.nav_connect -> getString(R.string.tab_home)
            R.id.nav_servers -> getString(R.string.tab_servers)
            R.id.nav_logs -> getString(R.string.logs)
            R.id.nav_usage -> getString(R.string.tab_routing)
            else -> getString(R.string.tab_more)
        }
        toolbar.menu.findItem(R.id.action_add_profile)?.isVisible = pageId == R.id.nav_servers
        toolbar.menu.findItem(R.id.action_import_file)?.isVisible = pageId == R.id.nav_servers
        toolbar.menu.findItem(R.id.action_import_qr)?.isVisible = pageId == R.id.nav_servers
        toolbar.menu.findItem(R.id.action_clipboard_import)?.isVisible = pageId == R.id.nav_servers
        toolbar.menu.findItem(R.id.action_more)?.isVisible = pageId == R.id.nav_servers
        toolbar.menu.findItem(R.id.action_logs_copy)?.isVisible = pageId == R.id.nav_logs
        toolbar.menu.findItem(R.id.action_logs_clear)?.isVisible = pageId == R.id.nav_logs
    }

    private fun setupUsagePage() {
        val content = findViewById<LinearLayout>(R.id.usageContent)
        content.gravity = Gravity.CENTER
        content.setPadding(dp(28), dp(36), dp(28), dp(36))

        val icon = ImageView(this).apply {
            setImageResource(R.drawable.ic_nav_speed)
            imageTintList = ColorStateList.valueOf(AppearancePrefs.accentColor(this@MainActivity))
        }
        content.addView(icon, LinearLayout.LayoutParams(dp(48), dp(48)))

        content.addView(TextView(this).apply {
            text = getString(R.string.usage_not_ready)
            textSize = 18f
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text))
            gravity = Gravity.CENTER
            setPadding(0, dp(18), 0, dp(8))
        }, LinearLayout.LayoutParams(-1, -2))

        content.addView(TextView(this).apply {
            text = getString(R.string.usage_not_ready_desc)
            textSize = 13f
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_dim))
            gravity = Gravity.CENTER
        }, LinearLayout.LayoutParams(-1, -2))
    }

    private fun setupLogsPage() {
        val content = findViewById<FrameLayout>(R.id.logsContent)
        val scroll = ScrollView(this).apply {
            setPadding(dp(12), dp(8), dp(12), dp(16))
            clipToPadding = false
        }
        tvLogs = TextView(this).apply {
            typeface = android.graphics.Typeface.MONOSPACE
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTextIsSelectable(true)
            setPadding(dp(8), dp(8), dp(8), dp(8))
            setTextColor(com.google.android.material.color.MaterialColors.getColor(
                this@MainActivity, com.google.android.material.R.attr.colorOnSurface,
                ContextCompat.getColor(this@MainActivity, R.color.text),
            ))
        }
        scroll.addView(tvLogs, ViewGroup.LayoutParams(-1, -2))
        content.addView(scroll, FrameLayout.LayoutParams(-1, -1))

        logsEmptyState = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(24), dp(24), dp(24), dp(24))
        }
        val emptyIcon = ImageView(this).apply {
            setImageResource(R.drawable.ic_delete_sweep_filled)
            imageTintList = ColorStateList.valueOf(
                com.google.android.material.color.MaterialColors.getColor(
                    this@MainActivity,
                    com.google.android.material.R.attr.colorOnSurfaceVariant,
                    ContextCompat.getColor(this@MainActivity, R.color.text_dim),
                ),
            )
            contentDescription = null
        }
        logsEmptyState.addView(emptyIcon, LinearLayout.LayoutParams(dp(112), dp(112)))
        logsEmptyState.addView(TextView(this).apply {
            text = getString(R.string.empty_logs)
            textSize = 16f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setTextColor(com.google.android.material.color.MaterialColors.getColor(
                this@MainActivity, com.google.android.material.R.attr.colorOnSurface,
                ContextCompat.getColor(this@MainActivity, R.color.text),
            ))
            gravity = Gravity.CENTER
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(2) })
        content.addView(logsEmptyState, FrameLayout.LayoutParams(-1, -1))
        refreshLogsDisplay()
    }

    private fun refreshLogsDisplay() {
        val logs = buildLogsText()
        val isEmpty = logs.isBlank()
        tvLogs.text = logs
        tvLogs.visibility = if (isEmpty) View.GONE else View.VISIBLE
        logsEmptyState.visibility = if (isEmpty) View.VISIBLE else View.GONE
    }

    private fun writeStartupInfoOnce() {
        synchronized(STARTUP_LOG_LOCK) {
            if (startupInfoWritten) return
            startupInfoWritten = true
        }
        val packageInfo = packageManager.getPackageInfo(packageName, 0)
        @Suppress("DEPRECATION")
        val legacyVersionCode = packageInfo.versionCode
        val versionCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            packageInfo.longVersionCode
        } else {
            legacyVersionCode.toLong()
        }
        EventLog.info("STARTUP", "RustRay v${packageInfo.versionName ?: "unknown"} ($versionCode)")
        EventLog.info("STARTUP", "Device: ${Build.MANUFACTURER} ${Build.MODEL}")
        EventLog.info(
            "STARTUP",
            "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}) · ${Build.SUPPORTED_ABIS.firstOrNull() ?: "unknown"}",
        )

        val connectivity = getSystemService(ConnectivityManager::class.java)
        val networks = if (connectivity == null) {
            emptyList()
        } else {
            connectivity.allNetworks.mapNotNull { network ->
                val capabilities = connectivity.getNetworkCapabilities(network) ?: return@mapNotNull null
                if (
                    !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) ||
                    capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                ) return@mapNotNull null
                val transport = when {
                    capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
                    capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "Mobile"
                    else -> return@mapNotNull null
                }
                val properties = connectivity.getLinkProperties(network) ?: return@mapNotNull null
                val interfaceName = properties.interfaceName?.takeIf { it.isNotBlank() }
                    ?: return@mapNotNull null
                Triple(network, transport, properties to interfaceName)
            }
        }
        val activeNetwork = connectivity?.activeNetwork
        val selectedNetwork = networks.firstOrNull { it.first == activeNetwork }
            ?: networks.firstOrNull { it.second == "Wi-Fi" }
            ?: networks.firstOrNull()
        if (selectedNetwork == null) {
            EventLog.info("STARTUP", "Network down")
            return
        }

        val properties = selectedNetwork.third.first
        val interfaceName = selectedNetwork.third.second
        EventLog.info("STARTUP", "Network up: $interfaceName (${selectedNetwork.second})")
        val ip = properties.linkAddresses.asSequence()
            .map { it.address }
            .firstOrNull { !it.isLoopbackAddress && !it.isLinkLocalAddress }
            ?.hostAddress?.substringBefore('%') ?: "unknown"
        val dns = properties.dnsServers.joinToString(", ") { it.hostAddress.substringBefore('%') }
            .ifBlank { "none" }
        EventLog.info("STARTUP", "IP: $ip · DNS: $dns")
    }

    private fun setupMorePage() {
        val content = findViewById<LinearLayout>(R.id.moreContent)
        content.setPadding(dp(16), dp(12), dp(16), dp(20))
        addMoreItem(content, R.drawable.ic_settings, R.string.settings, R.string.more_settings_desc) {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        addMoreItem(content, R.drawable.ic_nav_appearance, R.string.nav_appearance, R.string.more_appearance_desc) {
            startActivity(Intent(this, AppearanceActivity::class.java))
        }
        addMoreItem(content, R.drawable.ic_nav_split, R.string.nav_split_tunneling, R.string.more_split_desc) {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        addMoreItem(content, R.drawable.ic_nav_info, R.string.nav_about, R.string.more_about_desc) {
            showAboutDialog()
        }
        addMoreItem(content, R.drawable.ic_nav_share, R.string.nav_share, R.string.more_share_desc) {
            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, getString(R.string.share_text))
            }
            startActivity(Intent.createChooser(shareIntent, getString(R.string.nav_share)))
        }
    }

    private fun addMoreItem(
        container: LinearLayout,
        iconRes: Int,
        titleRes: Int,
        descriptionRes: Int,
        action: () -> Unit,
    ) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), 0, dp(14), 0)
            isClickable = true
            isFocusable = true
            val value = TypedValue()
            theme.resolveAttribute(android.R.attr.selectableItemBackground, value, true)
            background = ContextCompat.getDrawable(this@MainActivity, value.resourceId)
            setOnClickListener { action() }
        }
        val icon = ImageView(this).apply {
            setImageResource(iconRes)
            imageTintList = ColorStateList.valueOf(AppearancePrefs.accentColor(this@MainActivity))
        }
        row.addView(icon, LinearLayout.LayoutParams(dp(24), dp(24)))

        val labels = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), 0, 0, 0)
        }
        labels.addView(TextView(this).apply {
            text = getString(titleRes)
            textSize = 14f
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text))
        })
        labels.addView(TextView(this).apply {
            text = getString(descriptionRes)
            textSize = 11f
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_dim))
            setPadding(0, dp(3), 0, 0)
        })
        row.addView(labels, LinearLayout.LayoutParams(0, -2, 1f))
        container.addView(row, LinearLayout.LayoutParams(-1, dp(64)))
        val divider = View(this).apply {
            setBackgroundColor(
                com.google.android.material.color.MaterialColors.getColor(
                    this@MainActivity,
                    com.google.android.material.R.attr.colorOutline,
                    ContextCompat.getColor(this@MainActivity, R.color.text_dim),
                ),
            )
        }
        container.addView(divider, LinearLayout.LayoutParams(-1, dp(1)))
    }

    private fun renderGroups() {
        groupsContainer.removeAllViews()
        val groups = groupStore.load()
        if (groups.none { it.id == activeGroupId }) {
            activeGroupId = ProfileGroupStore.DEFAULT_ID
            groupStore.select(activeGroupId)
        }
        groups.forEach { group ->
            val active = group.id == activeGroupId
            val button = MaterialButton(this).apply {
                text = group.name
                isAllCaps = false
                textSize = 11f
                isSingleLine = true
                ellipsize = android.text.TextUtils.TruncateAt.END
                maxWidth = minOf(dp(180), (resources.displayMetrics.widthPixels * 0.45f).toInt())
                minWidth = 0
                minHeight = 0
                minimumWidth = 0
                minimumHeight = 0
                insetTop = 0
                insetBottom = 0
                cornerRadius = dp(15)
                val hasClose = active && group.id != ProfileGroupStore.DEFAULT_ID
                setPadding(dp(12), 0, if (hasClose) dp(8) else dp(12), 0)
                if (hasClose) {
                    setIconResource(android.R.drawable.ic_menu_close_clear_cancel)
                    iconGravity = MaterialButton.ICON_GRAVITY_TEXT_END
                    iconSize = dp(12)
                    iconPadding = dp(4)
                }
                backgroundTintList = ColorStateList.valueOf(
                    if (active) AppearancePrefs.accentColor(this@MainActivity)
                    else com.google.android.material.color.MaterialColors.getColor(
                        this@MainActivity,
                        com.google.android.material.R.attr.colorSurfaceVariant,
                        ContextCompat.getColor(this@MainActivity, R.color.surface),
                    ),
                )
                setTextColor(
                    if (active) AppearancePrefs.contrastForeground(AppearancePrefs.accentColor(this@MainActivity))
                    else com.google.android.material.color.MaterialColors.getColor(
                        this@MainActivity,
                        com.google.android.material.R.attr.colorOnSurfaceVariant,
                        ContextCompat.getColor(this@MainActivity, R.color.text_dim),
                    ),
                )
                setOnClickListener {
                    if (active && group.id != ProfileGroupStore.DEFAULT_ID) {
                        confirmDeleteGroup(group)
                    } else {
                        activeGroupId = group.id
                        groupStore.select(group.id)
                        recycler.scrollToPosition(0)
                        refreshProfiles()
                    }
                }
                setOnLongClickListener {
                    if (group.id != ProfileGroupStore.DEFAULT_ID) {
                        showEditGroupDialog(group)
                    }
                    true
                }
            }
            groupsContainer.addView(button, LinearLayout.LayoutParams(-2, dp(30)).apply {
                marginEnd = dp(8)
            })
        }
    }

    private fun confirmDeleteGroup(group: ProfileGroup) {
        AlertDialog.Builder(this)
            .setTitle(R.string.group_delete_title)
            .setMessage(getString(R.string.group_delete_message, group.name))
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.delete) { _, _ ->
                val remainingProfiles = store.load().filterNot { it.groupId == group.id }
                store.save(remainingProfiles)
                val selectedId = store.selectedId()
                if (selectedId != null && remainingProfiles.none { it.id == selectedId }) {
                    store.select(remainingProfiles.firstOrNull()?.id)
                }
                groupStore.remove(group.id)
                activeGroupId = ProfileGroupStore.DEFAULT_ID
                groupStore.select(activeGroupId)
                refreshProfiles()
                refreshUi()
            }
            .show().also { AppearanceStyler.applyDialog(it, this) }
    }

    private fun showAddGroupDialog() {
        showGroupDialog(null)
    }

    private fun showEditGroupDialog(group: ProfileGroup) {
        showGroupDialog(group)
    }

    private fun showGroupDialog(group: ProfileGroup?) {
        val view = layoutInflater.inflate(R.layout.dialog_config_group, null)
        AppearanceStyler.apply(view, this)
        val tilName = view.findViewById<com.google.android.material.textfield.TextInputLayout>(R.id.tilGroupName)
        val etName = view.findViewById<TextInputEditText>(R.id.etGroupName)
        val tilSubscription = view.findViewById<com.google.android.material.textfield.TextInputLayout>(R.id.tilGroupSubscription)
        val etSubscription = view.findViewById<TextInputEditText>(R.id.etGroupSubscription)
        val tvSubscriptionInfo = view.findViewById<View>(R.id.tvSubscriptionInfo)
        val groupProfileDivider = view.findViewById<View>(R.id.groupProfileDivider)
        val tvGroupProfileCount = view.findViewById<TextView>(R.id.tvGroupProfileCount)
        etName.setText(group?.name.orEmpty())
        etSubscription.setText(group?.subscriptionUrl.orEmpty())
        val isEditing = group != null
        groupProfileDivider.visibility = if (isEditing) View.VISIBLE else View.GONE
        tvGroupProfileCount.visibility = if (isEditing) View.VISIBLE else View.GONE
        if (group != null) {
            val profileCount = store.load().count { it.groupId == group.id }
            tvGroupProfileCount.text = resources.getQuantityString(
                R.plurals.group_profile_count,
                profileCount,
                profileCount,
            )
        }
        etSubscription.setOnFocusChangeListener { _, hasFocus ->
            tvSubscriptionInfo.visibility = if (hasFocus) View.VISIBLE else View.GONE
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle(if (group == null) R.string.group_add_title else R.string.group_edit_title)
            .setView(view)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.done, null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val name = etName.text?.toString()?.trim().orEmpty()
                val subscriptionUrl = etSubscription.text?.toString()?.trim().orEmpty()
                when {
                    name.isBlank() -> {
                        tilName.error = getString(R.string.group_name_required)
                        etName.requestFocus()
                    }
                    groupStore.load().any {
                        it.id != group?.id && it.name.equals(name, true)
                    } -> {
                        tilName.error = getString(R.string.group_name_exists)
                        etName.requestFocus()
                    }
                    group == null -> {
                        val added = groupStore.add(name, subscriptionUrl)
                        if (added != null) {
                            activeGroupId = added.id
                            groupStore.select(added.id)
                            refreshProfiles()
                            dialog.dismiss()
                            if (added.subscriptionUrl.isNotBlank()) updateSubscription(added)
                        }
                    }
                    groupStore.update(group.id, name, subscriptionUrl) -> {
                        renderGroups()
                        refreshProfiles()
                        dialog.dismiss()
                        groupStore.load().firstOrNull { it.id == group.id }
                            ?.takeIf { it.subscriptionUrl.isNotBlank() }
                            ?.let { updateSubscription(it) }
                    }
                }
            }
        }
        dialog.show()
        AppearanceStyler.applyDialog(dialog, this)
    }

    private fun updateSubscription(group: ProfileGroup) {
        val requestedUrl = group.subscriptionUrl
        if (requestedUrl.isBlank()) return
        toast(getString(R.string.group_subscription_updating))
        Thread {
            try {
                val downloaded = SubscriptionFetcher.fetch(requestedUrl)
                runOnUiThread {
                    val currentGroup = groupStore.load().firstOrNull { it.id == group.id }
                    if (currentGroup == null || currentGroup.subscriptionUrl != requestedUrl) {
                        toast(getString(R.string.group_subscription_changed))
                        return@runOnUiThread
                    }
                    VpnState.syncFromDisk(this)
                    val protectedId = VpnState.profileId.takeIf {
                        VpnState.phase == VpnPhase.CONNECTED || VpnState.phase == VpnPhase.CONNECTING
                    }
                    val count = store.replaceSubscriptionProfiles(group.id, downloaded, protectedId)
                    refreshProfiles()
                    toast(getString(R.string.group_subscription_updated, count))
                }
            } catch (_: Throwable) {
                runOnUiThread {
                    toast(getString(R.string.group_subscription_failed))
                }
            }
        }.start()
    }

    private fun showMainOverflow() {
        val popup = PopupMenu(this, toolbar.findViewById<View>(R.id.action_more) ?: toolbar)
        val menu = popup.menu

        val viewMenu = menu.addSubMenu("View as")
        viewMenu.add(MENU_VIEW_GROUP, 2001, 0, "List")
        viewMenu.add(MENU_VIEW_GROUP, 2002, 1, "Grid")
        viewMenu.setGroupCheckable(MENU_VIEW_GROUP, true, true)
        viewMenu.findItem(if (gridView) 2002 else 2001).isChecked = true

        val sortMenu = menu.addSubMenu("Sort by")
        sortMenu.add(MENU_SORT_GROUP, 2011, 0, "Created / Position")
        sortMenu.add(MENU_SORT_GROUP, 2012, 1, "Protocol")
        sortMenu.add(MENU_SORT_GROUP, 2013, 2, getString(R.string.filter_ping))
        sortMenu.setGroupCheckable(MENU_SORT_GROUP, true, true)
        val selectedSortId = when (profileSort) {
            ProfileSort.PROTOCOL -> 2012
            ProfileSort.PING -> 2013
            else -> 2011
        }
        sortMenu.findItem(selectedSortId).isChecked = true

        val pingMenu = menu.addSubMenu("Ping tool")
        pingMenu.add(Menu.NONE, 2021, 0, "Ping current group (real delay)")
        pingMenu.add(Menu.NONE, 2022, 1, "Ping real delay (selected)")
        pingMenu.add(Menu.NONE, 2023, 2, "Ping TCP only (selected)")
        pingMenu.add(Menu.NONE, 2024, 3, "Stop ping").isEnabled = PingManager.isRunning()
        menu.add(Menu.NONE, 2031, 3, "Find selected")
        if (groupStore.load().firstOrNull { it.id == activeGroupId }?.subscriptionUrl?.isNotBlank() == true) {
            menu.add(Menu.NONE, 2041, 4, R.string.group_update_subscription)
        }

        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                2001 -> {
                    setGridView(false)
                    recycler.layoutManager = LinearLayoutManager(this)
                    refreshProfiles()
                }
                2002 -> {
                    setGridView(true)
                    recycler.layoutManager = androidx.recyclerview.widget.GridLayoutManager(this, 2)
                    refreshProfiles()
                }
                2011 -> {
                    setProfileSort(ProfileSort.RECENTLY_ADDED)
                    refreshProfiles()
                }
                2012 -> {
                    setProfileSort(ProfileSort.PROTOCOL)
                    refreshProfiles()
                }
                2013 -> {
                    setProfileSort(ProfileSort.PING)
                    refreshProfiles()
                }
                2021 -> startRealDelay(cachedProfiles.filter { it.groupId == activeGroupId })
                2022 -> {
                    val target = selected?.takeIf { it.groupId == activeGroupId }
                    if (target == null) toast(getString(R.string.no_profile_selected))
                    else startRealDelay(listOf(target))
                }
                2023 -> {
                    val target = selected?.takeIf { it.groupId == activeGroupId }
                    if (target == null) toast(getString(R.string.no_profile_selected))
                    else startTcpPing(listOf(target))
                }
                2024 -> stopPing()
                2031 -> findSelectedProfile()
                2041 -> {
                    groupStore.load().firstOrNull { it.id == activeGroupId }
                        ?.takeIf { it.subscriptionUrl.isNotBlank() }
                        ?.let { updateSubscription(it) }
                }
                else -> return@setOnMenuItemClickListener false
            }
            true
        }
        popup.show()
        tintPopupMenuRadioButtons(popup, AppearancePrefs.accentColor(this))
    }

    private fun tintPopupMenuRadioButtons(popup: PopupMenu, accent: Int) {
        runCatching {
            val helperField = PopupMenu::class.java.getDeclaredField("mPopup").apply {
                isAccessible = true
            }
            val helper = helperField.get(popup)
            val getListView = helper.javaClass.getMethod("getListView")
            val listView = getListView.invoke(helper) as? View ?: return
            val tint = ColorStateList.valueOf(accent)

            fun tintButtons(view: View) {
                if (view is CompoundButton) {
                    androidx.core.widget.CompoundButtonCompat.setButtonTintList(view, tint)
                }
                if (view is ViewGroup) {
                    for (index in 0 until view.childCount) {
                        tintButtons(view.getChildAt(index))
                    }
                }
            }

            listView.post { tintButtons(listView) }
        }
    }

    private fun requestPingNotificationPermissionThen(action: () -> Unit) {
        if (
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED
        ) {
            pendingPingStart = action
            runCatching {
                pingNotificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }.onFailure {
                pendingPingStart = null
                action()
            }
        } else {
            action()
        }
    }

    private fun currentPingGroupName(): String =
        groupStore.load().firstOrNull { it.id == activeGroupId }?.name ?: "Default"

    private fun startRealDelay(profiles: List<Profile>) {
        if (profiles.isEmpty()) {
            toast(getString(R.string.empty_profiles))
            return
        }
        val groupName = currentPingGroupName()
        requestPingNotificationPermissionThen {
            val outcome = PingManager.startRealDelay(
                applicationContext,
                profiles,
                store,
                SettingsStore(this).load(),
                groupName,
            ) { skippedIds ->
                runOnUiThread {
                    skippedIds.forEach { adapter.clearPingResult(it) }
                    refreshProfiles()
                    toast(
                        "Skipped " + skippedIds.size +
                            " profile(s): SSH and HTTPUpgrade custom payload are not supported.",
                    )
                }
            }
            if (outcome.error != null) {
                toast(outcome.error)
                return@requestPingNotificationPermissionThen
            }
            if (!outcome.started) {
                toast(getString(R.string.empty_profiles))
                return@requestPingNotificationPermissionThen
            }
            syncPingResults()
        }
    }

    private fun startTcpPing(profiles: List<Profile>) {
        if (profiles.isEmpty()) {
            toast(getString(R.string.empty_profiles))
            return
        }
        val groupName = currentPingGroupName()
        requestPingNotificationPermissionThen {
            if (!PingManager.startTcpOnly(applicationContext, profiles, store, groupName)) {
                toast("A ping is already running.")
                return@requestPingNotificationPermissionThen
            }
            syncPingResults()
        }
    }

    private fun stopPing() {
        PingManager.stop()
    }

    private fun syncPingResults() {
        if (!::adapter.isInitialized) return
        PingManager.snapshot().forEach { (profileId, result) ->
            val status = when (result.status) {
                PingManager.Status.SUCCESS -> ProfileAdapter.PingStatus.SUCCESS
                PingManager.Status.TIMEOUT -> ProfileAdapter.PingStatus.TIMEOUT
                PingManager.Status.ERROR -> ProfileAdapter.PingStatus.ERROR
            }
            adapter.setPingResult(profileId, status, result.latencyMs)
        }
    }
    private fun findSelectedProfile() {
        val targetId = store.selectedId() ?: selected?.id
        val target = cachedProfiles.firstOrNull { it.id == targetId }
        if (target == null) {
            toast(getString(R.string.no_profile_selected))
            return
        }
        activeGroupId = target.groupId
        groupStore.select(activeGroupId)
        setProfileSort(ProfileSort.RECENTLY_ADDED)
        protocolFilter = null
        profileStatus = ProfileStatus.ALL
        refreshProfiles()
        val position = cachedProfiles.filter { it.groupId == activeGroupId }
            .reversed().indexOfFirst { it.id == target.id }
        if (position >= 0) recycler.post { recycler.scrollToPosition(position) }
    }

    private fun setProfileSort(sort: ProfileSort) {
        profileSort = sort
        getPreferences(MODE_PRIVATE).edit()
            .putString(KEY_PROFILE_SORT, sort.name)
            .apply()
    }

    private fun setGridView(enabled: Boolean) {
        gridView = enabled
        getPreferences(MODE_PRIVATE).edit()
            .putBoolean(KEY_GRID_VIEW, enabled)
            .apply()
    }

    private fun isProfileFilterActive(): Boolean =
        profileSort != ProfileSort.RECENTLY_ADDED ||
            protocolFilter != null ||
            profileStatus != ProfileStatus.ALL

    private fun updateFilterIcon() {
        toolbar.menu.findItem(R.id.action_more)?.apply {
            setIcon(if (isProfileFilterActive()) R.drawable.ic_bar_filter_active else R.drawable.ic_bar_filter)
            icon?.mutate()?.setTint(toolbarIconColor)
        }
    }

    override fun onStart() {
        super.onStart()
        handler.post(ticker)
    }

    override fun onStop() {
        super.onStop()
        handler.removeCallbacks(ticker)
    }

    override fun onResume() {
        super.onResume()
        val currentAccentIndex = AppearancePrefs.storedAccentIndex(this)
        val currentAccentEnabled = AppearancePrefs.accentEnabled(this)
        if (currentAccentIndex != appliedAccentIndex || currentAccentEnabled != appliedAccentEnabled) {
            appliedAccentIndex = currentAccentIndex
            appliedAccentEnabled = currentAccentEnabled
            recreate()
            return
        }
        AppearanceStyler.apply(findViewById(android.R.id.content), this)
        applyMainAppearance()
        refreshProfiles()
        syncPingResults()
        refreshUi()
        maybeHandleAutoConnect(intent)
        maybeHandleIncomingRr(intent)
    }

    private fun refreshProfiles() {
        VpnState.syncFromDisk(this)
        val profiles = store.load()
        cachedProfiles = profiles
        var selectedId = store.selectedId()
        val isVpnActive = VpnState.phase == VpnPhase.CONNECTED || VpnState.phase == VpnPhase.CONNECTING
        val activeId = VpnState.profileId?.takeIf { id -> isVpnActive && profiles.any { it.id == id } }
        if (activeId != null) {
            selectedId = activeId
            if (store.selectedId() != activeId) {
                store.select(activeId)
            }
        }
        if (selectedId != null && profiles.none { it.id == selectedId }) {
            selectedId = null
        }
        if (selectedId == null && profiles.isNotEmpty()) {
            selectedId = profiles.first().id
            store.select(selectedId)
        }
        selected = profiles.firstOrNull { it.id == selectedId }
        renderGroups()
        val visibleProfiles = profiles
            .filter { profile ->
                profile.groupId == activeGroupId &&
                    (protocolFilter == null || profile.protocol == protocolFilter) &&
                    when (profileStatus) {
                        ProfileStatus.ALL -> true
                        ProfileStatus.EXPIRED -> profile.isExpired()
                        ProfileStatus.LOCKED -> profile.isRrLocked
                    }
            }
            .let { filtered ->
                when (profileSort) {
                    ProfileSort.RECENTLY_ADDED -> filtered.reversed()
                    ProfileSort.NAME_ASC -> filtered.sortedBy { it.name.lowercase(Locale.ROOT) }
                    ProfileSort.NAME_DESC -> filtered.sortedByDescending { it.name.lowercase(Locale.ROOT) }
                    ProfileSort.PROTOCOL -> filtered.sortedBy { it.protocol.wire }
                    ProfileSort.PING -> filtered.sortedWith(
                        compareBy<Profile> {
                            if (it.pingTested && it.pingStatus == "success" && it.pingLatencyMs != null) 0 else 1
                        }.thenBy { it.pingLatencyMs ?: Long.MAX_VALUE },
                    )
                }
            }
        adapter.submit(visibleProfiles, selectedId, gridView)
        val activeGroupProfiles = profiles.filter { it.groupId == activeGroupId }
        tvProfileCount.text = getString(R.string.server_profile_count, activeGroupProfiles.size)
        val hasNoGroupProfiles = activeGroupProfiles.isEmpty()
        tvEmptyTitle.text = if (activeGroupId == ProfileGroupStore.DEFAULT_ID) {
            getString(R.string.empty_profiles_title)
        } else {
            getString(R.string.group_empty)
        }
        tvEmptySubtitle.visibility = if (activeGroupId == ProfileGroupStore.DEFAULT_ID) View.VISIBLE else View.GONE
        emptyState.visibility = if (visibleProfiles.isEmpty() && hasNoGroupProfiles) View.VISIBLE else View.GONE
        tvEmptyFiltered.visibility = if (visibleProfiles.isEmpty() && !hasNoGroupProfiles) View.VISIBLE else View.GONE
        updateFilterIcon()
        RustRayWidgetProvider.refreshAll(this)
        TileSync.requestUpdates(this)
    }

    private fun selectProfile(profile: Profile) {
        if (VpnState.phase == VpnPhase.CONNECTED || VpnState.phase == VpnPhase.CONNECTING) {
            toast(getString(R.string.toast_disconnect_before_switch))
            refreshProfiles()
            return
        }
        store.select(profile.id)
        refreshProfiles()
        refreshUi()
    }

    private fun openEditor(profile: Profile?, protocol: Protocol? = null) {
        startActivity(
            Intent(this, EditProfileActivity::class.java).apply {
                profile?.let { putExtra(EditProfileActivity.EXTRA_PROFILE_ID, it.id) }
                putExtra(EditProfileActivity.EXTRA_GROUP_ID, activeGroupId)
                protocol?.let { putExtra(EditProfileActivity.EXTRA_PROTOCOL, it.name) }
            },
        )
    }

    private fun confirmDelete(profile: Profile) {
        VpnState.syncFromDisk(this)
        if ((VpnState.phase == VpnPhase.CONNECTED || VpnState.phase == VpnPhase.CONNECTING) &&
            VpnState.profileId == profile.id
        ) {
            toast(getString(R.string.toast_disconnect_before_delete))
            return
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.dialog_delete_title)
            .setMessage(profile.name)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.delete) { _, _ ->
                store.delete(profile.id)
                refreshProfiles()
                refreshUi()
            }
            .show().also { AppearanceStyler.applyDialog(it, this) }
    }

    private fun onConnectClicked() {
        when (VpnState.phase) {
            VpnPhase.CONNECTED, VpnPhase.CONNECTING -> {
                startService(Intent(this, AppVpnService::class.java).setAction(AppVpnService.ACTION_STOP))
            }

            VpnPhase.STOPPING -> Unit

            else -> {
                val profile = selected
                if (profile == null) {
                    toast(getString(R.string.toast_add_profile_first))
                    return
                }
                if (profile.isExpired()) {
                    toast(getString(R.string.err_config_expired))
                    return
                }
                beginConnect(profile)
            }
        }
    }

    private fun beginConnect(profile: Profile) {
        pendingStartId = profile.id
        val consent = VpnService.prepare(this)
        if (consent != null) {
            consentLauncher.launch(consent)
        } else {
            requestNotificationThenStart(profile.id)
        }
    }

    private fun requestNotificationThenStart(id: String) {
        pendingStartId = id
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED &&
            !notificationAsked
        ) {
            notificationAsked = true
            notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            startPendingVpn()
        }
    }

    private fun startPendingVpn() {
        val id = pendingStartId
        pendingStartId = null
        if (id == null) return
        val intent = Intent(this, AppVpnService::class.java)
            .setAction(AppVpnService.ACTION_CONNECT)
            .putExtra(AppVpnService.EXTRA_PROFILE_ID, id)
        ContextCompat.startForegroundService(this, intent)
    }

    private fun refreshUi() {
        VpnState.syncFromDisk(this)
        if (pageLogs.visibility == View.VISIBLE) refreshLogsDisplay()
        val phase = VpnState.phase
        val color = when (phase) {
            VpnPhase.CONNECTED -> AppearancePrefs.accentColor(this)
            VpnPhase.CONNECTING, VpnPhase.STOPPING -> ContextCompat.getColor(this, R.color.warning)
            VpnPhase.ERROR -> com.google.android.material.color.MaterialColors.getColor(
                this,
                com.google.android.material.R.attr.colorError,
                ContextCompat.getColor(this, R.color.error),
            )
            VpnPhase.STOPPED -> com.google.android.material.color.MaterialColors.getColor(
                this,
                com.google.android.material.R.attr.colorOnSurfaceVariant,
                ContextCompat.getColor(this, R.color.text_dim),
            )
        }
        statusDot.backgroundTintList = ColorStateList.valueOf(color)
        tvStatus.text = when (phase) {
            VpnPhase.STOPPED -> getString(R.string.status_disconnected)
            VpnPhase.CONNECTING -> getString(R.string.status_connecting)
            VpnPhase.CONNECTED -> getString(R.string.status_connected)
            VpnPhase.STOPPING -> getString(R.string.status_disconnecting)
            VpnPhase.ERROR -> getString(R.string.status_failed)
        }
        tvStatus.setTextColor(
            if (phase == VpnPhase.CONNECTED) {
                AppearancePrefs.accessibleAccent(this, statusCardColor())
            } else {
                color
            },
        )

        val error = VpnState.error
        if (phase == VpnPhase.ERROR && !error.isNullOrBlank()) {
            tvError.text = error
            tvError.visibility = View.VISIBLE
        } else {
            tvError.visibility = View.GONE
        }

        tvDuration.text = if (phase == VpnPhase.CONNECTED && VpnState.startedAtElapsed > 0) {
            formatUptime(SystemClock.elapsedRealtime() - VpnState.startedAtElapsed)
        } else {
            "00:00:00"
        }

        val running = phase == VpnPhase.CONNECTED
        val active = running || phase == VpnPhase.CONNECTING
        btnConnect.text = when {
            phase == VpnPhase.STOPPING -> getString(R.string.status_disconnecting)
            running || phase == VpnPhase.CONNECTING -> getString(R.string.disconnect)
            else -> getString(R.string.connect)
        }
        btnConnect.isEnabled = phase != VpnPhase.STOPPING
        btnConnect.backgroundTintList = ColorStateList.valueOf(
            if (active) com.google.android.material.color.MaterialColors.getColor(
                this,
                com.google.android.material.R.attr.colorError,
                ContextCompat.getColor(this, R.color.error),
            ) else AppearancePrefs.accentColor(this),
        )
        btnConnect.setTextColor(
            if (active) com.google.android.material.color.MaterialColors.getColor(
                this,
                com.google.android.material.R.attr.colorOnError,
                ContextCompat.getColor(this, android.R.color.white),
            ) else if (AppearancePrefs.hasActiveAccent(this)) {
                AppearancePrefs.contrastForeground(AppearancePrefs.accentColor(this))
            } else {
                com.google.android.material.color.MaterialColors.getColor(
                    this,
                    com.google.android.material.R.attr.colorOnPrimary,
                    ContextCompat.getColor(this, R.color.on_primary),
                )
            },
        )

        if (phase != lastPhase) {
            if (running) {
                lastUpTotal = -1L
                lastDownTotal = -1L
                lastSampleAt = 0L
            }
            lastPhase = phase
        }

        if (!running) {
            resetTraffic()
            return
        }

        val up = VpnState.uplinkBytes
        val down = VpnState.downlinkBytes
        val now = SystemClock.elapsedRealtime()
        if (lastUpTotal < 0 || lastDownTotal < 0 || now - lastSampleAt > 5000) {
            tvUpRate.text = formatRate(0)
            tvDownRate.text = formatRate(0)        } else if (lastSampleAt > 0) {
            val elapsedMs = (now - lastSampleAt).coerceAtLeast(1)
            val upRate = ((up - lastUpTotal).coerceAtLeast(0) * 1000) / elapsedMs
            val downRate = ((down - lastDownTotal).coerceAtLeast(0) * 1000) / elapsedMs
            tvUpRate.text = formatRate(upRate)
            tvDownRate.text = formatRate(downRate)
        }
        lastUpTotal = up
        lastDownTotal = down
        lastSampleAt = now

        tvUpTotal.text = formatBytes(up)
        tvDownTotal.text = formatBytes(down)
        tvConnections.text = getString(R.string.active_connections_fmt, VpnState.activeConnections)
    }

    private fun formatUptime(elapsedMs: Long): String {
        val totalSeconds = elapsedMs.coerceAtLeast(0L) / 1_000L
        val hours = totalSeconds / 3_600L
        val minutes = (totalSeconds % 3_600L) / 60L
        val seconds = totalSeconds % 60L
        return String.format(Locale.US, "%02d:%02d:%02d", hours, minutes, seconds)
    }

    private fun resetTraffic() {
        lastUpTotal = -1L
        lastDownTotal = -1L
        lastSampleAt = 0L
        tvUpRate.text = formatRate(0)
        tvDownRate.text = formatRate(0)
        tvUpTotal.text = formatBytes(0)
        tvDownTotal.text = formatBytes(0)
        tvConnections.text = getString(R.string.active_connections_zero)
    }

    private fun showAddProfileMenu() {
        val anchor = toolbar.findViewById<View>(R.id.action_add_profile) ?: toolbar
        PopupMenu(this, anchor).apply {
            menuInflater.inflate(R.menu.add_profile, menu)
            setOnMenuItemClickListener { item ->
                when (item.itemId) {
                    R.id.action_add_vless -> { openEditor(null, Protocol.VLESS); true }
                    R.id.action_add_vmess -> { openEditor(null, Protocol.VMESS); true }
                    R.id.action_add_trojan -> { openEditor(null, Protocol.TROJAN); true }
                    R.id.action_add_ssh -> { openEditor(null, Protocol.SSH); true }
                    else -> false
                }
            }
            show()
        }
    }

    private fun handleClipboardImportClick() {
        if (!clipboardImportPrefs().getBoolean(KEY_INSTANT_IMPORT, false)) {
            showClipboardImportDialog()
            return
        }

        if (clipboardFirstTap) {
            showClipboardImportDialog()
            return
        }

        val link = readClipboardLink()
        if (link == null || runCatching { buildImportedProfile(link) }.isFailure) {
            showClipboardImportDialog()
            return
        }

        if (!importLink(link)) showClipboardImportDialog()
    }

    private fun clipboardImportPrefs() =
        getSharedPreferences(PREFS_CLIPBOARD_IMPORT, MODE_PRIVATE)

    private fun showClipboardImportDialog() {
        clipboardFirstTap = false
        val view = layoutInflater.inflate(R.layout.dialog_clipboard_import, null)
        AppearanceStyler.apply(view, this)
        val tilInput = view.findViewById<com.google.android.material.textfield.TextInputLayout>(R.id.tilClipboardLink)
        val input = view.findViewById<TextInputEditText>(R.id.etClipboardLink)
        val instantImport = view.findViewById<com.google.android.material.switchmaterial.SwitchMaterial>(R.id.switchInstantImport)
        val clear = view.findViewById<TextView>(R.id.btnClipboardClear)
        val instantImportLabel = view.findViewById<TextView>(R.id.tvInstantImportLabel)
        instantImport.isChecked = clipboardImportPrefs().getBoolean(KEY_INSTANT_IMPORT, false)
        val accent = AppearancePrefs.accentColor(this)
        val checkedTrack = Color.argb(0x66, Color.red(accent), Color.green(accent), Color.blue(accent))
        val defaultThumbTint = instantImport.thumbTintList
        val defaultTrackTint = instantImport.trackTintList
        instantImport.thumbTintList = ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
            intArrayOf(
                accent,
                defaultThumbTint?.getColorForState(intArrayOf(), defaultThumbTint.defaultColor) ?: Color.LTGRAY,
            ),
        )
        instantImport.trackTintList = ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
            intArrayOf(
                checkedTrack,
                defaultTrackTint?.getColorForState(intArrayOf(), defaultTrackTint.defaultColor) ?: Color.GRAY,
            ),
        )
        instantImport.setOnCheckedChangeListener { _, checked ->
            clipboardImportPrefs().edit().putBoolean(KEY_INSTANT_IMPORT, checked).apply()
        }
        instantImportLabel.setOnClickListener {
            instantImport.isChecked = !instantImport.isChecked
        }
        input.setText(readClipboardLink().orEmpty())
        input.setSelection(input.text?.length ?: 0)

        clear.setOnClickListener {
            input.text?.clear()
            tilInput.error = null
        }
        input.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                tilInput.error = null
            }
            override fun afterTextChanged(s: android.text.Editable?) = Unit
        })

        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.clipboard_import_title)
            .setView(view)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.import_action, null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val link = input.text?.toString()?.trim().orEmpty()
                if (link.isBlank()) {
                    tilInput.error = getString(R.string.clipboard_link_required)
                } else {
                    tilInput.error = null
                    if (importLink(link)) dialog.dismiss()
                }
            }
        }
        dialog.show()
        AppearanceStyler.applyDialog(dialog, this)
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    private fun readClipboardLink(): String? {
        val clipboard = getSystemService(ClipboardManager::class.java) ?: return null
        val clip = clipboard.primaryClip ?: return null
        if (clip.itemCount == 0) return null
        val text = clip.getItemAt(0).coerceToText(this)?.toString()?.trim() ?: return null
        return extractShareLink(text)
    }

    private fun extractShareLink(text: String): String? =
        Regex("(?:vless|vmess|trojan)://\\S+", RegexOption.IGNORE_CASE)
            .find(text)
            ?.value
            ?.trimEnd('.', ',', ';', ')', ']', '}', '"', '\'')

    private fun launchScanner(openGallery: Boolean = false) {
        scannerLauncher.launch(Intent(this, ScannerActivity::class.java).apply {
            putExtra(ScannerActivity.EXTRA_OPEN_GALLERY, openGallery)
        })
    }

    private fun importLink(link: String): Boolean {
        return try {
            val normalizedLink = link.trim()
            val profile = buildImportedProfile(normalizedLink).copy(groupId = activeGroupId)
            store.upsert(profile)
            val isVpnActive = VpnState.phase == VpnPhase.CONNECTED || VpnState.phase == VpnPhase.CONNECTING
            if (!isVpnActive || store.selectedId() == null) {
                store.select(profile.id)
            }
            refreshProfiles()
            refreshUi()
            val msg = if (isVpnActive) getString(R.string.toast_imported_active, profile.name) else getString(R.string.toast_imported, profile.name)
            toast(msg)
            true
        } catch (error: Throwable) {
            val detail = error.message?.lineSequence()?.firstOrNull()?.take(200)
                ?: error.javaClass.simpleName
            toast(getString(R.string.toast_import_failed, detail))
            false
        }
    }

    private fun buildImportedProfile(link: String): Profile = ShareLinkParser.parse(link)

    private fun appVersion(): String =
        packageManager.getPackageInfo(packageName, 0).versionName ?: "unknown"

    private fun showAboutDialog() {
        AlertDialog.Builder(this)
            .setTitle(R.string.nav_about)
            .setMessage(getString(R.string.about_message, appVersion()))
            .setPositiveButton(R.string.close, null)
            .show().also { AppearanceStyler.applyDialog(it, this) }
    }

    private fun buildLogsText(): String {
        val raw = EventLog.dump()
        if (raw.isBlank() || raw == "No events yet.") return ""
        val entryPattern = Regex(
            """^\d{4}-\d{2}-\d{2} (\d{2}:\d{2}:\d{2})\.\d{3}\s+(INFO|WARN|ERROR|DEBUG|VERBOSE)\s+\[[^]]+\]\s?(.*)$""",
        )
        return raw.lineSequence().joinToString("\n") { line ->
            val match = entryPattern.matchEntire(line) ?: return@joinToString line
            val level = match.groupValues[2]
            val prefix = if (level == "WARN" || level == "ERROR") "$level " else ""
            "[${match.groupValues[1]}] $prefix${match.groupValues[3]}"
        }.trimEnd()
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        refreshProfiles()
        refreshUi()
        maybeHandleAutoConnect(intent)
        maybeHandleIncomingRr(intent)
    }

    private fun maybeHandleAutoConnect(intent: Intent?) {
        if (intent?.getBooleanExtra(EXTRA_AUTO_CONNECT, false) == true) {
            intent.removeExtra(EXTRA_AUTO_CONNECT)
            if (VpnState.phase == VpnPhase.STOPPED || VpnState.phase == VpnPhase.ERROR) {
                onConnectClicked()
            }
        }
    }


    private fun maybeHandleIncomingRr(intent: Intent?) {
        val uri = intent?.data ?: return
        if (intent.action == Intent.ACTION_VIEW) {
            intent.data = null
            importRrFromUri(uri)
        }
    }

    private fun importRrFromUri(uri: Uri) {
        try {
            val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() }
                ?: throw IllegalStateException("Cannot read file")
            val displayName = resolveFileName(uri) ?: "config.rr"
            val result = RrConfigCodec.importFromBytes(bytes, displayName)
            val importedProfile = result.profile.copy(groupId = activeGroupId)
            store.upsert(importedProfile)
            val isVpnActive = VpnState.phase == VpnPhase.CONNECTED || VpnState.phase == VpnPhase.CONNECTING
            if (!isVpnActive || store.selectedId() == null) {
                store.select(importedProfile.id)
            }
            refreshProfiles()
            refreshUi()
            val msg = if (isVpnActive) {
                getString(R.string.toast_imported_active, importedProfile.name)
            } else {
                getString(R.string.toast_imported, importedProfile.name)
            }
            toast(msg)
            if (result.notesHtml.isNotBlank()) {
                showHtmlNotesDialog(importedProfile.name, result.notesHtml)
            }
        } catch (error: Throwable) {
            val detail = error.message?.lineSequence()?.firstOrNull()?.take(200)
                ?: error.javaClass.simpleName
            toast(getString(R.string.toast_import_failed, detail))
        }
    }

    private fun resolveFileName(uri: Uri): String? {
        return runCatching {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        }.getOrNull() ?: uri.lastPathSegment
    }

    private fun showHtmlNotesDialog(title: String, rawNotes: String) {
        val html = if (rawNotes.contains('<') && rawNotes.contains('>')) {
            rawNotes
        } else {
            rawNotes.replace("\n", "<br>")
        }
        val density = resources.displayMetrics.density
        val padH = (20 * density).toInt()
        val padV = (12 * density).toInt()
        val tv = TextView(this).apply {
            text = HtmlCompat.fromHtml(html, HtmlCompat.FROM_HTML_MODE_COMPACT)
            movementMethod = LinkMovementMethod.getInstance()
            setTextColor(com.google.android.material.color.MaterialColors.getColor(
                context,
                com.google.android.material.R.attr.colorOnSurface,
                ContextCompat.getColor(context, R.color.text),
            ))
            setLinkTextColor(com.google.android.material.color.MaterialColors.getColor(
                context,
                com.google.android.material.R.attr.colorPrimary,
                ContextCompat.getColor(context, R.color.accent),
            ))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setPadding(padH, padV, padH, padV)
        }
        val scroll = ScrollView(this).apply { addView(tv) }
        AlertDialog.Builder(this)
            .setTitle(title.ifBlank { getString(R.string.notes_dialog_title) })
            .setView(scroll)
            .setPositiveButton(R.string.close, null)
            .show().also { AppearanceStyler.applyDialog(it, this) }
    }

    private fun showExportRrDialog(profile: Profile) {
        if (profile.isRrLocked) {
            toast(getString(R.string.export_locked_forbidden))
            return
        }
        val view = layoutInflater.inflate(R.layout.dialog_export_rr, null)
        AppearanceStyler.apply(view, this)
        val etName = view.findViewById<TextInputEditText>(R.id.etExportName)
        val cbLockServer = view.findViewById<CheckBox>(R.id.cbLockServer)
        val cbLockPayload = view.findViewById<CheckBox>(R.id.cbLockPayload)
        val etExpiry = view.findViewById<TextInputEditText>(R.id.etExportExpiry)
        val btnClearExpiry = view.findViewById<View>(R.id.btnClearExpiry)
        val etNotes = view.findViewById<TextInputEditText>(R.id.etExportNotes)
        etName.setText(profile.name)
        var expiryEpochMs = 0L
        val dateFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)

        etExpiry.setOnClickListener {
            val cal = Calendar.getInstance()
            if (expiryEpochMs > 0L) cal.timeInMillis = expiryEpochMs
            val pickerTheme = datePickerThemes.getOrNull(AppearancePrefs.accentIndex(this)) ?: 0
            val dialog = DatePickerDialog(
                this,
                pickerTheme,
                { _, year, month, day ->
                    val chosen = Calendar.getInstance().apply {
                        set(year, month, day, 23, 59, 59)
                        set(Calendar.MILLISECOND, 999)
                    }
                    expiryEpochMs = chosen.timeInMillis
                    etExpiry.setText(dateFmt.format(chosen.time))
                },
                cal.get(Calendar.YEAR),
                cal.get(Calendar.MONTH),
                cal.get(Calendar.DAY_OF_MONTH),
            )
            dialog.datePicker.minDate = System.currentTimeMillis()
            dialog.show()
            if (pickerTheme != 0) {
                val dialogBackground = com.google.android.material.color.MaterialColors.getColor(
                    dialog.context,
                    android.R.attr.colorBackgroundFloating,
                    ContextCompat.getColor(this, R.color.surface),
                )
                val buttonColor = AppearancePrefs.accessibleAccent(this, dialogBackground)
                dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE)
                    ?.setTextColor(buttonColor)
                dialog.getButton(android.content.DialogInterface.BUTTON_NEGATIVE)
                    ?.setTextColor(buttonColor)
            }
        }
        btnClearExpiry.setOnClickListener {
            expiryEpochMs = 0L
            etExpiry.setText("")
        }

        AlertDialog.Builder(this)
            .setTitle(R.string.export_rr_title)
            .setView(view)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.export_action) { _, _ ->
                try {
                    val rawName = etName.text?.toString()?.trim().orEmpty().ifBlank { profile.name }
                    val safeFileName = rawName.replace(Regex("[^A-Za-z0-9._ -]"), "_").trim().ifBlank { "config" }
                    val finalFileName = if (safeFileName.endsWith(".rr", ignoreCase = true)) safeFileName else "$safeFileName.rr"
                    val opts = RrExportOptions(
                        fileName = rawName,
                        lockServer = cbLockServer.isChecked,
                        lockPayload = cbLockPayload.isChecked,
                        expiryEpochMs = expiryEpochMs,
                        notesHtml = etNotes.text?.toString().orEmpty(),
                    )
                    val encrypted = RrConfigCodec.exportToBytes(profile, opts)
                    val outDir = File(cacheDir, "exports").apply { mkdirs() }
                    val outFile = File(outDir, finalFileName)
                    outFile.writeBytes(encrypted)
                    val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", outFile)
                    val shareIntent = Intent(Intent.ACTION_SEND).apply {
                        type = "application/octet-stream"
                        putExtra(Intent.EXTRA_STREAM, uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    startActivity(Intent.createChooser(shareIntent, getString(R.string.export_share_chooser)))
                } catch (error: Throwable) {
                    val detail = error.message?.lineSequence()?.firstOrNull()?.take(200)
                        ?: error.javaClass.simpleName
                    toast(getString(R.string.export_failed, detail))
                }
            }
            .show().also { AppearanceStyler.applyDialog(it, this) }
    }

    companion object {
        private val STARTUP_LOG_LOCK = Any()
        @Volatile private var startupInfoWritten = false
        private const val PREFS_CLIPBOARD_IMPORT = "clipboard_import"
        private const val KEY_INSTANT_IMPORT = "instant_import"
        const val EXTRA_AUTO_CONNECT = "auto_connect"
        private const val STATE_PENDING_START_ID = "state_pending_start_id"
        private const val KEY_PROFILE_SORT = "profile_sort"
        private const val KEY_GRID_VIEW = "grid_view"
        private const val PING_TIMEOUT_MS = 3000
        private const val MENU_SORT_GROUP = 100
        private const val MENU_VIEW_GROUP = 103
        private const val MENU_PROTOCOL_GROUP = 101
        private const val MENU_STATUS_GROUP = 102
        private const val MENU_SORT_RECENT = 1001
        private const val MENU_SORT_NAME_ASC = 1002
        private const val MENU_SORT_NAME_DESC = 1003
        private const val MENU_PROTOCOL_ALL = 1100
        private const val MENU_PROTOCOL_VLESS = 1101
        private const val MENU_PROTOCOL_VMESS = 1102
        private const val MENU_PROTOCOL_TROJAN = 1103
        private const val MENU_PROTOCOL_SSH = 1104
        private const val MENU_STATUS_ALL = 1200
        private const val MENU_STATUS_EXPIRED = 1201
        private const val MENU_STATUS_LOCKED = 1202
        private const val MENU_RESET_FILTERS = 1300

        private val datePickerThemes = intArrayOf(
            R.style.RR_Picker_A00, R.style.RR_Picker_A01,
            R.style.RR_Picker_A02, R.style.RR_Picker_A03,
            R.style.RR_Picker_A04, R.style.RR_Picker_A05,
            R.style.RR_Picker_A06, R.style.RR_Picker_A07,
            R.style.RR_Picker_A08, R.style.RR_Picker_A09,
            R.style.RR_Picker_A10, R.style.RR_Picker_A11,
            R.style.RR_Picker_A12, R.style.RR_Picker_A13,
            R.style.RR_Picker_A14, R.style.RR_Picker_A15,
            R.style.RR_Picker_A16, R.style.RR_Picker_A17,
            R.style.RR_Picker_A18, R.style.RR_Picker_A19,
            R.style.RR_Picker_A20, R.style.RR_Picker_A21,
            R.style.RR_Picker_A22, R.style.RR_Picker_A23,
            R.style.RR_Picker_A24, R.style.RR_Picker_A25,
            R.style.RR_Picker_A26, R.style.RR_Picker_A27,
            R.style.RR_Picker_A28, R.style.RR_Picker_A29,
            R.style.RR_Picker_A30, R.style.RR_Picker_A31,
        )
    }
}