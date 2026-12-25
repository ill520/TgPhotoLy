package com.local.tgphotosync

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.text.SpannableString
import android.text.Spanned
import android.text.method.PasswordTransformationMethod
import android.text.style.RelativeSizeSpan
import android.transition.AutoTransition
import android.transition.TransitionManager
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.doOnNextLayout
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import java.text.NumberFormat
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.Executors
import kotlin.math.abs

internal fun AppCompatActivity.offerPauseCatchUp(offer: RealtimeSyncSettings.PauseOffer?) {
    if (offer == null || isFinishing || isDestroyed) return
    AlertDialog.Builder(this)
        .setTitle(R.string.pause_catch_up_title)
        .setMessage(R.string.pause_catch_up_message)
        .setNegativeButton(R.string.pause_catch_up_allow) { _, _ ->
            PinAccess.requestEdit(this) {
                if (!RealtimeSyncSettings.allowCatchUp(this, offer)) {
                    Toast.makeText(this, R.string.pause_catch_up_failed, Toast.LENGTH_LONG).show()
                }
            }
        }
        .setPositiveButton(R.string.pause_catch_up_skip, null)
        .show()
}

internal class SyncSettingsDraft : ViewModel() {
    var token: String? = null
    var historyToken: String? = null
}

class MainActivity : AppCompatActivity(), PinEditor {
    // 底部导航三个入口：主页、记录、设置。其余页面挂在它们下面，页眉显示「返回」。
    private enum class Page(val root: Int, val tab: Int? = null, val parent: Page? = null) {
        HOME(R.id.homeScreen, R.id.navHome),
        OVERVIEW(R.id.overviewScreen, parent = HOME),
        RECORDS(R.id.recordsScreen, R.id.navRecords),
        SETTINGS(R.id.settingsScreen, R.id.navSettings),
        BOT_TOKEN(R.id.botTokenScreen, parent = SETTINGS),
        ADVANCED(R.id.advancedSettingsScreen, parent = SETTINGS),
        PERMISSIONS(R.id.permissionsScreen, parent = ADVANCED),
        GUIDES(R.id.guidesLandingScreen, parent = SETTINGS),
        HELP(R.id.helpScreen, parent = GUIDES),
        DEV_GUIDE(R.id.developerGuideScreen, parent = GUIDES),
        DISCLAIMER(R.id.disclaimerScreen, parent = SETTINGS)
    }

    private data class PageVisit(
        val page: Page,
        val failures: Boolean = false,
        val pending: Boolean = false,
        val logScope: LogMediaScope = LogMediaScope.REALTIME,
        val guideOrigin: Page? = null
    ) {
        fun save() = Bundle().apply {
            putString("selectedPage", page.name)
            putBoolean("failures", failures)
            putBoolean("pending", pending)
            putString("logScope", logScope.name)
            putString("tokenGuideOrigin", guideOrigin?.name)
        }

        companion object {
            fun restore(state: Bundle): PageVisit? {
                val page = Page.entries.firstOrNull { it.name == state.getString("selectedPage") } ?: return null
                return PageVisit(
                    page, state.getBoolean("failures"), state.getBoolean("pending"),
                    LogMediaScope.entries.firstOrNull { it.name == state.getString("logScope") } ?: LogMediaScope.REALTIME,
                    Page.entries.firstOrNull { it.name == state.getString("tokenGuideOrigin") }
                )
            }
        }
    }

    private data class GalleryCounts(
        val images: Int, val videos: Int, val scope: String,
        val uploaded: Int, val skipped: Int, val failed: Int, val filtered: Int, val historyTotal: Int
    )

    private lateinit var etToken: EditText
    private lateinit var etHistoryToken: EditText
    private lateinit var btnSaveHistoryToken: Button
    private lateinit var btnToggleHistoryToken: ImageButton
    private lateinit var historyTokenMessage: TextView
    private lateinit var historyForwardingHost: View
    private lateinit var historyRecordsHost: ViewGroup
    private lateinit var historyForwardingForm: ForwardingForm
    private lateinit var historyRecordScreen: SyncRecordsScreen
    private lateinit var btnStart: Button
    private lateinit var btnStop: Button
    private val homeTotals by lazy { HomeSessionCounts(this) }
    private var preparingHomeSession = false
    private var countingHomeSession = false
    private var nextCountRead = 0L
    private lateinit var sessionCounts: TextView
    private lateinit var btnRealtime: Button
    private lateinit var homeSyncContent: RealtimePhotoSourceControls
    private var recordingAccessReminded = false
    private var shownWarningReasons: List<Int>? = null
    private lateinit var setupChecklist: SetupChecklist
    private var onboarding = Onboarding.State.NEW
    private var setupSeenIncomplete = false
    private lateinit var overviewBackgroundStatus: TextView
    private lateinit var overviewBackgroundDetails: TextView
    private lateinit var homeSyncIndicator: SyncStatusIndicator
    private lateinit var btnSave: Button
    private lateinit var btnToggleToken: ImageButton
    private var tokenGuideOrigin: Page? = null
    private lateinit var btnMediaLocation: Button
    private lateinit var resumeAfterBoot: SwitchCompat
    private lateinit var backgroundStatus: TextView
    private lateinit var syncStatusIndicator: SyncStatusIndicator
    private lateinit var tvStats: TextView
    private lateinit var uploadValue: TextView
    private lateinit var tvProgress: TextView
    private lateinit var pendingCount: TextView
    private lateinit var failedCount: TextView
    private lateinit var skippedCount: TextView
    private lateinit var tvLog: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var tvMediaCounts: TextView
    private lateinit var tvMediaScope: TextView
    private lateinit var photoCount: TextView
    private lateinit var videoCount: TextView
    private lateinit var btnRefreshMediaCounts: Button
    private lateinit var settingsMessage: TextView
    private lateinit var recordScreen: SyncRecordsScreen
    private lateinit var homeTargets: Map<LiveRouteSlot, HomeRealtimeTargetControl>
    private val homeTarget get() = homeTargets.getValue(LiveRouteSlot.FIRST)
    private val botTransfer = OfflineTransferDialog(this,
        available = {
            PinAccess.mayEdit(this) && currentPage == Page.BOT_TOKEN &&
                !SyncService.snapshot.running && !waitingForPermission
        },
        source = {
            BotDraft.from(ForwardingRoutes.usableToken(this, etToken.text.toString()),
                requireNotNull(homeTarget.transferAddress()))
        },
        fill = { incoming ->
            showToken(false)
            etToken.setText(incoming.token)
            homeTarget.fillTransferDraft(incoming.address)
            toast(R.string.transfer_done)
        }
    )
    private lateinit var draft: SyncSettingsDraft
    private var changingTokenFields = false

    private val prefs by lazy { getSharedPreferences(SyncConfig.PREFS_NAME, MODE_PRIVATE) }
    private val uiHandler = Handler(Looper.getMainLooper())
    private val galleryExecutor = Executors.newSingleThreadExecutor()
    private val diagnosticsExecutor = Executors.newSingleThreadExecutor()
    private lateinit var homeTransferAlerts: HomeTransferAlerts
    private var homeAlertsResumed = false
    private val numberFormat = NumberFormat.getIntegerInstance()
    private lateinit var savedToken: String
    private lateinit var savedHistoryToken: String
    private val historyNeedsSave get() = draft.historyToken.orEmpty().trim() != savedHistoryToken
    private var hasConfig = false
    private var configIssue: String? = null
    private var realtimeConfigIssue: String? = null
    private var needsSave = false
    private var currentVisit = PageVisit(Page.HOME)
    private val currentPage get() = currentVisit.page
    private val previousPages = ArrayDeque<PageVisit>()
    private var pageInitialized = false
    private var waitingForPermission = false
    private var pendingRealtimeOnly = false
    private var nextBackgroundCheckAt = 0L
    private var backgroundAccess: BackgroundAccessState? = null
    private var homeWarningCollapsed = false
    private var wasRunning = false
    private var tokenVisible = false
    private var historyTokenVisible = false
    private var updatingBootSwitch = false
    private var guardDialog: AlertDialog? = null
    private var mediaPermissionDialogShowing = false
    private var mediaScan: CancellationSignal? = null
    private var mediaCounts: GalleryCounts? = null
    private var mediaScanFailed = false

    private val mediaPermissions = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        if (hasFullMediaAccess(this)) {
            requestNotificationAndStart()
        } else {
            waitingForPermission = false
            pendingRealtimeOnly = false
            refreshBackgroundAccess(force = true)
            refreshUi()
            showMediaAccessDialog()
        }
    }

    private val mediaLocationPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (!granted) toast(R.string.settings_media_location_denied)
        refreshUi()
    }

    private val notificationPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) startSync() else showNotificationRequired()
    }

    private val refreshTask = object : Runnable {
        override fun run() {
            refreshBackgroundAccess()
            refreshUi()
            uiHandler.postDelayed(this, 500)
        }
    }

    // 欢迎页显示时按返回键：等同于「开始设置」，不会把人困在欢迎页。
    private val welcomeBack = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = closeWelcome(Onboarding.State.CHECKLIST)
    }

    private val backNavigation = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = navigateUp()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        Appearance.applyTheme(this)
        Appearance.current(this).rememberLaunchLook(this)
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        StarArcNavigation.install(this)
        SkinDecor.install(this)
        GlassWindowHelper.enableEdgeToEdge(this)
        bindViews()
        GlassWindowHelper.applyMainInsets(
            findViewById(R.id.mainContentRoot),
            findViewById(R.id.mainHeaderContainer),
            findViewById(R.id.mainPageContainer),
            findViewById(R.id.mainBottomNav)
        )
        draft = ViewModelProvider(this)[SyncSettingsDraft::class.java]
        savedToken = ForwardingRoutes.botToken(this)
        savedHistoryToken = ForwardingRoutes.historyBotToken(this)
        refreshConfig()
        if (draft.token == null) draft.token = savedToken
        if (draft.historyToken == null) draft.historyToken = savedHistoryToken
        needsSave = draft.token?.trim() != savedToken
        populateTokenFields()
        recordScreen = SyncRecordsScreen(this, findViewById(R.id.recordsScreen),
            onPendingReviewChanged = { homeTransferAlerts.refresh() })
        val embeddedRecords = layoutInflater.inflate(R.layout.screen_records, historyRecordsHost, false)
        historyRecordsHost.addView(embeddedRecords)
        historyRecordScreen = SyncRecordsScreen(this, embeddedRecords, LogMediaScope.HISTORY, embedded = true,
            onPendingReviewChanged = { homeTransferAlerts.refresh() })
        onBackPressedDispatcher.addCallback(this, backNavigation)
        historyForwardingForm = ForwardingForm(
            this, historyForwardingHost,
            tokenDraftIssue = { getString(R.string.dashboard_save_before_start).takeIf { historyNeedsSave } },
            onSaved = {
                refreshConfig()
                homeTargets.values.forEach { it.reload() }
                mediaScan?.cancel()
                mediaScan = null
                mediaCounts = null
                scanMediaCounts()
                refreshUi()
            }
        )
        homeTargets = bindLiveRouteSettings(this, findViewById(R.id.realtimeRouteCards), ::hasUnsavedTokenDraft) {
            homeTargets.values.forEach { it.reload() }
            refreshConfig()
            refreshUi()
        }
        bindActions()
        setupOnboarding()
        StarryDecor.decorateHome(this)
        if (StarryDecor.isActive(this)) {
            flight = findViewById<StarFlightScene>(R.id.homeScreen).also {
                it.bind(savedInstanceState?.getBoolean("flightStarted") == true)
            }
        }
        bindContactActions(savedInstanceState?.getBoolean("contactsExpanded") == true)
        SyncContinuity.ensureSyncNotificationChannel(this)
        waitingForPermission = savedInstanceState?.getBoolean("permissionPending") ?: false
        pendingRealtimeOnly = savedInstanceState?.getBoolean("pendingRealtimeOnly") ?: false
        if (savedInstanceState?.getBoolean("homeWarningCollapsed") == true) {
            setHomeWarningCollapsed(true)
        }
        savedInstanceState?.getBundle("previousPages")?.let { history ->
            repeat(history.size()) { index ->
                history.getBundle(index.toString())?.let(PageVisit::restore)?.let(previousPages::addLast)
            }
        }
        val visit = savedInstanceState?.getBundle("currentVisit")?.let(PageVisit::restore)
            ?: savedInstanceState?.let(PageVisit::restore) ?: PageVisit(Page.HOME)
        renderPage(visit, scanOverview = false)
    }

    private fun bindViews() {
        etToken = findViewById(R.id.etToken)
        etHistoryToken = findViewById(R.id.etHistoryToken)
        btnSaveHistoryToken = findViewById(R.id.btnSaveHistoryToken)
        btnToggleHistoryToken = findViewById(R.id.btnToggleHistoryToken)
        historyTokenMessage = findViewById(R.id.historyTokenMessage)
        historyForwardingHost = findViewById(R.id.historyForwardingHost)
        historyRecordsHost = findViewById(R.id.historyRecordsHost)
        btnStart = findViewById(R.id.btnStart)
        btnStop = findViewById(R.id.btnStop)
        btnRealtime = findViewById(R.id.btnOverviewRealtime)
        sessionCounts = findViewById(R.id.tvHomeSessionCounts)
        val content = findViewById<View>(R.id.homeSyncContent)
        homeSyncContent = RealtimePhotoSourceControls(content, onChange = ::refreshUi)
        homeTransferAlerts = HomeTransferAlerts(this, diagnosticsExecutor, ::openTransferLog)
        overviewBackgroundStatus = findViewById(R.id.tvOverviewBackgroundStatus)
        overviewBackgroundDetails = findViewById(R.id.tvOverviewBackgroundDetails)
        homeSyncIndicator = findViewById(R.id.homeSyncIndicator)
        // 首次收到会话状态前不显示共用指示器默认的暂停图标，也不占用计数行。
        homeSyncIndicator.isVisible = false
        sessionCounts.isVisible = false
        btnSave = findViewById(R.id.btnSaveSettings)
        btnToggleToken = findViewById(R.id.btnToggleToken)
        btnMediaLocation = findViewById(R.id.btnMediaLocation)
        resumeAfterBoot = findViewById(R.id.swResumeAfterBoot)
        backgroundStatus = findViewById(R.id.tvBackgroundStatus)
        findViewById<View>(R.id.mediaLocationSettings).isVisible = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
        syncStatusIndicator = findViewById(R.id.syncStatusIndicator)
        tvStats = findViewById(R.id.tvStats)
        uploadValue = findViewById(R.id.tvUploadValue)
        tvProgress = findViewById(R.id.tvProgress)
        pendingCount = findViewById(R.id.pendingCount)
        failedCount = findViewById(R.id.failedCount)
        skippedCount = findViewById(R.id.skippedCount)
        tvLog = findViewById(R.id.tvLog)
        progressBar = findViewById(R.id.syncProgress)
        tvMediaCounts = findViewById(R.id.tvMediaCounts)
        tvMediaScope = findViewById(R.id.tvMediaScope)
        photoCount = findViewById(R.id.photoCount)
        videoCount = findViewById(R.id.videoCount)
        btnRefreshMediaCounts = findViewById(R.id.btnRefreshMediaCounts)
        settingsMessage = findViewById(R.id.settingsMessage)
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        GlassWindowHelper.dismissKeyboardOnOutsideTap(this, ev)
        return super.dispatchTouchEvent(ev)
    }

    private fun bindActions() {
        btnStart.setOnClickListener {
            GlassWindowHelper.tapFeedback(it)
            validateAndRequestPermissions()
        }
        btnStop.setOnClickListener {
            GlassWindowHelper.tapFeedback(it)
            SyncService.pauseHistory(this)
        }
        findViewById<View>(R.id.btnEndHistoryPriority).setOnClickListener {
            if (SyncService.realtimeWaitingForHistory) {
                // 运行中由同步服务自行切换，正在发送的请求照常收取回执。
                AlertDialog.Builder(this).setTitle(R.string.end_history_priority)
                    .setMessage(R.string.end_history_priority_running)
                    .setNegativeButton(R.string.cancel_action, null)
                    .setPositiveButton(R.string.end_history_priority) { _, _ ->
                        SyncService.endHistoryPriority(this)
                        refreshUi()
                    }.show()
                return@setOnClickListener
            }
            AlertDialog.Builder(this).setTitle(R.string.end_history_priority)
                .setMessage(R.string.end_history_priority_confirm)
                .setNegativeButton(R.string.cancel_action, null)
                .setPositiveButton(R.string.end_history_priority) { _, _ ->
                    if (SyncService.withPausedSync { SyncContinuity.recordHistoryCompleted(this) } != true)
                        toast(R.string.end_history_priority_failed)
                    refreshUi()
                }.show()
        }
        btnRealtime.setOnClickListener {
            GlassWindowHelper.tapFeedback(it)
            when {
                homePhotosRunning() -> toggleRealtimeSync()
                else -> requestHomeStart()
            }
        }
        btnSave.setOnClickListener {
            GlassWindowHelper.tapFeedback(it)
            saveSettings()
        }
        btnToggleToken.setOnClickListener { showToken(!tokenVisible) }
        findViewById<View>(R.id.btnBotExport).setOnClickListener {
            showToken(false)
            botTransfer.export()
        }
        findViewById<View>(R.id.btnBotImport).setOnClickListener {
            showToken(false)
            botTransfer.restore()
        }
        findViewById<View>(R.id.btnRealtimeTokenGuide).setOnClickListener { openTokenGuide(Page.BOT_TOKEN) }
        findViewById<View>(R.id.btnHistoryTokenGuide).setOnClickListener { openTokenGuide(Page.OVERVIEW) }
        ViewCompat.setAccessibilityHeading(findViewById(R.id.tokenGuideHeading), true)
        findViewById<View>(R.id.btnGuideBotFather).setOnClickListener { openExternalLink("https://t.me/BotFather") }
        findViewById<View>(R.id.btnGuideReturnToToken).setOnClickListener { returnToTokenField() }
        btnSaveHistoryToken.setOnClickListener {
            GlassWindowHelper.tapFeedback(it)
            saveSettings(realtimeOnly = false)
        }
        btnToggleHistoryToken.setOnClickListener { showHistoryToken(!historyTokenVisible) }
        btnMediaLocation.setOnClickListener { manageMediaLocationPermission() }
        findViewById<View>(R.id.btnForwardingSettings).setOnClickListener {
            if (historyForwardingHost.isVisible) {
                historyForwardingHost.isVisible = false
            } else openForwardingSettings()
        }
        for (id in listOf(R.id.btnBackgroundHealth, R.id.btnOverviewBackgroundHealth, R.id.btnHomeWarningSettings)) {
            findViewById<View>(id).setOnClickListener { openBackgroundHealth() }
        }
        bindHomeWarningActions()
        findViewById<View>(R.id.btnRealtimeSettings).setOnClickListener {
            hideKeyboard()
            showToken(false)
            showPage(Page.SETTINGS)
        }
        findViewById<View>(R.id.btnHomeLiveRouteSettings).setOnClickListener {
            showPage(Page.SETTINGS)
        }
        bindNoticeSettings()
        syncBootSwitch()
        resumeAfterBoot.setOnCheckedChangeListener { _, enabled ->
            if (updatingBootSwitch) return@setOnCheckedChangeListener
            if (!SyncContinuity.setEnabled(this, enabled)) {
                toast(R.string.background_optout_write_failed)
                syncBootSwitch()
            }
            refreshBackgroundAccess(force = true)
            updateBackgroundStatus(SyncService.snapshot.running)
        }
        findViewById<View>(R.id.btnBackgroundBatterySettings).setOnClickListener {
            try {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (_: ActivityNotFoundException) {
                openMediaSettings()
            } catch (_: SecurityException) {
                openMediaSettings()
            }
        }
        findViewById<View>(R.id.tvRedmiBackgroundHelp).isVisible =
            Build.MANUFACTURER.equals("xiaomi", ignoreCase = true) ||
                Build.BRAND.equals("redmi", ignoreCase = true) || Build.BRAND.equals("poco", ignoreCase = true)
        for (page in Page.entries) {
            page.tab?.let { id -> findViewById<View>(id).setOnClickListener { selectTab(page) } }
        }
        findViewById<View>(R.id.navOverview).setOnClickListener { showPage(Page.OVERVIEW) }
        findViewById<View>(R.id.navHelp).setOnClickListener { showPage(Page.GUIDES) }
        findViewById<View>(R.id.navDisclaimer).setOnClickListener { showPage(Page.DISCLAIMER) }
        findViewById<View>(R.id.btnNavigateUp).setOnClickListener { onBackPressedDispatcher.onBackPressed() }
        findViewById<View>(R.id.btnFailureRecords).setOnClickListener { openHistoryRecords(failures = true) }
        findViewById<View>(R.id.btnHistoryRecords).setOnClickListener {
            if (historyRecordsHost.isVisible) historyRecordsHost.isVisible = false
            else openHistoryRecords()
        }
        btnRefreshMediaCounts.setOnClickListener { scanMediaCounts() }
        findViewById<View>(R.id.btnTargetQueue).setOnClickListener {
            val details = SyncService.snapshot.targetQueueDetails(this) ?: getString(R.string.transfer_target_queue_empty)
            AlertDialog.Builder(this).setTitle(R.string.transfer_target_queue)
                .setMessage(details).setPositiveButton(R.string.start_guard_understood, null).show()
        }
        findViewById<androidx.appcompat.widget.SwitchCompat>(R.id.swNativeMotionPhotos).apply {
            isChecked = MotionPhotoDelivery.nativeEnabled(this@MainActivity)
            setOnCheckedChangeListener { _, enabled -> MotionPhotoDelivery.setNative(this@MainActivity, enabled) }
        }
        findViewById<androidx.appcompat.widget.SwitchCompat>(R.id.swRestorableVolumes).apply {
            isChecked = SplitArchive.restorable(this@MainActivity)
            setOnCheckedChangeListener { _, enabled -> SplitArchive.setRestorable(this@MainActivity, enabled) }
        }
        findViewById<androidx.appcompat.widget.SwitchCompat>(R.id.swOriginalAttachment).apply {
            isVisible = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
            isChecked = GalleryAttachmentAccess.current(this@MainActivity).original
            setOnCheckedChangeListener { _, enabled ->
                GalleryAttachmentAccess.select(this@MainActivity, enabled)
                if (enabled && !hasPhotoLocationAccess(this@MainActivity)) manageMediaLocationPermission()
            }
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            findViewById<TextView>(R.id.attachmentPrivacyHelp).setText(R.string.attachment_privacy_legacy)
        }
        renderUploadNetwork()
        findViewById<View>(R.id.btnUploadNetwork).setOnClickListener { chooseUploadNetwork() }
        findViewById<View>(R.id.btnWatermark).setOnClickListener {
            startActivity(Intent(this, WatermarkActivity::class.java))
        }
        findViewById<View>(R.id.btnRecordsMove).setOnClickListener {
            if (PinAccess.appOpen) startActivity(Intent(this, RecordsMoveActivity::class.java))
        }
        findViewById<View>(R.id.btnAddTile).setOnClickListener { SyncTileService.offer(this) }
        findViewById<View>(R.id.btnSettingsLocks).setOnClickListener { PinPrompts.settings(this) }
        findViewById<View>(R.id.btnRecordingHistory).setOnClickListener {
            if (PinAccess.appOpen) startActivity(Intent(this, RecordingHistoryActivity::class.java))
        }
        findViewById<View>(R.id.btnUnlockToken).setOnClickListener { PinAccess.requestEdit(this) }
        findViewById<View>(R.id.btnUnlockHistory).setOnClickListener { PinAccess.requestEdit(this) }
        findViewById<View>(R.id.btnSettingsBotToken).setOnClickListener {
            showPage(Page.BOT_TOKEN)
            PinAccess.requestEdit(this)
        }
        findViewById<View>(R.id.btnSettingsCustomize).setOnClickListener {
            startActivity(Intent(this, CustomizeActivity::class.java))
        }
        findViewById<View>(R.id.btnSettingsAppIcon).setOnClickListener { chooseAppIcon() }
        findViewById<Button>(R.id.btnSettingsLanguage).setOnClickListener { chooseLanguage() }
        findViewById<View>(R.id.btnSettingsAdvanced).setOnClickListener {
            AdvancedToolsGate.open(this) { showPage(Page.ADVANCED) }
        }
        findViewById<View>(R.id.btnAdvancedLargeFile).setOnClickListener {
            AdvancedToolsGate.open(this) { startActivity(LargeFileActivity.intent(this)) }
        }
        findViewById<View>(R.id.btnAdvancedSecondRoute).setOnClickListener {
            AdvancedToolsGate.open(this) { startActivity(SecondRouteActivity.intent(this)) }
        }
        findViewById<View>(R.id.btnLockAdvanced).setOnClickListener {
            AdvancedToolsGate.lock()
            previousPages.removeAll { it.page == Page.ADVANCED || it.page == Page.PERMISSIONS }
            navigateUp()
        }
        findViewById<View>(R.id.btnAdvancedTelegramNetwork).setOnClickListener {
            startActivity(Intent(this, TelegramNetworkActivity::class.java))
        }
        findViewById<View>(R.id.btnAdvancedPermissions).setOnClickListener { showPage(Page.PERMISSIONS) }
        findViewById<View>(R.id.btnUserGuide).setOnClickListener { openTokenGuide() }
        findViewById<View>(R.id.btnReopenSetup).setOnClickListener { reopenSetupChecklist() }
        findViewById<View>(R.id.btnDeveloperGuide).setOnClickListener { showPage(Page.DEV_GUIDE) }
        for (id in listOf(R.id.btnOverviewPermissions, R.id.btnMediaPermissions)) {
            findViewById<View>(id).setOnClickListener { openMediaSettings() }
        }
        findViewById<View>(R.id.btnNotificationSettings).setOnClickListener {
            startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName))
        }
        etToken.doAfterTextChanged { onDraftEdited() }
        etHistoryToken.doAfterTextChanged { onDraftEdited(realtimeOnly = false) }
        etToken.setOnEditorActionListener { _, actionId, _ ->
            if (actionId != EditorInfo.IME_ACTION_DONE) return@setOnEditorActionListener false
            saveSettings()
            true
        }
        etHistoryToken.setOnEditorActionListener { _, actionId, _ ->
            if (actionId != EditorInfo.IME_ACTION_DONE) return@setOnEditorActionListener false
            saveSettings(realtimeOnly = false)
            true
        }
        val appearance = Appearance.current(this)
        val nextAppearance = appearance.next
        findViewById<Button>(R.id.btnCycleTheme).apply {
            text = getString(R.string.settings_appearance_row, getString(appearance.label))
            setCompoundDrawablesRelativeWithIntrinsicBounds(appearance.icon, 0, R.drawable.ic_row_chevron, 0)
            contentDescription = getString(
                R.string.theme_switch_description,
                getString(appearance.label),
                getString(nextAppearance.label)
            )
            setOnClickListener {
                isEnabled = false
                nextAppearance.select(this@MainActivity)
            }
        }
        val appVersion = packageManager.getPackageInfo(packageName, 0).versionName.orEmpty()
        findViewById<TextView>(R.id.drawerVersion).text = getString(R.string.drawer_version, appVersion.replace("-lite", ""), getString(R.string.edition_name))
    }

    /** 点底部导航：切到该入口的首页；已在该首页时滚回顶部。 */
    private fun selectTab(page: Page) {
        if (historyForwardingForm.isSaving) return
        if (currentPage == page) {
            (findViewById<View>(page.root) as? ScrollView)?.smoothScrollTo(0, 0)
            return
        }
        hideKeyboard()
        previousPages.clear()
        renderPage(PageVisit(page), scanOverview = false)
    }

    private fun openForwardingSettings() {
        showPage(Page.OVERVIEW, scanOverview = false)
        hideKeyboard()
        showToken(false)
        PinAccess.requestEdit(this) {
            historyForwardingHost.isVisible = true
            historyForwardingForm.refresh()
            scrollToHistorySection(historyForwardingHost)
        }
    }

    private fun openHistoryRecords(failures: Boolean = false, pending: Boolean = false) {
        showPage(Page.OVERVIEW, scanOverview = false)
        historyRecordsHost.isVisible = true
        historyRecordScreen.show(failures = failures, pending = pending)
        scrollToHistorySection(historyRecordsHost, revealAll = true)
    }

    private fun openRealtimeTargetSettings() = openRealtimeTargetSettings(LiveRouteSlot.FIRST)

    private fun openRealtimeTargetSettings(slot: LiveRouteSlot) {
        showPage(Page.SETTINGS)
        PinAccess.requestEdit(this) { homeTargets.getValue(slot).focusTarget() }
    }

    private fun openTransferLog(alert: TransferAlert) {
        val pending = alert.status == "pending"
        when (val scope = alert.source.galleryScope) {
            LogMediaScope.HISTORY -> {
                openHistoryRecords(pending = pending)
                historyRecordScreen.showTransferAlert(alert)
            }
            LogMediaScope.REALTIME, LogMediaScope.LEGACY -> {
                showPage(Page.RECORDS, pending = pending, logScope = scope)
                recordScreen.showTransferAlert(alert)
            }
        }
    }

    private fun scrollToHistorySection(section: View, revealAll: Boolean = false) {
        fun reveal(view: View) {
            val height = if (revealAll) view.height else
                (160 * resources.displayMetrics.density).toInt().coerceAtMost(view.height)
            if (view.isShown) view.requestRectangleOnScreen(Rect(0, 0, view.width, height))
        }
        if (section.isLayoutRequested || !section.isLaidOut) section.doOnNextLayout(::reveal)
        else section.post { reveal(section) }
    }

    private fun bindContactActions(initiallyExpanded: Boolean) {
        val toggle = findViewById<View>(R.id.btnContact)
        val contacts = findViewById<View>(R.id.drawerContactLinks)

        fun render(expanded: Boolean) {
            contacts.isVisible = expanded
            toggle.isActivated = expanded
            ViewCompat.setStateDescription(toggle, getString(
                if (expanded) R.string.contact_expanded else R.string.contact_collapsed
            ))
        }

        render(initiallyExpanded)
        toggle.setOnClickListener {
            val expand = !toggle.isActivated
            TransitionManager.beginDelayedTransition(contacts.parent as ViewGroup, AutoTransition().setDuration(160L))
            render(expand)
            if (expand) {
                contacts.doOnNextLayout { links ->
                    if (toggle.isActivated && links.isShown) {
                        links.requestRectangleOnScreen(Rect(0, 0, links.width, links.height))
                    }
                }
            }
        }
        findViewById<View>(R.id.btnContactTelegram).setOnClickListener { openExternalLink("https://t.me/lanyuan") }
        findViewById<View>(R.id.btnContactX).setOnClickListener { openExternalLink("https://x.com/seaskyfor") }
    }

    private fun openExternalLink(url: String) {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
        try {
            startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            toast(R.string.external_link_unavailable)
        } catch (_: SecurityException) {
            toast(R.string.external_link_unavailable)
        }
    }

    private fun openTokenGuide(source: Page? = null) {
        showPage(Page.HELP, guideOrigin = source)
        val guide = findViewById<ScrollView>(R.id.helpScreen)
        guide.post { guide.scrollTo(0, 0) }
    }

    private fun returnToTokenField() {
        val page = tokenGuideOrigin ?: Page.OVERVIEW
        if (tokenGuideOrigin != null) navigateUp() else showPage(page, scanOverview = false)
        val field = if (page == Page.OVERVIEW) etHistoryToken else etToken
        PinAccess.requestEdit(this) {
            field.post {
                if (!PinAccess.mayEdit(this)) return@post
                field.requestFocus()
                field.requestRectangleOnScreen(Rect(0, 0, field.width, field.height), true)
            }
        }
    }

    private fun navigateUp() {
        val previous = previousPages.removeLastOrNull()
            ?: PageVisit(tokenGuideOrigin ?: currentPage.parent ?: Page.HOME)
        renderPage(previous, scanOverview = false)
    }

    private fun goHome() {
        previousPages.clear()
        renderPage(PageVisit(Page.HOME), scanOverview = false)
    }

    private fun showPage(
        page: Page, failures: Boolean = false, scanOverview: Boolean = true,
        pending: Boolean = false, logScope: LogMediaScope = LogMediaScope.REALTIME, guideOrigin: Page? = null
    ) {
        if (page != currentPage) previousPages.addLast(currentVisit)
        renderPage(PageVisit(page, failures, pending, logScope, guideOrigin), scanOverview)
    }

    /** 设置页第一行直接显示机器人令牌是否已填写，没填时用醒目的颜色提示。 */
    private fun renderSettingsTokenStatus() {
        val ready = ForwardingRoutes.botToken(this).isNotEmpty()
        findViewById<TextView>(R.id.settingsBotTokenStatus).apply {
            setText(if (ready) R.string.settings_token_ready else R.string.settings_token_missing)
            setTextColor(getColor(if (ready) R.color.app_muted else R.color.app_danger))
        }
    }

    private fun renderPage(visit: PageVisit, scanOverview: Boolean) {
        val page = visit.page
        if ((page == Page.ADVANCED || page == Page.PERMISSIONS) && !AdvancedToolsGate.enabled) {
            previousPages.removeAll { it.page == Page.ADVANCED || it.page == Page.PERMISSIONS }
            if (previousPages.lastOrNull()?.page == Page.SETTINGS) previousPages.removeLast()
            renderPage(PageVisit(Page.SETTINGS), false)
            return
        }
        tokenGuideOrigin = visit.guideOrigin.takeIf { page == Page.HELP }
        if (page == Page.HELP) findViewById<Button>(R.id.btnGuideReturnToToken).setText(when (tokenGuideOrigin) {
            Page.OVERVIEW -> R.string.token_guide_return_history
            Page.BOT_TOKEN -> R.string.token_guide_return_realtime
            else -> R.string.token_guide_go_to_field
        })
        val animateSwitch = pageInitialized && page != currentPage
        if (animateSwitch) PinAccess.leavePage(this)
        pageInitialized = true
        if (page != Page.SETTINGS) homeTargets.values.forEach { it.cancel() }
        if (page != Page.BOT_TOKEN) {
            botTransfer.dismiss()
            showToken(false)
            hideKeyboard()
        }
        if (page != Page.OVERVIEW) showHistoryToken(false)
        val tabPage = generateSequence(page) { it.parent }.last()
        for (target in Page.entries) {
            val view = findViewById<View>(target.root)
            val show = page == target
            view.animate().cancel()
            view.isVisible = show
            if (show && animateSwitch) {
                view.alpha = 0.90f
                view.translationY = 8f * resources.displayMetrics.density
                view.animate()
                    .alpha(1f)
                    .translationY(0f)
                    .setDuration(140L)
                    .setInterpolator(DecelerateInterpolator())
                    .start()
            } else {
                view.alpha = 1f
                view.translationY = 0f
            }
            target.tab?.let { findViewById<View>(it).isSelected = target == tabPage }
        }
        currentVisit = visit
        if (PinStore.any()) renderPinControls()
        if (page == Page.BOT_TOKEN) renderTokenFeedback()
        if (page == Page.SETTINGS) renderSettingsTokenStatus()
        if (page == Page.OVERVIEW) renderTokenFeedback(realtimeOnly = false)
        findViewById<View>(R.id.tvHomeHeading).isVisible =
            page == Page.HOME && resources.getBoolean(R.bool.ui_show_home_heading) && flight?.running != true
        // 下级页面显示「返回」；从别处的链接跳到「记录」「设置」时也显示，方便原路返回。点底部导航进入的首页不显示。
        findViewById<View>(R.id.subpageHeader).isVisible =
            page != Page.HOME && (page.parent != null || previousPages.isNotEmpty())
        backNavigation.isEnabled = page != Page.HOME
        if (page == Page.HOME) {
            homeSyncContent.reload()
        }
        if (page == Page.HOME || page == Page.SETTINGS) {
            refreshConfig()
            homeTargets.values.forEach { it.reload() }
        }
        if (page == Page.RECORDS) {
            recordScreen.show(failures = visit.failures, pending = visit.pending, scope = visit.logScope)
        }
        if (page == Page.OVERVIEW && scanOverview && !SyncService.snapshot.running) scanMediaCounts()
        refreshUi()
    }


    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("flightStarted", flight?.started == true)
        outState.putBundle("currentVisit", currentVisit.save())
        outState.putBundle("previousPages", Bundle().apply {
            previousPages.forEachIndexed { index, visit -> putBundle(index.toString(), visit.save()) }
        })
        outState.putBoolean("permissionPending", waitingForPermission)
        outState.putBoolean("pendingRealtimeOnly", pendingRealtimeOnly)
        outState.putBoolean("homeWarningCollapsed", homeWarningCollapsed)
        outState.putBoolean("contactsExpanded", findViewById<View>(R.id.btnContact).isActivated)
        super.onSaveInstanceState(outState)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (PinAccess.appOpen && lifecycle.currentState == androidx.lifecycle.Lifecycle.State.RESUMED) {
            handleNavigationIntent(intent)
        }
    }

    private fun handleNavigationIntent(intent: Intent?) {
        if (intent?.getBooleanExtra(EXTRA_OPEN_HOME, false) == true) {
            intent.removeExtra(EXTRA_OPEN_HOME)
            goHome()
            if (LiveSyncSwitch.takeHomeRequest() && !homePhotosRunning()) requestHomeStart()
        } else if (intent?.getBooleanExtra(SyncService.EXTRA_REJECTED_TARGET, false) == true) {
            val realtime = intent.getStringExtra(SyncService.EXTRA_LOG_SCOPE) == LogMediaScope.REALTIME.name
            intent.removeExtra(SyncService.EXTRA_REJECTED_TARGET)
            intent.removeExtra(SyncService.EXTRA_SHOW_LOG)
            intent.removeExtra(SyncService.EXTRA_LOG_SCOPE)
            if (realtime && !RealtimeSyncSettings.load(this).useHistory) openRealtimeTargetSettings()
            else openForwardingSettings()
        } else if (intent?.getBooleanExtra(SyncService.EXTRA_REJECTED_TOKEN, false) == true) {
            val realtime = intent.getStringExtra(SyncService.EXTRA_LOG_SCOPE) != LogMediaScope.HISTORY.name
            intent.removeExtra(SyncService.EXTRA_REJECTED_TOKEN)
            intent.removeExtra(SyncService.EXTRA_LOG_SCOPE)
            intent.removeExtra(SyncService.EXTRA_SHOW_LOG)
            val token = if (realtime) savedToken else savedHistoryToken
            val reason = ForwardingRoutes.credentialRejection(this, token)
            if (reason != null) openSettingsForToken(realtime, reason, error = true)
            else showPage(if (realtime) Page.BOT_TOKEN else Page.OVERVIEW, scanOverview = false)
        } else if (intent?.getBooleanExtra(SyncService.EXTRA_SHOW_LOG, false) == true) {
            intent.removeExtra(SyncService.EXTRA_SHOW_LOG)
            val scope = LogMediaScope.entries.firstOrNull { it.name == intent.getStringExtra(SyncService.EXTRA_LOG_SCOPE) }
                ?: LogMediaScope.REALTIME
            val pending = intent.getBooleanExtra(SyncService.EXTRA_LOG_PENDING, false)
            intent.removeExtra(SyncService.EXTRA_LOG_SCOPE)
            intent.removeExtra(SyncService.EXTRA_LOG_PENDING)
            if (scope == LogMediaScope.HISTORY) openHistoryRecords(failures = !pending, pending = pending)
            else showPage(Page.RECORDS, failures = !pending, pending = pending, logScope = scope)
        }
    }

    private fun primaryAllowed() = PinAccess.mayEdit(this) &&
        (!PinStore.enabled(PinKind.ROUTES) || currentPage == Page.BOT_TOKEN)

    private fun historyAllowed() = PinAccess.mayEdit(this) &&
        (!PinStore.enabled(PinKind.ROUTES) || currentPage == Page.OVERVIEW)

    // A locked EditText must have no secret to select, copy, autofill or restore.
    private fun populateTokenFields() {
        changingTokenFields = true
        try {
            val primary = if (primaryAllowed()) draft.token.orEmpty() else ""
            val history = if (historyAllowed()) draft.historyToken.orEmpty() else ""
            if (etToken.text.toString() != primary) etToken.setText(primary)
            if (etHistoryToken.text.toString() != history) etHistoryToken.setText(history)
        } finally {
            changingTokenFields = false
        }
    }

    override fun refreshPinAccess() {
        if (!::homeTargets.isInitialized) return
        renderPinControls()
        if (!PinAccess.appOpen || isFinishing || isDestroyed) return
        if (primaryAllowed()) renderTokenFeedback()
        if (historyAllowed()) renderTokenFeedback(realtimeOnly = false)
        refreshUi()
    }

    private fun renderPinControls() {
        val primary = primaryAllowed()
        val history = historyAllowed()
        if (!primary) {
            showToken(false)
            botTransfer.dismiss()
        }
        if (!history) {
            showHistoryToken(false)
            historyForwardingHost.isVisible = false
            historyForwardingForm.lock()
        }
        if (!PinAccess.mayEdit(this)) homeTargets.values.forEach { it.cancel() }
        populateTokenFields()
        listOf(R.id.primaryTokenEditor, R.id.btnRealtimeSettings, R.id.transferCaption,
            R.id.btnBotExport, R.id.btnBotImport).forEach { findViewById<View>(it).isVisible = primary }
        findViewById<View>(R.id.btnUnlockToken).isVisible = !primary
        findViewById<View>(R.id.historyTokenEditor).isVisible = history
        findViewById<View>(R.id.btnUnlockHistory).isVisible = !history
        renderRouteLock()
        updateTokenWindowSecurity()
    }

    private fun refreshDraft() {
        if (primaryAllowed()) draft.token = etToken.text.toString()
        needsSave = draft.token?.trim() != savedToken
        if (historyAllowed()) draft.historyToken = etHistoryToken.text.toString()
    }

    private fun onDraftEdited(realtimeOnly: Boolean = true) {
        if (changingTokenFields || !PinAccess.mayEdit(this)) return
        refreshDraft()
        renderTokenFeedback(realtimeOnly)
        if (!realtimeOnly) historyForwardingForm.refresh()
        refreshUi()
    }

    private fun renderTokenFeedback(realtimeOnly: Boolean = true) {
        val status = if (realtimeOnly) settingsMessage else historyTokenMessage
        val text = (if (realtimeOnly) draft.token else draft.historyToken).orEmpty().trim()
        val rejected = ForwardingRoutes.credentialRejection(this, text)
        if (rejected != null) {
            status.renderFieldFeedback(rejected, FieldFeedback.ERROR)
            return
        }
        val valid = runCatching { SyncConfig.validateToken(text) }.isSuccess
        val unsaved = if (realtimeOnly) needsSave else historyNeedsSave
        val message = when {
            text.isEmpty() -> R.string.token_field_empty
            !valid -> R.string.token_field_invalid
            unsaved -> R.string.token_field_valid_draft
            else -> R.string.token_field_valid_saved
        }
        status.renderFieldFeedback(getString(message),
            if (valid) FieldFeedback.SUCCESS else FieldFeedback.ERROR)
    }

    private fun refreshConfig() {
        configIssue = try { SyncMode.HISTORY_ONLY.startupConfig(this, restoring = false); null }
        catch (error: IllegalArgumentException) { error.message ?: getString(R.string.dashboard_need_config) }
        hasConfig = configIssue == null
        realtimeConfigIssue = try { RealtimeSyncSettings.activeConfig(this); null }
        catch (error: IllegalArgumentException) { error.message ?: getString(R.string.home_target_configure) }
    }

    internal fun hasUnsavedTokenDraft(): Boolean = needsSave

    private fun saveSettings(quiet: Boolean = false, realtimeOnly: Boolean = true): Boolean {
        if (SyncService.snapshot.running || waitingForPermission) return false
        if (!(if (realtimeOnly) primaryAllowed() else historyAllowed())) {
            showPage(if (realtimeOnly) Page.BOT_TOKEN else Page.OVERVIEW, scanOverview = false)
            PinAccess.requestEdit(this) { saveSettings(quiet, realtimeOnly) }
            return false
        }
        val input = if (realtimeOnly) etToken else etHistoryToken
        val token = try { ForwardingRoutes.usableToken(this, input.text.toString()) }
        catch (_: IllegalArgumentException) {
            renderTokenFeedback(realtimeOnly)
            return false
        }
        if (!ForwardingRoutes.saveBotToken(this, token, history = !realtimeOnly)) {
            setSettingsMessage(getString(R.string.forwarding_token_save_error), error = true, realtimeOnly = realtimeOnly)
            return false
        }
        if (realtimeOnly) savedToken = token else savedHistoryToken = token
        refreshConfig()
        refreshDraft()
        homeTargets.values.forEach { it.reload() }
        historyForwardingForm.refresh()
        showToken(false)
        showHistoryToken(false)
        hideKeyboard()
        renderTokenFeedback(realtimeOnly)
        refreshUi()
        if (quiet) toast(R.string.start_guard_token_saved_notice)
        return true
    }

    private fun setSettingsMessage(message: String, error: Boolean = false, realtimeOnly: Boolean = true) {
        val status = if (realtimeOnly) settingsMessage else historyTokenMessage
        status.renderFieldFeedback(message, if (error) FieldFeedback.ERROR else FieldFeedback.INFO)
    }

    private fun showToken(show: Boolean) {
        if (show && !primaryAllowed()) return
        if (show == tokenVisible) return
        tokenVisible = show
        val position = etToken.selectionEnd.coerceAtLeast(0)
        etToken.transformationMethod = if (show) null else PasswordTransformationMethod.getInstance()
        etToken.setSelection(position.coerceAtMost(etToken.length()))
        btnToggleToken.isActivated = show
        btnToggleToken.contentDescription = getString(if (show) R.string.token_mask_action else R.string.token_reveal_action)
        updateTokenWindowSecurity()
    }

    private fun showHistoryToken(show: Boolean) {
        if (show && !historyAllowed()) return
        if (show == historyTokenVisible) return
        historyTokenVisible = show
        val position = etHistoryToken.selectionEnd.coerceAtLeast(0)
        etHistoryToken.transformationMethod = if (show) null else PasswordTransformationMethod.getInstance()
        etHistoryToken.setSelection(position.coerceAtMost(etHistoryToken.length()))
        btnToggleHistoryToken.isActivated = show
        btnToggleHistoryToken.contentDescription = getString(if (show) R.string.token_mask_action else R.string.token_reveal_action)
        updateTokenWindowSecurity()
    }

    // 令牌以明文显示时禁止截屏，最近任务缩略图也不会留下令牌。
    private fun updateTokenWindowSecurity() {
        if (tokenVisible || historyTokenVisible || PinStore.any()) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
    }

    private fun hideKeyboard() {
        val focused = currentFocus ?: return
        getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(focused.windowToken, 0)
        focused.clearFocus()
    }

    private fun openMediaSettings() {
        startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
    }

    // 主页只代表窗口 1：后台会话可能仅为第二转发方向运行，此时主页仍视为「未开启」。
    private fun homePhotosRunning(): Boolean = SyncService.snapshot.let {
        it.running && it.mode != SyncMode.HISTORY_ONLY && RealtimeSyncSettings.load(this).enabled
    }

    private fun modeAlreadyRunning(realtime: Boolean): Boolean = SyncService.snapshot.let {
        if (realtime) homePhotosRunning() else it.running && it.mode != SyncMode.REALTIME_ONLY
    }

    // 窗口 2（第二转发方向）是高级隐藏功能，主页只看窗口 1 是否选了来源。
    private fun hasSelectedPhotos() = LiveForwardRoutes.photoSources(this, LiveRouteSlot.FIRST).isNotEmpty()

    private fun requestHomeStart() {
        if (!checkRealtimeTargetDrafts()) return
        val photo = LiveForwardRoutes.photoRoutes(this)
        // 窗口 2 的未核验状态不在主页提示（它是高级隐藏功能）。
        val missing = photo.unverifiedSlots.filter { it == LiveRouteSlot.FIRST }
        if (missing.isNotEmpty() && photo.hasFirstRoute) {
            AlertDialog.Builder(this).setTitle(R.string.home_partial_routes_title)
                .setMessage(R.string.home_partial_routes_message)
                .setNegativeButton(R.string.start_guard_go_settings) { _, _ -> openRealtimeTargetSettings() }
                .setPositiveButton(R.string.home_partial_routes_start) { _, _ -> startHomeSelection() }.show()
        } else startHomeSelection()
    }

    private fun checkRealtimeTargetDrafts(): Boolean {
        val title = R.string.start_guard_realtime_title
        if (homeTargets.values.any { it.isCheckingOrReviewing() }) {
            showGuardDialog(title, getString(R.string.start_guard_realtime_checking),
                R.string.start_guard_understood, onPositive = {})
            return false
        }
        val (slot, editor) = homeTargets.entries.firstOrNull { it.value.hasPendingChangedInput() } ?: return true
        showGuardDialog(
            title, getString(R.string.live_route_edit_pending, editor.windowName),
            R.string.start_guard_confirm_realtime, onPositive = { openRealtimeTargetSettings(slot) },
            neutralLabel = R.string.live_route_discard_draft,
            onNeutral = { PinAccess.requestEdit(this) { editor.discardDraft() } }
        )
        return false
    }

    private fun startHomeSelection() {
        if (preparingHomeSession || !checkRealtimeTargetDrafts()) return
        if (!hasSelectedPhotos()) {
            toast(R.string.home_no_sources)
            return
        }
        preparingHomeSession = true
        refreshUi()
        diagnosticsExecutor.execute {
            val ready = runCatching { homeTotals.begin() }.isSuccess
            runOnUiThread {
                if (isDestroyed || isFinishing) return@runOnUiThread
                preparingHomeSession = false
                if (!ready) toast(R.string.home_session_storage_error)
                else if (checkRealtimeTargetDrafts()) {
                    if (hasSelectedPhotos()) toggleRealtimeSync() else toast(R.string.home_no_sources)
                }
                refreshUi()
            }
        }
    }

    private fun toggleRealtimeSync() {
        if (waitingForPermission) return
        if (!homePhotosRunning()) {
            validateAndRequestPermissions(realtimeOnly = true)
            return
        }
        val offer = RealtimeSyncSettings.pauseOffer(this, LiveRouteSlot.FIRST)
        if (!RealtimeSyncSettings.setEnabled(this, false)) {
            toast(R.string.realtime_switch_save_failed)
            return
        }
        SyncService.pauseRealtime(this)
        refreshUi()
        offerPauseCatchUp(offer)
    }

    private fun validateAndRequestPermissions(realtimeOnly: Boolean = false) {
        if (waitingForPermission || modeAlreadyRunning(realtimeOnly)) return
        if (!checkStartGuard(realtimeOnly)) return
        if (hasPartialMediaAccess(this)) {
            refreshBackgroundAccess(force = true)
            refreshUi()
            showMediaAccessDialog()
            return
        }
        pendingRealtimeOnly = realtimeOnly
        waitingForPermission = true
        refreshUi()
        if (hasFullMediaAccess(this)) {
            requestNotificationAndStart()
        } else {
            mediaPermissions.launch(
                when {
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE -> arrayOf(
                        Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO,
                        Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
                    )
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU -> arrayOf(
                        Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO
                    )
                    else -> arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
                }
            )
        }
    }

    private fun checkStartGuard(realtimeOnly: Boolean): Boolean {
        refreshConfig()
        val modeLabel = getString(if (realtimeOnly) R.string.start_guard_mode_realtime else R.string.start_guard_mode_history)
        val title = if (realtimeOnly) R.string.start_guard_realtime_title else R.string.start_guard_history_title
        try {
            SyncRulesStore.load(this)
        } catch (_: IllegalStateException) {
            showRulesRecovery(title)
            return false
        }
        if (realtimeOnly) SyncContinuity.historyResumeIssue(this)?.let { reason ->
            showGuardDialog(title, reason, R.string.start_guard_mode_history,
                onPositive = { showPage(Page.OVERVIEW, scanOverview = false) })
            return false
        }
        val access = GalleryAttachmentAccess.current(this)
        if (hasFullMediaAccess(this) && access.original && !access.locationGranted) {
            showGuardDialog(title, getString(R.string.attachment_access_changed), R.string.start_guard_go_settings,
                onPositive = { showPage(Page.SETTINGS) })
            return false
        }
        val edited = (if (realtimeOnly) draft.token else draft.historyToken).orEmpty().trim()
        val savedForMode = if (realtimeOnly) savedToken else savedHistoryToken
        val tokenPage = getString(if (realtimeOnly) R.string.token_page_realtime else R.string.token_page_history)
        ForwardingRoutes.credentialRejection(this, edited)?.let { reason ->
            showGuardDialog(title, reason, R.string.start_guard_go_settings,
                onPositive = { openSettingsForToken(realtimeOnly, reason, error = true) })
            return false
        }
        if (if (realtimeOnly) needsSave else historyNeedsSave) {
            val tokenCheck = runCatching { SyncConfig.validateToken(edited) }
            when {
                edited.isEmpty() -> showGuardDialog(
                    title,
                    getString(R.string.start_guard_token_unsaved_empty, modeLabel, tokenPage),
                    R.string.start_guard_go_settings,
                    onPositive = { openSettingsForToken(realtimeOnly, getString(R.string.dashboard_save_before_start), error = true) }
                )
                tokenCheck.isFailure -> showGuardDialog(
                    title,
                    getString(R.string.start_guard_token_unsaved_invalid, modeLabel, tokenPage),
                    R.string.start_guard_go_settings,
                    onPositive = {
                        openSettingsForToken(realtimeOnly, tokenCheck.exceptionOrNull()?.message
                            ?: getString(R.string.dashboard_save_before_start), error = true)
                    }
                )
                else -> showGuardDialog(
                    title,
                    getString(R.string.start_guard_token_unsaved_valid, modeLabel, tokenPage),
                    R.string.start_guard_go_settings,
                    onPositive = { openSettingsForToken(realtimeOnly, getString(R.string.dashboard_save_before_start)) },
                    neutralLabel = R.string.start_guard_save_token_now,
                    onNeutral = { saveSettings(quiet = true, realtimeOnly = realtimeOnly) }
                )
            }
            return false
        }
        if (savedForMode.isBlank()) {
            showGuardDialog(
                title,
                getString(R.string.start_guard_token_missing, modeLabel, tokenPage),
                R.string.start_guard_go_settings,
                onPositive = { openSettingsForToken(realtimeOnly, getString(R.string.token_field_empty), error = true) }
            )
            return false
        }
        val savedTokenCheck = runCatching { SyncConfig.validateToken(savedForMode) }
        if (savedTokenCheck.isFailure) {
            val detail = savedTokenCheck.exceptionOrNull()?.message.orEmpty()
            showGuardDialog(
                title,
                getString(R.string.start_guard_token_malformed, modeLabel, tokenPage),
                R.string.start_guard_go_settings,
                onPositive = { openSettingsForToken(realtimeOnly, detail, error = true) }
            )
            return false
        }
        if (realtimeOnly) {
            if (!checkRealtimeTargetDrafts()) return false
            if (realtimeConfigIssue != null) {
                val route = RealtimeSyncSettings.load(this)
                val token = savedTokenCheck.getOrThrow()
                val history = runCatching { ForwardingRoutes.activeConfig(this) }.getOrNull()
                val verifiedHistory = runCatching { RealtimeSyncSettings.verifiedHistoryForRealtime(this) }.getOrNull()
                val dedicated = route.dedicatedTarget(history)
                when {
                    dedicated != null && route.needsVerification(token) -> showGuardDialog(
                        title,
                        getString(R.string.start_guard_realtime_stale,
                            forwardingTargetLabel(route.displayAddress, dedicated, route.targetTitle)),
                        R.string.start_guard_reverify_realtime,
                        onPositive = ::openRealtimeTargetSettings
                    )
                    route.useHistory && !route.allowsHistory(token, restoring = false) -> showGuardDialog(
                        title,
                        getString(R.string.start_guard_realtime_history_stale),
                        R.string.start_guard_go_forwarding,
                        onPositive = { openForwardingSettings() },
                        neutralLabel = R.string.start_guard_fill_realtime,
                        onNeutral = ::openRealtimeTargetSettings
                    )
                    route.useHistory -> showGuardDialog(
                        title,
                        realtimeConfigIssue ?: getString(R.string.start_guard_realtime_history_missing),
                        R.string.start_guard_go_forwarding,
                        onPositive = { openForwardingSettings() },
                        neutralLabel = R.string.start_guard_fill_realtime,
                        onNeutral = ::openRealtimeTargetSettings
                    )
                    verifiedHistory != null -> showGuardDialog(
                        title,
                        getString(R.string.start_guard_realtime_choose_or_history),
                        R.string.start_guard_fill_realtime,
                        onPositive = ::openRealtimeTargetSettings,
                        neutralLabel = R.string.start_guard_use_history,
                        onNeutral = {
                            showPage(Page.SETTINGS)
                            PinAccess.requestEdit(this) { homeTarget.confirmUseHistory() }
                        }
                    )
                    else -> showGuardDialog(
                        title,
                        getString(R.string.start_guard_realtime_missing),
                        R.string.start_guard_fill_realtime,
                        onPositive = ::openRealtimeTargetSettings
                    )
                }
                return false
            }
        } else if (historyForwardingForm.hasUnsavedHistoryRoutes()) {
            showGuardDialog(title, getString(R.string.forwarding_history_unsaved),
                R.string.start_guard_go_forwarding, onPositive = { openForwardingSettings() })
            return false
        } else if (configIssue != null) {
            val message = if (realtimeConfigIssue == null) {
                getString(R.string.start_guard_history_realtime_only, configIssue)
            } else {
                getString(R.string.start_guard_history_missing, configIssue)
            }
            showGuardDialog(
                title,
                message,
                R.string.start_guard_go_forwarding,
                onPositive = { openForwardingSettings() }
            )
            return false
        }
        return true
    }

    private fun showRulesRecovery(title: Int) {
        val previous = SyncRulesStore.previous(this)
        val restored = previous ?: SyncRules()
        val message = getString(
            if (previous == null) R.string.sync_rules_restore_default else R.string.sync_rules_restore_previous,
            describeRules(restored)
        )
        showGuardDialog(title, message, R.string.sync_rules_restore, onPositive = {
            val context = applicationContext
            Thread {
                val saved = runCatching {
                    SyncService.withPausedSync {
                        if (previous == null) SyncRulesStore.saveIfUnchanged(context, null, restored)
                        else SyncRulesStore.rollback(context, expectedCurrent = null, expectedPrevious = previous) != null
                    } == true
                }.getOrDefault(false)
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    toast(if (saved) R.string.sync_rules_restored else R.string.sync_rules_restore_failed)
                    if (saved) refreshUi()
                }
            }.start()
        })
    }

    private fun openSettingsForToken(realtimeOnly: Boolean, message: String, error: Boolean = false) {
        showPage(if (realtimeOnly) Page.BOT_TOKEN else Page.OVERVIEW, scanOverview = false)
        PinAccess.requestEdit(this) {
            setSettingsMessage(message, error = error, realtimeOnly = realtimeOnly)
            val input = if (realtimeOnly) etToken else etHistoryToken
            input.post {
                if (!PinAccess.mayEdit(this)) return@post
                input.requestFocus()
                input.setSelection(input.length())
            }
        }
    }

    private fun showMediaAccessDialog() {
        val message = if (hasPartialMediaAccess(this)) R.string.media_permission_dialog_partial
        else R.string.media_permission_dialog_denied
        showGuardDialog(
            R.string.media_permission_dialog_title,
            getString(message),
            R.string.media_permission_open_settings,
            onPositive = { openMediaSettings() },
            isMediaPermissionDialog = true
        )
    }

    private fun showGuardDialog(
        title: Int,
        message: String,
        positiveLabel: Int,
        onPositive: () -> Unit,
        neutralLabel: Int? = null,
        onNeutral: (() -> Unit)? = null,
        isMediaPermissionDialog: Boolean = false
    ) {
        guardDialog?.dismiss()
        val builder = AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(message)
            .setNegativeButton(R.string.cancel_action, null)
            .setPositiveButton(positiveLabel) { _, _ -> onPositive() }
        if (neutralLabel != null && onNeutral != null) {
            builder.setNeutralButton(neutralLabel) { _, _ -> onNeutral() }
        }
        val dialog = builder.create()
        guardDialog = dialog
        mediaPermissionDialogShowing = isMediaPermissionDialog
        dialog.setOnDismissListener {
            if (guardDialog === dialog) {
                guardDialog = null
                mediaPermissionDialogShowing = false
            }
        }
        dialog.show()
    }

    private fun manageMediaLocationPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || waitingForPermission) return
        if (!hasFullMediaAccess(this)) {
            toast(R.string.settings_media_location_photos_first)
            openMediaSettings()
        } else if (hasPhotoLocationAccess(this) ||
            (prefs.getBoolean(PREF_MEDIA_LOCATION_REQUESTED, false) &&
                !shouldShowRequestPermissionRationale(Manifest.permission.ACCESS_MEDIA_LOCATION))
        ) {
            openMediaSettings()
        } else {
            requestMediaLocationPermission()
        }
    }

    private fun requestMediaLocationPermission() {
        prefs.edit().putBoolean(PREF_MEDIA_LOCATION_REQUESTED, true).apply()
        mediaLocationPermission.launch(Manifest.permission.ACCESS_MEDIA_LOCATION)
    }

    private fun requestNotificationAndStart() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED &&
            !prefs.getBoolean("notification_permission_requested", false)
        ) {
            prefs.edit().putBoolean("notification_permission_requested", true).apply()
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            startSync()
        }
    }

    private fun startSync() {
        waitingForPermission = false
        val realtimeOnly = pendingRealtimeOnly
        pendingRealtimeOnly = false
        if (!SyncContinuity.canShowSyncNotification(this)) {
            showNotificationRequired()
            return
        }
        if (!hasFullMediaAccess(this)) {
            refreshBackgroundAccess(force = true)
            refreshUi()
            showMediaAccessDialog()
            return
        }
        if (!checkStartGuard(realtimeOnly)) {
            refreshUi()
            return
        }
        if (!modeAlreadyRunning(realtimeOnly)) {
            if (realtimeOnly && !RealtimeSyncSettings.setEnabled(this, true)) {
                toast(R.string.realtime_switch_save_failed)
                refreshBackgroundAccess(force = true)
                refreshUi()
                return
            }
            try {
                val service = Intent(this, SyncService::class.java)
                if (realtimeOnly) service.action = SyncService.ACTION_START_REALTIME
                ContextCompat.startForegroundService(this, service)
            } catch (_: IllegalStateException) {
                toast(R.string.sync_start_unavailable)
            }
        }
        refreshBackgroundAccess(force = true)
        refreshUi()
    }

    private fun refreshUi() {
        renderSetupChecklist()
        val state = SyncService.snapshot
        if (currentPage == Page.RECORDS) recordScreen.renderRealtimeQueue(state)
        val editable = !state.running && !waitingForPermission
        val realtimeSession = state.running && state.mode == SyncMode.REALTIME_ONLY
        val historySession = state.running && !realtimeSession
        btnStart.isVisible = !historySession
        btnStart.isEnabled = !waitingForPermission && !historySession
        btnStart.updateText(getString(when {
            hasConfig && !historyNeedsSave -> R.string.overview_start_history
            else -> R.string.dashboard_configure
        }))
        btnStop.isVisible = historySession
        renderGallerySchedule(state, historySession)
        renderTargetRecheck(state)
        // 运行时“暂停历史补传”已经会放行实时队列。仅在整个服务暂停后提供单独解除优先的入口。
        findViewById<View>(R.id.btnEndHistoryPriority).isVisible = currentPage == Page.OVERVIEW &&
            editable && SyncContinuity.unfinishedHistory(this) != null
        if (currentPage == Page.HOME) renderRealtimeButton(state)
        val editPrimary = editable && primaryAllowed()
        val editHistory = editable && historyAllowed()
        if (etToken.isEnabled != editPrimary) {
            etToken.isEnabled = editPrimary
            if (!editPrimary) showToken(false)
        }
        if (etHistoryToken.isEnabled != editHistory) {
            etHistoryToken.isEnabled = editHistory
            if (!editHistory) showHistoryToken(false)
        }
        btnSaveHistoryToken.isEnabled = editHistory
        btnToggleHistoryToken.isEnabled = editHistory
        btnSave.isEnabled = editPrimary
        btnToggleToken.isEnabled = editPrimary
        btnMediaLocation.isEnabled = !waitingForPermission
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            btnMediaLocation.updateText(getString(
                if (hasPhotoLocationAccess(this)) R.string.settings_media_location_granted
                else R.string.settings_manage_media_location
            ))
        }
        if (currentPage == Page.PERMISSIONS) updateBackgroundStatus(state.running)
        if (state.running != wasRunning) {
            wasRunning = state.running
            if (state.running) {
                setSettingsMessage(getString(R.string.dashboard_settings_locked))
                setSettingsMessage(getString(R.string.dashboard_settings_locked), realtimeOnly = false)
            } else {
                renderTokenFeedback()
                renderTokenFeedback(realtimeOnly = false)
                if (currentPage == Page.OVERVIEW) scanMediaCounts()
            }
        }

        val counts = if (state.scanned && historySession) {
            // 单独暂停历史后，实时服务仍在运行，保留刚才的历史进度供页面展示。
            GalleryCounts(state.imageCount, state.videoCount, state.volumeSummary, state.uploaded, state.skipped,
                state.failed, state.filtered, state.total).also { mediaCounts = it }
        } else {
            mediaCounts
        }
        val unknown = getString(R.string.dashboard_unknown)
        val progressCounts = if (historySession && !state.scanned) null else counts
        val total = progressCounts?.historyTotal
        val uploaded = progressCounts?.uploaded
        val failed = progressCounts?.failed
        val skipped = progressCounts?.skipped
        val filtered = progressCounts?.filtered ?: 0
        val overviewNeedsConfig = (!hasConfig || historyNeedsSave) && !state.running
        val realtimeStopped = !state.running && state.mode == SyncMode.REALTIME_ONLY
        val status = when {
            overviewNeedsConfig -> getString(R.string.dashboard_configure)
            realtimeStopped -> getString(R.string.overview_history_idle)
            else -> state.displayStatus
        }
        val detail = when {
            overviewNeedsConfig && historyNeedsSave -> getString(R.string.dashboard_save_before_start)
            overviewNeedsConfig -> configIssue ?: getString(R.string.dashboard_need_config)
            realtimeStopped -> getString(R.string.overview_history_waiting)
            else -> state.displayDetail
        }
        syncStatusIndicator.setRunning(historySession)
        if (currentPage == Page.HOME && homeAlertsResumed) homeTransferAlerts.refresh()
        tvStats.updateText(if (realtimeSession) getString(R.string.history_realtime_in_progress) else status)
        uploadValue.updateText(formatCount(uploaded, unknown))
        tvProgress.updateText(getString(R.string.dashboard_total, formatCount(total, unknown)))
        findViewById<View>(R.id.progressSummary).contentDescription =
            getString(R.string.dashboard_progress_a11y, formatCount(uploaded, unknown), formatCount(total, unknown))
        findViewById<View>(R.id.btnFailureRecords).contentDescription =
            getString(R.string.dashboard_failures_a11y, formatCount(failed, unknown))
        pendingCount.updateText(formatCount(
            if (total == null || uploaded == null || skipped == null || failed == null) null
            else (total - uploaded - skipped - failed - filtered).coerceAtLeast(0), unknown
        ))
        skippedCount.updateText(formatCount(skipped, unknown))
        failedCount.updateText(formatCount(failed, unknown))
        val ruleNotice = findViewById<TextView>(R.id.tvRuleFiltered)
        ruleNotice.isVisible = filtered > 0
        if (filtered > 0) ruleNotice.updateText(getString(R.string.dashboard_rule_filtered, numberFormat.format(filtered)))
        tvLog.updateText(if (realtimeSession) getString(R.string.overview_history_wait_for_realtime)
            else listOfNotNull(detail, state.queueHeadReason.takeIf { historySession })
                .distinct().joinToString("\n"))
        findViewById<View>(R.id.btnTargetQueue).isVisible = historySession && state.targetHeads.size > 1

        progressBar.isIndeterminate = historySession && !state.scanned
        progressBar.max = (total ?: 0).coerceAtLeast(1)
        progressBar.progress = uploaded ?: 0
        renderMediaCounts(counts)
    }

    private fun renderGallerySchedule(state: SyncSnapshot, historySession: Boolean) {
        val onHome = currentPage == Page.HOME
        if (!onHome && currentPage != Page.OVERVIEW) return
        val schedule = findViewById<TextView>(if (onHome) R.id.homeGallerySchedule else R.id.historyGallerySchedule)
        schedule.isVisible = historySession
        if (!historySession) return
        // 主页只代表窗口 1，不能把窗口 2 单独运行显示成主页实时同步已开启。
        val combined = state.mode == SyncMode.COMBINED && (!onHome || state.realtimeStartedAtElapsedMs != null)
        schedule.updateText(buildList {
            add(getString(R.string.overview_history_running))
            if (combined) {
                val count = state.historyWaitingLiveCount
                add(if (count < 0) getString(R.string.overview_history_live_checking)
                    else getString(R.string.overview_history_live_waiting, count))
                add(getString(R.string.sync_notice_waiting_history))
                if (onHome) add(getString(R.string.overview_pause_live_hint))
            }
            if (!onHome) add(getString(R.string.overview_pause_history_hint))
        }.joinToString("\n"))
    }

    private var flight: StarFlightScene? = null

    private fun renderRealtimeButton(state: SyncSnapshot) {
        val startedAt = state.realtimeStartedAtElapsedMs
        btnRealtime.isEnabled = !preparingHomeSession && !waitingForPermission
        val running = startedAt != null
        btnRealtime.isActivated = running
        val showSpinner = running && flight == null
        homeSyncIndicator.isVisible = showSpinner
        homeSyncIndicator.setRunning(showSpinner)
        SkinDecor.setRunning(this, running)
        val elapsed = startedAt?.let { ((SystemClock.elapsedRealtime() - it) / 1_000L).coerceAtLeast(0L) }
        if (elapsed == null) {
            btnRealtime.updateText(getString(R.string.overview_realtime_start))
        } else {
            // 第二行用小一号字显示本次已开启时长（时:分:秒），每次刷新界面时更新。
            val label = getString(if (state.mode == SyncMode.COMBINED) R.string.overview_pause_live
                else R.string.overview_realtime_pause)
            val text = label + "\n" + getString(R.string.overview_realtime_elapsed,
                elapsed / 3_600, elapsed / 60 % 60, elapsed % 60)
            if (!text.contentEquals(btnRealtime.text)) {
                btnRealtime.text = SpannableString(text).apply {
                    setSpan(RelativeSizeSpan(0.8f), label.length + 1, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
            }
        }
        flight?.let {
            val changed = it.running != running
            it.render(elapsed, realtimeConfigIssue == null && !needsSave && savedToken.isNotEmpty())
            if (changed) {
                findViewById<View>(R.id.tvHomeHeading).isVisible =
                    !running && resources.getBoolean(R.bool.ui_show_home_heading)
                applyHomeCards()
            }
            StarryDecor.refreshSourceLock(this, liveRouteEditBlocked(this, LiveRouteSlot.FIRST))
        }
        // 星空在暂停后另有“上次已同步”摘要。普通主题只在实时同步期间显示本次计数。
        sessionCounts.isVisible = running || flight?.started == true
        if (!sessionCounts.isVisible) {
            nextCountRead = 0
            return
        }
        fun display(value: HomeSessionCounts.Totals) {
            val label = if (!running && flight?.started == true) R.string.flight_previous else R.string.home_session_counts
            val text = getString(label, numberFormat.format(value.photos), numberFormat.format(value.videos))
            if (sessionCounts.text.toString() != text) sessionCounts.text = StarryDecor.highlightNumbers(this, text)
        }
        display(homeTotals.totals)
        if (running && nextCountRead == Long.MAX_VALUE) nextCountRead = 0
        if (!countingHomeSession && SystemClock.elapsedRealtime() >= nextCountRead) {
            countingHomeSession = true
            nextCountRead = if (running) SystemClock.elapsedRealtime() + 1000 else Long.MAX_VALUE
            diagnosticsExecutor.execute {
                val counts = runCatching { homeTotals.read() }.getOrNull()
                runOnUiThread {
                    countingHomeSession = false
                    if (!isDestroyed && !isFinishing && sessionCounts.isShown && counts != null) display(counts)
                }
            }
        }
    }

    private fun showNotificationRequired() {
        waitingForPermission = false
        pendingRealtimeOnly = false
        refreshBackgroundAccess(force = true)
        refreshUi()
        AlertDialog.Builder(this).setTitle(R.string.sync_notice_required)
            .setMessage(R.string.sync_notice_help)
            .setNegativeButton(R.string.cancel_action, null)
            .setPositiveButton(R.string.sync_notice_settings) { _, _ ->
                val open = if (SyncContinuity.notificationStatus(this) == SyncContinuity.NotificationStatus.CHANNEL_DISABLED)
                    Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_CHANNEL_ID, SyncService.CHANNEL)
                else Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                startActivity(open.putExtra(Settings.EXTRA_APP_PACKAGE, packageName))
            }.show()
    }

    private fun bindNoticeSettings() {
        findViewById<View>(R.id.btnSyncNoticeSettings).setOnClickListener {
            SyncContinuity.ensureSyncNotificationChannel(this)
            startActivity(Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
                .putExtra(Settings.EXTRA_CHANNEL_ID, SyncService.CHANNEL))
        }
    }

    private fun syncBootSwitch() {
        val enabled = SyncContinuity.isEnabled(this)
        if (resumeAfterBoot.isChecked == enabled) return
        updatingBootSwitch = true
        resumeAfterBoot.isChecked = enabled
        updatingBootSwitch = false
    }

    private fun updateBackgroundStatus(syncRunning: Boolean) {
        val hasAnyConfig = syncRunning || (hasConfig && !historyNeedsSave) ||
            (realtimeConfigIssue == null && !needsSave)
        backgroundStatus.updateText(getString(when {
            !resumeAfterBoot.isChecked -> R.string.background_resume_off
            !hasAnyConfig -> R.string.background_resume_needs_config
            !hasFullMediaAccess(this) -> R.string.background_resume_needs_media
            !SyncContinuity.noticeRequirementMet(this) -> R.string.background_resume_needs_notification
            backgroundAccess?.backgroundRestricted == true -> R.string.overview_background_resume_restricted
            syncRunning && SyncContinuity.wasArmed(this) -> R.string.background_resume_ready
            syncRunning -> R.string.background_resume_unavailable
            SyncContinuity.hasDeferredBoot(this) -> R.string.background_resume_deferred
            else -> R.string.background_resume_waiting
        }))
    }

    private fun refreshBackgroundAccess(force: Boolean = false) {
        val now = SystemClock.elapsedRealtime()
        if (!force && now < nextBackgroundCheckAt) return
        nextBackgroundCheckAt = now + BACKGROUND_STATUS_INTERVAL_MS
        val access = BackgroundAccessState.read(this)
        BackgroundAccessReminder.check(this, access)
        val previous = backgroundAccess
        val reasons = backgroundWarningReasons(access)
        val previousReasons = shownWarningReasons
        if (access == previous && reasons == previousReasons) return
        shownWarningReasons = reasons
        backgroundAccess = access
        val warning = reasons.isNotEmpty()
        applyHomeCards()
        if (warning) {
            val limited = access.backgroundRestricted == true || R.string.home_warning_media in reasons
            val heading = if (limited) R.string.home_warning_title else R.string.home_warning_notifications_title
            findViewById<TextView>(R.id.tvHomeWarningTitle).updateText(getString(heading))
            val visibleReasons = if (access.manufacturerAutostartNeedsCheck) reasons + R.string.home_warning_oem else reasons
            findViewById<TextView>(R.id.tvHomeWarningReasons).updateText(visibleReasons.joinToString("\n") { "• ${getString(it)}" })
            if (previousReasons != null && !previousReasons.containsAll(reasons)) {
                setHomeWarningCollapsed(false)
            }
            return
        }
        setHomeWarningCollapsed(false)
        val title = when {
            access.backgroundRestricted == null || access.batteryExempt == null -> R.string.overview_background_unknown
            access.batteryExempt == false || access.powerSaving == true -> R.string.overview_background_advice
            else -> R.string.overview_background_ready
        }
        val details = buildList {
            if (access.batteryExempt == false) add(R.string.overview_background_battery)
            if (access.powerSaving == true) add(R.string.overview_background_power_saving)
            if (!access.resumeEnabled) add(R.string.overview_background_boot)
            if (access.manufacturerAutostartNeedsCheck) add(R.string.overview_background_oem)
        }
        overviewBackgroundStatus.updateText(getString(title))
        overviewBackgroundDetails.isVisible = details.isNotEmpty()
        overviewBackgroundDetails.updateText(details.joinToString(" · ") { getString(it) })
    }

    private fun setupOnboarding() {
        setupChecklist = SetupChecklist(
            findViewById(R.id.homeSetupChecklist),
            onSkip = ::dismissSetupChecklist,
            actions = listOf(
                { showPage(Page.BOT_TOKEN) },
                { openRealtimeTargetSettings() },
                { openBackgroundHealth() },
                { if (!homePhotosRunning()) requestHomeStart() }
            )
        )
        val welcome = findViewById<View>(R.id.onboardingWelcome)
        ViewCompat.setOnApplyWindowInsetsListener(welcome) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            val gutter = GlassWindowHelper.readableGutter(resources, R.dimen.ui_content_max_width, bars.left + bars.right)
            view.setPadding(bars.left + gutter, bars.top, bars.right + gutter, bars.bottom)
            insets
        }
        findViewById<View>(R.id.btnWelcomeStart).setOnClickListener {
            GlassWindowHelper.tapFeedback(it)
            closeWelcome(Onboarding.State.CHECKLIST)
        }
        findViewById<View>(R.id.btnWelcomeSkip).setOnClickListener {
            GlassWindowHelper.tapFeedback(it)
            closeWelcome(Onboarding.State.SKIPPED)
        }
        onBackPressedDispatcher.addCallback(this, welcomeBack)
        onboarding = Onboarding.state(this)
        if (onboarding == Onboarding.State.NEW && ForwardingRoutes.botToken(this).isNotEmpty()) {
            // 老用户升级：填过令牌的不再弹欢迎页；接收目标也设好了就直接算完成。
            onboarding = if (setupProgress().target) Onboarding.State.DONE else Onboarding.State.CHECKLIST
            Onboarding.set(this, onboarding)
        }
        showWelcome(onboarding == Onboarding.State.NEW)
        applyHomeCards()
    }

    private fun showWelcome(show: Boolean) {
        findViewById<View>(R.id.onboardingWelcome).isVisible = show
        val behind = if (show) View.INVISIBLE else View.VISIBLE
        findViewById<View>(R.id.mainHeaderContainer).visibility = behind
        findViewById<View>(R.id.mainPageContainer).visibility = behind
        findViewById<View>(R.id.mainBottomNav).visibility = behind
        welcomeBack.isEnabled = show
    }

    private fun closeWelcome(next: Onboarding.State) {
        onboarding = next
        Onboarding.set(this, next)
        showWelcome(false)
        renderPage(currentVisit, scanOverview = false)
        applyHomeCards()
        refreshUi()
    }

    private fun dismissSetupChecklist() {
        val finished = setupProgress().allDone
        onboarding = if (finished) Onboarding.State.DONE else Onboarding.State.SKIPPED
        Onboarding.set(this, onboarding)
        applyHomeCards()
        if (!finished) toast(R.string.setup_skip_done)
    }

    private fun reopenSetupChecklist() {
        onboarding = Onboarding.State.CHECKLIST
        Onboarding.set(this, onboarding)
        setupSeenIncomplete = false
        goHome()
        applyHomeCards()
        // 用户明确重开清单时从第一步显示，普通切页仍保留原滚动位置。
        findViewById<ScrollView>(R.id.homeScreen).scrollTo(0, 0)
        refreshUi()
        toast(R.string.guide_setup_reopened)
    }

    private fun openBackgroundHealth() {
        hideKeyboard()
        startActivity(Intent(this, BackgroundHealthActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP))
    }

    private fun setupProgress(): SetupProgress {
        val photo = runCatching { LiveForwardRoutes.photoRoutes(this) }.getOrNull()
        val access = backgroundAccess
        return SetupProgress(
            token = ForwardingRoutes.botToken(this).isNotEmpty(),
            target = photo != null && photo.hasFirstRoute &&
                LiveRouteSlot.FIRST !in photo.unverifiedSlots,
            access = access != null && access.fullMedia && access.backgroundRestricted != true &&
                access.notificationStatus == SyncContinuity.NotificationStatus.READY,
            running = homePhotosRunning()
        )
    }

    /** 清单全部打勾时自动收起；如果是重新打开时就已全部完成，则保留到用户点「收起」。 */
    private fun renderSetupChecklist() {
        if (onboarding != Onboarding.State.CHECKLIST) return
        val progress = setupProgress()
        if (!progress.allDone) {
            setupSeenIncomplete = true
        } else if (setupSeenIncomplete) {
            onboarding = Onboarding.State.DONE
            Onboarding.set(this, onboarding)
            applyHomeCards()
            toast(R.string.setup_all_done)
            return
        }
        findViewById<Button>(R.id.btnSetupSkip).setText(
            if (progress.allDone) R.string.setup_collapse else R.string.setup_skip
        )
        setupChecklist.render(progress)
    }

    /** 主页顶部只放一张卡：新手清单优先，其次是后台警告，最后是后台状态。 */
    private fun applyHomeCards() {
        val checklist = onboarding == Onboarding.State.CHECKLIST
        val warning = !shownWarningReasons.isNullOrEmpty()
        findViewById<View>(R.id.homeSetupChecklist).isVisible = checklist
        findViewById<View>(R.id.homeBackgroundWarning).isVisible = warning && !checklist
        findViewById<View>(R.id.homeBackgroundAccessCard).isVisible =
            !warning && !checklist && flight?.running != true
    }

    private fun backgroundWarningReasons(access: BackgroundAccessState): List<Int> = buildList {
        if (access.backgroundRestricted == true) add(R.string.home_warning_restricted)
        if (!access.fullMedia && hasSelectedPhotos()) add(R.string.home_warning_media)
        if (access.notificationStatus != SyncContinuity.NotificationStatus.READY)
            add(R.string.home_warning_notifications)
        if (access.reminderChannelDisabled) add(R.string.home_warning_reminders)
    }

    private fun bindHomeWarningActions() {
        val header = findViewById<View>(R.id.homeWarningHeader)
        header.setOnClickListener {
            GlassWindowHelper.tapFeedback(it)
            setHomeWarningCollapsed(true, animate = true)
        }
        findViewById<View>(R.id.btnHomeWarningExpand).setOnClickListener {
            GlassWindowHelper.tapFeedback(it)
            setHomeWarningCollapsed(false, animate = true)
        }

        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop
        var startX = 0f
        var startY = 0f
        header.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = event.rawX
                    startY = event.rawY
                    view.isPressed = true
                    view.parent.requestDisallowInterceptTouchEvent(true)
                }
                MotionEvent.ACTION_MOVE -> {
                    if (abs(event.rawX - startX) > touchSlop || abs(event.rawY - startY) > touchSlop) {
                        view.isPressed = false
                    }
                }
                MotionEvent.ACTION_UP -> {
                    view.isPressed = false
                    view.parent.requestDisallowInterceptTouchEvent(false)
                    val horizontal = abs(event.rawX - startX)
                    val upward = startY - event.rawY
                    val tap = horizontal <= touchSlop && abs(upward) <= touchSlop
                    val swipeUp = upward > touchSlop * 3 && upward > horizontal
                    if (tap || swipeUp) view.performClick()
                }
                MotionEvent.ACTION_CANCEL -> {
                    view.isPressed = false
                    view.parent.requestDisallowInterceptTouchEvent(false)
                }
            }
            true
        }
    }

    private fun setHomeWarningCollapsed(collapsed: Boolean, animate: Boolean = false) {
        if (homeWarningCollapsed == collapsed) return
        val warning = findViewById<View>(R.id.homeBackgroundWarning)
        if (animate && warning.isShown) {
            TransitionManager.beginDelayedTransition(warning.parent as ViewGroup, AutoTransition().setDuration(110L))
        }
        homeWarningCollapsed = collapsed
        findViewById<View>(R.id.homeWarningExpanded).isVisible = !collapsed
        findViewById<View>(R.id.btnHomeWarningExpand).isVisible = collapsed
    }

    private fun formatCount(value: Int?, unknown: String): String = value?.let { numberFormat.format(it) } ?: unknown

    private fun TextView.updateText(value: String) {
        if (text.toString() != value) text = value
    }

    private fun renderMediaCounts(counts: GalleryCounts?) {
        val hasAccess = hasFullMediaAccess(this)
        val available = hasAccess && counts != null
        btnRefreshMediaCounts.isEnabled = hasAccess && mediaScan == null
        tvMediaCounts.updateText(when {
            !hasAccess -> getString(R.string.media_full_access_required)
            mediaScan != null -> getString(R.string.media_count_loading)
            mediaScanFailed -> getString(R.string.media_count_error)
            !available -> getString(R.string.media_count_unavailable)
            else -> ""
        })
        tvMediaCounts.isVisible = tvMediaCounts.text.isNotEmpty()
        findViewById<View>(R.id.galleryMetrics).isVisible = available
        val unknown = getString(R.string.dashboard_unknown)
        photoCount.updateText(formatCount(counts?.images, unknown))
        videoCount.updateText(formatCount(counts?.videos, unknown))
        tvMediaScope.isVisible = available && !counts?.scope.isNullOrEmpty()
        tvMediaScope.updateText(counts?.scope.orEmpty())
    }

    private fun scanMediaCounts() {
        if (!hasFullMediaAccess(this) || mediaScan != null) return
        if (SyncService.snapshot.running) {
            SyncService.requestGalleryScan()
            return
        }
        val signal = CancellationSignal()
        mediaScan = signal
        mediaScanFailed = false
        val context = applicationContext
        galleryExecutor.execute {
            val summary = try {
                val result = GalleryScanner(context).scan(signal) { signal.throwIfCanceled() }
                val rules = SyncRulesStore.load(context)
                val history = try { SyncMode.HISTORY_ONLY.startupConfig(context, restoring = false) }
                    catch (_: IllegalArgumentException) { null }
                val zone = ZoneId.systemDefault()
                val baseline = RealtimeMediaBoundary.load(context)?.snapshot(context)
                val (unmatched, states) = SyncDbHelper(context).use { db ->
                    db.reconcileGalleryKeys(result, baseline) to db.getDoneRecords()
                }
                var historyTotal = 0
                var uploaded = 0
                var skipped = 0
                var failed = 0
                var filtered = 0
                for (item in result.items) {
                    signal.throwIfCanceled()
                    if (item.id in unmatched) continue
                    if (baseline != null && baseline.classify(item) != RealtimeMediaScope.HISTORY) continue
                    val year = Instant.ofEpochSecond(item.modified).atZone(zone).year
                    if (history?.historyTarget(year) == null) continue
                    historyTotal++
                    when (states[item.id]) {
                        "ok" -> uploaded++
                        "skip" -> skipped++
                        "fail" -> failed++
                        else -> {
                            if (!rules.allows(year, item.image, item.screenshot)) filtered++
                        }
                    }
                }
                val scope = result.volumes.joinToString("\n") { volume ->
                    context.getString(R.string.media_count_volume, galleryVolumeLabel(volume.name), volume.images, volume.videos)
                }
                GalleryCounts(result.volumes.sumOf { it.images }, result.volumes.sumOf { it.videos }, scope, uploaded,
                    skipped, failed, filtered, historyTotal)
            } catch (_: RuntimeException) {
                null
            }
            runOnUiThread {
                if (!isDestroyed && mediaScan === signal) {
                    mediaScan = null
                    mediaCounts = summary
                    mediaScanFailed = summary == null
                    refreshUi()
                }
            }
        }
        refreshUi()
    }

    private fun toast(message: Int) = Toast.makeText(this, message, Toast.LENGTH_LONG).show()

    // 设置 → 应用图标：在默认与盾牌之间切换桌面启动图标。
    private fun chooseAppIcon() {
        val styles = listOf(
            LauncherIconStyle.CLASSIC to getString(R.string.app_icon_classic),
            LauncherIconStyle.SHIELD to getString(R.string.app_icon_shield)
        )
        val current = LauncherIconStyle.current(this)
        val checked = styles.indexOfFirst { it.first == current }.coerceAtLeast(0)
        AlertDialog.Builder(this)
            .setTitle(R.string.app_icon_title)
            .setSingleChoiceItems(styles.map { it.second }.toTypedArray(), checked) { dialog, which ->
                val picked = styles[which].first
                dialog.dismiss()
                if (picked != current) {
                    LauncherIconStyle.apply(this, picked)
                    Toast.makeText(this, getString(R.string.app_icon_switched, styles[which].second),
                        Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton(R.string.cancel_action, null)
            .show()
    }

    private fun renderUploadNetwork() {
        findViewById<Button>(R.id.btnUploadNetwork).text = getString(R.string.upload_network_row,
            getString(if (UploadNetwork.wifiOnly(this)) R.string.upload_network_wifi else R.string.upload_network_any))
    }

    private fun chooseUploadNetwork() {
        val options = arrayOf(getString(R.string.upload_network_any_choice), getString(R.string.upload_network_wifi_choice))
        AlertDialog.Builder(this)
            .setTitle(R.string.upload_network_title)
            .setSingleChoiceItems(options, if (UploadNetwork.wifiOnly(this)) 1 else 0) { dialog, which ->
                dialog.dismiss()
                UploadNetwork.setWifiOnly(this, which == 1)
                renderUploadNetwork()
                refreshUi()
            }
            .setNegativeButton(R.string.cancel_action, null)
            .show()
    }

    private fun renderWatermarkRow() {
        val config = Watermark.load(this)
        findViewById<Button>(R.id.btnWatermark).text = getString(R.string.watermark_row,
            getString(if (config.active) config.style.label else R.string.watermark_off))
    }

    private fun renderLanguageRow(language: AppLanguage) {
        findViewById<Button>(R.id.btnSettingsLanguage).text = getString(R.string.language_row, getString(language.label))
    }

    /** 跟随系统和指定相同语言之间切换时，配置不变，页面可能不会重建。 */
    private fun chooseLanguage() {
        val languages = AppLanguage.entries
        val current = AppLanguage.current(this)
        AlertDialog.Builder(this)
            .setTitle(R.string.language_title)
            .setSingleChoiceItems(languages.map { getString(it.label) }.toTypedArray(), languages.indexOf(current)) { dialog, which ->
                dialog.dismiss()
                val selected = languages[which]
                if (selected != current) {
                    AppLanguage.select(this, selected)
                    renderLanguageRow(selected)
                }
            }
            .setNegativeButton(R.string.cancel_action, null)
            .show()
    }

    override fun onResume() {
        super.onResume()
        renderLanguageRow(AppLanguage.current(this))
        if (!PinAccess.appOpen) return
        if (PinStore.any()) refreshPinAccess()
        handleNavigationIntent(intent)
        botTransfer.resumeExport()
        BackupResumeReminder.dismiss(this)
        renderWatermarkRow()
        homeAlertsResumed = true
        nextCountRead = 0
        homeSyncContent.reload()
        SyncContinuity.retryDeferredBootFromForeground(this)
        syncBootSwitch()
        refreshConfig()
        homeTargets.values.forEach { it.reload() }
        refreshBackgroundAccess(force = true)
        if (mediaPermissionDialogShowing && hasFullMediaAccess(this)) guardDialog?.dismiss()
        uiHandler.post(refreshTask)
        if (currentPage == Page.OVERVIEW && !SyncService.snapshot.running) scanMediaCounts()
        remindLostRecordingAccess()
    }

    /** 已开启录音但系统收回了文件夹授权时，每次启动应用主动提醒一次并引导重新授权。 */
    private fun remindLostRecordingAccess() {
        if (recordingAccessReminded || isFinishing) return
        val slot = LiveRouteSlot.entries.firstOrNull { RecordingAccess.enabled(this, it) } ?: return
        if (RecordingAccess.state(this) != RecordingAccessState.LOST) return
        recordingAccessReminded = true
        AlertDialog.Builder(this).setTitle(R.string.recording_access_lost_title)
            .setMessage(R.string.recording_access_lost)
            .setPositiveButton(R.string.recording_access_reauthorize) { _, _ ->
                startActivity(RecordingAccessActivity.intent(this, slot))
            }
            .setNegativeButton(R.string.recording_access_later, null)
            .show()
    }

    override fun onPause() {
        botTransfer.pauseCamera()
        homeAlertsResumed = false
        uiHandler.removeCallbacks(refreshTask)
        homeTargets.values.forEach { it.cancel() }
        showToken(false)
        showHistoryToken(false)
        super.onPause()
    }

    override fun onStop() {
        botTransfer.dismiss()
        super.onStop()
    }

    override fun onDestroy() {
        botTransfer.close()
        guardDialog?.dismiss()
        diagnosticsExecutor.shutdownNow()
        mediaScan?.cancel()
        galleryExecutor.shutdownNow()
        homeTargets.values.forEach { it.close() }
        recordScreen.close()
        historyRecordScreen.close()
        super.onDestroy()
    }

    companion object {
        internal const val EXTRA_OPEN_HOME = "com.local.tgphotosync.OPEN_HOME"
        private const val BACKGROUND_STATUS_INTERVAL_MS = 5_000L
        private const val PREF_MEDIA_LOCATION_REQUESTED = "media_location_permission_requested"

        fun hasPhotoLocationAccess(context: Context): Boolean =
            Build.VERSION.SDK_INT < Build.VERSION_CODES.Q ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_MEDIA_LOCATION) ==
                PackageManager.PERMISSION_GRANTED

        fun hasPartialMediaAccess(context: Context): Boolean =
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
                !hasFullMediaAccess(context) &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED) ==
                PackageManager.PERMISSION_GRANTED

        fun hasFullMediaAccess(context: Context): Boolean {
            fun granted(permission: String) =
                ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                granted(Manifest.permission.READ_MEDIA_IMAGES) && granted(Manifest.permission.READ_MEDIA_VIDEO)
            } else {
                granted(Manifest.permission.READ_EXTERNAL_STORAGE)
            }
        }
    }
}
