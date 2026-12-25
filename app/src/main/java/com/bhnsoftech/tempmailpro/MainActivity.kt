package com.bhnsoftech.tempmailpro

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.lifecycle.ViewModelProvider
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import com.bhnsoftech.tempmailpro.data.MessageCache
import com.bhnsoftech.tempmailpro.provider.ProviderHealth
import com.bhnsoftech.tempmailpro.provider.Providers
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import org.json.JSONObject
import java.util.concurrent.Executors
import kotlin.random.Random

class MainActivity : AppCompatActivity() {
    private lateinit var prefs: Prefs
    private val updateModel by lazy { ViewModelProvider(this)[UpdatePromptViewModel::class.java] }
    private var updatePrompt: UpdatePrompt? = null
    private var promptedVersion: String? = null
    private lateinit var adapter: MessageAdapter
    private lateinit var toolbar: MaterialToolbar
    private lateinit var addressView: TextView
    private lateinit var swipe: SwipeRefreshLayout
    private lateinit var listView: RecyclerView
    private lateinit var emptyView: View
    private lateinit var emptyTitle: TextView
    private lateinit var emptyHint: TextView
    private lateinit var errorView: View
    private lateinit var errorText: TextView
    private lateinit var progress: ProgressBar
    private lateinit var footer: TextView
    private lateinit var searchInput: EditText
    private lateinit var categoryFilters: View
    private lateinit var retryButton: MaterialButton
    private lateinit var categoryChips: LinearLayout
    private var menuAnchor: View? = null

    private val all = ArrayList<MailSummary>()
    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private var loading = false
    private var recovering = false
    private var query = ""
    private var unreadOnly = false

    private val autoRefreshTask =
        object : Runnable {
            override fun run() {
                if (prefs.autoRefresh) {
                    loadMessages(silent = true)
                    scheduleAutoRefresh()
                }
            }
        }

    /**
     * Normally the next tick is [REFRESH_INTERVAL_MS] away, but a throttled server asks for more room and the
     * caller passes that wait instead — polling anyway only extends the ban.
     */
    private fun scheduleAutoRefresh(delayMs: Long = REFRESH_INTERVAL_MS) {
        main.removeCallbacks(autoRefreshTask)
        if (prefs.autoRefresh) main.postDelayed(autoRefreshTask, delayMs)
    }

    private var pendingPassphrase: CharArray? = null

    private val notifyPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                enableNotifications()
            } else {
                prefs.notifyMail = false
                MailPoll.sync(this)
                snackbar(getString(R.string.notifications_blocked))
            }
        }

    private val exportBackup =
        registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
            if (uri != null) writeBackup(uri, pendingPassphrase)
            pendingPassphrase = null
        }

    private val importBackup =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) askPassphrase(R.string.backup_import) { readBackup(uri, it) }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        if (!SecurityGuard.enforce(this)) {
            finish()
            return
        }
        prefs = Prefs(this)
        AppCompatDelegate.setDefaultNightMode(prefs.nightMode)
        super.onCreate(savedInstanceState)
        // Both hand-offs happen before the layout exists: neither the welcome nor the lock needs an inbox, and a
        // screen nobody will see should not be built.
        if (!prefs.welcomeSeen && prefs.address == null) {
            startActivity(Intent(this, WelcomeActivity::class.java))
            finish()
            return
        }
        if (AppLock.isLocked(this)) {
            startActivity(Intent(this, LockActivity::class.java))
            finish()
            return
        }
        setContentView(R.layout.activity_main)
        EdgeToEdge.setup(this)

        toolbar = findViewById(R.id.toolbar)
        setSupportActionBar(toolbar)

        addressView = findViewById(R.id.address)
        swipe = findViewById(R.id.swipe)
        listView = findViewById(R.id.list)
        emptyView = findViewById(R.id.empty)
        emptyTitle = findViewById(R.id.emptyTitle)
        emptyHint = findViewById(R.id.emptyHint)
        errorView = findViewById(R.id.errorView)
        errorText = findViewById(R.id.errorText)
        progress = findViewById(R.id.progress)
        footer = findViewById(R.id.footer)
        searchInput = findViewById(R.id.searchInput)
        categoryFilters = findViewById(R.id.categoryFilters)
        retryButton = findViewById(R.id.retryButton)
        categoryChips = findViewById(R.id.categoryChips)

        adapter = MessageAdapter(this) { summary -> openMessage(summary) }
        adapter.showCategories = prefs.categories
        listView.layoutManager = LinearLayoutManager(this)
        listView.adapter = adapter

        swipe.setOnRefreshListener { loadMessages(silent = false) }
        retryButton.setOnClickListener { loadMessages(silent = false) }
        findViewById<View>(R.id.copyButton).setOnClickListener { copyAddress() }
        findViewById<View>(R.id.shareButton).setOnClickListener { shareAddress() }
        findViewById<View>(R.id.newAddressButton).setOnClickListener { confirmNewAddress() }
        findViewById<View>(R.id.customizeButton).setOnClickListener { showCustomAddressSheet() }
        findViewById<View>(R.id.qrButton).setOnClickListener { showQr() }

        supportFragmentManager.setFragmentResultListener(AccountsSheet.RESULT_KEY, this) { _, bundle ->
            when (bundle.getString(AccountsSheet.RESULT)) {
                AccountsSheet.RESULT_SWITCHED -> onAccountSwitched()
                AccountsSheet.RESULT_NEW -> confirmNewAddress()
            }
        }
        supportFragmentManager.setFragmentResultListener(CustomAddressSheet.RESULT_KEY, this) { _, bundle ->
            val address = bundle.getString(CustomAddressSheet.RESULT_ADDRESS) ?: return@setFragmentResultListener
            onCustomAddressCreated(address)
        }

        searchInput.addTextChangedListener(
            object : TextWatcher {
                override fun beforeTextChanged(
                    s: CharSequence?,
                    start: Int,
                    count: Int,
                    after: Int,
                ) = Unit

                override fun onTextChanged(
                    s: CharSequence?,
                    start: Int,
                    before: Int,
                    count: Int,
                ) = Unit

                override fun afterTextChanged(s: Editable?) {
                    query = s?.toString()?.trim().orEmpty()
                    applyFilter()
                }
            },
        )

        MailNotifications.ensureChannel(this)
        MailPoll.sync(this)
        Cleanup.sync(this)
        MailWidget.update(this)
        applySwitchTo(intent)
        ensureAccount()
    }

    /**
     * A quiet background read of the release feed. The screen never waits for it, and every failure ends as silence.
     */
    private fun checkUpdates() {
        updateModel.listen { showUpdatePrompt() }
        updateModel.check(this)
    }

    /** One prompt at a time, never over the lock screen, and never on top of a busy screen. */
    private fun showUpdatePrompt() {
        if (isFinishing || isDestroyed) return
        if (loading || recovering) return
        if (AppLock.isLocked(this)) return
        val release = updateModel.release ?: return
        if (updatePrompt?.isShowing == true) return
        if (release.version == promptedVersion) return
        promptedVersion = release.version
        updatePrompt =
            UpdatePrompt(this, release) {
                prefs.snooze(release.version)
                updateModel.consume()
            }.also { it.show() }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        if (!SecurityGuard.enforce(this)) {
            finish()
            return
        }
        // A screen that already handed off to the welcome or the lock has no inbox to refresh, and its views were
        // never built.
        if (isFinishing) return
        // The unlock lasts a minute. Coming back to the inbox after that asks again, exactly as opening a message
        // does — otherwise leaving the app open in the recents list would keep the inbox readable forever.
        if (AppLock.isLocked(this)) {
            startActivity(Intent(this, LockActivity::class.java))
            finish()
            return
        }
        if (prefs.hasAccount) loadMessages(silent = true)
        scheduleAutoRefresh()
        checkUpdates()
        showUpdatePrompt()
    }

    override fun onPause() {
        super.onPause()
        updateModel.unlisten()
        main.removeCallbacks(autoRefreshTask)
    }

    override fun onDestroy() {
        super.onDestroy()
        main.removeCallbacksAndMessages(null)
        io.shutdownNow()
    }

    private fun ui(block: () -> Unit) {
        main.post { if (!isFinishing && !isDestroyed) block() }
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.menu_main, menu)
        menuAnchor = menu.findItem(R.id.action_more)?.actionView
        menuAnchor?.setOnClickListener { showHomeMenu() }
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean =
        when (item.itemId) {
            R.id.action_refresh -> {
                loadMessages(silent = false)
                true
            }
            else -> super.onOptionsItemSelected(item)
        }

    private fun showHomeMenu() {
        fun row(
            id: Int,
            icon: Int,
            label: Int,
            group: Int,
            toggle: Boolean = false,
            checked: Boolean = false,
            error: Boolean = false,
            detail: String? = null,
        ) = HomeMenu.Row(id, icon, label, group, toggle, checked, error, detail)

        val rows =
            listOf(
                row(R.id.action_new_address, R.drawable.ic_menu_add, R.string.new_address, group = 0),
                row(R.id.action_change_domain, R.drawable.ic_menu_dns, R.string.change_domain, group = 0),
                row(R.id.action_switch_address, R.drawable.ic_menu_accounts, R.string.your_addresses, group = 0),
                row(
                    R.id.action_auto_refresh,
                    R.drawable.ic_menu_autorenew,
                    R.string.auto_refresh,
                    group = 1,
                    toggle = true,
                    checked = prefs.autoRefresh,
                ),
                row(
                    R.id.action_auto_copy,
                    R.drawable.ic_copy,
                    R.string.auto_copy_code,
                    group = 1,
                    toggle = true,
                    checked = prefs.autoCopyCode,
                ),
                row(
                    R.id.action_notify,
                    R.drawable.ic_menu_bell,
                    R.string.notifications,
                    group = 1,
                    toggle = true,
                    checked = prefs.notifyMail,
                ),
                row(R.id.action_language, R.drawable.ic_translate, R.string.language, group = 2),
                row(R.id.action_theme, R.drawable.ic_menu_palette, R.string.theme, group = 2),
                row(
                    R.id.action_categories,
                    R.drawable.ic_menu_category,
                    R.string.categories,
                    group = 2,
                    toggle = true,
                    checked = prefs.categories,
                ),
                row(
                    R.id.action_auto_delete,
                    R.drawable.ic_menu_broom,
                    R.string.auto_delete,
                    group = 2,
                    detail = autoDeleteLabel(),
                ),
                row(
                    R.id.action_app_lock,
                    R.drawable.ic_menu_lock,
                    R.string.app_lock,
                    group = 2,
                    toggle = true,
                    checked = prefs.appLock,
                ),
                row(R.id.action_provider_status, R.drawable.ic_menu_dns, R.string.provider_status, group = 3),
                row(R.id.action_backup, R.drawable.ic_menu_backup, R.string.backup, group = 3),
                row(R.id.action_delete_account, R.drawable.ic_menu_delete, R.string.delete_account, group = 3, error = true),
                row(R.id.action_welcome, R.drawable.ic_mail, R.string.welcome_replay, group = 4),
                row(R.id.action_about, R.drawable.ic_menu_info, R.string.about, group = 4),
            )
        HomeMenu.show(this, menuAnchor ?: toolbar, rows) { id ->
            when (id) {
                R.id.action_new_address -> confirmNewAddress()
                R.id.action_change_domain -> chooseDomain()
                R.id.action_switch_address -> AccountsSheet.show(supportFragmentManager)
                R.id.action_notify -> toggleNotifications()
                R.id.action_auto_refresh -> toggleAutoRefresh()
                R.id.action_auto_copy -> toggleAutoCopy()
                R.id.action_language -> chooseLanguage()
                R.id.action_theme -> chooseTheme()
                R.id.action_app_lock -> toggleAppLock()
                R.id.action_auto_delete -> chooseAutoDelete()
                R.id.action_categories -> toggleCategories()
                R.id.action_provider_status -> showProviderStatus()
                R.id.action_backup -> chooseBackup()
                R.id.action_delete_account -> confirmDeleteAccount()
                R.id.action_welcome -> showWelcome()
                R.id.action_about -> showAbout()
            }
        }
    }

    /** A notification carries the address it was posted for, so the tap lands in the right inbox. */
    private fun applySwitchTo(intent: Intent?) {
        val address = intent?.getStringExtra(MailNotifications.EXTRA_SWITCH_TO) ?: return
        if (address == prefs.address) return
        val account = SavedAccounts.find(prefs.accounts, address) ?: return
        prefs.saveAccount(account.address, account.password, account.accountId, account.token, account.domain)
    }

    private fun onAccountSwitched() {
        all.clear()
        adapter.showCategories = prefs.categories
        adapter.submit(emptyList())
        addressView.text = prefs.address
        updateSubtitle()
        loadMessages(silent = false)
        prefs.address?.let { snackbar(getString(R.string.switched_to, it)) }
    }

    private fun toggleAutoRefresh() {
        val enabled = !prefs.autoRefresh
        prefs.autoRefresh = enabled
        scheduleAutoRefresh()
        snackbar(getString(if (enabled) R.string.auto_refresh_on else R.string.auto_refresh_off))
    }

    private fun chooseBackup() {
        val labels = arrayOf(getString(R.string.backup_export), getString(R.string.backup_import))
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.backup)
            .setMessage(R.string.backup_warning)
            .setItems(labels) { _, which ->
                if (which == 0) {
                    askPassphrase(R.string.backup_export) { passphrase ->
                        pendingPassphrase = passphrase
                        exportBackup.launch(Backup.fileName(System.currentTimeMillis()))
                    }
                } else {
                    importBackup.launch(arrayOf("application/json"))
                }
            }.setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun askPassphrase(
        title: Int,
        onPassphrase: (CharArray) -> Unit,
    ) {
        val input =
            EditText(this).apply {
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                hint = getString(R.string.backup_passphrase)
                setPadding(dp(24), dp(8), dp(24), dp(8))
            }
        val dialog =
            MaterialAlertDialogBuilder(this)
                .setTitle(title)
                .setView(input)
                .setPositiveButton(R.string.ok, null)
                .setNegativeButton(R.string.cancel, null)
        val shown = dialog.show()
        shown.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val typed = input.text?.toString().orEmpty()
            val passphrase = typed.toCharArray()
            if (passphrase.size < Backup.MIN_PASSPHRASE) {
                snackbar(getString(R.string.backup_short))
                return@setOnClickListener
            }
            shown.dismiss()
            onPassphrase(passphrase)
        }
    }

    private fun writeBackup(
        uri: Uri,
        passphrase: CharArray?,
    ) {
        if (passphrase == null) return
        snackbar(getString(R.string.backup_reading))
        Thread {
            val accounts = prefs.accounts
            val payload = Backup.payload(accounts, settingsJson(), System.currentTimeMillis())
            val sealed = runCatching { Backup.seal(payload, passphrase) }.getOrNull()
            val written =
                sealed != null &&
                    runCatching {
                        contentResolver.openOutputStream(uri)?.use { it.write(sealed.toByteArray(Charsets.UTF_8)) } != null
                    }.getOrDefault(false)
            runOnUiThread {
                snackbar(
                    if (written) {
                        getString(R.string.backup_exported, accounts.size)
                    } else {
                        getString(R.string.backup_failed)
                    },
                )
            }
        }.start()
    }

    private fun readBackup(
        uri: Uri,
        passphrase: CharArray,
    ) {
        snackbar(getString(R.string.backup_reading))
        Thread {
            val payload =
                runCatching {
                    val text = contentResolver.openInputStream(uri)?.use { it.readBytes().toString(Charsets.UTF_8) }
                    Backup.open(text.orEmpty(), passphrase)
                }.getOrNull()
            runOnUiThread {
                if (payload == null) {
                    snackbar(getString(R.string.backup_failed))
                } else {
                    restore(payload)
                }
            }
        }.start()
    }

    private fun restore(payload: Backup.Payload) {
        prefs.accounts = Backup.mergeAccounts(prefs.accounts, payload.accounts)
        applySettings(payload.settings)
        MailPoll.sync(this)
        Cleanup.sync(this)
        MailWidget.update(this)
        snackbar(getString(R.string.backup_imported, payload.accounts.size))
        val active = SavedAccounts.find(prefs.accounts, prefs.address.orEmpty())
        val target = active ?: payload.accounts.firstOrNull() ?: return
        signIn(target)
    }

    /** A restored address carries no token, so the first one is signed in again right away. */
    private fun signIn(account: SavedAccount) {
        Thread {
            val token = runCatching { Api.login(account.address, account.password) }.getOrNull()
            runOnUiThread {
                if (!token.isNullOrBlank()) {
                    prefs.saveAccount(account.address, account.password, account.accountId, token, account.domain)
                    onAccountSwitched()
                }
            }
        }.start()
    }

    private fun settingsJson(): JSONObject =
        JSONObject()
            .put("language", prefs.language)
            .put("nightMode", prefs.nightMode)
            .put("autoRefresh", prefs.autoRefresh)
            .put("autoCopyCode", prefs.autoCopyCode)
            .put("notifyMail", prefs.notifyMail)
            .put("appLock", prefs.appLock)
            .put("autoDeleteHours", prefs.autoDeleteHours)

    private fun applySettings(settings: JSONObject) {
        if (settings.has("language")) {
            prefs.language = settings.optString("language", prefs.language)
            LocaleSettings.apply(prefs.language)
        }
        if (settings.has("nightMode")) {
            prefs.nightMode = settings.optInt("nightMode", prefs.nightMode)
            AppCompatDelegate.setDefaultNightMode(prefs.nightMode)
        }
        prefs.autoRefresh = settings.optBoolean("autoRefresh", prefs.autoRefresh)
        prefs.autoCopyCode = settings.optBoolean("autoCopyCode", prefs.autoCopyCode)
        prefs.notifyMail = settings.optBoolean("notifyMail", prefs.notifyMail)
        prefs.appLock = settings.optBoolean("appLock", prefs.appLock)
        prefs.autoDeleteHours = settings.optInt("autoDeleteHours", prefs.autoDeleteHours)
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private var selectedCategory: Category? = null

    /**
     * Rebuilds the chip row from the current inbox. Unread stays available even when category labels
     * are off, while "All" always clears both filters.
     */
    private fun bindCategoryFilters() {
        val unread = all.count { !it.seen }
        if (unreadOnly && unread == 0) unreadOnly = false
        if (!prefs.categories) selectedCategory = null
        val showUnread = unread > 0
        val showCategories = prefs.categories && all.isNotEmpty()
        if (!showUnread && !showCategories) {
            categoryFilters.visibility = View.GONE
            categoryChips.removeAllViews()
            selectedCategory = null
            unreadOnly = false
            return
        }
        if (showCategories) {
            val counts = Categories.counts(all)
            if (selectedCategory != null && counts[selectedCategory] == 0) selectedCategory = null
        }
        categoryFilters.visibility = View.VISIBLE
        categoryChips.removeAllViews()
        addFilterChip(getString(R.string.category_all), all.size, selectedCategory == null && !unreadOnly) {
            selectedCategory = null
            unreadOnly = false
            refreshFilterSelection()
        }
        if (showUnread) {
            addFilterChip(getString(R.string.filter_unread), unread, unreadOnly) {
                selectedCategory = null
                unreadOnly = true
                refreshFilterSelection()
            }
        }
        if (showCategories) {
            val counts = Categories.counts(all)
            Category.entries.forEach { category ->
                val count = counts[category] ?: 0
                if (count > 0) {
                    addFilterChip(getString(category.labelRes), count, selectedCategory == category) {
                        selectedCategory = category
                        unreadOnly = false
                        refreshFilterSelection()
                    }
                }
            }
        }
    }

    private fun refreshFilterSelection() {
        bindCategoryFilters()
        applyFilter()
        listView.scrollToPosition(0)
    }

    private fun addFilterChip(
        label: String,
        count: Int,
        selected: Boolean,
        onClick: () -> Unit,
    ) {
        val chip =
            MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                text = getString(R.string.category_chip_label, label, count)
                isAllCaps = false
                minWidth = 0
                minimumWidth = 0
                insetTop = 0
                insetBottom = 0
                cornerRadius = resources.getDimensionPixelSize(R.dimen.chip_corner)
                setTextAppearance(R.style.TextAppearance_TempMailPro_FilterChip)
                setOnClickListener { onClick() }
            }
        val tint =
            if (selected) {
                com.google.android.material.R.attr.colorPrimaryContainer
            } else {
                com.google.android.material.R.attr.colorSurface
            }
        val ink =
            if (selected) {
                com.google.android.material.R.attr.colorOnPrimaryContainer
            } else {
                com.google.android.material.R.attr.colorOnSurfaceVariant
            }
        chip.backgroundTintList = ColorStateList.valueOf(MaterialColors.getColor(chip, tint))
        chip.setTextColor(MaterialColors.getColor(chip, ink))
        chip.strokeWidth = if (selected) 0 else resources.getDimensionPixelSize(R.dimen.hairline)
        val outline = com.google.android.material.R.attr.colorOutline
        chip.strokeColor = ColorStateList.valueOf(MaterialColors.getColor(chip, outline))
        val gap = resources.getDimensionPixelSize(R.dimen.chip_spacing)
        val params = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        params.marginEnd = gap
        categoryChips.addView(chip, params)
    }

    private fun toggleCategories() {
        prefs.categories = !prefs.categories
        adapter.showCategories = prefs.categories
        if (!prefs.categories) selectedCategory = null
        bindCategoryFilters()
        applyFilter()
        snackbar(getString(if (prefs.categories) R.string.categories_on else R.string.categories_off))
    }

    private fun autoDeleteLabel(): String = getString(autoDeleteLabelRes(prefs.autoDeleteHours))

    private fun chooseAutoDelete() {
        val windows = AutoDelete.windows
        val labels = windows.map { hours -> getString(autoDeleteLabelRes(hours)) }.toTypedArray()
        val dialog =
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.auto_delete)
                .setMessage(R.string.auto_delete_hint)
                .setNegativeButton(R.string.cancel, null)
        dialog.setSingleChoiceItems(labels, windows.indexOf(prefs.autoDeleteHours)) { sheet, which ->
            prefs.autoDeleteHours = windows[which]
            Cleanup.sync(this)
            snackbar(
                if (windows[which] == AutoDelete.OFF) {
                    getString(R.string.auto_delete_done)
                } else {
                    getString(R.string.auto_delete_set, labels[which])
                },
            )
            sheet.dismiss()
        }
        dialog.show()
    }

    private fun autoDeleteLabelRes(hours: Int): Int =
        when (hours) {
            1 -> R.string.auto_delete_1h
            24 -> R.string.auto_delete_24h
            168 -> R.string.auto_delete_7d
            else -> R.string.auto_delete_off
        }

    private fun toggleAppLock() {
        if (prefs.appLock) {
            prefs.appLock = false
            snackbar(getString(R.string.app_lock_off))
            return
        }
        if (!AppLock.available(this)) {
            snackbar(getString(R.string.app_lock_unavailable))
            return
        }
        prefs.appLock = true
        AppLock.markUnlocked()
        snackbar(getString(R.string.app_lock_on))
    }

    private fun toggleNotifications() {
        if (prefs.notifyMail) {
            prefs.notifyMail = false
            MailPoll.sync(this)
            snackbar(getString(R.string.notifications_off))
            return
        }
        when {
            MailNotifications.allowed(this) -> enableNotifications()
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU ->
                notifyPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
            else -> snackbar(getString(R.string.notifications_blocked))
        }
    }

    private fun enableNotifications() {
        prefs.notifyMail = true
        MailPoll.sync(this)
        BatteryOptimization.request(this)
        Cleanup.sync(this)
        MailWidget.update(this)
        snackbar(getString(R.string.notifications_on))
    }

    private fun toggleAutoCopy() {
        val enabled = !prefs.autoCopyCode
        prefs.autoCopyCode = enabled
        snackbar(getString(if (enabled) R.string.auto_copy_on else R.string.auto_copy_off))
    }

    private fun ensureAccount() {
        if (!prefs.hasAccount) {
            createAccount(forceNew = false)
            return
        }
        addressView.text = prefs.address
        val saved = prefs.address.orEmpty()
        io.execute {
            val domains = runCatching { DomainStore.refresh(prefs) }.getOrElse { DomainStore.live(prefs) }
            val savedDomain = saved.substringAfterLast('@', "").lowercase()
            if (domains.isNotEmpty() && savedDomain !in domains) {
                ui { createAccount(forceNew = true) }
            } else {
                ui { loadMessages(silent = false) }
            }
        }
    }

    private fun createAccount(
        forceNew: Boolean,
        preferredDomain: String? = null,
    ) {
        showProgress(true)
        addressView.text = getString(R.string.creating)
        val previousId = prefs.accountId
        val previousToken = prefs.token
        io.execute {
            try {
                if (forceNew && previousId != null && previousToken != null) {
                    runCatching { Api.deleteAccount(previousToken, previousId) }
                }
                val domains = runCatching { DomainStore.refresh(prefs) }.getOrElse { DomainStore.live(prefs) }
                if (domains.isEmpty()) throw IllegalStateException(getString(R.string.no_domains))
                val candidates = DomainStore.candidates(domains, preferredDomain, prefs.domain, forceNew)
                if (candidates.isEmpty()) throw IllegalStateException(getString(R.string.no_domains))

                var address = ""
                var password = ""
                var accountId = ""
                var chosenDomain = ""
                var providerId = ""
                var failure: Throwable? = null
                var success = false
                for (domain in candidates.take(6)) {
                    for (attempt in 0 until 2) {
                        address = randomLocalPart() + "@" + domain
                        password = randomPassword()
                        try {
                            val created = Api.createAccountInfo(address, password)
                            accountId = created.address
                            providerId = created.provider.ifBlank { Providers.forDomain(domain)?.id.orEmpty() }
                            chosenDomain = domain
                            success = true
                            failure = null
                            break
                        } catch (e: ApiException) {
                            failure = e
                            if (e.status == 429 || e.status == 0) throw e
                            if (e.status != 422 && e.status != 409) throw e
                        }
                    }
                    if (success) break
                }
                if (!success) throw failure ?: IllegalStateException(getString(R.string.create_failed))

                val token = Api.login(address, password)
                prefs.saveAccount(address, password, accountId, token, chosenDomain, providerId)
                ui {
                    showProgress(false)
                    addressView.text = address
                    snackbar(getString(R.string.new_address_created))
                    loadMessages(silent = false)
                }
            } catch (t: Throwable) {
                ui {
                    showProgress(false)
                    addressView.text = prefs.address ?: getString(R.string.address_label)
                    if (prefs.hasAccount) snackbar(describe(t)) else showError(getString(R.string.create_failed))
                }
            }
        }
    }

    private fun loadMessages(silent: Boolean) {
        if (loading || !prefs.hasAccount) {
            swipe.isRefreshing = false
            return
        }
        loading = true
        if (!silent && all.isEmpty()) showProgress(true)
        errorView.visibility = View.GONE

        io.execute {
            try {
                val list = fetchMessages()
                MessageCache.save(this, prefs.address.orEmpty(), list)
                ui {
                    loading = false
                    swipe.isRefreshing = false
                    showProgress(false)
                    all.clear()
                    all.addAll(list)
                    bindCategoryFilters()
                    applyFilter()
                    updateSubtitle()
                    MailWidget.update(this@MainActivity)
                }
            } catch (t: Throwable) {
                if (SessionRecovery.isDeadSession(t)) {
                    ui {
                        loading = false
                        swipe.isRefreshing = false
                        showProgress(false)
                        recoverDeadAddress()
                    }
                    return@execute
                }
                val hadRows = all.isNotEmpty()
                val cached = if (hadRows) emptyList() else MessageCache.load(this, prefs.address.orEmpty())
                ui {
                    loading = false
                    swipe.isRefreshing = false
                    showProgress(false)
                    if (!hadRows && cached.isNotEmpty()) {
                        // The provider is unreachable but the last known mail stays readable.
                        all.clear()
                        all.addAll(cached)
                        bindCategoryFilters()
                        applyFilter()
                        updateSubtitle()
                        snackbar(describe(t))
                    } else if (silent && all.isNotEmpty()) {
                        snackbar(describe(t))
                    } else {
                        showError(describe(t))
                    }
                    if (RateLimit.isThrottled(t)) scheduleAutoRefresh(RateLimit.delayMillis(t))
                }
            }
        }
    }

    private fun fetchMessages(): List<MailSummary> = withFreshToken(prefs) { Api.messages(it) }

    /**
     * The stored account is gone from the server (mail.tm purges idle accounts and retires domains), so the
     * token can never be refreshed. Register a replacement on a live domain and tell the user what changed.
     */
    private fun recoverDeadAddress() {
        if (recovering) return
        recovering = true
        snackbar(getString(R.string.recovering_address))
        io.execute {
            val result = runCatching { SessionRecovery.recover(prefs) }
            ui {
                recovering = false
                result
                    .onSuccess { address ->
                        all.clear()
                        adapter.submit(emptyList())
                        addressView.text = address
                        bindCategoryFilters()
                        updateSubtitle()
                        snackbar(getString(R.string.recovered_address, address))
                        loadMessages(silent = false)
                    }.onFailure {
                        showError(getString(R.string.error_session_expired), R.string.new_address) { confirmNewAddress() }
                    }
            }
        }
    }

    private fun applyFilter() {
        val filtered =
            InboxFilter.apply(
                messages = all,
                category = selectedCategory,
                unreadOnly = unreadOnly,
                query = query,
                categoriesEnabled = prefs.categories,
                categoryLabel = { getString(it.labelRes) },
            )
        adapter.submit(filtered)
        val isEmpty = filtered.isEmpty()
        emptyView.visibility = if (isEmpty) View.VISIBLE else View.GONE
        listView.visibility = if (isEmpty) View.INVISIBLE else View.VISIBLE
        if (isEmpty) {
            emptyTitle.text =
                getString(
                    when {
                        query.isNotBlank() -> R.string.no_results
                        unreadOnly -> R.string.no_unread
                        else -> R.string.no_messages
                    },
                )
            emptyHint.visibility = if (query.isBlank()) View.VISIBLE else View.GONE
            if (query.isBlank()) {
                emptyHint.text = getString(if (unreadOnly) R.string.no_unread_hint else R.string.no_messages_hint)
            }
        }
    }

    private fun updateSubtitle() {
        val unread = all.count { !it.seen }
        toolbar.subtitle =
            when {
                all.isEmpty() -> null
                unread > 0 -> resources.getQuantityString(R.plurals.unread_count, unread, unread)
                else -> resources.getQuantityString(R.plurals.messages_count, all.size, all.size)
            }
        footer.visibility = if (all.isEmpty()) View.GONE else View.VISIBLE
        footer.text = resources.getQuantityString(R.plurals.messages_count, all.size, all.size)
    }

    private fun showProgress(visible: Boolean) {
        progress.visibility = if (visible) View.VISIBLE else View.GONE
        if (visible) {
            emptyView.visibility = View.GONE
            errorView.visibility = View.GONE
            listView.visibility = View.INVISIBLE
        }
    }

    /**
     * Retrying only makes sense while the address is still valid, so a dead session replaces the button with the
     * one action that helps: registering a new address.
     */
    private fun showError(
        message: String,
        actionLabel: Int = R.string.retry,
        onAction: (() -> Unit)? = null,
    ) {
        errorText.text = message
        errorView.visibility = View.VISIBLE
        emptyView.visibility = View.GONE
        listView.visibility = View.INVISIBLE
        retryButton.setText(actionLabel)
        retryButton.setOnClickListener { onAction?.invoke() ?: loadMessages(silent = false) }
    }

    private fun showCustomAddressSheet() {
        if (supportFragmentManager.findFragmentByTag(CUSTOM_SHEET_TAG) != null) return
        CustomAddressSheet().show(supportFragmentManager, CUSTOM_SHEET_TAG)
    }

    private fun showQr() {
        val address = prefs.address ?: return
        QrDialog.show(this, address)
    }

    private fun onCustomAddressCreated(address: String) {
        all.clear()
        adapter.showCategories = prefs.categories
        adapter.submit(emptyList())
        updateSubtitle()
        showAddressAnimated(address)
        snackbar(getString(R.string.new_address_created))
        loadMessages(silent = false)
    }

    /** Fades the old address out and the new one in, so the swap is noticeable but calm. */
    private fun showAddressAnimated(address: String) {
        val lift = 6f * resources.displayMetrics.density
        addressView
            .animate()
            .alpha(0f)
            .setDuration(120)
            .withEndAction {
                addressView.text = address
                addressView.translationY = lift
                addressView
                    .animate()
                    .alpha(1f)
                    .translationY(0f)
                    .setDuration(180)
                    .start()
            }.start()
    }

    private fun copyAddress() {
        val address = prefs.address ?: return
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("email", address))
        snackbar(getString(R.string.copied))
    }

    private fun shareAddress() {
        val address = prefs.address ?: return
        val intent =
            Intent(Intent.ACTION_SEND)
                .setType("text/plain")
                .putExtra(Intent.EXTRA_TEXT, address)
        startActivity(Intent.createChooser(intent, getString(R.string.share_address)))
    }

    private fun confirmNewAddress() {
        MaterialAlertDialogBuilder(this)
            .setMessage(R.string.confirm_new_address)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.ok) { _, _ -> createAccount(forceNew = true) }
            .show()
    }

    private fun confirmDeleteAccount() {
        Dialogs.confirmDelete(this, R.string.confirm_delete_account, R.string.delete) {
            val token = prefs.token
            val accountId = prefs.accountId
            prefs.clearAccount()
            all.clear()
            adapter.submit(emptyList())
            updateSubtitle()
            if (token != null && accountId != null) {
                io.execute { runCatching { Api.deleteAccount(token, accountId) } }
            }
            snackbar(getString(R.string.account_deleted))
        }
    }

    private fun chooseDomain() {
        io.execute {
            try {
                val domains = runCatching { DomainStore.refresh(prefs) }.getOrElse { DomainStore.live(prefs) }
                ui {
                    if (domains.isEmpty()) {
                        snackbar(getString(R.string.no_domains))
                        return@ui
                    }
                    val current = domains.indexOf(prefs.domain ?: "").coerceAtLeast(0)
                    MaterialAlertDialogBuilder(this)
                        .setTitle(R.string.change_domain)
                        .setSingleChoiceItems(domains.toTypedArray(), current) { dialog, which ->
                            dialog.dismiss()
                            val picked = domains[which]
                            if (picked != prefs.domain) {
                                prefs.domain = picked
                                createAccount(forceNew = true, preferredDomain = picked)
                            }
                        }.setNegativeButton(R.string.cancel, null)
                        .show()
                }
            } catch (t: Throwable) {
                ui { snackbar(describe(t)) }
            }
        }
    }

    private fun chooseLanguage() {
        val tags = arrayOf("", "ar", "en", "ru", "tr", "de", "zh", "ja", "hi")
        val labels =
            arrayOf(
                getString(R.string.language_system),
                getString(R.string.language_ar),
                getString(R.string.language_en),
                getString(R.string.language_ru),
                getString(R.string.language_tr),
                getString(R.string.language_de),
                getString(R.string.language_zh),
                getString(R.string.language_ja),
                getString(R.string.language_hi),
            )
        val current = tags.indexOf(prefs.language).coerceAtLeast(0)
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.language)
            .setSingleChoiceItems(labels, current) { dialog, which ->
                dialog.dismiss()
                val tag = tags[which]
                if (tag != prefs.language) {
                    prefs.language = tag
                    LocaleSettings.apply(tag)
                }
            }.setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun chooseTheme() {
        val modes =
            intArrayOf(
                AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM,
                AppCompatDelegate.MODE_NIGHT_NO,
                AppCompatDelegate.MODE_NIGHT_YES,
            )
        val labels =
            arrayOf(
                getString(R.string.theme_system),
                getString(R.string.theme_light),
                getString(R.string.theme_dark),
            )
        val current = modes.indexOf(prefs.nightMode).coerceAtLeast(0)
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.theme)
            .setSingleChoiceItems(labels, current) { dialog, which ->
                dialog.dismiss()
                prefs.nightMode = modes[which]
                AppCompatDelegate.setDefaultNightMode(modes[which])
            }.setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun showWelcome() {
        startActivity(Intent(this, WelcomeActivity::class.java).putExtra(WelcomeActivity.EXTRA_REPLAY, true))
    }

    private fun showAbout() {
        startActivity(Intent(this, AboutActivity::class.java))
    }

    private fun openMessage(item: MailSummary) {
        val intent = Intent(this, MessageActivity::class.java)
        intent.putExtra(MessageActivity.EXTRA_ID, item.id)
        startActivity(intent)
    }

    private fun snackbar(message: String) {
        Snackbar.make(findViewById(android.R.id.content), message, Snackbar.LENGTH_SHORT).show()
    }

    /** Lists every provider with the three states the user cares about: working, slow, down. */
    private fun showProviderStatus() {
        val column =
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(20), dp(8), dp(20), dp(8))
            }
        val dialog =
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.provider_status_title)
                .setView(ScrollView(this).apply { addView(column) })
                .setPositiveButton(android.R.string.ok, null)
                .create()
        dialog.show()
        val loading =
            TextView(this).apply {
                text = getString(R.string.provider_status_loading)
                setPadding(0, dp(12), 0, dp(12))
            }
        column.addView(loading)
        Thread {
            val result = runCatching { Api.providers() }
            ui {
                column.removeAllViews()
                result
                    .onSuccess { providers ->
                        if (providers.isEmpty()) {
                            column.addView(TextView(this).apply { text = getString(R.string.provider_status_empty) })
                        } else {
                            providers.forEach { column.addView(providerRow(it)) }
                        }
                    }.onFailure {
                        column.addView(
                            TextView(this).apply {
                                text = getString(R.string.provider_status_failed)
                                setTextColor(Color.RED)
                            },
                        )
                    }
            }
        }.start()
    }

    private fun providerRow(status: ProviderStatus): View {
        val row =
            LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, dp(10), 0, dp(10))
            }
        val name =
            TextView(this).apply {
                text = status.name
                textSize = 16f
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
        val health = ProviderHealth.from(status.status)
        val label =
            when (health) {
                ProviderHealth.WORKING -> R.string.provider_works
                ProviderHealth.SLOW -> R.string.provider_slow
                ProviderHealth.DOWN -> R.string.provider_down
                ProviderHealth.UNKNOWN -> R.string.provider_unknown_state
            }
        val color =
            when (health) {
                ProviderHealth.WORKING -> Color.rgb(46, 125, 50)
                ProviderHealth.SLOW -> Color.rgb(249, 168, 37)
                ProviderHealth.DOWN -> Color.rgb(198, 40, 40)
                ProviderHealth.UNKNOWN -> Color.GRAY
            }
        val state =
            TextView(this).apply {
                text = getString(label)
                setTextColor(color)
                gravity = Gravity.END
                textSize = 14f
            }
        row.addView(name)
        row.addView(state)
        return row
    }

    private fun describe(t: Throwable): String = Failures.message(this, t, providerName())

    /** The provider that owns the address on screen, so an error can name it. */
    private fun providerName(): String {
        val bound = prefs.provider
        if (bound.isNotBlank()) return Providers.displayName(bound)
        return Providers.forAddress(prefs.address)?.displayName ?: Providers.displayName(null)
    }

    private fun randomLocalPart(): String {
        val chars = "abcdefghijklmnopqrstuvwxyz0123456789"
        val builder = StringBuilder("user")
        repeat(6) { builder.append(chars[Random.nextInt(chars.length)]) }
        return builder.toString()
    }

    private fun randomPassword(): String {
        val chars = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789!@#%"
        val builder = StringBuilder()
        repeat(14) { builder.append(chars[Random.nextInt(chars.length)]) }
        return builder.toString()
    }

    private companion object {
        const val REFRESH_INTERVAL_MS = 15_000L
        const val CUSTOM_SHEET_TAG = "custom_address"
    }
}
