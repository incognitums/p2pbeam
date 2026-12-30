package dev.p2pbeam.app

import android.Manifest
import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.net.ConnectivityManager
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.animation.AlphaAnimation
import android.view.animation.Animation
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.concurrent.thread

data class SavedPeer(
    val hostName: String,
    val pairInput: String,
    val targetsSummary: String,
    val savedAt: Long
)

data class RemoteEntry(
    val name: String,
    val type: String,
    val size: Long,
    val mtimeMs: Long,
    val isApk: Boolean
)

enum class FileTab {
    REMOTE,
    LOCAL,
}

enum class HomeTab {
    CONNECT,
    SHARE,
    FILES,
}

class MainActivity : AppCompatActivity(), TransferManager.Listener {

    private lateinit var homeHeader: LinearLayout
    private lateinit var homeLivePill: TextView
    private lateinit var homeStageFrame: android.widget.FrameLayout
    private lateinit var bottomNavBar: LinearLayout
    private lateinit var navConnectBtn: LinearLayout
    private lateinit var navShareBtn: LinearLayout
    private lateinit var navFilesBtn: LinearLayout
    private lateinit var navConnectIcon: TextView
    private lateinit var navConnectLabel: TextView
    private lateinit var navShareIcon: TextView
    private lateinit var navShareLabel: TextView
    private lateinit var navFilesIcon: TextView
    private lateinit var navFilesLabel: TextView
    private lateinit var connectPage: ScrollView
    private lateinit var sharePage: ScrollView
    private lateinit var sessionPage: LinearLayout
    private var activeHomeTab: HomeTab = HomeTab.CONNECT

    private lateinit var statusText: TextView
    private lateinit var pinRow: LinearLayout
    private lateinit var pinInput: EditText
    private lateinit var myDevicesCard: LinearLayout
    private lateinit var myDevicesList: LinearLayout

    private lateinit var sessionHostText: TextView
    private lateinit var accessBadge: TextView
    private lateinit var sessionTargetsText: TextView
    private lateinit var btnBackOffline: TextView
    private lateinit var btnSessionShare: TextView
    private lateinit var btnQueue: TextView
    private lateinit var btnToggleSearch: TextView
    private lateinit var quickBar: LinearLayout
    private lateinit var quickDestText: TextView
    private lateinit var btnQuickLogs: TextView
    private lateinit var btnQuickType: TextView
    private lateinit var btnQuickDisconnect: TextView
    private lateinit var tabBar: LinearLayout
    private lateinit var btnTabRemote: TextView
    private lateinit var btnTabLocal: TextView
    private lateinit var btnUpDir: TextView
    private lateinit var pathBreadcrumb: TextView
    private lateinit var btnViewMode: TextView
    private lateinit var btnSort: TextView
    private lateinit var btnZipDir: View
    private lateinit var btnLocalActionChip: TextView
    private lateinit var searchRow: LinearLayout
    private lateinit var searchInput: EditText
    private lateinit var fileListContainer: LinearLayout
    private lateinit var bottomActionBar: LinearLayout
    private lateinit var localActionBar: LinearLayout
    private lateinit var transferBar: LinearLayout
    private lateinit var downloadProgressBar: ProgressBar
    private lateinit var btnCancelTransfer: TextView
    private lateinit var sessionStatusText: TextView

    private var queueDialog: Dialog? = null
    private var queueListLayout: LinearLayout? = null
    private var queueDialogSummary: TextView? = null
    private var queueClearDoneBtn: TextView? = null
    private var queueCancelAllBtn: TextView? = null
    private var wasTransferring: Boolean = false
    @Volatile
    private var isUiActive: Boolean = false
    private val promptedApkJobIds = mutableSetOf<String>()
    private var lastKnownUploadDoneCount: Int = 0
    private var lastKnownDownloadDoneCount: Int = 0

    private var isConnectedSession: Boolean = false
    private lateinit var btnSelectMode: TextView
    private lateinit var multiSelectBar: LinearLayout
    private lateinit var multiSelectCountTv: TextView
    private lateinit var btnMultiSelectAll: TextView
    private lateinit var btnMultiPrimaryAction: TextView
    private lateinit var btnMultiDeleteAction: TextView
    private lateinit var btnMultiMoveAction: TextView
    private lateinit var btnMultiCopyAction: TextView
    private lateinit var btnMultiZipAction: TextView
    private lateinit var btnMultiCancelAction: TextView
    private lateinit var clipboardBar: LinearLayout
    private lateinit var clipboardTextTv: TextView
    private lateinit var btnClipboardPaste: TextView
    private lateinit var btnClipboardClear: TextView
    private enum class FileClipboardOp { MOVE, COPY }
    private data class LocalClipboard(val op: FileClipboardOp, val entries: List<LocalEntry>, val sourceLocation: LocalLocation)
    private data class RemoteClipboard(val op: FileClipboardOp, val relPaths: List<String>, val sourceRemotePath: String)
    private var localClipboard: LocalClipboard? = null
    private var remoteClipboard: RemoteClipboard? = null
    private var isMultiSelectMode: Boolean = false
    private val selectedRemoteNames = linkedSetOf<String>()
    private val selectedLocalKeys = linkedSetOf<String>()
    private var pendingShareUris: List<Uri> = emptyList()
    private var pendingShareDialogShown: Boolean = false
    private var showQuickBar: Boolean = false
    private var isSearchVisible: Boolean = false
    private var activeTab: FileTab = FileTab.REMOTE
    private var currentLocalLocation: LocalLocation? = null
    private val safNavStack = ArrayDeque<LocalLocation>()
    private var currentLocalEntries: List<LocalEntry> = emptyList()

    private var authToken: String? = null
    private var devicePublicKeyHex: String = ""
    private var connectedPairInput: String = ""
    private var pendingPcAudioChannel: Pair<String, String>? = null
    private var currentAuthError: JSONObject? = null
    private lateinit var shareStatusPill: TextView
    private lateinit var btnConnectBgWarning: Button
    private lateinit var btnShareBgWarning: Button
    private lateinit var btnShareGrantAccess: Button
    private lateinit var miniPlayerHolder: MiniPlayerHolder
    private lateinit var pcAudioMiniBarHolder: PcAudioMiniBarHolder
    private val pcAudioListener = object : PcAudioListener {
        override fun onPcAudioStateChanged(state: PcAudioState) {
            if (::pcAudioMiniBarHolder.isInitialized) {
                PcAudioUi.bindMiniBar(pcAudioMiniBarHolder, state)
            }
        }
    }
    private val audioPlayerListener = object : AudioPlayerListener {
        override fun onAudioStateChanged(state: AudioPlayerState) {
            if (::miniPlayerHolder.isInitialized) {
                AudioPlayerUi.bindMiniPlayer(miniPlayerHolder, state)
            }
        }
    }
    private lateinit var shareFolderText: TextView
    private lateinit var btnShareModeRo: TextView
    private lateinit var btnShareModeUp: TextView
    private lateinit var btnShareModeFull: TextView
    private lateinit var btnStartPhoneShare: Button
    private lateinit var shareStartingRow: LinearLayout
    private lateinit var shareStartingText: TextView
    private lateinit var btnLocalShare: TextView
    private lateinit var sessionShareLoadingBar: LinearLayout
    private lateinit var sessionShareLoadingText: TextView
    private lateinit var shareActiveBox: LinearLayout
    private lateinit var shareQrLockedCover: LinearLayout
    private lateinit var shareQrCard: LinearLayout
    private lateinit var shareQrHint: TextView
    private lateinit var shareQrImage: ImageView
    private lateinit var shareStatsText: TextView
    private lateinit var shareCodeText: TextView
    private lateinit var sharePcHintTv: TextView
    private lateinit var chkAllowPcAirDrive: android.widget.CheckBox
    private lateinit var btnTtl15: TextView
    private lateinit var btnTtl30: TextView
    private lateinit var btnTtl60: TextView
    private lateinit var btnTtlOff: TextView
    private lateinit var appLockOverlay: LinearLayout
    private lateinit var securityPrefs: ShareSecurityPrefs
    private var selectedShareDir: String = ""
    private var selectedShareMode: String = "readonly"
    private var allowPcAirDrive: Boolean = true
    private var ignorePcAirDriveCheckChange: Boolean = false
    private var isSharingActive: Boolean = false
    private var isStartingShare: Boolean = false
    private var shareStartingLabel: String = "Starting P2P Share…"
    private var shareQrRevealed: Boolean = false
    private var activeShareExpiresAtMs: Long = 0L
    private var isAppLocked: Boolean = false
    private var suppressNextAppLock: Boolean = false
    private var lastBackgroundedAtMs: Long = 0L
    private var activeSharePairCode: String = ""
    private var activeShareDir: String = ""
    private var activeShareMode: String = "readonly"
    private var activeShareTransferCount: Int = 0
    private var activeShareLastTransfer: String = ""
    private var activeShareQrBitmap: Bitmap? = null
    private var shareDialog: AlertDialog? = null
    private var shareWatcherActive: Boolean = false
    private var lastShareGeneration: Int = -1
    private var lastShareLabel: String = ""
    private val uiHandler = Handler(Looper.getMainLooper())
    private val shareWatchRunnable = object : Runnable {
        override fun run() {
            if (!shareWatcherActive || !isUiActive || !isSharingActive) return
            refreshShareStatus(silent = true)
            if (shareWatcherActive && isUiActive && isSharingActive) {
                uiHandler.postDelayed(this, 3000L)
            }
        }
    }
    private var sessionWatcherActive = false
    private val sessionWatchRunnable = object : Runnable {
        override fun run() {
            if (!sessionWatcherActive || !isUiActive || !isConnectedSession || currentAuthError != null) return
            thread {
                val ae = fetchClientAuthError()
                if (ae != null && isUiActive && isConnectedSession) {
                    runOnUiThread {
                        if (currentAuthError == null) handleAuthDeclined(ae)
                    }
                }
            }
            if (sessionWatcherActive && isUiActive && isConnectedSession && currentAuthError == null) {
                uiHandler.postDelayed(this, 3000L)
            }
        }
    }
    private var connectedHost: String = "Peer"
    private var connectedTargets: String = ""
    private var currentRemotePath: String = ""
    private var currentAccessMode: String = "upload"
    @Volatile
    private var isLanDirectSession: Boolean = false
    private var viewMode: FileViewMode = FileViewMode.LIST
    private var sortMode: String = "name"
    private var searchQuery: String = ""
    private var currentEntries: List<RemoteEntry> = emptyList()

    private val baseUrl = "http://127.0.0.1:18888"
    private val fileShareUrl = "http://127.0.0.1:18894"

    private val multiFilePickerLauncher = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) {
            val queued = TransferManager.enqueueUploads(applicationContext, uris, fileShareUrl, currentRemotePath)
            Toast.makeText(this, "Queued ${queued.size} upload(s)", Toast.LENGTH_SHORT).show()
        }
    }

    private val exportBackupLauncher = registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri == null) return@registerForActivityResult
        thread {
            val res = AppBackupManager.exportToUri(applicationContext, uri)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                res.onSuccess {
                    Toast.makeText(this, "Backup exported successfully", Toast.LENGTH_LONG).show()
                }.onFailure { err ->
                    Toast.makeText(this, "Export failed: ${err.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private val importBackupLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@registerForActivityResult
        thread {
            val res = AppBackupManager.importFromUri(applicationContext, uri)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                res.onSuccess { sum ->
                    renderSavedPeers()
                    Toast.makeText(
                        this,
                        "Restored ${sum.savedPeers} device(s), ${sum.playlists} playlist(s), ${sum.bookmarks} bookmark(s), ${sum.audioChannels} channel(s)",
                        Toast.LENGTH_LONG,
                    ).show()
                }.onFailure { err ->
                    Toast.makeText(this, "Import failed: ${err.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private val openTreeLauncher = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            LocalStorageManager.setSafDestination(applicationContext, uri)
            safNavStack.clear()
            currentLocalLocation = LocalStorageManager.getActiveDestination(applicationContext)
            refreshDestinationStrip()
            if (sessionPage.visibility == View.VISIBLE && activeTab == FileTab.LOCAL) {
                loadLocalList()
            }
            Toast.makeText(this, "Download folder updated", Toast.LENGTH_SHORT).show()
        }
    }

    private val allFilesSettingsLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { _ ->
        onFullStoragePermissionResult("Full Storage Access enabled", showDeniedToast = false)
    }

    private val legacyStoragePermLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { _ ->
        onFullStoragePermissionResult("Storage permission granted", showDeniedToast = true)
    }

    private fun onFullStoragePermissionResult(successToast: String, showDeniedToast: Boolean) {
        if (LocalStorageManager.hasAllFilesPermission(this)) {
            val dir = currentLocalLocation?.fileDir ?: LocalStorageManager.defaultAllFilesDir()
            LocalStorageManager.setAllFilesDestination(applicationContext, dir)
            safNavStack.clear()
            currentLocalLocation = LocalStorageManager.getActiveDestination(applicationContext)
            refreshDestinationStrip()
            if (sessionPage.visibility == View.VISIBLE && activeTab == FileTab.LOCAL) {
                loadLocalList()
            }
            Toast.makeText(this, successToast, Toast.LENGTH_SHORT).show()
            if (::shareFolderText.isInitialized) {
                val savedShare = getSharedPreferences("p2pbeam", MODE_PRIVATE).getString("share_dir", null)
                if (savedShare.isNullOrBlank()) {
                    selectedShareDir = resolveDefaultShareDir()
                }
                updateShareCardUi()
            }
        } else if (showDeniedToast) {
            Toast.makeText(this, "Storage permission denied", Toast.LENGTH_SHORT).show()
        }
    }

    private val scanLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        if (res.resultCode == RESULT_OK) {
            val qr = res.data?.getStringExtra(ScanQrActivity.EXTRA_QR_TEXT).orEmpty()
            if (qr.isNotBlank()) {
                if (PcAudioReceiver.parseStreamUrl(qr) != null) {
                    openPcAudioSheet(initialUrl = qr, autoStart = true)
                } else {
                    previewPairing(qr)
                }
            }
        }
    }

    private val cameraPermLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) launchScanner() else statusText.text = "Camera permission required to scan QR."
    }

    private val notifPermLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { _ -> }

    private val deviceCredentialLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { res ->
        AuthGuardUi.handleDeviceCredentialResult(res.resultCode == RESULT_OK)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        DebugLogManager.installCrashHandler(applicationContext)
        DebugLogManager.log(applicationContext, "lifecycle", "onCreate")

        @Suppress("DEPRECATION")
        window.apply {
            clearFlags(android.view.WindowManager.LayoutParams.FLAG_TRANSLUCENT_STATUS)
            addFlags(android.view.WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
            statusBarColor = Color.parseColor("#0F172A")
            navigationBarColor = Color.parseColor("#090D16")
        }
        try {
            val ctrl = androidx.core.view.WindowCompat.getInsetsController(window, window.decorView)
            ctrl.isAppearanceLightStatusBars = false
            ctrl.isAppearanceLightNavigationBars = false
        } catch (_: Exception) {}

        val prefs = getSharedPreferences("p2pbeam", MODE_PRIVATE)
        securityPrefs = ShareSecurityPrefs.load(this)
        authToken = prefs.getString("token", null)
        viewMode = FileViewMode.fromKey(prefs.getString("file_view_mode", "list"))
        sortMode = prefs.getString("file_sort_mode", "name") ?: "name"
        showQuickBar = prefs.getBoolean("show_quick_bar", false)
        selectedShareMode = prefs.getString("share_mode", "readonly") ?: "readonly"
        if (selectedShareMode !in listOf("readonly", "upload", "full")) selectedShareMode = "readonly"
        allowPcAirDrive = prefs.getBoolean("share_allow_pc_airdrive", true)
        selectedShareDir = prefs.getString("share_dir", null)?.takeIf { it.isNotBlank() && File(it).isDirectory } ?: resolveDefaultShareDir()

        val verName = try {
            packageManager.getPackageInfo(packageName, 0).versionName ?: "dev"
        } catch (_: Exception) { "dev" }

        val rootContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#090D16"))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(rootContainer) { v, insets ->
            val bars = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        val hd = { v: Int -> FileViewUi.dp(this, v) }
        homeHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#0F172A"))
            setPadding(hd(18), hd(12), hd(14), hd(12))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        val brandCol = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        brandCol.addView(TextView(this).apply {
            text = "p2pbeam"
            textSize = 20f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#F1F5F9"))
        })
        brandCol.addView(TextView(this).apply {
            text = " $verName"
            textSize = 11f
            setTextColor(Color.parseColor("#64748B"))
            setPadding(hd(6), hd(2), 0, 0)
        })
        homeLivePill = TextView(this).apply {
            text = "● LIVE"
            textSize = 11.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#4ADE80"))
            background = cardBg("#0F291E", "#166534")
            setPadding(hd(10), hd(5), hd(10), hd(5))
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { rightMargin = hd(8) }
            setOnClickListener {
                if (activeHomeTab == HomeTab.SHARE && isSharingActive && activeShareQrBitmap != null) {
                    revealShareQrAndThen { showFullscreenQrDialog() }
                } else {
                    selectHomeTab(HomeTab.SHARE)
                }
            }
        }
        val btnHomeSettings = TextView(this).apply {
            text = "⚙"
            textSize = 18f
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#E2E8F0"))
            background = FileViewUi.ripplePill("#1E293B", hd(10).toFloat())
            setPadding(hd(12), hd(6), hd(12), hd(6))
            setOnClickListener { showSettingsBottomSheet() }
        }
        homeHeader.addView(brandCol)
        homeHeader.addView(homeLivePill)
        homeHeader.addView(btnHomeSettings)

        homeStageFrame = android.widget.FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }

        // === PAGE 1A: CONNECT TAB ===
        connectPage = ScrollView(this).apply {
            isFillViewport = true
            layoutParams = android.widget.FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        val connectCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(hd(18), hd(14), hd(18), hd(24))
        }

        statusText = TextView(this).apply {
            text = "Starting embedded runtime..."
            textSize = 13.5f
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(hd(4), 0, hd(4), hd(14))
        }

        pinRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            visibility = View.GONE
            setPadding(0, 0, 0, 20)
        }
        pinInput = EditText(this).apply {
            hint = "6-digit PIN (external client)"
            setTextColor(Color.parseColor("#E8EEFC"))
            setHintTextColor(Color.parseColor("#64748B"))
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val btnLogin = Button(this).apply {
            text = "Login"
            setOnClickListener { loginWithPin(pinInput.text.toString().trim()) }
        }
        pinRow.addView(pinInput)
        pinRow.addView(btnLogin)

        // Saved Peers ("My Devices")
        myDevicesCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg("#11192B", "#1F2B45")
            setPadding(36, 32, 36, 32)
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = 24 }
        }
        val myDevTitle = TextView(this).apply {
            text = "My Devices"
            textSize = 18f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#E8EEFC"))
            setPadding(0, 0, 0, 12)
        }
        myDevicesList = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        myDevicesCard.addView(myDevTitle)
        myDevicesCard.addView(myDevicesList)

        val scanCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg("#11192B", "#1F2B45")
            setPadding(hd(20), hd(20), hd(20), hd(20))
        }
        val scanPrompt = TextView(this).apply {
            text = "Connect to Peer"
            textSize = 18f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#F1F5F9"))
        }
        val scanDesc = TextView(this).apply {
            text = "Scan a QR code from Desktop Console or another Phone, or paste a pairing code."
            textSize = 13.5f
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(0, hd(6), 0, hd(18))
        }
        val btnScan = Button(this).apply {
            text = "📷  Scan QR Code"
            isAllCaps = false
            textSize = 16f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            background = pillBg("#2563EB")
            setPadding(hd(16), hd(14), hd(16), hd(14))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            setOnClickListener { ensureCameraAndScan() }
        }
        val btnPasteCode = Button(this).apply {
            text = "📋  Paste Pairing Code"
            isAllCaps = false
            textSize = 14f
            setTextColor(Color.parseColor("#E2E8F0"))
            background = cardBg("#182338", "#2B3B5E")
            setPadding(hd(16), hd(12), hd(16), hd(12))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = hd(10) }
            setOnClickListener { showPasteCodeDialog() }
        }
        scanCard.addView(scanPrompt)
        scanCard.addView(scanDesc)
        scanCard.addView(btnScan)
        scanCard.addView(btnPasteCode)

        val cd = { v: Int -> FileViewUi.dp(this, v) }
        val shareCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg("#11192B", "#1F2B45")
            setPadding(36, 32, 36, 32)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = 24 }
        }
        val shareHdrRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val sharePrompt = TextView(this).apply {
            text = "Share from This Phone"
            textSize = 18f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#E8EEFC"))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        shareStatusPill = TextView(this).apply {
            text = "OFF"
            textSize = 11f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#94A3B8"))
            background = pillBg("#1E293B")
            setPadding(cd(10), cd(4), cd(10), cd(4))
        }
        shareHdrRow.addView(sharePrompt)
        shareHdrRow.addView(shareStatusPill)

        val shareDesc = TextView(this).apply {
            text = "Share photos or any folder directly to PC or another Android via P2P QR."
            textSize = 13.5f
            setTextColor(Color.parseColor("#8B9DC3"))
            setPadding(0, 8, 0, 14)
        }

        btnShareGrantAccess = Button(this).apply {
            text = "🔓 Grant Full Storage Access (Photos / Any Folder)"
            isAllCaps = false
            textSize = 12.5f
            setTextColor(Color.parseColor("#FDE68A"))
            background = FileViewUi.ripplePill("#78350F", cd(10).toFloat())
            setPadding(cd(12), cd(8), cd(12), cd(8))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = cd(10) }
            setOnClickListener { requestAllFilesPermission() }
        }
        btnShareBgWarning = Button(this).apply {
            text = "🔋 Keep p2pbeam Alive in Background — Tap to configure"
            isAllCaps = false
            textSize = 12.5f
            setTextColor(Color.parseColor("#FDE68A"))
            background = FileViewUi.ripplePill("#78350F", cd(10).toFloat())
            setPadding(cd(12), cd(8), cd(12), cd(8))
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = cd(10) }
            setOnClickListener { BackgroundSetupUi.showBackgroundSetupSheet(this@MainActivity) { suppressNextAppLock = true } }
        }

        val shareFolderRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = cardBg("#0B1120", "#1F2B45")
            setPadding(cd(12), cd(10), cd(10), cd(10))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = cd(10) }
        }
        shareFolderText = TextView(this).apply {
            text = formatShareShortLabel(selectedShareDir)
            textSize = 13f
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.MIDDLE
            setTextColor(Color.parseColor("#E8EEFC"))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = cd(8) }
        }
        val btnPickShareFolder = FileViewUi.pillButton(
            context = this,
            text = "Choose",
            bgHex = "#24324D",
            textSizeSp = 12.5f,
            padHDp = 12,
            padVDp = 7,
            radiusDp = 9,
            bold = true,
        ) { showShareFolderPickerSheet() }
        shareFolderRow.addView(shareFolderText)
        shareFolderRow.addView(btnPickShareFolder)

        val shareModeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = cd(12) }
        }
        fun buildModeChip(modeKey: String, label: String): TextView = TextView(this).apply {
            text = label
            textSize = 12f
            gravity = Gravity.CENTER
            setTypeface(null, Typeface.BOLD)
            setPadding(cd(8), cd(8), cd(8), cd(8))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                if (modeKey != "full") marginEnd = cd(6)
            }
            setOnClickListener {
                val targetDir = if (isSharingActive) activeShareDir.ifBlank { selectedShareDir } else selectedShareDir
                val applyMode = {
                    selectedShareMode = modeKey
                    getSharedPreferences("p2pbeam", MODE_PRIVATE).edit().putString("share_mode", modeKey).apply()
                    updateShareCardUi()
                    if (isSharingActive && activeShareMode != modeKey) {
                        updateActivePhoneShare(targetDir, modeKey, openQrDialog = false)
                    }
                }
                val needsElevateAuth = modeKey != "readonly" && (isSharingActive || modeKey == "full")
                val runWithWarning = {
                    if (modeKey == "full" && selectedShareMode != "full" && isSensitiveShareDir(targetDir)) {
                        confirmFullModeAndApply(targetDir, applyMode)
                    } else {
                        applyMode()
                    }
                }
                if (needsElevateAuth && modeKey != selectedShareMode) {
                    requireShareAuth(
                        title = "Allow ${modeKey.uppercase(Locale.US)} Access",
                        subtitle = "Verify identity before elevating share permissions",
                    ) { runWithWarning() }
                } else {
                    runWithWarning()
                }
            }
        }
        btnShareModeRo = buildModeChip("readonly", "Read-Only")
        btnShareModeUp = buildModeChip("upload", "+ Upload")
        btnShareModeFull = buildModeChip("full", "Full")
        shareModeRow.addView(btnShareModeRo)
        shareModeRow.addView(btnShareModeUp)
        shareModeRow.addView(btnShareModeFull)

        val shareTtlRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = cd(12) }
        }
        shareTtlRow.addView(TextView(this).apply {
            text = "⏱ Auto-Stop"
            textSize = 11.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#94A3B8"))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = cd(8) }
        })
        fun buildTtlChip(mins: Int, label: String): TextView = TextView(this).apply {
            text = label
            textSize = 11.5f
            gravity = Gravity.CENTER
            setTypeface(null, Typeface.BOLD)
            setPadding(cd(6), cd(6), cd(6), cd(6))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                if (mins != 0) marginEnd = cd(5)
            }
            setOnClickListener { setAutoStopMinutes(mins) }
        }
        btnTtl15 = buildTtlChip(15, "15m")
        btnTtl30 = buildTtlChip(30, "30m")
        btnTtl60 = buildTtlChip(60, "1h")
        btnTtlOff = buildTtlChip(0, "Manual")
        shareTtlRow.addView(btnTtl15)
        shareTtlRow.addView(btnTtl30)
        shareTtlRow.addView(btnTtl60)
        shareTtlRow.addView(btnTtlOff)

        btnStartPhoneShare = Button(this).apply {
            text = "📡 Start Sharing (Show QR)"
            isAllCaps = false
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#042F2E"))
            background = pillBg("#10B981")
            setPadding(32, 24, 32, 24)
            setOnClickListener {
                val runAction = {
                    val authTitle = if (isSharingActive) "Update Active Share" else "Start Phone Share"
                    val authSub = "Verify identity to share ${formatShareShortLabel(selectedShareDir)}"
                    requireShareAuth(title = authTitle, subtitle = authSub) {
                        if (isSharingActive) {
                            updateActivePhoneShare(selectedShareDir, selectedShareMode, openQrDialog = false)
                        } else {
                            startPhoneShare(selectedShareDir, selectedShareMode, openQrDialog = false)
                        }
                    }
                }
                if (selectedShareMode == "full" && isSensitiveShareDir(selectedShareDir) && !isSharingActive) {
                    confirmFullModeAndApply(selectedShareDir, runAction)
                } else {
                    runAction()
                }
            }
        }

        shareActiveBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = cd(10) }
        }
        shareQrLockedCover = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = cardBg("#0B1120", "#334155")
            setPadding(cd(18), cd(26), cd(18), cd(26))
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = cd(8) }
            addView(TextView(this@MainActivity).apply {
                text = "🔒 QR & Pair Code Hidden"
                textSize = 14f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor("#E2E8F0"))
                gravity = Gravity.CENTER
            })
            addView(TextView(this@MainActivity).apply {
                text = "Tap to authenticate & reveal"
                textSize = 12f
                setTextColor(Color.parseColor("#93C5FD"))
                gravity = Gravity.CENTER
                setPadding(0, cd(6), 0, 0)
            })
            setOnClickListener { revealShareQrAndThen {} }
        }
        shareQrCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                cornerRadius = cd(16).toFloat()
                setColor(Color.WHITE)
            }
            setPadding(cd(14), cd(14), cd(14), cd(14))
            setOnClickListener { revealShareQrAndThen { showFullscreenQrDialog() } }
        }
        shareQrImage = ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(cd(188), cd(188))
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        shareQrCard.addView(shareQrImage)
        shareQrHint = TextView(this).apply {
            text = "Tap QR to enlarge for scanning"
            textSize = 11.5f
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(0, cd(6), 0, cd(6))
        }
        shareStatsText = TextView(this).apply {
            text = "Waiting for peer…"
            textSize = 12.5f
            gravity = Gravity.CENTER_HORIZONTAL
            setTextColor(Color.parseColor("#93C5FD"))
            setPadding(0, 0, 0, cd(6))
        }
        shareCodeText = TextView(this).apply {
            text = ""
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
            setTextColor(Color.parseColor("#CBD5E1"))
            background = cardBg("#0B1120", "#1F2B45")
            setPadding(cd(10), cd(8), cd(10), cd(8))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            setOnClickListener {
                revealShareQrAndThen {
                    if (activeSharePairCode.isNotBlank()) copyToClipboard("Pairing code", activeSharePairCode)
                }
            }
        }
        chkAllowPcAirDrive = android.widget.CheckBox(this).apply {
            text = "Allow connected PC to Web View / Map Drive"
            isChecked = allowPcAirDrive
            textSize = 12.5f
            setTextColor(Color.parseColor("#CBD5E1"))
            buttonTintList = android.content.res.ColorStateList.valueOf(Color.parseColor("#38BDF8"))
            setPadding(cd(4), cd(2), 0, cd(4))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = cd(4) }
            setOnCheckedChangeListener { _, isChecked ->
                if (ignorePcAirDriveCheckChange) return@setOnCheckedChangeListener
                val commitCheck = {
                    allowPcAirDrive = isChecked
                    prefs.edit().putBoolean("share_allow_pc_airdrive", isChecked).apply()
                    updateShareCardUi()
                    thread {
                        try {
                            refreshRuntimeToken()
                            apiCall("POST", "/api/share/pc-airdrive", JSONObject().put("allow", isChecked))
                        } catch (_: Exception) {}
                    }
                }
                if (isChecked && isSharingActive && !allowPcAirDrive) {
                    requireShareAuth(
                        title = "Allow PC Air-Drive",
                        subtitle = "Verify identity to expose Phone Share to connected PC",
                        onCancel = {
                            ignorePcAirDriveCheckChange = true
                            chkAllowPcAirDrive.isChecked = false
                            ignorePcAirDriveCheckChange = false
                        },
                    ) { commitCheck() }
                } else {
                    commitCheck()
                }
            }
        }
        sharePcHintTv = TextView(this).apply {
            text = "PC Air-Drive: paste code in Client Console (Map Drive) or p2pbeam mount <code> Z:"
            textSize = 11f
            setTextColor(Color.parseColor("#64748B"))
            setPadding(0, cd(5), 0, cd(10))
        }
        val shareBtnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        val btnShareCopy = FileViewUi.pillButton(
            context = this,
            text = "📋 Copy",
            bgHex = "#24324D",
            textSizeSp = 12f,
            padHDp = 8,
            padVDp = 9,
            radiusDp = 10,
            bold = true,
        ) {
            revealShareQrAndThen {
                if (activeSharePairCode.isNotBlank()) copyToClipboard("Pairing code", activeSharePairCode)
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = cd(5) }
        }
        val btnShareBigQr = FileViewUi.pillButton(
            context = this,
            text = "🔍 QR",
            bgHex = "#2563EB",
            textColorHex = "#FFFFFF",
            textSizeSp = 12f,
            padHDp = 8,
            padVDp = 9,
            radiusDp = 10,
            bold = true,
        ) { revealShareQrAndThen { showFullscreenQrDialog() } }.apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.85f).apply { marginEnd = cd(5) }
        }
        val btnShareNewQr = FileViewUi.pillButton(
            context = this,
            text = "🔄 New QR",
            bgHex = "#334155",
            textColorHex = "#E8EEFC",
            textSizeSp = 12f,
            padHDp = 8,
            padVDp = 9,
            radiusDp = 10,
            bold = true,
        ) {
            requireShareAuth(
                title = "Generate New Share QR",
                subtitle = "Old QR code will stop working immediately",
            ) {
                startPhoneShare(
                    activeShareDir.ifBlank { selectedShareDir },
                    activeShareMode.ifBlank { selectedShareMode },
                    openQrDialog = false,
                    rotate = true,
                )
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.05f).apply { marginEnd = cd(5) }
        }
        val btnShareStop = FileViewUi.pillButton(
            context = this,
            text = "⏹ Stop",
            bgHex = "#991B1B",
            textColorHex = "#FFFFFF",
            textSizeSp = 12f,
            padHDp = 8,
            padVDp = 9,
            radiusDp = 10,
            bold = true,
        ) { stopPhoneShare() }.apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.85f)
        }
        shareBtnRow.addView(btnShareCopy)
        shareBtnRow.addView(btnShareBigQr)
        shareBtnRow.addView(btnShareNewQr)
        shareBtnRow.addView(btnShareStop)
        shareActiveBox.addView(shareQrLockedCover)
        shareActiveBox.addView(shareQrCard)
        shareActiveBox.addView(shareQrHint)
        shareActiveBox.addView(shareStatsText)
        shareActiveBox.addView(shareCodeText)
        shareActiveBox.addView(sharePcHintTv)
        shareActiveBox.addView(shareBtnRow)

        shareStartingRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            background = cardBg("#132033", "#38BDF8")
            setPadding(cd(12), cd(10), cd(12), cd(10))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = cd(8) }
        }
        val shareSpinner = ProgressBar(this, null, android.R.attr.progressBarStyleSmall).apply {
            isIndeterminate = true
            indeterminateTintList = ColorStateList.valueOf(Color.parseColor("#38BDF8"))
            layoutParams = LinearLayout.LayoutParams(cd(18), cd(18)).apply { marginEnd = cd(10) }
        }
        shareStartingText = TextView(this).apply {
            text = "Starting P2P Share…"
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#BAE6FD"))
        }
        shareStartingRow.addView(shareSpinner)
        shareStartingRow.addView(shareStartingText)

        shareCard.addView(shareHdrRow)
        shareCard.addView(shareDesc)
        shareCard.addView(btnShareGrantAccess)
        shareCard.addView(btnShareBgWarning)
        shareCard.addView(shareFolderRow)
        shareCard.addView(shareModeRow)
        shareCard.addView(shareTtlRow)
        shareCard.addView(chkAllowPcAirDrive)
        shareCard.addView(btnStartPhoneShare)
        shareCard.addView(shareStartingRow)
        shareCard.addView(shareActiveBox)

        (myDevicesCard.layoutParams as? LinearLayout.LayoutParams)?.apply {
            topMargin = hd(16)
            bottomMargin = 0
        }
        (shareCard.layoutParams as? LinearLayout.LayoutParams)?.apply {
            topMargin = 0
        }

        val connectSpacer = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        val connectFooter = TextView(this).apply {
            text = "Tap a saved device or scan QR to browse, preview & Air-Drive"
            textSize = 12f
            gravity = Gravity.CENTER_HORIZONTAL
            setTextColor(Color.parseColor("#64748B"))
            setPadding(0, hd(18), 0, hd(6))
        }

        btnConnectBgWarning = Button(this).apply {
            text = "🔋 Keep p2pbeam Alive in Background — Tap to configure"
            isAllCaps = false
            textSize = 12.5f
            setTextColor(Color.parseColor("#FDE68A"))
            background = FileViewUi.ripplePill("#78350F", hd(10).toFloat())
            setPadding(hd(12), hd(9), hd(12), hd(9))
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = hd(12) }
            setOnClickListener { BackgroundSetupUi.showBackgroundSetupSheet(this@MainActivity) { suppressNextAppLock = true } }
        }

        connectCol.addView(statusText)
        connectCol.addView(pinRow)
        connectCol.addView(btnConnectBgWarning)
        connectCol.addView(scanCard)
        connectCol.addView(myDevicesCard)
        connectCol.addView(connectSpacer)
        connectCol.addView(connectFooter)
        connectPage.addView(connectCol)

        // === PAGE 1B: SHARE TAB ===
        sharePage = ScrollView(this).apply {
            isFillViewport = true
            visibility = View.GONE
            layoutParams = android.widget.FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        val shareCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(hd(18), hd(14), hd(18), hd(24))
        }
        shareCol.addView(shareCard)
        shareCol.addView(TextView(this).apply {
            text = "Note: Phone Share keeps running in the background while on other tabs. Changing the shared folder updates immediately without rescanning."
            textSize = 12f
            setTextColor(Color.parseColor("#64748B"))
            setPadding(hd(4), hd(14), hd(4), hd(8))
        })
        sharePage.addView(shareCol)

        // === PAGE 2: NATIVE FILE MANAGER SESSION SCREEN ===
        sessionPage = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            layoutParams = android.widget.FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        val d = { v: Int -> FileViewUi.dp(this, v) }

        val headerCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#11192B"))
            setPadding(d(12), d(8), d(12), d(6))
        }
        val headerTopRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        btnBackOffline = FileViewUi.pillButton(
            context = this,
            text = "←",
            bgHex = "#24324D",
            textSizeSp = 17f,
            padHDp = 10,
            padVDp = 7,
            radiusDp = 11,
            bold = true,
            minWidthDp = 42,
            minHeightDp = 40,
        ) { showConnectPage() }.apply {
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = d(8) }
        }
        val headerTitleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = d(8)
            }
        }
        sessionHostText = TextView(this).apply {
            text = "● Connected"
            textSize = 15f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#22C55E"))
        }
        accessBadge = TextView(this).apply {
            text = "Upload"
            textSize = 10f
            maxLines = 1
            setTextColor(Color.parseColor("#E8EEFC"))
            background = pillBg("#1E293B")
            setPadding(d(8), d(2), d(8), d(2))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = d(2) }
        }
        headerTitleCol.addView(sessionHostText)
        headerTitleCol.addView(accessBadge)

        btnSessionShare = FileViewUi.pillButton(
            context = this,
            text = "📡",
            bgHex = "#1E293B",
            textColorHex = "#CBD5E1",
            textSizeSp = 14f,
            padHDp = 8,
            padVDp = 7,
            radiusDp = 11,
            bold = true,
            minWidthDp = 38,
            minHeightDp = 40,
        ) { showSessionAirDriveSheet() }.apply {
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = d(6) }
        }
        btnQueue = FileViewUi.pillButton(
            context = this,
            text = "Q",
            bgHex = "#24324D",
            textSizeSp = 14f,
            padHDp = 11,
            padVDp = 8,
            radiusDp = 11,
            bold = true,
            minWidthDp = 42,
            minHeightDp = 40,
        ) { showTransferQueueDialog() }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = d(7) }
        }
        val btnRefresh = FileViewUi.pillButton(
            context = this,
            text = "↻",
            bgHex = "#24324D",
            textSizeSp = 18f,
            padHDp = 10,
            padVDp = 7,
            radiusDp = 11,
            bold = true,
            minWidthDp = 42,
            minHeightDp = 40,
        ) {
            if (activeTab == FileTab.REMOTE) loadRemoteList(currentRemotePath) else loadLocalList()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = d(7) }
        }
        btnToggleSearch = FileViewUi.pillButton(
            context = this,
            text = "🔍",
            bgHex = "#1E293B",
            textSizeSp = 16f,
            padHDp = 10,
            padVDp = 7,
            radiusDp = 11,
            minWidthDp = 42,
            minHeightDp = 40,
        ) { toggleSearchBar(null) }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = d(7) }
        }
        val btnSessionPcAudio = FileViewUi.pillButton(
            context = this,
            text = "🔊",
            bgHex = "#1E293B",
            textSizeSp = 15f,
            padHDp = 9,
            padVDp = 7,
            radiusDp = 11,
            minWidthDp = 40,
            minHeightDp = 40,
        ) { openPcAudioSheet() }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = d(7) }
        }
        val btnSessionSettings = FileViewUi.pillButton(
            context = this,
            text = "⚙",
            bgHex = "#24324D",
            textSizeSp = 17f,
            padHDp = 10,
            padVDp = 7,
            radiusDp = 11,
            bold = true,
            minWidthDp = 42,
            minHeightDp = 40,
        ) { showSettingsBottomSheet() }

        headerTopRow.addView(btnBackOffline)
        headerTopRow.addView(headerTitleCol)
        headerTopRow.addView(btnSessionShare)
        headerTopRow.addView(btnQueue)
        headerTopRow.addView(btnRefresh)
        headerTopRow.addView(btnToggleSearch)
        headerTopRow.addView(btnSessionPcAudio)
        headerTopRow.addView(btnSessionSettings)

        // Optional collapsible Quick Bar (toggled from Overflow sheet or preference)
        quickBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = if (showQuickBar) View.VISIBLE else View.GONE
            background = GradientDrawable().apply {
                cornerRadius = d(8).toFloat()
                setColor(Color.parseColor("#0B1120"))
            }
            setPadding(d(10), d(6), d(10), d(6))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = d(6) }
        }
        val quickInfoRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        sessionTargetsText = TextView(this).apply {
            text = ""
            textSize = 11f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setTextColor(Color.parseColor("#8B9DC3"))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = d(8)
            }
        }
        quickDestText = TextView(this).apply {
            text = "Save: Download/p2pbeam"
            textSize = 11f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.MIDDLE
            setTextColor(Color.parseColor("#94A3B8"))
        }
        quickInfoRow.addView(sessionTargetsText)
        quickInfoRow.addView(quickDestText)

        val quickBtnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = d(5) }
        }
        btnQuickLogs = FileViewUi.pillButton(
            context = this,
            text = "📜 Logs",
            bgHex = "#1E293B",
            textSizeSp = 11.5f,
            padHDp = 9,
            padVDp = 4,
            radiusDp = 8,
        ) { showTransferLogs() }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = d(6) }
        }
        val btnQuickStorage = FileViewUi.pillButton(
            context = this,
            text = "🗂️ Storage",
            bgHex = "#1E293B",
            textSizeSp = 11.5f,
            padHDp = 9,
            padVDp = 4,
            radiusDp = 8,
        ) { showDestinationSettingsDialog() }
        val quickSpacer = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
        }
        btnQuickDisconnect = FileViewUi.pillButton(
            context = this,
            text = "Disconnect",
            bgHex = "#991B1B",
            textColorHex = "#FFFFFF",
            textSizeSp = 11.5f,
            padHDp = 10,
            padVDp = 4,
            radiusDp = 8,
            bold = true,
        ) {
            if (isConnectedSession) confirmDisconnect() else showConnectPage()
        }
        val btnQuickClipboard = FileViewUi.pillButton(
            context = this,
            text = "📋 Note",
            bgHex = "#1E293B",
            textSizeSp = 11.5f,
            padHDp = 9,
            padVDp = 4,
            radiusDp = 8,
        ) {
            if (!isConnectedSession) {
                Toast.makeText(this, "Connect to a PC first to sync notes", Toast.LENGTH_SHORT).show()
            } else {
                showClipboardSyncDialog()
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = d(6) }
        }
        btnQuickType = FileViewUi.pillButton(
            context = this,
            text = "⌨️ Type",
            bgHex = "#1E293B",
            textSizeSp = 11.5f,
            padHDp = 9,
            padVDp = 4,
            radiusDp = 8,
        ) {
            if (!isConnectedSession) {
                Toast.makeText(this, "Connect to a PC first to use Remote Keyboard", Toast.LENGTH_SHORT).show()
            } else {
                showRemoteKeyboardSetupDialog()
            }
        }.apply {
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = d(6) }
        }
        quickBtnRow.addView(btnQuickLogs)
        quickBtnRow.addView(btnQuickStorage)
        quickBtnRow.addView(btnQuickClipboard)
        quickBtnRow.addView(btnQuickType)
        quickBtnRow.addView(quickSpacer)
        quickBtnRow.addView(btnQuickDisconnect)
        quickBar.addView(quickInfoRow)
        quickBar.addView(quickBtnRow)

        tabBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = d(6) }
        }
        btnTabRemote = FileViewUi.pillButton(
            context = this,
            text = "☁ Remote",
            bgHex = "#2563EB",
            textColorHex = "#FFFFFF",
            textSizeSp = 13.5f,
            padHDp = 10,
            padVDp = 8,
            radiusDp = 10,
            bold = true,
            minHeightDp = 36,
        ) { switchTab(FileTab.REMOTE) }.apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = d(6) }
        }
        btnTabLocal = FileViewUi.pillButton(
            context = this,
            text = "📁 Local",
            bgHex = "#1E293B",
            textColorHex = "#94A3B8",
            textSizeSp = 13.5f,
            padHDp = 10,
            padVDp = 8,
            radiusDp = 10,
            bold = true,
            minHeightDp = 36,
        ) { switchTab(FileTab.LOCAL) }.apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        tabBar.addView(btnTabRemote)
        tabBar.addView(btnTabLocal)

        headerCard.addView(headerTopRow)
        headerCard.addView(quickBar)
        headerCard.addView(tabBar)

        // Compact Navigation + View + Sort Toolbar (+ collapsible Search)
        val toolbar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0D1424"))
            setPadding(d(12), d(6), d(12), d(6))
        }
        val navRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        btnUpDir = FileViewUi.pillButton(
            context = this,
            text = "↑",
            bgHex = "#24324D",
            textSizeSp = 15f,
            padHDp = 10,
            padVDp = 6,
            radiusDp = 10,
            bold = true,
            minWidthDp = 40,
            minHeightDp = 36,
        ) {
            if (activeTab == FileTab.REMOTE) navigateUpFolder() else navigateLocalUp()
        }.apply {
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = d(6) }
        }
        pathBreadcrumb = TextView(this).apply {
            text = "/"
            textSize = 13.5f
            setTextColor(Color.parseColor("#E8EEFC"))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.START
            isClickable = true
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = d(6) }
            setOnClickListener { openBookmarksHistorySheet() }
        }
        btnViewMode = FileViewUi.pillButton(
            context = this,
            text = "☰▾",
            bgHex = "#1E293B",
            textSizeSp = 14.5f,
            padHDp = 10,
            padVDp = 6,
            radiusDp = 10,
            minWidthDp = 44,
            minHeightDp = 36,
        ) { showViewModeSheet() }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = d(6) }
        }
        btnSort = FileViewUi.pillButton(
            context = this,
            text = "⇅▾",
            bgHex = "#1E293B",
            textSizeSp = 14.5f,
            padHDp = 10,
            padVDp = 6,
            radiusDp = 10,
            minWidthDp = 44,
            minHeightDp = 36,
        ) { showSortModeSheet() }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = d(6) }
        }
        btnSelectMode = FileViewUi.pillButton(
            context = this,
            text = "☑",
            bgHex = "#1E293B",
            textSizeSp = 14f,
            padHDp = 10,
            padVDp = 6,
            radiusDp = 10,
            bold = true,
            minWidthDp = 40,
            minHeightDp = 36,
        ) { toggleMultiSelectMode() }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = d(6) }
        }
        btnZipDir = FileViewUi.iconPillButton(
            context = this,
            iconResId = R.drawable.ic_download_tray,
            text = ".zip",
            bgHex = "#15803D",
            textColorHex = "#FFFFFF",
            textSizeSp = 12.5f,
            padHDp = 9,
            padVDp = 6,
            radiusDp = 10,
            iconSizeDp = 15,
            bold = true,
            minHeightDp = 36,
        ) {
            val u = "$fileShareUrl/api/download-zip?path=" + Uri.encode(currentRemotePath)
            queueDownload(u)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = d(6) }
        }
        btnLocalActionChip = FileViewUi.pillButton(
            context = this,
            text = "🎯 Target",
            bgHex = "#166534",
            textColorHex = "#FFFFFF",
            textSizeSp = 12.5f,
            padHDp = 10,
            padVDp = 6,
            radiusDp = 10,
            bold = true,
            minWidthDp = 42,
            minHeightDp = 36,
        ) {
            setCurrentLocalAsTarget()
        }.apply {
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = d(6) }
        }
        val btnToolbarMore = FileViewUi.pillButton(
            context = this,
            text = "⋯",
            bgHex = "#1E293B",
            textSizeSp = 17f,
            padHDp = 10,
            padVDp = 6,
            radiusDp = 10,
            bold = true,
            minWidthDp = 42,
            minHeightDp = 36,
        ) { showHeaderOverflowSheet() }

        navRow.addView(btnUpDir)
        navRow.addView(pathBreadcrumb)
        navRow.addView(btnViewMode)
        navRow.addView(btnSort)
        navRow.addView(btnSelectMode)
        navRow.addView(btnZipDir)
        navRow.addView(btnLocalActionChip)
        navRow.addView(btnToolbarMore)

        searchRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = d(6) }
        }
        searchInput = EditText(this).apply {
            hint = "Search files..."
            textSize = 13f
            setSingleLine(true)
            setTextColor(Color.parseColor("#E8EEFC"))
            setHintTextColor(Color.parseColor("#64748B"))
            background = cardBg("#11192B", "#1F2B45")
            setPadding(d(12), d(6), d(12), d(6))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = d(6) }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    searchQuery = s?.toString().orEmpty()
                    if (activeTab == FileTab.REMOTE) renderRemoteEntries() else renderLocalEntries()
                }
                override fun afterTextChanged(s: Editable?) {}
            })
        }
        val btnCloseSearch = FileViewUi.pillButton(
            context = this,
            text = "✕",
            bgHex = "#1E293B",
            textSizeSp = 12f,
            padHDp = 9,
            padVDp = 6,
            radiusDp = 9,
        ) { toggleSearchBar(false) }
        searchRow.addView(searchInput)
        searchRow.addView(btnCloseSearch)

        updateToolbarControlLabels()
        toolbar.addView(navRow)
        toolbar.addView(searchRow)

        // Native File List ScrollView
        val fileScroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
            setBackgroundColor(Color.parseColor("#090D16"))
        }
        fileListContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(d(10), d(8), d(10), d(12))
        }
        fileScroll.addView(fileListContainer)

        // Compact Bottom Write Action Bar
        bottomActionBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.parseColor("#0D1424"))
            setPadding(d(12), d(8), d(12), d(8))
        }
        val btnUploadFiles = FileViewUi.iconPillButton(
            context = this,
            iconResId = R.drawable.ic_upload_tray,
            text = "Upload Files",
            bgHex = "#0284C7",
            textColorHex = "#FFFFFF",
            textSizeSp = 13f,
            padHDp = 12,
            padVDp = 9,
            radiusDp = 12,
            iconSizeDp = 17,
            bold = true,
        ) { suppressNextAppLock = true; multiFilePickerLauncher.launch(arrayOf("*/*")) }.apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.3f).apply { marginEnd = d(8) }
        }
        val btnNewFolder = FileViewUi.pillButton(
            context = this,
            text = "+ New Folder",
            bgHex = "#24324D",
            textSizeSp = 13f,
            padHDp = 12,
            padVDp = 9,
            radiusDp = 12,
            bold = true,
        ) { showNewFolderDialog() }.apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        bottomActionBar.addView(btnUploadFiles)
        bottomActionBar.addView(btnNewFolder)

        // Compact Bottom Local Folder Action Bar
        localActionBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            visibility = View.GONE
            setBackgroundColor(Color.parseColor("#0D1424"))
            setPadding(d(12), d(8), d(12), d(8))
        }
        val btnLocalNewFolder = FileViewUi.pillButton(
            context = this,
            text = "+ New Folder",
            bgHex = "#24324D",
            textSizeSp = 13f,
            padHDp = 12,
            padVDp = 9,
            radiusDp = 12,
            bold = true,
        ) { showLocalNewFolderDialog() }.apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = d(8) }
        }
        val btnLocalStorage = FileViewUi.pillButton(
            context = this,
            text = "📂 Folder",
            bgHex = "#2563EB",
            textColorHex = "#FFFFFF",
            textSizeSp = 13f,
            padHDp = 10,
            padVDp = 9,
            radiusDp = 12,
            bold = true,
        ) { showDestinationSettingsDialog() }.apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = d(8) }
        }
        btnLocalShare = FileViewUi.pillButton(
            context = this,
            text = "📡 Share",
            bgHex = "#10B981",
            textColorHex = "#042F2E",
            textSizeSp = 13f,
            padHDp = 10,
            padVDp = 9,
            radiusDp = 12,
            bold = true,
        ) { showShareCurrentLocalFolderSheet() }.apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        localActionBar.addView(btnLocalNewFolder)
        localActionBar.addView(btnLocalStorage)
        localActionBar.addView(btnLocalShare)

        // Transfer Progress + Cancel Bar
        transferBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setBackgroundColor(Color.parseColor("#0D1424"))
            setPadding(d(12), d(4), d(12), d(6))
        }
        downloadProgressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = d(8) }
        }
        btnCancelTransfer = FileViewUi.pillButton(
            context = this,
            text = "Cancel",
            bgHex = "#991B1B",
            textColorHex = "#FFFFFF",
            textSizeSp = 11.5f,
            padHDp = 10,
            padVDp = 5,
            radiusDp = 9,
            bold = true,
        ) {
            TransferManager.cancelActive(applicationContext)
            sessionStatusText.text = "Cancelling transfer..."
        }
        transferBar.addView(downloadProgressBar)
        transferBar.addView(btnCancelTransfer)

        val sessionBottom = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.parseColor("#11192B"))
            setPadding(d(12), d(5), d(12), d(8))
        }
        sessionStatusText = TextView(this).apply {
            text = "Ready"
            textSize = 11.5f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setTextColor(Color.parseColor("#8B9DC3"))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = d(8) }
        }
        val sessionFooter = TextView(this).apply {
            text = "v$verName"
            textSize = 10.5f
            setTextColor(Color.parseColor("#64748B"))
        }
        sessionBottom.addView(sessionStatusText)
        sessionBottom.addView(sessionFooter)

        sessionShareLoadingBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setBackgroundColor(Color.parseColor("#132033"))
            setPadding(d(12), d(6), d(12), d(6))
        }
        val sessionShareSpinner = ProgressBar(this, null, android.R.attr.progressBarStyleSmall).apply {
            isIndeterminate = true
            indeterminateTintList = ColorStateList.valueOf(Color.parseColor("#38BDF8"))
            layoutParams = LinearLayout.LayoutParams(d(16), d(16)).apply { marginEnd = d(8) }
        }
        sessionShareLoadingText = TextView(this).apply {
            text = "Starting Phone Air-Drive…"
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#BAE6FD"))
        }
        sessionShareLoadingBar.addView(sessionShareSpinner)
        sessionShareLoadingBar.addView(sessionShareLoadingText)

        // Dark-Navy Multi-Select Bottom Action Bar
        multiSelectBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setBackgroundColor(Color.parseColor("#0B1120"))
            setPadding(d(10), d(8), d(10), d(8))
        }
        multiSelectCountTv = TextView(this).apply {
            text = "0"
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#E2E8F0"))
            maxLines = 1
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = d(6)
            }
        }
        btnMultiSelectAll = FileViewUi.pillButton(
            context = this,
            text = "All",
            bgHex = "#1E293B",
            textColorHex = "#CBD5E1",
            textSizeSp = 11.5f,
            padHDp = 9,
            padVDp = 7,
            radiusDp = 9,
            bold = true,
        ) { selectAllVisibleInCurrentTab() }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = d(5) }
        }
        btnMultiPrimaryAction = FileViewUi.pillButton(
            context = this,
            text = "Download",
            bgHex = "#16A34A",
            textColorHex = "#FFFFFF",
            textSizeSp = 11.5f,
            padHDp = 10,
            padVDp = 7,
            radiusDp = 9,
            bold = true,
        ) { runMultiPrimaryAction() }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = d(5) }
        }
        btnMultiDeleteAction = FileViewUi.pillButton(
            context = this,
            text = "Delete",
            bgHex = "#991B1B",
            textColorHex = "#FFFFFF",
            textSizeSp = 11.5f,
            padHDp = 10,
            padVDp = 7,
            radiusDp = 9,
            bold = true,
        ) { runMultiDeleteAction() }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = d(5) }
        }
        btnMultiCancelAction = FileViewUi.pillButton(
            context = this,
            text = "Cancel",
            bgHex = "#24324D",
            textColorHex = "#E8EEFC",
            textSizeSp = 11.5f,
            padHDp = 9,
            padVDp = 7,
            radiusDp = 9,
            bold = true,
        ) { exitMultiSelectMode() }
        btnMultiMoveAction = FileViewUi.pillButton(
            context = this,
            text = "✂️ Move",
            bgHex = "#1E3A8A",
            textColorHex = "#E2E8F0",
            textSizeSp = 11.5f,
            padHDp = 9,
            padVDp = 7,
            radiusDp = 9,
            bold = true,
        ) { runMultiClipboardAction(FileClipboardOp.MOVE) }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = d(5) }
        }
        btnMultiCopyAction = FileViewUi.pillButton(
            context = this,
            text = "📋 Copy",
            bgHex = "#1E293B",
            textColorHex = "#E2E8F0",
            textSizeSp = 11.5f,
            padHDp = 9,
            padVDp = 7,
            radiusDp = 9,
            bold = true,
        ) { runMultiClipboardAction(FileClipboardOp.COPY) }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = d(5) }
        }
        btnMultiZipAction = FileViewUi.pillButton(
            context = this,
            text = "🗜️ Zip",
            bgHex = "#4C1D95",
            textColorHex = "#F5F3FF",
            textSizeSp = 11.5f,
            padHDp = 9,
            padVDp = 7,
            radiusDp = 9,
            bold = true,
        ) { showMultiCompressZipDialog() }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = d(5) }
        }
        val multiBtnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(btnMultiSelectAll)
            addView(btnMultiPrimaryAction)
            addView(btnMultiMoveAction)
            addView(btnMultiCopyAction)
            addView(btnMultiZipAction)
            addView(btnMultiDeleteAction)
            addView(btnMultiCancelAction)
        }
        val multiBtnScroll = android.widget.HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
            addView(multiBtnRow)
        }
        multiSelectBar.addView(multiSelectCountTv)
        multiSelectBar.addView(multiBtnScroll)

        // Clipboard Bar for Move / Copy -> Paste Here
        clipboardBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#102033"))
                setStroke(d(1), Color.parseColor("#2563EB"))
            }
            setPadding(d(10), d(8), d(10), d(8))
        }
        clipboardTextTv = TextView(this).apply {
            text = ""
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#E2E8F0"))
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = d(8)
            }
        }
        btnClipboardPaste = FileViewUi.pillButton(
            context = this,
            text = "📥 Paste Here",
            bgHex = "#10B981",
            textColorHex = "#FFFFFF",
            textSizeSp = 11.5f,
            padHDp = 11,
            padVDp = 7,
            radiusDp = 9,
            bold = true,
        ) { pasteClipboardHere() }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = d(6) }
        }
        btnClipboardClear = FileViewUi.pillButton(
            context = this,
            text = "✕",
            bgHex = "#334155",
            textColorHex = "#E2E8F0",
            textSizeSp = 12f,
            padHDp = 10,
            padVDp = 7,
            radiusDp = 9,
            bold = true,
        ) {
            if (activeTab == FileTab.LOCAL) localClipboard = null else remoteClipboard = null
            syncClipboardBar()
        }
        clipboardBar.addView(clipboardTextTv)
        clipboardBar.addView(btnClipboardPaste)
        clipboardBar.addView(btnClipboardClear)

        sessionPage.addView(headerCard)
        sessionPage.addView(toolbar)
        sessionPage.addView(fileScroll)
        sessionPage.addView(clipboardBar)
        sessionPage.addView(multiSelectBar)
        sessionPage.addView(bottomActionBar)
        sessionPage.addView(localActionBar)
        sessionPage.addView(transferBar)
        sessionPage.addView(sessionShareLoadingBar)
        sessionPage.addView(sessionBottom)

        // === BOTTOM NAVIGATION BAR ===
        val nd = { v: Int -> FileViewUi.dp(this, v) }
        fun buildNavItem(iconStr: String, labelStr: String, onClickAction: () -> Unit): Triple<LinearLayout, TextView, TextView> {
            val col = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(nd(6), nd(6), nd(6), nd(8))
                isClickable = true
                isFocusable = true
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                setOnClickListener { onClickAction() }
            }
            val iconTv = TextView(this).apply {
                text = iconStr
                textSize = 17f
                gravity = Gravity.CENTER
                setPadding(nd(14), nd(3), nd(14), nd(3))
            }
            val labelTv = TextView(this).apply {
                text = labelStr
                textSize = 11.5f
                gravity = Gravity.CENTER
                setPadding(0, nd(2), 0, 0)
            }
            col.addView(iconTv)
            col.addView(labelTv)
            return Triple(col, iconTv, labelTv)
        }

        val (cBtn, cIcon, cLbl) = buildNavItem("🔗", "Connect") { selectHomeTab(HomeTab.CONNECT) }
        val (sBtn, sIcon, sLbl) = buildNavItem("📡", "Share") { selectHomeTab(HomeTab.SHARE) }
        val (fBtn, fIcon, fLbl) = buildNavItem("📁", "Files") { selectHomeTab(HomeTab.FILES) }
        navConnectBtn = cBtn; navConnectIcon = cIcon; navConnectLabel = cLbl
        navShareBtn = sBtn; navShareIcon = sIcon; navShareLabel = sLbl
        navFilesBtn = fBtn; navFilesIcon = fIcon; navFilesLabel = fLbl

        val bottomNavRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#0B1120"))
            setPadding(nd(8), nd(2), nd(8), nd(4))
        }
        bottomNavRow.addView(navConnectBtn)
        bottomNavRow.addView(navShareBtn)
        bottomNavRow.addView(navFilesBtn)

        bottomNavBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        bottomNavBar.addView(View(this).apply {
            setBackgroundColor(Color.parseColor("#1E293B"))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1)
        })
        bottomNavBar.addView(bottomNavRow)

        homeStageFrame.addView(connectPage)
        homeStageFrame.addView(sharePage)
        homeStageFrame.addView(sessionPage)

        pcAudioMiniBarHolder = PcAudioUi.createMiniBar(
            context = this,
            onOpen = { openPcAudioSheet() },
            onStop = { PcAudioReceiver.stop(this) },
        )
        miniPlayerHolder = AudioPlayerUi.createMiniPlayer(this) { openFullAudioPlayer() }
        rootContainer.addView(homeHeader)
        rootContainer.addView(homeStageFrame)
        rootContainer.addView(pcAudioMiniBarHolder.root)
        rootContainer.addView(miniPlayerHolder.root)
        rootContainer.addView(bottomNavBar)

        appLockOverlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor("#090D16"))
            setPadding(hd(28), hd(28), hd(28), hd(28))
            visibility = View.GONE
            isClickable = true
            isFocusable = true
            addView(TextView(this@MainActivity).apply {
                text = "🔒"
                textSize = 44f
                gravity = Gravity.CENTER
            })
            addView(TextView(this@MainActivity).apply {
                text = "p2pbeam Locked"
                textSize = 21f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor("#F1F5F9"))
                gravity = Gravity.CENTER
                setPadding(0, cd(12), 0, cd(6))
            })
            addView(TextView(this@MainActivity).apply {
                text = "Verify identity to open"
                textSize = 13.5f
                setTextColor(Color.parseColor("#94A3B8"))
                gravity = Gravity.CENTER
                setPadding(0, 0, 0, cd(22))
            })
            addView(FileViewUi.pillButton(
                context = this@MainActivity,
                text = "🔓 Unlock",
                bgHex = "#2563EB",
                textColorHex = "#FFFFFF",
                textSizeSp = 14.5f,
                padHDp = 26,
                padVDp = 12,
                radiusDp = 12,
                bold = true,
            ) { promptUnlockApp() })
        }

        val appRootFrame = FrameLayout(this).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            addView(rootContainer, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            ))
            addView(appLockOverlay, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            ))
        }
        setContentView(appRootFrame)
        if (BuildConfig.ENABLE_IN_APP_UPDATER) {
            appRootFrame.post { AppUpdater.checkSilentlyIfDue(this) }
        }

        if (securityPrefs.lockAppOnOpen && AuthGuardUi.isDeviceSecure(this)) {
            isAppLocked = true
            appLockOverlay.visibility = View.VISIBLE
            appLockOverlay.post {
                if (isAppLocked) promptUnlockApp()
            }
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (isAppLocked) {
                    moveTaskToBack(true)
                    return
                }
                if (sessionPage.visibility == View.VISIBLE) {
                    if (isMultiSelectMode) {
                        exitMultiSelectMode()
                    } else if (isSearchVisible) {
                        toggleSearchBar(false)
                    } else if (activeTab == FileTab.LOCAL) {
                        val cur = currentLocalLocation
                        if (cur != null && LocalStorageManager.canNavigateUp(cur, safNavStack.size)) {
                            navigateLocalUp()
                        } else if (isConnectedSession) {
                            switchTab(FileTab.REMOTE)
                        } else {
                            selectHomeTab(HomeTab.CONNECT)
                        }
                    } else if (currentRemotePath.isNotEmpty()) {
                        navigateUpFolder()
                    } else {
                        confirmDisconnect()
                    }
                } else if (activeHomeTab != HomeTab.CONNECT) {
                    selectHomeTab(HomeTab.CONNECT)
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })

        updateBottomNavUi()
        updateHomeLivePill()
        updateShareCardUi()
        updateBackgroundWarningUi()
        renderSavedPeers()
        checkLocalStatus()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED &&
            !prefs.getBoolean("notif_asked", false)
        ) {
            prefs.edit().putBoolean("notif_asked", true).apply()
            suppressNextAppLock = true
            notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        if (BuildConfig.ENABLE_IN_APP_UPDATER) {
            AppUpdater.checkSilentlyIfDue(this)
        }

        if (AudioPlayerManager.getState().tracks.isEmpty()) {
            AudioPlayerManager.restoreLastSession(
                context = applicationContext,
                connectedHost = connectedHost,
                isConnected = isConnectedSession,
                fileShareUrl = fileShareUrl,
            )
        }
    }

    override fun onStart() {
        super.onStart()
        DebugLogManager.log(
            applicationContext,
            "lifecycle",
            "onStart connected=$isConnectedSession lan=$isLanDirectSession share=$isSharingActive",
        )
        isUiActive = true
        if (suppressNextAppLock) {
            suppressNextAppLock = false
            lastBackgroundedAtMs = 0L
        } else if (securityPrefs.lockAppOnOpen && AuthGuardUi.isDeviceSecure(this)) {
            val awayMs = if (lastBackgroundedAtMs > 0L) (SystemClock.elapsedRealtime() - lastBackgroundedAtMs) else 0L
            lastBackgroundedAtMs = 0L
            if (isAppLocked || awayMs >= 3_000L) {
                lockAppAndPrompt(triggerPrompt = true)
            }
        } else {
            lastBackgroundedAtMs = 0L
        }
        TransferManager.addListener(this)
        AudioPlayerManager.addListener(audioPlayerListener)
        PcAudioReceiver.addListener(pcAudioListener)
        if (::miniPlayerHolder.isInitialized) {
            AudioPlayerUi.bindMiniPlayer(miniPlayerHolder, AudioPlayerManager.getState())
        }
        if (::pcAudioMiniBarHolder.isInitialized) {
            PcAudioUi.bindMiniBar(pcAudioMiniBarHolder, PcAudioReceiver.getState())
        }
        val jobs = TransferManager.getJobsSnapshot()
        val active = TransferManager.getActiveJob()
        updateTransferUi(jobs, active)

        val doneUploads = jobs.count {
            it.direction == TransferDirection.UPLOAD && it.state == TransferState.DONE
        }
        if (doneUploads > lastKnownUploadDoneCount) {
            lastKnownUploadDoneCount = doneUploads
            if (sessionPage.visibility == View.VISIBLE && isConnectedSession && activeTab == FileTab.REMOTE) {
                loadRemoteList(currentRemotePath)
            }
        }

        val doneDownloads = jobs.count {
            it.direction == TransferDirection.DOWNLOAD && it.state == TransferState.DONE
        }
        if (doneDownloads > lastKnownDownloadDoneCount) {
            lastKnownDownloadDoneCount = doneDownloads
            if (sessionPage.visibility == View.VISIBLE && activeTab == FileTab.LOCAL) {
                loadLocalList()
            }
        }

        if (sessionPage.visibility == View.VISIBLE) {
            refreshDestinationStrip()
        }

        val pendingApk = jobs.lastOrNull {
            it.state == TransferState.DONE &&
                it.direction == TransferDirection.DOWNLOAD &&
                it.apkFilePath != null &&
                it.sha256 != null &&
                !promptedApkJobIds.contains(it.id) &&
                File(it.apkFilePath).exists()
        }
        if (pendingApk != null) {
            promptedApkJobIds.add(pendingApk.id)
            confirmApkInstall(File(pendingApk.apkFilePath!!), pendingApk.sha256!!)
        }

        if (::shareFolderText.isInitialized) {
            updateShareCardUi()
        }
        updateBackgroundWarningUi()
        if (isSharingActive) {
            startShareWatcher()
            refreshShareStatus(silent = true)
        }
        if (isConnectedSession && currentAuthError == null) {
            startSessionWatcher()
        }
        maybeOpenQueueFromIntent(intent)
        handleIncomingShareIntent(intent)
    }

    override fun onStop() {
        DebugLogManager.log(
            applicationContext,
            "lifecycle",
            "onStop connected=$isConnectedSession lan=$isLanDirectSession share=$isSharingActive",
        )
        isUiActive = false
        if (!isChangingConfigurations) {
            shareQrRevealed = false
            AuthGuardUi.clearGrace()
            if (securityPrefs.requireAuthToShare) {
                shareDialog?.dismiss()
                shareDialog = null
            }
            if (::shareQrLockedCover.isInitialized && isSharingActive) {
                updateShareCardUi()
            }
            lastBackgroundedAtMs = if (suppressNextAppLock) 0L else SystemClock.elapsedRealtime()
        }
        stopSessionWatcher()
        stopShareWatcher()
        val jobs = TransferManager.getJobsSnapshot()
        lastKnownUploadDoneCount = jobs.count {
            it.direction == TransferDirection.UPLOAD && it.state == TransferState.DONE
        }
        lastKnownDownloadDoneCount = jobs.count {
            it.direction == TransferDirection.DOWNLOAD && it.state == TransferState.DONE
        }
        TransferManager.removeListener(this)
        AudioPlayerManager.removeListener(audioPlayerListener)
        PcAudioReceiver.removeListener(pcAudioListener)
        super.onStop()
    }

    override fun onDestroy() {
        PcAudioReceiver.removeListener(pcAudioListener)
        if (::homeLivePill.isInitialized) setPulseAnim(homeLivePill, false)
        if (::shareStatusPill.isInitialized) setPulseAnim(shareStatusPill, false)
        if (::btnSessionShare.isInitialized) setPulseAnim(btnSessionShare, false)
        if (::btnLocalShare.isInitialized) setPulseAnim(btnLocalShare, false)
        shareDialog?.dismiss()
        shareDialog = null
        queueDialog?.dismiss()
        queueDialog = null
        queueListLayout = null
        queueDialogSummary = null
        queueClearDoneBtn = null
        queueCancelAllBtn = null
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        maybeOpenQueueFromIntent(intent)
        handleIncomingShareIntent(intent)
    }

    private fun maybeOpenQueueFromIntent(intent: Intent?) {
        if (intent?.getBooleanExtra(BeamService.EXTRA_OPEN_QUEUE, false) == true) {
            intent.removeExtra(BeamService.EXTRA_OPEN_QUEUE)
            if (queueDialog?.isShowing != true) {
                showTransferQueueDialog()
            }
        }
        if (intent?.getBooleanExtra(BeamService.EXTRA_OPEN_AUDIO, false) == true) {
            intent.removeExtra(BeamService.EXTRA_OPEN_AUDIO)
            if (AudioPlayerManager.getState().currentTrack != null) {
                openFullAudioPlayer()
            }
        }
    }

    override fun onQueueUpdated(jobs: List<TransferJob>, activeJob: TransferJob?) {
        updateTransferUi(jobs, activeJob)
    }

    override fun onTransferCompleted(job: TransferJob) {
        if (job.state == TransferState.DONE && job.direction == TransferDirection.UPLOAD) {
            lastKnownUploadDoneCount = TransferManager.getJobsSnapshot().count {
                it.direction == TransferDirection.UPLOAD && it.state == TransferState.DONE
            }
            Toast.makeText(this, "Uploaded ${job.fileName}", Toast.LENGTH_SHORT).show()
            if (sessionPage.visibility == View.VISIBLE && isConnectedSession && activeTab == FileTab.REMOTE) {
                loadRemoteList(currentRemotePath)
            }
        } else if (job.state == TransferState.DONE && job.direction == TransferDirection.DOWNLOAD) {
            lastKnownDownloadDoneCount = TransferManager.getJobsSnapshot().count {
                it.direction == TransferDirection.DOWNLOAD && it.state == TransferState.DONE
            }
            Toast.makeText(this, "Saved ${job.savedLabel ?: job.fileName}", Toast.LENGTH_LONG).show()
            if (sessionPage.visibility == View.VISIBLE && activeTab == FileTab.LOCAL) {
                loadLocalList()
            }
            val apkPath = job.apkFilePath
            val sha = job.sha256
            if (isUiActive && !isFinishing && !isDestroyed && apkPath != null && sha != null &&
                !promptedApkJobIds.contains(job.id)
            ) {
                val apkFile = File(apkPath)
                if (apkFile.exists()) {
                    promptedApkJobIds.add(job.id)
                    confirmApkInstall(apkFile, sha)
                }
            }
        } else if (job.state == TransferState.FAILED) {
            Toast.makeText(
                this,
                "${job.fileName}: ${job.errorMessage ?: "Transfer failed"}",
                Toast.LENGTH_LONG
            ).show()
            if (isConnectedSession) {
                thread {
                    val ae = fetchClientAuthError()
                    if (ae != null) {
                        runOnUiThread { handleAuthDeclined(ae) }
                    }
                }
            }
        }
    }

    private fun queueDownload(urlStr: String) {
        val job = TransferManager.enqueueDownload(applicationContext, urlStr)
        Toast.makeText(this, "Queued: ${job.fileName}", Toast.LENGTH_SHORT).show()
    }

    private fun queueRemoteFolderDownload(remoteRelPath: String, displayFolderName: String) {
        val baseUrl = fileShareUrl.trimEnd('/')
        if (baseUrl.isBlank()) {
            Toast.makeText(this, "Not connected to file share", Toast.LENGTH_SHORT).show()
            return
        }
        val rootFolder = displayFolderName.trim().ifBlank { "folder" }
        Toast.makeText(this, "Scanning $rootFolder...", Toast.LENGTH_SHORT).show()
        thread {
            val queuedItems = ArrayList<Pair<String, String>>()
            val maxFiles = 2000
            val maxDepth = 12
            val queue = ArrayDeque<Triple<String, String, Int>>()
            queue.add(Triple(remoteRelPath.trim('/'), rootFolder, 0))
            var scanErr: String? = null

            while (queue.isNotEmpty() && queuedItems.size < maxFiles) {
                val (curRemote, curSubdir, depth) = queue.removeFirst()
                val entries = try {
                    LibraryUi.fetchRemoteListEntries(baseUrl, curRemote)
                } catch (e: Exception) {
                    if (scanErr == null) scanErr = e.message ?: "Scan error"
                    continue
                }
                for (entry in entries) {
                    if (entry.name == "." || entry.name == "..") continue
                    val nextRemote = joinRel(curRemote, entry.name)
                    if (entry.type == "dir") {
                        if (depth < maxDepth) {
                            queue.add(Triple(nextRemote, joinRel(curSubdir, entry.name), depth + 1))
                        }
                    } else {
                        val dlUrl = "$baseUrl/api/download?path=" + Uri.encode(nextRemote)
                        queuedItems.add(dlUrl to curSubdir)
                        if (queuedItems.size >= maxFiles) break
                    }
                }
            }

            if (queuedItems.isNotEmpty()) {
                for ((dlUrl, subdir) in queuedItems) {
                    TransferManager.enqueueDownload(applicationContext, dlUrl, subdir)
                }
            }

            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                when {
                    queuedItems.isEmpty() && scanErr != null -> {
                        Toast.makeText(this, "Folder scan failed: $scanErr", Toast.LENGTH_SHORT).show()
                    }
                    queuedItems.isEmpty() -> {
                        Toast.makeText(this, "No files found in $rootFolder", Toast.LENGTH_SHORT).show()
                    }
                    queuedItems.size >= maxFiles -> {
                        Toast.makeText(this, "Queued first $maxFiles file(s) from $rootFolder", Toast.LENGTH_LONG).show()
                    }
                    else -> {
                        Toast.makeText(this, "Queued ${queuedItems.size} file(s) from $rootFolder", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
    }

    private fun updateTransferUi(jobs: List<TransferJob>, activeJob: TransferJob?) {
        val pendingCount = jobs.count { !it.isTerminal() }
        val qRadius = FileViewUi.dp(this, 11).toFloat()
        if (pendingCount > 0) {
            btnQueue.text = "Q ($pendingCount)"
            btnQueue.background = FileViewUi.ripplePill("#2563EB", qRadius)
            btnQueue.setTextColor(Color.WHITE)
        } else if (jobs.isNotEmpty()) {
            btnQueue.text = "Q (${jobs.size})"
            btnQueue.background = FileViewUi.ripplePill("#1E293B", qRadius)
            btnQueue.setTextColor(Color.parseColor("#E8EEFC"))
        } else {
            btnQueue.text = "Q"
            btnQueue.background = FileViewUi.ripplePill("#24324D", qRadius)
            btnQueue.setTextColor(Color.parseColor("#E8EEFC"))
        }

        if (activeJob != null) {
            wasTransferring = true
            transferBar.visibility = View.VISIBLE
            val indet = activeJob.totalBytes <= 0L || activeJob.bytesDone == 0L
            downloadProgressBar.isIndeterminate = indet
            if (!indet) {
                downloadProgressBar.progress = activeJob.progressPercent()
            }
            val queued = jobs.count { it.state == TransferState.QUEUED }
            val extra = if (queued > 0) " • +$queued queued" else ""
            sessionStatusText.text = "${activeJob.statusText}$extra"
        } else if (pendingCount > 0) {
            wasTransferring = true
            transferBar.visibility = View.VISIBLE
            downloadProgressBar.isIndeterminate = true
            sessionStatusText.text = "Preparing $pendingCount queued transfer(s)..."
        } else {
            transferBar.visibility = View.GONE
            if (wasTransferring) {
                wasTransferring = false
                sessionStatusText.text = jobs.lastOrNull()?.statusText ?: "Ready"
            }
        }

        if (queueDialog?.isShowing == true) {
            updateQueueDialogContent(jobs)
        }
    }

    private fun showTransferQueueDialog() {
        val d = { v: Int -> FileViewUi.dp(this, v) }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(d(18), d(18), d(18), d(16))
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(
            TextView(this).apply {
                text = "Transfer Queue"
                textSize = 18f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor("#F8FAFC"))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            },
        )
        var dlg: Dialog? = null
        header.addView(
            FileViewUi.pillButton(
                context = this,
                text = "✕",
                bgHex = "#1E293B",
                textColorHex = "#94A3B8",
                textSizeSp = 13f,
                padHDp = 10,
                padVDp = 5,
                radiusDp = 999,
                bold = true,
            ) { dlg?.dismiss() },
        )
        root.addView(header)

        val summaryTv = TextView(this).apply {
            textSize = 12.5f
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(0, d(6), 0, d(10))
        }
        root.addView(summaryTv)

        val maxScrollPx = (resources.displayMetrics.heightPixels * 0.52f).toInt().coerceAtLeast(d(220))
        val scroll = FileViewUi.boundedScrollView(this, maxScrollPx).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }
        val listLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        scroll.addView(listLayout)
        root.addView(scroll)

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = d(14) }
        }
        val clearBtn = FileViewUi.pillButton(
            context = this,
            text = "Clear Done",
            bgHex = "#1E293B",
            textColorHex = "#CBD5E1",
            textSizeSp = 12.5f,
            padHDp = 12,
            padVDp = 9,
            radiusDp = 10,
            bold = true,
        ) { TransferManager.clearFinished(applicationContext) }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = d(8) }
        }
        val cancelBtn = FileViewUi.pillButton(
            context = this,
            text = "Cancel All",
            bgHex = "#450A0A",
            textColorHex = "#FCA5A5",
            textSizeSp = 12.5f,
            padHDp = 12,
            padVDp = 9,
            radiusDp = 10,
            bold = true,
        ) { TransferManager.cancelAll(applicationContext) }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = d(8) }
        }
        val closeBtn = FileViewUi.pillButton(
            context = this,
            text = "Close",
            bgHex = "#2563EB",
            textColorHex = "#FFFFFF",
            textSizeSp = 12.5f,
            padHDp = 16,
            padVDp = 9,
            radiusDp = 10,
            bold = true,
        ) { dlg?.dismiss() }
        btnRow.addView(clearBtn)
        btnRow.addView(cancelBtn)
        btnRow.addView(closeBtn)
        root.addView(btnRow)

        dlg = FileViewUi.createDarkCardDialog(this, root).apply {
            setOnDismissListener {
                queueDialog = null
                queueListLayout = null
                queueDialogSummary = null
                queueClearDoneBtn = null
                queueCancelAllBtn = null
            }
        }
        queueDialogSummary = summaryTv
        queueListLayout = listLayout
        queueClearDoneBtn = clearBtn
        queueCancelAllBtn = cancelBtn
        queueDialog = dlg
        updateQueueDialogContent(TransferManager.getJobsSnapshot())
        dlg.show()
    }

    private fun updateQueueDialogContent(jobs: List<TransferJob>) {
        val listLayout = queueListLayout ?: return
        val summaryTv = queueDialogSummary ?: return

        val runningCount = jobs.count { it.state == TransferState.RUNNING }
        val queuedCount = jobs.count { it.state == TransferState.QUEUED }
        val doneCount = jobs.count { it.state == TransferState.DONE }
        val failCount = jobs.count { it.state == TransferState.FAILED || it.state == TransferState.CANCELLED }
        summaryTv.text = "Running: $runningCount • Queued: $queuedCount • Done: $doneCount • Stopped: $failCount"

        val canClear = jobs.any { it.isTerminal() }
        val canCancel = (runningCount + queuedCount) > 0
        queueClearDoneBtn?.let {
            it.isEnabled = canClear
            it.alpha = if (canClear) 1f else 0.4f
        }
        queueCancelAllBtn?.let {
            it.isEnabled = canCancel
            it.alpha = if (canCancel) 1f else 0.4f
        }

        listLayout.removeAllViews()
        if (jobs.isEmpty()) {
            listLayout.addView(TextView(this).apply {
                text = "Queue is empty.\nTap Download or Upload Files to queue background transfers."
                textSize = 14f
                setTextColor(Color.parseColor("#8B9DC3"))
                setPadding(12, 24, 12, 24)
            })
            return
        }

        val ordered = jobs.filter { it.state == TransferState.RUNNING } +
            jobs.filter { it.state == TransferState.QUEUED } +
            jobs.filter { it.isTerminal() }.asReversed()

        for (job in ordered) {
            listLayout.addView(buildQueueJobCard(job))
        }
    }

    private fun buildQueueJobCard(job: TransferJob): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg("#11192B", "#1F2B45")
            setPadding(22, 16, 22, 16)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = 12 }
        }

        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val isDownload = (job.direction == TransferDirection.DOWNLOAD)
        val dirBadge = FileViewUi.circleIconBadge(
            context = this,
            iconResId = if (isDownload) R.drawable.ic_download_tray else R.drawable.ic_upload_tray,
            bgHex = if (isDownload) "#16A34A" else "#0EA5E9",
            sizeDp = 26,
            padDp = 5,
        ).apply {
            val sz = FileViewUi.dp(this@MainActivity, 26)
            layoutParams = LinearLayout.LayoutParams(sz, sz).apply {
                marginEnd = FileViewUi.dp(this@MainActivity, 8)
            }
        }
        val titleTv = TextView(this).apply {
            text = job.fileName
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#E8EEFC"))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.MIDDLE
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = 10 }
        }
        val badgeColor = when (job.state) {
            TransferState.RUNNING -> "#2563EB"
            TransferState.QUEUED -> "#D97706"
            TransferState.DONE -> "#16A34A"
            TransferState.FAILED -> "#DC2626"
            TransferState.CANCELLED -> "#475569"
        }
        val stateBadge = TextView(this).apply {
            text = job.state.name
            textSize = 10f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            background = pillBg(badgeColor)
            setPadding(14, 5, 14, 5)
        }
        topRow.addView(dirBadge)
        topRow.addView(titleTv)
        topRow.addView(stateBadge)
        card.addView(topRow)

        val detailTv = TextView(this).apply {
            text = job.statusText
            textSize = 12f
            setTextColor(
                Color.parseColor(if (job.state == TransferState.FAILED) "#FCA5A5" else "#8B9DC3")
            )
            setPadding(0, 6, 0, 0)
        }
        card.addView(detailTv)

        if (job.state == TransferState.RUNNING) {
            val pb = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
                max = 100
                val indet = job.totalBytes <= 0L || job.bytesDone == 0L
                isIndeterminate = indet
                if (!indet) progress = job.progressPercent()
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = 8 }
            }
            card.addView(pb)
        }

        val actionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = 8 }
        }

        if (!job.isTerminal()) {
            actionRow.addView(Button(this).apply {
                text = "Cancel"
                isAllCaps = false
                textSize = 12f
                setTextColor(Color.WHITE)
                background = pillBg("#991B1B")
                setPadding(18, 8, 18, 8)
                setOnClickListener { TransferManager.cancelJob(applicationContext, job.id) }
            })
        } else {
            val canRetry = (job.state == TransferState.FAILED &&
                (job.direction == TransferDirection.DOWNLOAD || File(job.stagedFilePath).exists())) ||
                (job.state == TransferState.CANCELLED && job.direction == TransferDirection.DOWNLOAD)

            if (canRetry) {
                actionRow.addView(Button(this).apply {
                    text = "Retry"
                    isAllCaps = false
                    textSize = 12f
                    setTextColor(Color.WHITE)
                    background = pillBg("#2563EB")
                    setPadding(18, 8, 18, 8)
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { marginEnd = 8 }
                    setOnClickListener {
                        if (!TransferManager.retryJob(applicationContext, job.id)) {
                            Toast.makeText(
                                this@MainActivity,
                                "Cannot retry: source file no longer available",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                })
            }

            val apkPath = job.apkFilePath
            val sha = job.sha256
            if (job.state == TransferState.DONE && apkPath != null && sha != null && File(apkPath).exists()) {
                actionRow.addView(Button(this).apply {
                    text = "Install APK"
                    isAllCaps = false
                    textSize = 12f
                    setTextColor(Color.WHITE)
                    background = pillBg("#16A34A")
                    setPadding(18, 8, 18, 8)
                    setOnClickListener {
                        queueDialog?.dismiss()
                        confirmApkInstall(File(apkPath), sha)
                    }
                })
            }
        }

        if (actionRow.childCount > 0) {
            card.addView(actionRow)
        }
        return card
    }

    private fun cardBg(fillHex: String, strokeHex: String): GradientDrawable {
        return GradientDrawable().apply {
            cornerRadius = 28f
            setColor(Color.parseColor(fillHex))
            setStroke(2, Color.parseColor(strokeHex))
        }
    }

    private fun pillBg(fillHex: String): android.graphics.drawable.Drawable =
        FileViewUi.ripplePill(fillHex, 22f)

    // === Saved Peers Persistence ===

    private fun loadSavedPeers(): MutableList<SavedPeer> {
        val raw = getSharedPreferences("p2pbeam", MODE_PRIVATE).getString("saved_peers", "[]") ?: "[]"
        val out = mutableListOf<SavedPeer>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val host = o.optString("hostName", "")
                val pair = o.optString("pairInput", "")
                if (host.isNotBlank() && pair.isNotBlank()) {
                    out.add(
                        SavedPeer(
                            hostName = host,
                            pairInput = pair,
                            targetsSummary = o.optString("targetsSummary", ""),
                            savedAt = o.optLong("savedAt", 0L)
                        )
                    )
                }
            }
        } catch (_: Exception) {}
        return out
    }

    private fun persistSavedPeers(list: List<SavedPeer>) {
        val arr = JSONArray()
        for (p in list) {
            arr.put(
                JSONObject()
                    .put("hostName", p.hostName)
                    .put("pairInput", p.pairInput)
                    .put("targetsSummary", p.targetsSummary)
                    .put("savedAt", p.savedAt)
            )
        }
        getSharedPreferences("p2pbeam", MODE_PRIVATE).edit().putString("saved_peers", arr.toString()).apply()
    }

    private fun savePeer(hostName: String, rawPair: String, targetsSummary: String) {
        val list = loadSavedPeers().filter { it.hostName != hostName && it.pairInput != rawPair }.toMutableList()
        list.add(0, SavedPeer(hostName, rawPair, targetsSummary, System.currentTimeMillis()))
        persistSavedPeers(list.take(10))
        renderSavedPeers()
    }

    private fun removePeer(peer: SavedPeer) {
        val list = loadSavedPeers().filter { !(it.hostName == peer.hostName && it.pairInput == peer.pairInput) }
        persistSavedPeers(list)
        renderSavedPeers()
    }

    private fun renderSavedPeers() {
        val peers = loadSavedPeers()
        myDevicesList.removeAllViews()
        if (peers.isEmpty()) {
            myDevicesCard.visibility = View.GONE
            return
        }
        myDevicesCard.visibility = View.VISIBLE
        for ((idx, peer) in peers.withIndex()) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, if (idx == 0) 4 else 14, 0, 14)
            }
            val info = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = 12 }
            }
            val nameTv = TextView(this).apply {
                text = peer.hostName
                textSize = 15f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor("#E8EEFC"))
            }
            val subTv = TextView(this).apply {
                text = peer.targetsSummary.ifBlank { "Saved P2P peer" }
                textSize = 12f
                setTextColor(Color.parseColor("#8B9DC3"))
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            }
            info.addView(nameTv)
            info.addView(subTv)

            val btnQuickConnect = Button(this).apply {
                text = "Connect"
                textSize = 13f
                setTextColor(Color.WHITE)
                background = pillBg("#2563EB")
                setPadding(24, 12, 24, 12)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = 8 }
                setOnClickListener { connectTunnel(peer.pairInput, peer.hostName, peer.targetsSummary) }
            }
            val btnForget = Button(this).apply {
                text = "×"
                textSize = 15f
                setTextColor(Color.parseColor("#94A3B8"))
                background = pillBg("#1E293B")
                setPadding(18, 10, 18, 10)
                setOnClickListener {
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle("Remove ${peer.hostName}?")
                        .setMessage("Remove this saved device from My Devices?")
                        .setPositiveButton("Remove") { _, _ -> removePeer(peer) }
                        .setNegativeButton("Cancel", null)
                        .show()
                }
            }

            row.addView(info)
            row.addView(btnQuickConnect)
            row.addView(btnForget)
            myDevicesList.addView(row)
        }
    }

    // === Navigation & File Manager Helpers ===

    private fun joinRel(base: String, name: String): String {
        val cleanBase = base.trim('/')
        val cleanName = name.trim('/')
        return if (cleanBase.isEmpty()) cleanName else if (cleanName.isEmpty()) cleanBase else "$cleanBase/$cleanName"
    }

    private fun navigateUpFolder() {
        val parts = currentRemotePath.split('/').filter { it.isNotBlank() }.toMutableList()
        if (parts.isNotEmpty()) parts.removeAt(parts.size - 1)
        currentRemotePath = parts.joinToString("/")
        if (searchInput.text.isNotEmpty()) searchInput.setText("")
        loadRemoteList(currentRemotePath)
    }

    private fun updateToolbarControlLabels() {
        btnViewMode.text = "${viewMode.icon}▾"
        btnSort.text = "⇅▾"
        val r = FileViewUi.dp(this, 10).toFloat()
        btnSort.background = FileViewUi.ripplePill(if (sortMode != "name") "#2563EB" else "#1E293B", r)
    }

    private fun toggleSearchBar(force: Boolean?) {
        val next = force ?: !isSearchVisible
        isSearchVisible = next
        searchRow.visibility = if (next) View.VISIBLE else View.GONE
        val rad = FileViewUi.dp(this, 11).toFloat()
        btnToggleSearch.background = FileViewUi.ripplePill(if (next) "#2563EB" else "#1E293B", rad)
        if (!next && searchInput.text.isNotEmpty()) {
            searchInput.setText("")
        } else if (next) {
            searchInput.requestFocus()
        }
    }

    private fun toggleQuickBar() {
        showQuickBar = !showQuickBar
        getSharedPreferences("p2pbeam", MODE_PRIVATE)
            .edit()
            .putBoolean("show_quick_bar", showQuickBar)
            .apply()
        quickBar.visibility = if (showQuickBar) View.VISIBLE else View.GONE
        refreshDestinationStrip()
    }

    private fun currentFolderShortcut(): FolderShortcut? {
        return if (activeTab == FileTab.REMOTE) {
            if (!isConnectedSession) null else LibraryStore.makeRemoteShortcut(
                connectedHost,
                currentRemotePath,
                formatRemoteBreadcrumb(currentRemotePath),
            )
        } else {
            val loc = currentLocalLocation ?: return null
            LibraryStore.makeLocalShortcut(loc)
        }
    }

    private fun openFolderShortcut(shortcut: FolderShortcut) {
        if (shortcut.isRemote) {
            if (!isConnectedSession) {
                Toast.makeText(this, "Connect to ${shortcut.hostName.ifBlank { "peer" }} first", Toast.LENGTH_SHORT).show()
                return
            }
            if (shortcut.hostName.isNotBlank() && shortcut.hostName != connectedHost) {
                Toast.makeText(this, "Connect to ${shortcut.hostName} first (active: $connectedHost)", Toast.LENGTH_SHORT).show()
                return
            }
            activeTab = FileTab.REMOTE
            applyTabVisibility()
            openRemoteDirectory(shortcut.remotePath)
        } else {
            val loc = LibraryStore.toLocalLocation(shortcut)
            if (loc == null) {
                Toast.makeText(this, "Folder no longer exists: ${shortcut.displayPath}", Toast.LENGTH_SHORT).show()
                return
            }
            safNavStack.clear()
            currentLocalLocation = loc
            if (searchInput.text.isNotEmpty()) searchInput.setText("")
            if (activeTab != FileTab.LOCAL) {
                switchTab(FileTab.LOCAL)
            } else {
                loadLocalList()
            }
        }
    }

    private fun openBookmarksHistorySheet() {
        LibraryUi.showBookmarksHistorySheet(
            activity = this,
            currentShortcut = currentFolderShortcut(),
            connectedHost = connectedHost,
            isConnected = isConnectedSession,
            onOpenShortcut = { sc -> openFolderShortcut(sc) },
            onOpenPlaylists = { openMyPlaylistsSheet() },
        )
    }

    private fun openMyPlaylistsSheet() {
        LibraryUi.showMyPlaylistsSheet(
            activity = this,
            connectedHost = connectedHost,
            isConnected = isConnectedSession,
            fileShareUrl = fileShareUrl,
            onPlayTracks = { tracks, idx, plId, plName ->
                AudioPlayerManager.playPlaylist(applicationContext, tracks, idx, plId, plName)
                openFullAudioPlayer()
            },
            initialLocalLocation = currentLocalLocation,
            initialRemotePath = currentRemotePath,
            preferRemote = (activeTab == FileTab.REMOTE && isConnectedSession),
        )
    }

    private fun prependAudioFolderBannerIfNeeded() {
        val folderTracks = collectCurrentFolderSavedTracks()
        if (folderTracks.isEmpty()) return
        val d = { v: Int -> FileViewUi.dp(this, v) }
        val curName = currentFolderShortcut()?.label ?: "Current Folder"
        val banner = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = cardBg("#0C1B33", "#1E3A5F")
            setPadding(d(12), d(8), d(10), d(8))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = d(8) }
        }
        banner.addView(TextView(this).apply {
            text = "🎵 ${folderTracks.size} audio file(s)"
            textSize = 12.5f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#E2E8F0"))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = d(8)
            }
        })
        banner.addView(
            FileViewUi.pillButton(
                context = this,
                text = "+ Playlist",
                bgHex = "#2563EB",
                textColorHex = "#FFFFFF",
                textSizeSp = 11.5f,
                padHDp = 10,
                padVDp = 6,
                radiusDp = 9,
                bold = true,
            ) {
                LibraryUi.showAddToPlaylistSheet(this, folderTracks, curName)
            }.apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { marginEnd = d(6) }
            },
        )
        banner.addView(
            FileViewUi.pillButton(
                context = this,
                text = "Playlists",
                bgHex = "#1E293B",
                textColorHex = "#CBD5E1",
                textSizeSp = 11.5f,
                padHDp = 10,
                padVDp = 6,
                radiusDp = 9,
                bold = true,
            ) {
                openMyPlaylistsSheet()
            },
        )
        fileListContainer.addView(banner, 0)
    }

    private fun collectCurrentFolderSavedTracks(): List<SavedTrackItem> {
        return if (activeTab == FileTab.REMOTE) {
            val folderLabel = "$connectedHost · ${formatRemoteBreadcrumb(currentRemotePath)}"
            currentEntries
                .filter { it.type != "dir" && FilePreviewUi.isAudioFile(it.name) }
                .sortedWith(compareBy { it.name.lowercase(Locale.ROOT) })
                .map { item ->
                    val itemRel = joinRel(currentRemotePath, item.name)
                    SavedTrackItem(
                        id = "remote:$connectedHost:$itemRel",
                        title = item.name,
                        subtitle = folderLabel,
                        isRemote = true,
                        hostName = connectedHost,
                        remoteRelPath = itemRel,
                        fileSize = item.size,
                    )
                }
        } else {
            val loc = currentLocalLocation ?: return emptyList()
            val folderLabel = "Local · ${loc.displayPath}"
            currentLocalEntries
                .filter { !it.isDir && FilePreviewUi.isAudioFile(it.name, it.mimeType) }
                .sortedWith(compareBy { it.name.lowercase(Locale.ROOT) })
                .mapNotNull { item ->
                    val uri = resolveLocalMediaUri(item) ?: return@mapNotNull null
                    val idKey = item.filePath ?: item.contentUri?.toString() ?: item.name
                    SavedTrackItem(
                        id = "local:$idKey",
                        title = item.name,
                        subtitle = folderLabel,
                        isRemote = false,
                        localUri = uri.toString(),
                        localFilePath = item.filePath.orEmpty(),
                        fileSize = item.size,
                    )
                }
        }
    }

    private fun showHeaderOverflowSheet() {
        val dest = LocalStorageManager.getActiveDestination(applicationContext)
        val actions = mutableListOf<SheetAction>()
        if (isConnectedSession) {
            actions.add(
                SheetAction(
                    icon = "📡",
                    title = if (isSharingActive) "Phone Air-Drive (LIVE)" else "Start Phone Air-Drive",
                    subtitle = if (isSharingActive) {
                        "Sharing ${formatShareShortLabel(activeShareDir)} — tap to manage or stop"
                    } else {
                        "Share a phone folder so connected PC can Web View / Map Drive"
                    },
                    accentHex = if (isSharingActive) "#0F291E" else "#1E293B",
                    strokeHex = if (isSharingActive) "#166534" else "#334155",
                    onClick = { showSessionAirDriveSheet() },
                ),
            )
            actions.add(
                SheetAction(
                    icon = "📜",
                    title = "Transfer & Diagnostic Logs",
                    subtitle = "View recent uploads, downloads and device log",
                    onClick = { showTransferLogs() },
                ),
            )
        }
        actions.add(
            SheetAction(
                icon = "⭐",
                title = "Bookmarks & Recent Folders",
                subtitle = "Pin favorite folders or jump back to recent paths",
                onClick = { openBookmarksHistorySheet() },
            ),
        )
        actions.add(
            SheetAction(
                icon = "🎵",
                title = "My Playlists",
                subtitle = "Play & manage your saved audio playlists",
                onClick = { openMyPlaylistsSheet() },
            ),
        )
        val folderAudioTracks = collectCurrentFolderSavedTracks()
        if (folderAudioTracks.isNotEmpty()) {
            val curName = currentFolderShortcut()?.label ?: "Current Folder"
            actions.add(
                SheetAction(
                    icon = "➕",
                    title = "Add Folder Audio to Playlist",
                    subtitle = "${folderAudioTracks.size} audio file(s) in $curName",
                    onClick = { LibraryUi.showAddToPlaylistSheet(this, folderAudioTracks, curName) },
                ),
            )
        }
        actions.add(
            SheetAction(
                icon = "🗂️",
                title = "Download Folder & Storage",
                subtitle = "${dest.displayPath} (${LocalStorageManager.getBackendBadge(dest.backend)})",
                onClick = { showDestinationSettingsDialog() },
            ),
        )
        actions.add(
            SheetAction(
                icon = "🔍",
                title = if (isSearchVisible) "Hide Search Bar" else "Search Files",
                subtitle = "Filter files in the active folder",
                onClick = { toggleSearchBar(null) },
            ),
        )
        actions.add(
            SheetAction(
                icon = "🧰",
                title = if (showQuickBar) "Hide Quick Top Bar" else "Show Quick Top Bar",
                subtitle = "Pin Logs, Storage & Disconnect strip above tabs",
                isSelected = showQuickBar,
                onClick = { toggleQuickBar() },
            ),
        )
        actions.add(
            SheetAction(
                icon = "⚙️",
                title = "App Settings & Preview Cache",
                subtitle = "Device Key, storage & clear preview cache",
                onClick = { showSettingsBottomSheet() },
            ),
        )
        if (isConnectedSession) {
            actions.add(
                SheetAction(
                    icon = "🔌",
                    title = "Disconnect",
                    subtitle = "Close P2P tunnel to $connectedHost",
                    accentHex = "#2A1215",
                    strokeHex = "#7F1D1D",
                    titleColorHex = "#FCA5A5",
                    onClick = { confirmDisconnect() },
                ),
            )
        } else {
            actions.add(
                SheetAction(
                    icon = "←",
                    title = "Back to Connect Screen",
                    subtitle = "Return to paired devices & QR scanner",
                    onClick = { showConnectPage() },
                ),
            )
        }

        val headerTitle = if (isConnectedSession) "Connected: $connectedHost" else "Local File Manager"
        val headerSub = if (isConnectedSession && connectedTargets.isNotBlank()) {
            "$connectedTargets • Save: ${dest.displayPath}"
        } else {
            "Save: ${dest.displayPath}"
        }
        FileViewUi.showActionBottomSheet(
            context = this,
            icon = if (isConnectedSession) "📡" else "📁",
            title = headerTitle,
            subtitle = headerSub,
            actions = actions,
        )
    }

    private fun applyViewMode(mode: FileViewMode) {
        viewMode = mode
        getSharedPreferences("p2pbeam", MODE_PRIVATE)
            .edit()
            .putString("file_view_mode", mode.key)
            .apply()
        updateToolbarControlLabels()
        if (activeTab == FileTab.REMOTE) {
            renderRemoteEntries()
        } else {
            renderLocalEntries()
        }
    }

    private fun applySortMode(mode: String) {
        sortMode = mode
        getSharedPreferences("p2pbeam", MODE_PRIVATE)
            .edit()
            .putString("file_sort_mode", mode)
            .apply()
        updateToolbarControlLabels()
        if (activeTab == FileTab.REMOTE) {
            renderRemoteEntries()
        } else {
            renderLocalEntries()
        }
    }

    private fun showViewModeSheet() {
        val actions = FileViewMode.values().map { m ->
            SheetAction(
                icon = m.icon,
                title = m.title,
                subtitle = m.desc,
                isSelected = (viewMode == m),
                onClick = { applyViewMode(m) },
            )
        }
        FileViewUi.showActionBottomSheet(
            context = this,
            icon = viewMode.icon,
            title = "File View Layout",
            subtitle = "Choose how files are displayed",
            actions = actions,
        )
    }

    private fun showSortModeSheet() {
        val opts = listOf(
            Triple("name", "🔤", "Name (A → Z)" to "Alphabetical with folders first"),
            Triple("newest", "🕒", "Newest First" to "Most recently modified items first"),
            Triple("size", "📦", "Largest Size First" to "Biggest files sorted at the top"),
        )
        val actions = opts.map { (key, icon, labels) ->
            SheetAction(
                icon = icon,
                title = labels.first,
                subtitle = labels.second,
                isSelected = (sortMode == key),
                onClick = { applySortMode(key) },
            )
        }
        FileViewUi.showActionBottomSheet(
            context = this,
            icon = "⇅",
            title = "Sort Files",
            subtitle = "Choose sort order",
            actions = actions,
        )
    }

    private fun typeLabelFor(name: String, isDir: Boolean, isApk: Boolean): String {
        if (isDir) return "DIR"
        if (isApk) return "APK"
        val ext = name.substringAfterLast('.', "").uppercase(Locale.US)
        return if (ext.isNotEmpty() && ext.length <= 5) ext else "FILE"
    }

    private fun iconForFileName(name: String, isDir: Boolean): String {
        if (isDir) return "📁"
        val low = name.lowercase(Locale.US)
        return when {
            low.endsWith(".apk") -> "📦"
            low.endsWith(".jpg") || low.endsWith(".jpeg") || low.endsWith(".png") || low.endsWith(".webp") || low.endsWith(".gif") -> "🖼️"
            low.endsWith(".mp4") || low.endsWith(".mkv") || low.endsWith(".mov") || low.endsWith(".webm") -> "🎬"
            low.endsWith(".mp3") || low.endsWith(".wav") || low.endsWith(".flac") || low.endsWith(".m4a") -> "🎵"
            low.endsWith(".pdf") || low.endsWith(".txt") || low.endsWith(".md") -> "📝"
            low.endsWith(".zip") || low.endsWith(".rar") || low.endsWith(".7z") -> "🗜️"
            else -> "📄"
        }
    }

    private fun iconForEntry(e: RemoteEntry): String = iconForFileName(e.name, e.type == "dir")

    private fun formatEpochDate(ms: Long): String {
        if (ms <= 0L) return ""
        return try {
            SimpleDateFormat("MM/dd HH:mm", Locale.getDefault()).format(Date(ms))
        } catch (_: Exception) { "" }
    }

    private fun updateAccessBadge(mode: String) {
        currentAccessMode = mode
        if (activeTab != FileTab.REMOTE) return
        val (baseLabel, bg) = when (mode) {
            "full" -> "Full" to "#166534"
            "readonly" -> "Read-Only" to "#475569"
            else -> "Upload" to "#1D4ED8"
        }
        accessBadge.text = if (isLanDirectSession) "$baseLabel · ⚡ LAN" else baseLabel
        accessBadge.background = pillBg(bg)
        bottomActionBar.visibility = if (mode == "readonly") View.GONE else View.VISIBLE
    }

    private fun startSessionWatcher() {
        stopSessionWatcher()
        if (!isUiActive || !isConnectedSession || currentAuthError != null) return
        sessionWatcherActive = true
        uiHandler.postDelayed(sessionWatchRunnable, 2500L)
    }

    private fun stopSessionWatcher() {
        sessionWatcherActive = false
        uiHandler.removeCallbacks(sessionWatchRunnable)
    }

    private fun showConnectPage() {
        selectHomeTab(HomeTab.CONNECT)
    }

    private fun selectHomeTab(tab: HomeTab) {
        activeHomeTab = tab
        if (tab == HomeTab.FILES) {
            openOfflineLocalManager()
            return
        }
        isConnectedSession = false
        stopSessionWatcher()
        homeHeader.visibility = View.VISIBLE
        bottomNavBar.visibility = View.VISIBLE
        sessionPage.visibility = View.GONE
        connectPage.visibility = if (tab == HomeTab.CONNECT) View.VISIBLE else View.GONE
        sharePage.visibility = if (tab == HomeTab.SHARE) View.VISIBLE else View.GONE
        updateBottomNavUi()
        updateHomeLivePill()
        updateBackgroundWarningUi()
        if (tab == HomeTab.CONNECT) {
            renderSavedPeers()
        } else if (tab == HomeTab.SHARE) {
            updateShareCardUi()
            refreshShareStatus(silent = true)
        }
    }

    private fun updateBottomNavUi() {
        if (!::navConnectIcon.isInitialized) return
        val rad = FileViewUi.dp(this, 12).toFloat()
        fun styleItem(icon: TextView, label: TextView, active: Boolean) {
            icon.background = if (active) FileViewUi.ripplePill("#172554", rad) else null
            label.setTextColor(Color.parseColor(if (active) "#60A5FA" else "#64748B"))
            label.setTypeface(null, if (active) Typeface.BOLD else Typeface.NORMAL)
        }
        styleItem(navConnectIcon, navConnectLabel, activeHomeTab == HomeTab.CONNECT)
        styleItem(navShareIcon, navShareLabel, activeHomeTab == HomeTab.SHARE)
        styleItem(navFilesIcon, navFilesLabel, activeHomeTab == HomeTab.FILES)
        navShareLabel.text = when {
            isStartingShare -> "Share …"
            isSharingActive -> "Share ●"
            else -> "Share"
        }
        if (isStartingShare && activeHomeTab != HomeTab.SHARE) {
            navShareLabel.setTextColor(Color.parseColor("#FDE68A"))
        } else if (isSharingActive && activeHomeTab != HomeTab.SHARE) {
            navShareLabel.setTextColor(Color.parseColor("#4ADE80"))
        }
    }

    private fun setPulseAnim(view: View, active: Boolean) {
        if (active) {
            if (view.animation == null) {
                view.startAnimation(AlphaAnimation(1.0f, 0.45f).apply {
                    duration = 650L
                    repeatMode = Animation.REVERSE
                    repeatCount = Animation.INFINITE
                })
            }
        } else {
            view.clearAnimation()
            view.alpha = 1f
        }
    }

    private fun setShareBusy(busy: Boolean, label: String = "Starting P2P Share…") {
        isStartingShare = busy
        shareStartingLabel = label
        if (::sessionShareLoadingBar.isInitialized) {
            sessionShareLoadingBar.visibility = if (busy) View.VISIBLE else View.GONE
            if (busy && ::sessionShareLoadingText.isInitialized) {
                sessionShareLoadingText.text = label
            }
        }
        if (busy && ::sessionStatusText.isInitialized) {
            sessionStatusText.text = label
        }
        updateHomeLivePill()
        updateBottomNavUi()
        updateShareCardUi()
    }

    private fun updateHomeLivePill() {
        if (!::homeLivePill.isInitialized) return
        when {
            isStartingShare && !isSharingActive -> {
                homeLivePill.visibility = View.VISIBLE
                homeLivePill.text = "◌ STARTING…"
                homeLivePill.setTextColor(Color.parseColor("#FDE68A"))
                homeLivePill.background = cardBg("#3A260C", "#92400E")
                setPulseAnim(homeLivePill, true)
            }
            isSharingActive -> {
                homeLivePill.visibility = View.VISIBLE
                homeLivePill.text = "● LIVE"
                homeLivePill.setTextColor(Color.parseColor("#4ADE80"))
                homeLivePill.background = cardBg("#0F291E", "#166534")
                setPulseAnim(homeLivePill, false)
            }
            else -> {
                setPulseAnim(homeLivePill, false)
                homeLivePill.visibility = View.GONE
            }
        }
    }

    private fun showPasteCodeDialog() {
        val prefill = try {
            val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
            val clipText = cm.primaryClip?.getItemAt(0)?.text?.toString()?.trim().orEmpty()
            if (clipText.startsWith("B2.") || clipText.startsWith("BEAM1.") || clipText.startsWith("p2pbeam://")) {
                clipText
            } else {
                ""
            }
        } catch (_: Exception) {
            ""
        }
        FileViewUi.showTextInputDialog(
            context = this,
            title = "Paste Pairing Code",
            subtitle = "Paste a pairing code from p2pbeam Desktop or Phone Share.",
            initial = prefill,
            hint = "B2.xxxxx or BEAM1.xxxxx",
            positiveLabel = "Preview & Connect",
            multiline = true,
        ) { raw ->
            if (raw.isNotBlank()) previewPairing(raw)
        }
    }

    private fun showSettingsBottomSheet() {
        val hasAllFiles = LocalStorageManager.hasAllFilesPermission(applicationContext)
        val dest = LocalStorageManager.getActiveDestination(applicationContext)
        val cacheBytes = FilePreviewUi.getCacheSizeBytes(applicationContext)
        val keySub = if (devicePublicKeyHex.length >= 20) {
            "${devicePublicKeyHex.take(12)}…${devicePublicKeyHex.takeLast(8)} (Tap to view & copy)"
        } else {
            "Initializing identity key..."
        }
        val verName = try {
            packageManager.getPackageInfo(packageName, 0).versionName ?: "0.6.0-slim"
        } catch (_: Exception) {
            "0.6.0-slim"
        }
        val pcAudioState = PcAudioReceiver.getState()
        val pcAudioSub = when (pcAudioState.connectionState) {
            PcAudioConnectionState.LIVE -> "Live · ${pcAudioState.host.ifBlank { "PC" }} · ${pcAudioState.sampleRate / 1000} kHz · ${pcAudioState.kbps} kbps"
            PcAudioConnectionState.CONNECTING -> "Connecting to ${pcAudioState.host.ifBlank { "PC" }}..."
            PcAudioConnectionState.RECONNECTING -> "Reconnecting to ${pcAudioState.host.ifBlank { "PC" }}..."
            else -> "Listen live audio from p2pbeam-desktop.exe (Wi-Fi / USB)"
        }
        val actions = mutableListOf(
            SheetAction(
                icon = "🔊",
                title = "PC Audio Stream",
                subtitle = pcAudioSub,
                isSelected = pcAudioState.isActive,
                onClick = {
                    openPcAudioSheet()
                },
            ),
            SheetAction(
                icon = "🔌",
                title = "USB Tethering (Fast USB)",
                subtitle = "Open system USB Tethering switch for high-speed USB Direct transfer",
                onClick = {
                    openUsbTetheringSettings()
                },
            ),
            SheetAction(
                icon = "📋",
                title = "Quick Clipboard Sync",
                subtitle = "Send or receive text/links between PC and phone",
                onClick = {
                    if (!isConnectedSession) {
                        Toast.makeText(this, "Connect to a PC first to sync clipboard", Toast.LENGTH_SHORT).show()
                    } else {
                        showClipboardSyncDialog()
                    }
                },
            ),
            SheetAction(
                icon = "⌨️",
                title = "Remote PC Keyboard",
                subtitle = "Type from PC directly into any app on this phone (Thai, Enter, Backspace)",
                onClick = { showRemoteKeyboardSetupDialog() },
            ),
            SheetAction(
                icon = "📸",
                title = "Photo / Folder Backup",
                subtitle = if (PhotoBackupManager.isAutoBackupEnabled(applicationContext)) {
                    "Auto-backup ON · ${PhotoBackupManager.getConfig(applicationContext).remoteDir}"
                } else {
                    "Incremental backup from phone folder to PC (Zero-Cloud)"
                },
                onClick = { showPhotoBackupDialog() },
            ),
            SheetAction(
                icon = "💾",
                title = "Backup / Restore Data",
                subtitle = "Export or import Saved Devices, Playlists, Bookmarks & Audio Channels (.json)",
                onClick = { showBackupRestoreDialog() },
            ),
            SheetAction(
                icon = "🔐",
                title = "Share Security",
                subtitle = "Lock: ${if (securityPrefs.requireAuthToShare) "ON" else "OFF"} · Auto-Stop: ${ShareSecurityPrefs.autoStopLabel(securityPrefs.autoStopMinutes)} · Fresh QR: ${if (securityPrefs.freshCodeEverySession) "ON" else "OFF"} · App Lock: ${if (securityPrefs.lockAppOnOpen) "ON" else "OFF"}",
                onClick = { showShareSecuritySheet() },
            ),
            SheetAction(
                icon = "🔑",
                title = "Device Public Key",
                subtitle = keySub,
                onClick = { showDeviceKeyDialog() },
            ),
            SheetAction(
                icon = if (hasAllFiles) "✅" else "🔓",
                title = "Full Storage Access",
                subtitle = if (hasAllFiles) {
                    "Granted (Browse & share any folder on internal storage)"
                } else {
                    "Not granted — tap to allow All Files access"
                },
                onClick = {
                    if (hasAllFiles) {
                        Toast.makeText(this, "Full Storage Access is already granted", Toast.LENGTH_SHORT).show()
                    } else {
                        requestAllFilesPermission()
                    }
                },
            ),
            SheetAction(
                icon = "📥",
                title = "Download Destination",
                subtitle = "${dest.displayPath} (${LocalStorageManager.getBackendBadge(dest.backend)})",
                onClick = { showDestinationSettingsDialog() },
            ),
            SheetAction(
                icon = if (!BackgroundSetupUi.needsAttention(this)) "✅" else "🔋",
                title = "Background & Battery",
                subtitle = if (!BackgroundSetupUi.needsAttention(this)) {
                    "Unrestricted ✓ · Tap for ${BackgroundSetupUi.detectOemProfile().label} autostart & wake-up guide"
                } else {
                    "Setup needed — tap to allow uninterrupted background Air-Drive"
                },
                onClick = { BackgroundSetupUi.showBackgroundSetupSheet(this) { suppressNextAppLock = true } },
            ),
            SheetAction(
                icon = "🐞",
                title = "Debug Logging",
                subtitle = buildString {
                    append(if (DebugLogManager.isEnabled(applicationContext)) "ON" else "OFF")
                    append(" · ")
                    append(FilePreviewUi.formatBytes(DebugLogManager.getTotalLogBytes(applicationContext)))
                    if (DebugLogManager.hasCrashLog(applicationContext)) append(" · ⚠️ Crash recorded")
                },
                isSelected = DebugLogManager.isEnabled(applicationContext),
                onClick = { showDebugLoggingSheet() },
            ),
            SheetAction(
                icon = "🧹",
                title = "Clear Preview Cache",
                subtitle = "${FilePreviewUi.formatBytes(cacheBytes)} cached for images, PDFs & docs",
                onClick = {
                    val freed = FilePreviewUi.clearCache(applicationContext)
                    Toast.makeText(
                        this,
                        "Cleared ${FilePreviewUi.formatBytes(freed)} preview cache",
                        Toast.LENGTH_SHORT,
                    ).show()
                },
            ),
            SheetAction(
                icon = "ℹ️",
                title = "About p2pbeam v$verName",
                subtitle = "Zero-dependency P2P file beam, Phone Share & Air-Drive",
                onClick = {
                    Toast.makeText(this, "p2pbeam v$verName • No relay, pure P2P", Toast.LENGTH_SHORT).show()
                },
            ),
        )
        if (BuildConfig.ENABLE_IN_APP_UPDATER) {
            val aboutIndex = actions.lastIndex
            actions.add(
                aboutIndex,
                SheetAction(
                    icon = "🔄",
                    title = "Check for Updates",
                    subtitle = "Current: v$verName · GitHub Releases",
                    onClick = { AppUpdater.checkManual(this) },
                ),
            )
        }
        FileViewUi.showActionBottomSheet(
            context = this,
            icon = "⚙️",
            title = "Settings",
            subtitle = "Device identity, storage & preview cache",
            actions = actions,
        )
    }

    private fun requireShareAuth(
        title: String,
        subtitle: String,
        allowGraceMs: Long = 10_000L,
        forceEvenIfDisabled: Boolean = false,
        onCancel: () -> Unit = {},
        onAuthorized: () -> Unit,
    ) {
        if (!forceEvenIfDisabled && !securityPrefs.requireAuthToShare) {
            onAuthorized()
            return
        }
        AuthGuardUi.authenticate(
            activity = this,
            title = title,
            subtitle = subtitle,
            allowGraceMs = allowGraceMs,
            fallbackLauncher = deviceCredentialLauncher,
            onBeforeExternalLaunch = { suppressNextAppLock = true },
            onSuccess = onAuthorized,
            onCancel = onCancel,
        )
    }

    private fun revealShareQrAndThen(action: () -> Unit) {
        if (!securityPrefs.requireAuthToShare || shareQrRevealed) {
            action()
            return
        }
        requireShareAuth(
            title = "Reveal Share QR & Code",
            subtitle = "Verify identity to show QR & pairing code",
        ) {
            shareQrRevealed = true
            updateShareCardUi()
            action()
        }
    }

    private fun lockAppAndPrompt(triggerPrompt: Boolean = true) {
        if (!::appLockOverlay.isInitialized) return
        isAppLocked = true
        appLockOverlay.visibility = View.VISIBLE
        if (triggerPrompt) {
            promptUnlockApp()
        }
    }

    private fun promptUnlockApp() {
        AuthGuardUi.authenticate(
            activity = this,
            title = "Unlock p2pbeam",
            subtitle = "Verify identity to open p2pbeam",
            allowGraceMs = 0L,
            fallbackLauncher = deviceCredentialLauncher,
            onBeforeExternalLaunch = { suppressNextAppLock = true },
            onSuccess = {
                isAppLocked = false
                if (::appLockOverlay.isInitialized) {
                    appLockOverlay.visibility = View.GONE
                }
            },
            onCancel = {
                isAppLocked = true
                if (::appLockOverlay.isInitialized) {
                    appLockOverlay.visibility = View.VISIBLE
                }
            },
        )
    }

    private fun formatAutoStopSummary(): String {
        val label = ShareSecurityPrefs.autoStopLabel(securityPrefs.autoStopMinutes)
        if (!isSharingActive) return label
        val rem = AuthGuardUi.formatRemainingTime(activeShareExpiresAtMs)
        return if (rem.isNotBlank()) "$label ($rem)" else label
    }

    private fun setAutoStopMinutes(mins: Int) {
        securityPrefs = securityPrefs.copy(autoStopMinutes = mins)
        securityPrefs.save(this)
        if (isSharingActive) {
            activeShareExpiresAtMs = if (mins > 0) System.currentTimeMillis() + mins * 60_000L else 0L
        }
        updateShareCardUi()
        if (!isSharingActive) return
        thread {
            try {
                refreshRuntimeToken()
                val ttlParam = ShareSecurityPrefs.autoStopTtlParam(mins)
                val (code, json) = apiCall("POST", "/api/share/update", JSONObject().put("ttl", ttlParam))
                if (code == 200 && json.optBoolean("ok")) {
                    val sh = json.optJSONObject("share")
                    runOnUiThread {
                        if (sh != null) applyShareObject(sh)
                        BeamService.setShareState(
                            applicationContext,
                            isSharingActive,
                            formatShareShortLabel(activeShareDir),
                            activeShareExpiresAtMs,
                            activeShareTransferCount,
                        )
                        updateShareCardUi()
                        Toast.makeText(
                            this,
                            "Auto-Stop timer set to ${ShareSecurityPrefs.autoStopLabel(mins)}",
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                }
            } catch (_: Exception) {}
        }
    }

    private fun showAutoStopPickerSheet(onSelected: (() -> Unit)? = null) {
        val options = listOf(
            15 to "15 minutes" to "Auto-stop Phone Share after 15m",
            30 to "30 minutes (Recommended)" to "Balanced privacy & transfer window",
            60 to "1 hour" to "Longer Air-Drive sessions",
            0 to "Manual (No timer)" to "Stays active until stopped manually",
        )
        val actions = options.map { (pair, sub) ->
            val (mins, label) = pair
            SheetAction(
                icon = if (mins == 0) "∞" else "⏱",
                title = label,
                subtitle = sub,
                isSelected = (securityPrefs.autoStopMinutes == mins),
                onClick = {
                    setAutoStopMinutes(mins)
                    onSelected?.invoke()
                },
            )
        }
        FileViewUi.showActionBottomSheet(
            context = this,
            icon = "⏱",
            title = "Auto-Stop Phone Share",
            subtitle = "Choose how long sharing stays open automatically",
            actions = actions,
        )
    }

    private fun showShareSecuritySheet() {
        val deviceSecure = AuthGuardUi.isDeviceSecure(this)
        val actions = listOf(
            SheetAction(
                icon = if (securityPrefs.requireAuthToShare) "🔐" else "🔓",
                title = "Require Biometric / Screen Lock to Share",
                subtitle = if (securityPrefs.requireAuthToShare) {
                    "ON ✓ (Verifies before Start Share, Upload/Full, QR reveal & Reset)"
                } else {
                    "OFF — Anyone holding this phone can start sharing"
                },
                onClick = {
                    if (securityPrefs.requireAuthToShare) {
                        requireShareAuth(
                            title = "Disable Share Lock?",
                            subtitle = "Verify identity before turning off share authentication",
                            allowGraceMs = 0L,
                            forceEvenIfDisabled = true,
                        ) {
                            securityPrefs = securityPrefs.copy(requireAuthToShare = false)
                            securityPrefs.save(this)
                            shareQrRevealed = true
                            updateShareCardUi()
                            Toast.makeText(this, "Share authentication disabled", Toast.LENGTH_SHORT).show()
                        }
                    } else {
                        securityPrefs = securityPrefs.copy(requireAuthToShare = true)
                        securityPrefs.save(this)
                        updateShareCardUi()
                        Toast.makeText(this, "Share authentication enabled", Toast.LENGTH_SHORT).show()
                    }
                },
            ),
            SheetAction(
                icon = if (securityPrefs.lockAppOnOpen) "🛡️" else "📱",
                title = "Lock App on Open",
                subtitle = if (securityPrefs.lockAppOnOpen) {
                    "ON ✓ (Requires unlock on app open / resume)"
                } else if (!deviceSecure) {
                    "Requires Android PIN, pattern, or biometric lock"
                } else {
                    "OFF — App opens directly (share actions remain protected)"
                },
                onClick = {
                    if (securityPrefs.lockAppOnOpen) {
                        requireShareAuth(
                            title = "Disable App Lock?",
                            subtitle = "Verify identity before disabling app open lock",
                            allowGraceMs = 0L,
                            forceEvenIfDisabled = true,
                        ) {
                            securityPrefs = securityPrefs.copy(lockAppOnOpen = false)
                            securityPrefs.save(this)
                            Toast.makeText(this, "App lock disabled", Toast.LENGTH_SHORT).show()
                        }
                    } else if (!deviceSecure) {
                        Toast.makeText(this, "Set a screen lock in Android Settings first", Toast.LENGTH_LONG).show()
                    } else {
                        securityPrefs = securityPrefs.copy(lockAppOnOpen = true)
                        securityPrefs.save(this)
                        Toast.makeText(this, "Lock App on Open enabled", Toast.LENGTH_SHORT).show()
                    }
                },
            ),
            SheetAction(
                icon = "⏱",
                title = "Auto-Stop Phone Share (${ShareSecurityPrefs.autoStopLabel(securityPrefs.autoStopMinutes)})",
                subtitle = "Automatically stops Phone Share after timer expires",
                onClick = { showAutoStopPickerSheet() },
            ),
            SheetAction(
                icon = if (securityPrefs.freshCodeEverySession) "🔁" else "📌",
                title = "Fresh QR Code Every Share Session",
                subtitle = if (securityPrefs.freshCodeEverySession) {
                    "ON ✓ (New secret & QR on every Start — old QRs never work)"
                } else {
                    "OFF — Reuses saved phone QR until you tap 🔄 New QR"
                },
                onClick = {
                    val next = !securityPrefs.freshCodeEverySession
                    securityPrefs = securityPrefs.copy(freshCodeEverySession = next)
                    securityPrefs.save(this)
                    Toast.makeText(
                        this,
                        if (next) "Fresh QR every session enabled" else "Reusable phone QR enabled",
                        Toast.LENGTH_SHORT,
                    ).show()
                },
            ),
        )
        FileViewUi.showActionBottomSheet(
            context = this,
            icon = "🔐",
            title = "Share Security",
            subtitle = if (deviceSecure) "Protected by Android Biometric / Screen Lock" else "No Android screen lock configured",
            actions = actions,
        )
    }

    private fun copyToClipboard(label: String, value: String) {
        val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(label, value))
        Toast.makeText(this, "$label copied", Toast.LENGTH_SHORT).show()
    }

    private fun showDeviceKeyDialog() {
        if (devicePublicKeyHex.isBlank()) {
            thread {
                fetchClientAuthError()
                runOnUiThread {
                    if (devicePublicKeyHex.isNotBlank()) {
                        showDeviceKeyDialog()
                    } else {
                        Toast.makeText(this, "Device key is still initializing…", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            return
        }
        val d = { v: Int -> FileViewUi.dp(this, v) }
        val tv = TextView(this).apply {
            text = "Device Public Key (64-hex):\n\n$devicePublicKeyHex\n\nUse this key in Server Console → Clients & Security to Approve or Unblock this phone."
            textSize = 13f
            setTextIsSelectable(true)
            setTextColor(Color.parseColor("#E8EEFC"))
            setPadding(d(20), d(14), d(20), d(8))
        }
        AlertDialog.Builder(this)
            .setTitle("My Device Public Key")
            .setView(tv)
            .setPositiveButton("Copy Key") { _, _ ->
                copyToClipboard("Device public key", devicePublicKeyHex)
            }
            .setNeutralButton("🔄 Reset Key Pair") { _, _ ->
                confirmResetDeviceKeyPair()
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun confirmResetDeviceKeyPair() {
        AlertDialog.Builder(this)
            .setTitle("Reset Device Key Pair?")
            .setMessage("This disconnects active tunnels, stops Phone Share, and creates a brand-new identity keypair. Existing server approvals for your old key will stop working immediately.")
            .setPositiveButton("Reset Key Pair") { _, _ ->
                requireShareAuth(
                    title = "Reset Device Key Pair",
                    subtitle = "Verify identity to replace this device's identity key",
                    allowGraceMs = 0L,
                    forceEvenIfDisabled = securityPrefs.requireAuthToShare || securityPrefs.lockAppOnOpen,
                ) {
                thread {
                    try {
                        refreshRuntimeToken()
                        val (code, json) = apiCall("POST", "/api/identity/reset", JSONObject().put("stopShare", true))
                        runOnUiThread {
                            if (code == 200 && json.optBoolean("ok")) {
                                val nextPk = json.optString("publicKeyHex", "")
                                if (nextPk.isNotBlank()) {
                                    devicePublicKeyHex = nextPk
                                    getSharedPreferences(P2pbeamImeService.PREFS_NAME, MODE_PRIVATE)
                                        .edit()
                                        .putString(P2pbeamImeService.PREF_DEVICE_KEY_HEX, nextPk)
                                        .apply()
                                }
                                isConnectedSession = false
                                isSharingActive = false
                                activeSharePairCode = ""
                                activeShareQrBitmap = null
                                connectedPairInput = ""
                                stopSessionWatcher()
                                stopShareWatcher()
                                TransferManager.cancelAll(applicationContext)
                                AudioPlayerManager.stopIfRemote(applicationContext)
                                BeamService.setSessionState(applicationContext, false)
                                BeamService.setShareState(applicationContext, false, null)
                                updateHomeLivePill()
                                updateBottomNavUi()
                                updateShareCardUi()
                                showConnectPage()
                                statusText.text = "New Device Key ready: ${devicePublicKeyHex.take(10)}…"
                                Toast.makeText(this, "Device Key Pair reset!", Toast.LENGTH_LONG).show()
                            } else {
                                Toast.makeText(this, "Reset failed: ${json.optString("error", "HTTP $code")}", Toast.LENGTH_LONG).show()
                            }
                        }
                    } catch (e: Exception) {
                        runOnUiThread {
                            Toast.makeText(this, "Reset error: ${e.message}", Toast.LENGTH_LONG).show()
                        }
                    }
                }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun updateBackgroundWarningUi() {
        val batOk = BackgroundSetupUi.isBatteryOptIgnored(this)
        val notifOk = BackgroundSetupUi.areNotificationsEnabled(this)
        val needsSetup = !batOk || !notifOk
        val msg = if (!batOk) {
            "🔋 Keep p2pbeam Alive in Background — Tap to configure"
        } else {
            "🔔 Allow Notifications so background tunnel stays alive"
        }
        if (::btnConnectBgWarning.isInitialized) {
            btnConnectBgWarning.text = msg
            btnConnectBgWarning.visibility = if (needsSetup) View.VISIBLE else View.GONE
        }
        if (::btnShareBgWarning.isInitialized) {
            btnShareBgWarning.text = msg
            btnShareBgWarning.visibility = if (needsSetup) View.VISIBLE else View.GONE
        }
    }

    private fun fetchClientAuthError(): JSONObject? {
        return try {
            refreshRuntimeToken()
            var (code, json) = apiCall("GET", "/api/status")
            if (code == 401) {
                refreshRuntimeToken()
                val retry = apiCall("GET", "/api/status")
                code = retry.first
                json = retry.second
            }
            if (code !in 200..299) return null
            val pk = json.optString("publicKeyHex", "")
            if (pk.isNotBlank()) {
                devicePublicKeyHex = pk
                getSharedPreferences(P2pbeamImeService.PREFS_NAME, MODE_PRIVATE)
                    .edit()
                    .putString(P2pbeamImeService.PREF_DEVICE_KEY_HEX, pk)
                    .apply()
            }
            val tArr = json.optJSONArray("tunnels")
            val isLan = tArr != null && tArr.length() > 0 &&
                tArr.optJSONObject(0)?.optString("transport") == "lan-direct"
            if (isLan != isLanDirectSession) {
                isLanDirectSession = isLan
                DebugLogManager.log(
                    applicationContext,
                    "network",
                    "transport changed -> ${if (isLan) "lan-direct" else "p2p"}",
                )
                runOnUiThread {
                    if (isConnectedSession && currentAuthError == null) {
                        updateAccessBadge(currentAccessMode)
                    }
                }
            }
            json.optJSONObject("authError")
        } catch (_: Exception) {
            null
        }
    }

    private fun handleAuthDeclined(ae: JSONObject) {
        currentAuthError = ae
        stopSessionWatcher()
        TransferManager.cancelAll(applicationContext)
        AudioPlayerManager.stopIfRemote(applicationContext)
        BeamService.setSessionState(applicationContext, false)
        val title = ae.optString("title", "Access Declined")
        val message = ae.optString("message", "Server rejected this device.")
        val code = ae.optString("code", "REVOKED")
        DebugLogManager.log(applicationContext, "auth", "auth declined code=$code title=$title")

        if (activeTab != FileTab.REMOTE) {
            activeTab = FileTab.REMOTE
            applyTabVisibility()
            refreshDestinationStrip()
        }
        sessionHostText.text = "⛔ $connectedHost"
        sessionHostText.setTextColor(Color.parseColor("#F87171"))
        accessBadge.text = when (code) {
            "NOT_APPROVED" -> "Not Approved"
            "EXPIRED" -> "Expired"
            "LOCKED_TEMP" -> "Locked"
            "AUTH_FAILED" -> "Auth Failed"
            else -> "Revoked"
        }
        accessBadge.background = pillBg("#991B1B")
        bottomActionBar.visibility = View.GONE
        sessionStatusText.text = title
        val d = { v: Int -> FileViewUi.dp(this, v) }
        fileListContainer.removeAllViews()

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg("#2A1215", "#7F1D1D")
            setPadding(d(18), d(18), d(18), d(18))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = d(12) }
        }
        card.addView(TextView(this).apply {
            text = "⛔ $title"
            textSize = 17f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#FCA5A5"))
        })
        card.addView(TextView(this).apply {
            text = message
            textSize = 14f
            setTextColor(Color.parseColor("#E8EEFC"))
            setPadding(0, d(8), 0, d(12))
        })
        if (devicePublicKeyHex.isNotBlank()) {
            card.addView(TextView(this).apply {
                text = "Device Key:\n$devicePublicKeyHex"
                textSize = 12f
                typeface = Typeface.MONOSPACE
                setTextIsSelectable(true)
                setTextColor(Color.parseColor("#CBD5E1"))
                setPadding(0, 0, 0, d(14))
            })
        }

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        btnRow.addView(Button(this).apply {
            text = "📋 Copy Device Key"
            isAllCaps = false
            setTextColor(Color.parseColor("#E8EEFC"))
            background = FileViewUi.ripplePill("#24324D", d(10).toFloat())
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = d(8) }
            setOnClickListener { showDeviceKeyDialog() }
        })
        btnRow.addView(Button(this).apply {
            text = "↻ Retry Connection"
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = FileViewUi.ripplePill("#2563EB", d(10).toFloat())
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = d(8) }
            setOnClickListener {
                if (connectedPairInput.isNotBlank()) {
                    connectTunnel(connectedPairInput, connectedHost, connectedTargets)
                } else {
                    loadRemoteList("")
                }
            }
        })
        btnRow.addView(Button(this).apply {
            text = "🔌 Disconnect"
            isAllCaps = false
            setTextColor(Color.parseColor("#FCA5A5"))
            background = FileViewUi.ripplePill("#7F1D1D", d(10).toFloat())
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            setOnClickListener { disconnectTunnel() }
        })
        card.addView(btnRow)
        fileListContainer.addView(card)
    }

    private fun showSessionPage(host: String, targetsSummary: String) {
        isConnectedSession = true
        BeamService.setSessionState(applicationContext, true, host)
        isLanDirectSession = false
        currentAuthError = null
        lastShareGeneration = -1
        lastShareLabel = ""
        currentEntries = emptyList()
        connectedHost = host
        connectedTargets = targetsSummary
        currentRemotePath = ""
        searchQuery = ""
        toggleSearchBar(false)
        btnBackOffline.visibility = View.GONE
        sessionHostText.text = "● $host"
        sessionHostText.setTextColor(Color.parseColor("#22C55E"))
        sessionTargetsText.text = targetsSummary
        tabBar.visibility = View.VISIBLE
        quickBar.visibility = if (showQuickBar) View.VISIBLE else View.GONE
        btnQuickLogs.visibility = View.VISIBLE
        btnQuickType.visibility = View.VISIBLE
        updateQuickTypeButtonUi()
        btnQuickDisconnect.visibility = View.VISIBLE
        btnQuickDisconnect.text = "Disconnect"
        btnQuickDisconnect.background = FileViewUi.ripplePill("#991B1B", FileViewUi.dp(this, 8).toFloat())
        activeTab = FileTab.REMOTE
        updateAccessBadge("upload")
        applyTabVisibility()
        refreshDestinationStrip()
        homeHeader.visibility = View.GONE
        bottomNavBar.visibility = View.GONE
        connectPage.visibility = View.GONE
        sharePage.visibility = View.GONE
        val pendingAudio = pendingPcAudioChannel
        if (pendingAudio != null) {
            pendingPcAudioChannel = null
            val (targetHost, chName) = pendingAudio
            if (targetHost.isBlank() || targetHost.equals(host, ignoreCase = true)) {
                PcAudioReceiver.startP2pTunnel(applicationContext, fileShareUrl, host, channelName = chName)
            }
        }
        sessionPage.visibility = View.VISIBLE
        updateSessionShareButton()
        startSessionWatcher()
        loadRemoteList("")
        if (PhotoBackupManager.shouldRunAutoBackup(applicationContext) && currentAccessMode != "readonly") {
            thread {
                val res = PhotoBackupManager.runIncrementalBackup(applicationContext, fileShareUrl)
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    res.onSuccess { r ->
                        if (r.queued > 0) {
                            Toast.makeText(this, "Auto-backup queued ${r.queued} new file(s)", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }
        }
    }

    private fun openOfflineLocalManager() {
        activeHomeTab = HomeTab.FILES
        isConnectedSession = false
        stopSessionWatcher()
        searchQuery = ""
        toggleSearchBar(false)
        btnBackOffline.visibility = View.GONE
        sessionHostText.text = "📁 Files"
        sessionHostText.setTextColor(Color.parseColor("#60A5FA"))
        sessionTargetsText.text = "Device files & download destination"
        tabBar.visibility = View.GONE
        quickBar.visibility = if (showQuickBar) View.VISIBLE else View.GONE
        btnQuickLogs.visibility = View.GONE
        btnQuickType.visibility = View.GONE
        btnQuickDisconnect.visibility = View.GONE
        if (::btnSessionShare.isInitialized) btnSessionShare.visibility = View.GONE
        ensureValidLocalLocation()
        activeTab = FileTab.LOCAL
        applyTabVisibility()
        refreshDestinationStrip()
        homeHeader.visibility = View.GONE
        connectPage.visibility = View.GONE
        sharePage.visibility = View.GONE
        sessionPage.visibility = View.VISIBLE
        bottomNavBar.visibility = View.VISIBLE
        updateBottomNavUi()
        updateTransferUi(TransferManager.getJobsSnapshot(), TransferManager.getActiveJob())
        loadLocalList()
    }

    private fun switchTab(tab: FileTab) {
        if (activeTab == tab) return
        if (isMultiSelectMode) {
            isMultiSelectMode = false
            selectedRemoteNames.clear()
            selectedLocalKeys.clear()
        }
        activeTab = tab
        if (searchInput.text.isNotEmpty()) {
            searchInput.setText("")
            searchQuery = ""
        }
        applyTabVisibility()
        refreshDestinationStrip()
        if (tab == FileTab.REMOTE) {
            pathBreadcrumb.text = formatRemoteBreadcrumb(currentRemotePath)
            btnUpDir.visibility = if (currentRemotePath.isNotEmpty()) View.VISIBLE else View.GONE
            val declined = currentAuthError
            if (declined != null) {
                handleAuthDeclined(declined)
            } else {
                renderRemoteEntries()
                if (TransferManager.getActiveCount() == 0) {
                    sessionStatusText.text = "Ready (${currentEntries.size} items)"
                }
            }
        } else {
            ensureValidLocalLocation()
            loadLocalList()
        }
    }

    private fun ensureValidLocalLocation() {
        val existing = currentLocalLocation
        val stillValid = existing != null && (existing.fileDir == null || existing.fileDir.isDirectory)
        if (!stillValid) {
            safNavStack.clear()
            currentLocalLocation = LocalStorageManager.getActiveDestination(applicationContext)
        }
    }

    private fun applyTabVisibility() {
        val isLocal = (activeTab == FileTab.LOCAL)
        val tabRad = FileViewUi.dp(this, 10).toFloat()
        btnTabRemote.background = FileViewUi.ripplePill(if (!isLocal) "#2563EB" else "#1E293B", tabRad)
        btnTabRemote.setTextColor(if (!isLocal) Color.WHITE else Color.parseColor("#94A3B8"))
        btnTabLocal.background = FileViewUi.ripplePill(if (isLocal) "#2563EB" else "#1E293B", tabRad)
        btnTabLocal.setTextColor(if (isLocal) Color.WHITE else Color.parseColor("#94A3B8"))

        btnZipDir.visibility = if (isLocal) View.GONE else View.VISIBLE
        if (!isLocal) btnLocalActionChip.visibility = View.GONE
        if (isMultiSelectMode) {
            multiSelectBar.visibility = View.GONE
            bottomActionBar.visibility = View.GONE
            localActionBar.visibility = View.GONE
            return
        }
        multiSelectBar.visibility = View.GONE
        if (isLocal) {
            bottomActionBar.visibility = View.GONE
            localActionBar.visibility = View.VISIBLE
            val loc = currentLocalLocation ?: LocalStorageManager.getActiveDestination(applicationContext)
            accessBadge.text = LocalStorageManager.getBackendBadge(loc.backend)
            val badgeBg = when (loc.backend) {
                LocalBackend.ALL_FILES -> "#166534"
                LocalBackend.SAF_TREE -> "#7C3AED"
                LocalBackend.MEDIASTORE -> "#1E293B"
            }
            accessBadge.background = pillBg(badgeBg)
        } else {
            localActionBar.visibility = View.GONE
            updateAccessBadge(currentAccessMode)
        }
        syncClipboardBar()
    }

    private fun refreshDestinationStrip() {
        val activeDest = LocalStorageManager.getActiveDestination(applicationContext)
        quickDestText.text = "Save: ${activeDest.displayPath}"
        quickBar.visibility = if (showQuickBar) View.VISIBLE else View.GONE

        if (activeTab == FileTab.REMOTE) {
            pathBreadcrumb.setTextColor(Color.parseColor("#E8EEFC"))
            btnLocalActionChip.visibility = View.GONE
        } else {
            val cur = currentLocalLocation ?: activeDest
            val same = LocalStorageManager.isSameLocation(cur, activeDest)
            val chipRad = FileViewUi.dp(this, 10).toFloat()
            if (same) {
                pathBreadcrumb.text = "✓ ${cur.displayPath}"
                pathBreadcrumb.setTextColor(Color.parseColor("#4ADE80"))
                btnLocalActionChip.visibility = View.GONE
            } else {
                pathBreadcrumb.text = cur.displayPath
                pathBreadcrumb.setTextColor(Color.parseColor("#E8EEFC"))
                btnLocalActionChip.visibility = View.VISIBLE
                btnLocalActionChip.text = "🎯 Target"
                btnLocalActionChip.background = FileViewUi.ripplePill("#166534", chipRad)
                btnLocalActionChip.setTextColor(Color.WHITE)
            }
        }
    }

    private fun setCurrentLocalAsTarget() {
        val cur = currentLocalLocation ?: return
        LocalStorageManager.setDestinationFromLocation(applicationContext, cur)
        refreshDestinationStrip()
        Toast.makeText(this, "Download target set to ${cur.displayPath}", Toast.LENGTH_SHORT).show()
    }

    private fun navigateLocalUp() {
        val cur = currentLocalLocation ?: return
        val parent = LocalStorageManager.parentLocation(applicationContext, cur, safNavStack) ?: return
        currentLocalLocation = parent
        if (searchInput.text.isNotEmpty()) searchInput.setText("")
        loadLocalList()
    }

    private fun loadLocalList() {
        val loc = currentLocalLocation ?: LocalStorageManager.getActiveDestination(applicationContext)
        currentLocalLocation = loc
        pathBreadcrumb.text = loc.displayPath
        btnUpDir.visibility = if (LocalStorageManager.canNavigateUp(loc, safNavStack.size)) View.VISIBLE else View.GONE
        applyTabVisibility()
        refreshDestinationStrip()
        LibraryStore.recordHistory(applicationContext, LibraryStore.makeLocalShortcut(loc))
        sessionStatusText.text = "Loading ${loc.displayPath}..."

        thread {
            val entries = LocalStorageManager.listEntries(applicationContext, loc)
            runOnUiThread {
                currentLocalEntries = entries
                if (activeTab == FileTab.LOCAL) {
                    renderLocalEntries()
                    if (TransferManager.getActiveCount() == 0) {
                        sessionStatusText.text = "Local: ${entries.size} item(s)"
                    }
                }
            }
        }
    }

    private fun openLocalDirectory(loc: LocalLocation, entry: LocalEntry) {
        if (loc.backend == LocalBackend.SAF_TREE) {
            safNavStack.addLast(loc)
        }
        val nextLoc = LocalStorageManager.buildChildLocation(applicationContext, loc, entry)
        if (nextLoc != null) {
            currentLocalLocation = nextLoc
            if (searchInput.text.isNotEmpty()) searchInput.setText("")
            loadLocalList()
        }
    }

    private fun renderLocalEntries() {
        val loc = currentLocalLocation ?: return
        val q = searchQuery.trim().lowercase(Locale.US)
        val filtered = if (q.isEmpty()) {
            currentLocalEntries
        } else {
            currentLocalEntries.filter { it.name.lowercase(Locale.US).contains(q) }
        }

        val sorted = filtered.sortedWith(Comparator { a, b ->
            if (a.isDir != b.isDir) {
                return@Comparator if (a.isDir) -1 else 1
            }
            when (sortMode) {
                "newest" -> b.mtimeMs.compareTo(a.mtimeMs)
                "size" -> b.size.compareTo(a.size)
                else -> a.name.lowercase(Locale.US).compareTo(b.name.lowercase(Locale.US))
            }
        })

        val validLocalKeys = currentLocalEntries.map { localEntryKey(it) }.toSet()
        selectedLocalKeys.retainAll(validLocalKeys)
        syncMultiSelectBar()

        val canQuickUpload = isConnectedSession && currentAccessMode != "readonly"
        val displayItems = sorted.map { entry ->
            val entryKey = localEntryKey(entry)
            val isSelected = isMultiSelectMode && selectedLocalKeys.contains(entryKey)
            val lowName = entry.name.lowercase(Locale.US)
            val isThumbImage = !entry.isDir && (
                lowName.endsWith(".jpg") || lowName.endsWith(".jpeg") ||
                    lowName.endsWith(".png") || lowName.endsWith(".webp") || lowName.endsWith(".gif")
                )
            val isThumbVideo = !entry.isDir && entry.filePath != null && (
                lowName.endsWith(".mp4") || lowName.endsWith(".mkv") ||
                    lowName.endsWith(".webm") || lowName.endsWith(".mov") || lowName.endsWith(".3gp")
                )
            val thumbKey = if (isThumbImage || isThumbVideo) {
                entry.filePath ?: entry.contentUri?.toString()
            } else {
                null
            }
            val thumbLoader: (() -> android.graphics.Bitmap?)? = when {
                thumbKey != null && isThumbImage -> {
                    {
                        FileViewUi.decodeScaledBitmap({
                            when {
                                entry.filePath != null -> File(entry.filePath).inputStream()
                                entry.contentUri != null -> contentResolver.openInputStream(entry.contentUri)
                                else -> null
                            }
                        })
                    }
                }
                thumbKey != null && isThumbVideo -> {
                    {
                        val mmr = android.media.MediaMetadataRetriever()
                        try {
                            mmr.setDataSource(entry.filePath)
                            val frame = mmr.getFrameAtTime(1_000_000L, android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                            if (frame != null) {
                                android.graphics.Bitmap.createScaledBitmap(frame, 96, 96, true)
                            } else null
                        } catch (_: Exception) {
                            null
                        } finally {
                            runCatching { mmr.release() }
                        }
                    }
                }
                else -> null
            }

            val isMedia = !entry.isDir && !entry.isApk &&
                FilePreviewUi.detectKind(entry.name, entry.mimeType) == PreviewKind.MEDIA

            val primaryPair: Pair<String?, String> = when {
                entry.isDir -> null to "#24324D"
                canQuickUpload -> "Upload" to "#0EA5E9"
                entry.isApk -> "Install" to "#16A34A"
                isMedia -> "▶ Play" to "#2563EB"
                else -> "Open" to "#24324D"
            }

            val detailButtons = mutableListOf<Pair<String, () -> Unit>>()
            if (entry.isDir) {
                detailButtons.add("Open" to { openLocalDirectory(loc, entry) })
            } else {
                if (canQuickUpload) {
                    detailButtons.add("Upload" to { uploadLocalEntryToRemote(entry) })
                }
                if (!entry.isApk && FilePreviewUi.isPreviewable(entry.name, entry.mimeType)) {
                    detailButtons.add((if (isMedia) "▶ Play" else "👁️ Preview") to { openLocalPreview(entry) })
                }
                detailButtons.add(
                    if (entry.isApk) {
                        "Install" to { installLocalApk(entry) }
                    } else {
                        "Open" to { openLocalEntry(entry) }
                    },
                )
                detailButtons.add("Share" to { shareLocalEntry(entry) })
            }
            detailButtons.add("Actions ▾" to { showLocalEntryActions(entry) })

            DisplayFileItem(
                name = entry.name,
                isDir = entry.isDir,
                sizeBytes = entry.size,
                mtimeMs = entry.mtimeMs,
                isApk = entry.isApk,
                icon = iconForFileName(entry.name, entry.isDir),
                typeLabel = typeLabelFor(entry.name, entry.isDir, entry.isApk),
                detailSubline = entry.filePath ?: "${loc.displayPath}/${entry.name}",
                primaryLabel = primaryPair.first,
                primaryBgHex = primaryPair.second,
                primaryIconResId = if (!entry.isDir && canQuickUpload) R.drawable.ic_upload_tray else null,
                showMoreButton = !isMultiSelectMode,
                selectable = isMultiSelectMode,
                selected = isSelected,
                onToggleSelect = { toggleLocalSelection(entryKey) },
                onLongPressSelect = { enterMultiSelectWithLocal(entryKey) },
                thumbKey = thumbKey,
                thumbLoader = thumbLoader,
                onTap = {
                    if (isMultiSelectMode) {
                        toggleLocalSelection(entryKey)
                    } else if (entry.isDir) {
                        openLocalDirectory(loc, entry)
                    } else if (!entry.isApk && FilePreviewUi.isPreviewable(entry.name, entry.mimeType)) {
                        openLocalPreview(entry)
                    } else {
                        showLocalEntryActions(entry)
                    }
                },
                onPrimaryClick = if (isMultiSelectMode || entry.isDir) null else {
                    {
                        when {
                            canQuickUpload -> uploadLocalEntryToRemote(entry)
                            entry.isApk -> installLocalApk(entry)
                            isMedia -> openLocalPreview(entry)
                            else -> openLocalEntry(entry)
                        }
                    }
                },
                onMoreClick = { showLocalEntryActions(entry) },
                detailButtons = detailButtons,
            )
        }

        val emptyMsg = if (currentLocalEntries.isEmpty()) "Local folder is empty." else "No matching files."
        FileViewUi.renderFileItems(this, fileListContainer, displayItems, viewMode, emptyMsg)
        prependAudioFolderBannerIfNeeded()
    }

    private fun showLocalEntryActions(entry: LocalEntry) {
        val loc = currentLocalLocation ?: return
        val actions = mutableListOf<SheetAction>()
        if (entry.isDir) {
            actions.add(
                SheetAction(
                    icon = "📂",
                    title = "Open Folder",
                    subtitle = "Browse items inside ${entry.name}",
                    onClick = { openLocalDirectory(loc, entry) },
                ),
            )
            val childLoc = LocalStorageManager.buildChildLocation(applicationContext, loc, entry)
            if (childLoc != null) {
                actions.add(
                    SheetAction(
                        icon = "➕",
                        title = "Add Folder to Playlist",
                        subtitle = "Add audio files in ${entry.name} to a playlist",
                        onClick = {
                            Toast.makeText(this, "Scanning ${entry.name}...", Toast.LENGTH_SHORT).show()
                            thread {
                                val tracks = LibraryUi.collectLocalFolderAudioTracks(applicationContext, childLoc)
                                runOnUiThread {
                                    if (isFinishing || isDestroyed) return@runOnUiThread
                                    if (tracks.isEmpty()) {
                                        Toast.makeText(this, "No audio files found in ${entry.name}", Toast.LENGTH_SHORT).show()
                                    } else {
                                        LibraryUi.showAddToPlaylistSheet(this, tracks, entry.name)
                                    }
                                }
                            }
                        },
                    ),
                )
            }
            if (childLoc != null) {
                val bmSc = LibraryStore.makeLocalShortcut(childLoc, entry.name)
                val isBm = LibraryStore.isBookmarked(applicationContext, bmSc.id)
                actions.add(
                    SheetAction(
                        icon = if (isBm) "★" else "⭐",
                        title = if (isBm) "Remove Bookmark" else "Bookmark Folder",
                        subtitle = childLoc.displayPath,
                        isSelected = isBm,
                        onClick = {
                            val added = LibraryStore.toggleBookmark(applicationContext, bmSc)
                            Toast.makeText(
                                this,
                                if (added) "Bookmarked ${entry.name}" else "Removed bookmark",
                                Toast.LENGTH_SHORT,
                            ).show()
                        },
                    ),
                )
            }
            val activeDest = LocalStorageManager.getActiveDestination(applicationContext)
            if (childLoc != null && !LocalStorageManager.isSameLocation(childLoc, activeDest)) {
                actions.add(
                    SheetAction(
                        icon = "🎯",
                        title = "Set as Download Target",
                        subtitle = "Save future downloads into ${entry.name}",
                        accentHex = "#0F291E",
                        strokeHex = "#166534",
                        onClick = {
                            LocalStorageManager.setDestinationFromLocation(applicationContext, childLoc)
                            refreshDestinationStrip()
                            Toast.makeText(
                                this,
                                "Download target set to ${childLoc.displayPath}",
                                Toast.LENGTH_SHORT,
                            ).show()
                        },
                    ),
                )
            }
        } else {
            if (entry.isApk) {
                actions.add(
                    SheetAction(
                        icon = "📦",
                        title = "Install APK",
                        subtitle = "Verify SHA-256 and install package",
                        accentHex = "#0F291E",
                        strokeHex = "#166534",
                        onClick = { installLocalApk(entry) },
                    ),
                )
            } else {
                if (!entry.isApk && FilePreviewUi.isPreviewable(entry.name, entry.mimeType)) {
                    val isAudio = FilePreviewUi.isAudioFile(entry.name, entry.mimeType)
                    val isMedia = FilePreviewUi.detectKind(entry.name, entry.mimeType) == PreviewKind.MEDIA
                    actions.add(
                        SheetAction(
                            icon = when {
                                isAudio -> "🎵"
                                isMedia -> "🎬"
                                else -> "👁️"
                            },
                            title = when {
                                isAudio -> "Play Audio"
                                isMedia -> "Play Video"
                                else -> "Preview"
                            },
                            subtitle = when {
                                isAudio -> "Play in p2pbeam background audio player"
                                isMedia -> "Play inside p2pbeam video player"
                                else -> "View inside p2pbeam"
                            },
                            accentHex = "#0F172A",
                            strokeHex = "#38BDF8",
                            onClick = { openLocalPreview(entry) },
                        ),
                    )
                    if (isAudio) {
                        actions.add(
                            SheetAction(
                                icon = "➕",
                                title = "Add to Playlist",
                                subtitle = "Save ${entry.name} to a custom playlist",
                                onClick = {
                                    val uri = resolveLocalMediaUri(entry)
                                    if (uri != null) {
                                        val item = SavedTrackItem(
                                            id = "local:${entry.filePath ?: entry.contentUri?.toString() ?: entry.name}",
                                            title = entry.name,
                                            subtitle = "Local · ${loc.displayPath}",
                                            isRemote = false,
                                            localUri = uri.toString(),
                                            localFilePath = entry.filePath.orEmpty(),
                                            fileSize = entry.size,
                                        )
                                        LibraryUi.showAddToPlaylistSheet(this, listOf(item), entry.name)
                                    }
                                },
                            ),
                        )
                    }
                }
                actions.add(
                    SheetAction(
                        icon = "📄",
                        title = "Open File",
                        subtitle = "Open with default app on this device",
                        onClick = { openLocalEntry(entry) },
                    ),
                )
            }
            if (isConnectedSession && currentAccessMode != "readonly") {
                val remoteLabel = if (currentRemotePath.isEmpty()) "/" else "/$currentRemotePath"
                actions.add(
                    SheetAction(
                        icon = "↑",
                        iconResId = R.drawable.ic_upload_tray,
                        iconBgHex = "#0EA5E9",
                        title = "Upload to Remote",
                        subtitle = "Queue upload to $remoteLabel",
                        accentHex = "#0C2340",
                        strokeHex = "#0EA5E9",
                        onClick = { uploadLocalEntryToRemote(entry) },
                    ),
                )
            }
            actions.add(
                SheetAction(
                    icon = "📤",
                    title = "Share",
                    subtitle = "Send to another app",
                    onClick = { shareLocalEntry(entry) },
                ),
            )
        }
        actions.add(
            SheetAction(
                icon = "✂️",
                title = "Move",
                subtitle = "Move ${entry.name} to another folder",
                onClick = {
                    localClipboard = LocalClipboard(FileClipboardOp.MOVE, listOf(entry), loc)
                    syncClipboardBar()
                    Toast.makeText(this, "Navigate to destination folder and tap Paste Here", Toast.LENGTH_SHORT).show()
                },
            ),
        )
        actions.add(
            SheetAction(
                icon = "📋",
                title = "Copy",
                subtitle = "Copy ${entry.name} to another folder",
                onClick = {
                    localClipboard = LocalClipboard(FileClipboardOp.COPY, listOf(entry), loc)
                    syncClipboardBar()
                    Toast.makeText(this, "Navigate to destination folder and tap Paste Here", Toast.LENGTH_SHORT).show()
                },
            ),
        )
        if (!entry.isDir && entry.name.endsWith(".zip", ignoreCase = true)) {
            actions.add(
                SheetAction(
                    icon = "📦",
                    title = "Extract Here",
                    subtitle = "Unzip into current folder",
                    accentHex = "#1E1B4B",
                    strokeHex = "#6366F1",
                    onClick = { runLocalExtractZip(entry, createSubfolder = false) },
                ),
            )
            actions.add(
                SheetAction(
                    icon = "📂",
                    title = "Extract to Folder",
                    subtitle = "Unzip into a new subfolder",
                    accentHex = "#1E1B4B",
                    strokeHex = "#6366F1",
                    onClick = { runLocalExtractZip(entry, createSubfolder = true) },
                ),
            )
        }
        actions.add(
            SheetAction(
                icon = "ℹ️",
                title = "Details & SHA-256",
                subtitle = "Inspect path, size, date and checksum",
                onClick = { showLocalDetailsDialog(entry, loc) },
            ),
        )
        actions.add(
            SheetAction(
                icon = "✏️",
                title = "Rename",
                subtitle = "Change name of ${entry.name}",
                onClick = { showLocalRenameDialog(entry) },
            ),
        )
        actions.add(
            SheetAction(
                icon = "🗑️",
                title = "Delete",
                subtitle = "Permanently remove from device",
                accentHex = "#2A1215",
                strokeHex = "#7F1D1D",
                titleColorHex = "#FCA5A5",
                onClick = { confirmLocalDeleteEntry(entry) },
            ),
        )

        val subtitle = if (entry.isDir) {
            "Local Folder • ${loc.displayPath}"
        } else {
            val d = formatEpochDate(entry.mtimeMs)
            if (d.isNotEmpty()) "${TransferManager.fmtBytes(entry.size)} • $d" else TransferManager.fmtBytes(entry.size)
        }
        FileViewUi.showActionBottomSheet(
            context = this,
            icon = iconForFileName(entry.name, entry.isDir),
            title = entry.name,
            subtitle = subtitle,
            actions = actions,
        )
    }

    private fun openLocalEntry(entry: LocalEntry) {
        if (entry.isApk) {
            installLocalApk(entry)
            return
        }
        val uri = try {
            LocalStorageManager.getSharableUri(this, entry)
        } catch (e: Exception) {
            Toast.makeText(this, "Cannot share URI: ${e.message}", Toast.LENGTH_SHORT).show()
            null
        } ?: return
        val viewIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, entry.mimeType)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            suppressNextAppLock = true
            startActivity(viewIntent)
        } catch (_: Exception) {
            Toast.makeText(this, "No app installed to open ${entry.name}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun shareLocalEntry(entry: LocalEntry) {
        val uri = try {
            LocalStorageManager.getSharableUri(this, entry)
        } catch (e: Exception) {
            Toast.makeText(this, "Cannot access file: ${e.message}", Toast.LENGTH_SHORT).show()
            null
        } ?: return
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = entry.mimeType
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            suppressNextAppLock = true
            startActivity(Intent.createChooser(shareIntent, "Share ${entry.name}"))
        } catch (_: Exception) {
            Toast.makeText(this, "No app available to share this file", Toast.LENGTH_SHORT).show()
        }
    }

    private fun installLocalApk(entry: LocalEntry) {
        sessionStatusText.text = "Verifying APK SHA-256..."
        thread {
            try {
                val (apkFile, sha) = LocalStorageManager.prepareApkForInstall(applicationContext, entry)
                runOnUiThread {
                    if (TransferManager.getActiveCount() == 0) {
                        sessionStatusText.text = "Ready"
                    }
                    confirmApkInstall(apkFile, sha)
                }
            } catch (e: Exception) {
                runOnUiThread {
                    Toast.makeText(this, "APK prepare failed: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun uploadLocalEntryToRemote(entry: LocalEntry) {
        if (!isConnectedSession) {
            Toast.makeText(this, "Connect to a peer first", Toast.LENGTH_SHORT).show()
            return
        }
        if (currentAccessMode == "readonly") {
            Toast.makeText(this, "Remote peer is Read-Only", Toast.LENGTH_SHORT).show()
            return
        }
        val job = if (entry.backend == LocalBackend.ALL_FILES && !entry.filePath.isNullOrBlank()) {
            TransferManager.enqueueLocalFileUpload(
                applicationContext,
                File(entry.filePath),
                fileShareUrl,
                currentRemotePath,
            )
        } else if (entry.contentUri != null) {
            TransferManager.enqueueUploads(
                applicationContext,
                listOf(entry.contentUri),
                fileShareUrl,
                currentRemotePath,
            ).firstOrNull()
        } else {
            null
        }
        if (job != null) {
            val destLabel = if (currentRemotePath.isEmpty()) "/" else "/$currentRemotePath"
            Toast.makeText(this, "Queued upload: ${entry.name} -> $destLabel", Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(this, "Cannot read local file", Toast.LENGTH_SHORT).show()
        }
    }

    private fun showLocalNewFolderDialog() {
        val loc = currentLocalLocation ?: return
        FileViewUi.showTextInputDialog(
            context = this,
            title = "New Local Folder",
            hint = "Folder name",
            positiveLabel = "Create",
        ) { name ->
            if (name.isEmpty()) return@showTextInputDialog
            thread {
                val res = LocalStorageManager.createFolder(applicationContext, loc, name)
                runOnUiThread {
                    res.onSuccess { created ->
                        Toast.makeText(this, "Created $created", Toast.LENGTH_SHORT).show()
                        loadLocalList()
                    }.onFailure { err ->
                        Toast.makeText(this, "Failed: ${err.message}", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }

    private fun showLocalRenameDialog(entry: LocalEntry) {
        FileViewUi.showTextInputDialog(
            context = this,
            title = "Rename",
            initial = entry.name,
            hint = "New name",
            positiveLabel = "Rename",
            selectAll = true,
        ) { newName ->
            if (newName.isEmpty() || newName == entry.name) return@showTextInputDialog
            thread {
                val res = LocalStorageManager.renameEntry(applicationContext, entry, newName)
                runOnUiThread {
                    res.onSuccess {
                        Toast.makeText(this, "Renamed to $newName", Toast.LENGTH_SHORT).show()
                        loadLocalList()
                    }.onFailure { err ->
                        Toast.makeText(this, "Failed: ${err.message}", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }

    private fun confirmLocalDeleteEntry(entry: LocalEntry) {
        AlertDialog.Builder(this)
            .setTitle("Delete local item?")
            .setMessage("Permanently delete '${entry.name}' from device?")
            .setPositiveButton("Delete") { _, _ ->
                thread {
                    val res = LocalStorageManager.deleteEntry(applicationContext, entry)
                    runOnUiThread {
                        res.onSuccess {
                            Toast.makeText(this, "Deleted ${entry.name}", Toast.LENGTH_SHORT).show()
                            loadLocalList()
                        }.onFailure { err ->
                            Toast.makeText(this, "Failed: ${err.message}", Toast.LENGTH_LONG).show()
                        }
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showDestinationSettingsDialog() {
        val dest = LocalStorageManager.getActiveDestination(applicationContext)
        val hasAllFiles = LocalStorageManager.hasAllFilesPermission(applicationContext)
        val actions = mutableListOf<SheetAction>()
        val volumes = LocalStorageManager.listStorageVolumes(this)
        val activeViewLoc = currentLocalLocation ?: dest
        val activeViewPath = activeViewLoc.fileDir?.absolutePath?.trimEnd('/')

        if (hasAllFiles) {
            volumes.forEach { vol ->
                val icon = if (vol.isPrimary) "📱" else "💾"
                val freeStr = if (vol.freeBytes > 0L) " · ${TransferManager.fmtBytes(vol.freeBytes)} free" else ""
                val volPath = vol.rootDir.absolutePath.trimEnd('/')
                val isCurVol = activeViewLoc.backend == LocalBackend.ALL_FILES &&
                    activeViewPath != null &&
                    (activeViewPath == volPath || activeViewPath.startsWith("$volPath/"))
                actions.add(
                    SheetAction(
                        icon = icon,
                        title = vol.label,
                        subtitle = "${vol.rootDir.absolutePath}$freeStr",
                        isSelected = isCurVol,
                        onClick = {
                            safNavStack.clear()
                            currentLocalLocation = LocalLocation(
                                backend = LocalBackend.ALL_FILES,
                                displayPath = LocalStorageManager.formatAllFilesDisplayPath(vol.rootDir),
                                fileDir = vol.rootDir,
                            )
                            if (activeTab != FileTab.LOCAL) {
                                switchTab(FileTab.LOCAL)
                            } else {
                                loadLocalList()
                            }
                        },
                    ),
                )
            }
        } else {
            actions.add(
                SheetAction(
                    icon = "🔓",
                    title = "Enable Full Storage Access",
                    subtitle = "Unlock 1-tap Internal Storage & SD Card switching + sharing",
                    accentHex = "#3A260C",
                    strokeHex = "#92400E",
                    titleColorHex = "#FDE68A",
                    onClick = { requestAllFilesPermission() },
                ),
            )
        }

        val isSafViewSelected = activeViewLoc.backend == LocalBackend.SAF_TREE
        actions.add(
            SheetAction(
                icon = "📂",
                title = "Pick Custom Folder (SAF)",
                subtitle = when {
                    isSafViewSelected -> "Active: ${activeViewLoc.displayPath} · Press Back to cancel picker"
                    hasAllFiles -> "Android system picker (press Back to cancel · fallback only)"
                    else -> "Android system picker (press Back to cancel)"
                },
                isSelected = isSafViewSelected,
                onClick = { suppressNextAppLock = true; openTreeLauncher.launch(null) },
            ),
        )

        val curLoc = currentLocalLocation
        if (activeTab == FileTab.LOCAL && curLoc != null &&
            !LocalStorageManager.isSameLocation(curLoc, dest)
        ) {
            val targetSub = if (dest.backend == LocalBackend.SAF_TREE && curLoc.backend == LocalBackend.ALL_FILES) {
                "Save future downloads into ${curLoc.displayPath} (exits SAF)"
            } else {
                "Save future downloads into ${curLoc.displayPath}"
            }
            actions.add(
                SheetAction(
                    icon = "🎯",
                    title = "Set Current Folder as Target",
                    subtitle = targetSub,
                    accentHex = "#0F291E",
                    strokeHex = "#166534",
                    onClick = { setCurrentLocalAsTarget() },
                ),
            )
        }

        if (dest.backend == LocalBackend.SAF_TREE) {
            actions.add(
                SheetAction(
                    icon = "✕",
                    title = "Exit SAF Mode",
                    subtitle = if (hasAllFiles) {
                        "Switch target back to Download/p2pbeam (Full Access)"
                    } else {
                        "Switch target back to Download/p2pbeam (Standard)"
                    },
                    accentHex = "#2A1F10",
                    strokeHex = "#92400E",
                    titleColorHex = "#FDE68A",
                    onClick = {
                        LocalStorageManager.resetToDefaultDestination(applicationContext)
                        safNavStack.clear()
                        currentLocalLocation = LocalStorageManager.getActiveDestination(applicationContext)
                        refreshDestinationStrip()
                        if (activeTab == FileTab.LOCAL) loadLocalList()
                        Toast.makeText(this, "Exited SAF mode — using Download/p2pbeam", Toast.LENGTH_SHORT).show()
                    },
                ),
            )
        } else {
            actions.add(
                SheetAction(
                    icon = "↺",
                    title = "Reset to Download/p2pbeam",
                    subtitle = "Restore default download destination",
                    onClick = {
                        LocalStorageManager.resetToDefaultDestination(applicationContext)
                        safNavStack.clear()
                        currentLocalLocation = LocalStorageManager.getActiveDestination(applicationContext)
                        refreshDestinationStrip()
                        if (activeTab == FileTab.LOCAL) loadLocalList()
                        Toast.makeText(this, "Reset to Download/p2pbeam", Toast.LENGTH_SHORT).show()
                    },
                ),
            )
        }

        FileViewUi.showActionBottomSheet(
            context = this,
            icon = "🗂️",
            title = "Download Folder & Storage",
            subtitle = "Target: ${dest.displayPath} (${LocalStorageManager.getBackendBadge(dest.backend)})",
            actions = actions,
        )
    }

    private fun requestAllFilesPermission() {
        when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R -> {
                try {
                    val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
                        data = Uri.parse("package:$packageName")
                    }
                    suppressNextAppLock = true
                    allFilesSettingsLauncher.launch(intent)
                } catch (_: Exception) {
                    try {
                        suppressNextAppLock = true
                        allFilesSettingsLauncher.launch(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                    } catch (_: Exception) {
                        Toast.makeText(this, "Cannot open storage permission settings", Toast.LENGTH_LONG).show()
                    }
                }
            }
            Build.VERSION.SDK_INT == Build.VERSION_CODES.Q -> {
                Toast.makeText(
                    this,
                    "Android 10 uses 'Pick Custom Folder (SAF)' to grant access to custom folders.",
                    Toast.LENGTH_LONG,
                ).show()
            }
            else -> {
                suppressNextAppLock = true
                legacyStoragePermLauncher.launch(
                    arrayOf(
                        Manifest.permission.READ_EXTERNAL_STORAGE,
                        Manifest.permission.WRITE_EXTERNAL_STORAGE,
                    ),
                )
            }
        }
    }

    private fun showRemoteLoadingState(path: String) {
        if (activeTab != FileTab.REMOTE) return
        val d = { v: Int -> FileViewUi.dp(this, v) }
        fileListContainer.removeAllViews()
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = cardBg("#11192B", "#1F2B45")
            setPadding(d(20), d(28), d(20), d(28))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = d(12) }
        }
        val spinner = ProgressBar(this).apply {
            isIndeterminate = true
            layoutParams = LinearLayout.LayoutParams(d(42), d(42)).apply {
                bottomMargin = d(14)
            }
        }
        val title = TextView(this).apply {
            text = if (path.isEmpty() && currentEntries.isEmpty()) {
                "Connecting to $connectedHost..."
            } else {
                "Loading /${path}..."
            }
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER_HORIZONTAL
            setTextColor(Color.parseColor("#E8EEFC"))
        }
        val sub = TextView(this).apply {
            text = "Refreshing folder list over P2P tunnel"
            textSize = 13f
            gravity = Gravity.CENTER_HORIZONTAL
            setTextColor(Color.parseColor("#8B9DC3"))
            setPadding(0, d(6), 0, 0)
        }
        card.addView(spinner)
        card.addView(title)
        card.addView(sub)
        fileListContainer.addView(card)
    }

    private fun formatRemoteBreadcrumb(relPath: String): String {
        val clean = relPath.trim('/')
        return if (lastShareLabel.isNotBlank()) {
            if (clean.isNotEmpty()) "$lastShareLabel/$clean" else "$lastShareLabel/"
        } else {
            "/$clean"
        }
    }

    private fun isDeadStreamError(err: Throwable?): Boolean {
        val msg = (err?.message.orEmpty() + " " + err?.javaClass?.simpleName.orEmpty()).lowercase(Locale.US)
        return msg.contains("unexpected end of stream") ||
            msg.contains("eof") ||
            msg.contains("connection reset") ||
            msg.contains("broken pipe") ||
            msg.contains("socket closed") ||
            msg.contains("failed to connect") ||
            msg.contains("econnrefused")
    }

    private fun loadRemoteList(path: String) {
        currentRemotePath = path.trim('/')
        runOnUiThread {
            if (activeTab == FileTab.REMOTE) {
                pathBreadcrumb.text = formatRemoteBreadcrumb(currentRemotePath)
                btnUpDir.visibility = if (currentRemotePath.isNotEmpty()) View.VISIBLE else View.GONE
                if (TransferManager.getActiveCount() == 0) {
                    sessionStatusText.text = "Loading /${currentRemotePath}..."
                }
                showRemoteLoadingState(currentRemotePath)
            }
        }

        thread {
            var lastErr: Exception? = null
            for (attempt in 0 until 6) {
                try {
                    val u = "$fileShareUrl/api/list?path=" + Uri.encode(currentRemotePath)
                    val conn = (URL(u).openConnection() as HttpURLConnection).apply {
                        connectTimeout = 5000
                        readTimeout = 25000
                        setRequestProperty("Connection", "close")
                    }
                    val code = conn.responseCode
                    if (code == 404 && currentRemotePath.isNotEmpty()) {
                        runOnUiThread {
                            Toast.makeText(this, "🔄 Folder changed — jumped to new root", Toast.LENGTH_SHORT).show()
                            loadRemoteList("")
                        }
                        return@thread
                    }
                    val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                    val body = stream?.bufferedReader()?.readText().orEmpty()
                    val json = JSONObject(body)
                    if (code !in 200..299 || !json.optBoolean("ok")) {
                        throw IllegalStateException(json.optString("error", "HTTP $code"))
                    }
                    val mode = json.optString(
                        "accessMode",
                        if (json.optBoolean("inboxEnabled", false)) "upload" else "readonly"
                    )
                    val shareGen = json.optInt("shareGeneration", 0)
                    val shareLbl = json.optString("shareLabel", "")
                    val arr = json.optJSONArray("entries") ?: JSONArray()
                    val parsed = mutableListOf<RemoteEntry>()
                    for (i in 0 until arr.length()) {
                        val o = arr.getJSONObject(i)
                        parsed.add(
                            RemoteEntry(
                                name = o.optString("name", ""),
                                type = o.optString("type", "file"),
                                size = o.optLong("size", 0L),
                                mtimeMs = o.optLong("mtimeMs", 0L),
                                isApk = o.optBoolean("isApk", false)
                            )
                        )
                    }
                    runOnUiThread {
                        val prevGen = lastShareGeneration
                        if (shareGen > 0) lastShareGeneration = shareGen
                        if (shareLbl.isNotBlank()) lastShareLabel = shareLbl
                        if (prevGen > 0 && shareGen > 0 && prevGen != shareGen) {
                            val shown = if (lastShareLabel.isNotBlank()) lastShareLabel else "/"
                            Toast.makeText(this, "🔄 Peer switched folder to $shown (${mode.uppercase(Locale.US)})", Toast.LENGTH_SHORT).show()
                            if (currentRemotePath.isNotEmpty()) {
                                loadRemoteList("")
                                return@runOnUiThread
                            }
                        }
                        currentAuthError = null
                        currentEntries = parsed
                        currentAccessMode = mode
                        if (isConnectedSession) {
                            sessionHostText.text = "● $connectedHost"
                            sessionHostText.setTextColor(Color.parseColor("#22C55E"))
                            startSessionWatcher()
                            if (pendingShareUris.isNotEmpty() && currentAccessMode != "readonly" && !pendingShareDialogShown) {
                                val deferred = pendingShareUris
                                pendingShareUris = emptyList()
                                pendingShareDialogShown = true
                                showShareSheetUploadConfirmDialog(deferred) {
                                    pendingShareDialogShown = false
                                }
                            }
                        }
                        if (activeTab == FileTab.REMOTE) {
                            pathBreadcrumb.text = formatRemoteBreadcrumb(currentRemotePath)
                            updateAccessBadge(mode)
                            renderRemoteEntries()
                            if (connectedHost.isNotBlank()) {
                                LibraryStore.recordHistory(
                                    applicationContext,
                                    LibraryStore.makeRemoteShortcut(
                                        connectedHost,
                                        currentRemotePath,
                                        formatRemoteBreadcrumb(currentRemotePath),
                                    ),
                                )
                            }
                            if (TransferManager.getActiveCount() == 0) {
                                sessionStatusText.text = "Ready (${parsed.size} items)"
                            }
                        }
                    }
                    return@thread
                } catch (e: Exception) {
                    lastErr = e
                    var ae = fetchClientAuthError()
                    if (ae == null && attempt == 0) {
                        Thread.sleep(150L)
                        ae = fetchClientAuthError()
                    }
                    if (ae != null) {
                        TransferManager.appendClientLog(applicationContext, "Access declined ($currentRemotePath): ${ae.optString("code")}")
                        runOnUiThread { handleAuthDeclined(ae) }
                        return@thread
                    }
                    if (attempt >= 1 && isDeadStreamError(e)) break
                    Thread.sleep(450L * (attempt + 1))
                }
            }
            val finalAe = fetchClientAuthError()
            if (finalAe != null) {
                TransferManager.appendClientLog(applicationContext, "Access declined ($currentRemotePath): ${finalAe.optString("code")}")
                runOnUiThread { handleAuthDeclined(finalAe) }
                return@thread
            }
            val errMsg = lastErr?.message ?: "Connection failed"
            val dead = isDeadStreamError(lastErr)
            TransferManager.appendClientLog(applicationContext, "List error ($currentRemotePath): $errMsg")
            runOnUiThread {
                if (activeTab == FileTab.REMOTE) {
                    val d = { v: Int -> FileViewUi.dp(this, v) }
                    sessionStatusText.text = if (dead) "Connection lost — scan new QR or retry" else "Load error: $errMsg"
                    fileListContainer.removeAllViews()
                    val card = LinearLayout(this).apply {
                        orientation = LinearLayout.VERTICAL
                        background = cardBg("#1A1320", "#7F1D1D")
                        setPadding(d(18), d(18), d(18), d(18))
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply { topMargin = d(8) }
                    }
                    card.addView(TextView(this).apply {
                        text = if (dead) "⚠️ Connection Lost" else "⚠️ Unable to Load Folder"
                        textSize = 17f
                        setTypeface(null, Typeface.BOLD)
                        setTextColor(Color.parseColor("#FCA5A5"))
                    })
                    card.addView(TextView(this).apply {
                        text = if (dead) {
                            "The sender may have stopped sharing, generated a new QR code, or lost connection."
                        } else {
                            "Could not load folder from peer."
                        }
                        textSize = 13.5f
                        setTextColor(Color.parseColor("#E8EEFC"))
                        setPadding(0, d(8), 0, d(6))
                    })
                    card.addView(TextView(this).apply {
                        text = errMsg
                        textSize = 11.5f
                        setTextColor(Color.parseColor("#94A3B8"))
                        setPadding(0, 0, 0, d(14))
                    })
                    card.addView(Button(this).apply {
                        text = "📷 Scan New QR"
                        isAllCaps = false
                        setTextColor(Color.WHITE)
                        background = FileViewUi.ripplePill("#2563EB", d(10).toFloat())
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply { bottomMargin = d(8) }
                        setOnClickListener { ensureCameraAndScan() }
                    })
                    card.addView(Button(this).apply {
                        text = "↻ Retry"
                        isAllCaps = false
                        setTextColor(Color.parseColor("#E8EEFC"))
                        background = FileViewUi.ripplePill("#24324D", d(10).toFloat())
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply { bottomMargin = d(8) }
                        setOnClickListener { loadRemoteList(currentRemotePath) }
                    })
                    card.addView(Button(this).apply {
                        text = "🔌 Disconnect"
                        isAllCaps = false
                        setTextColor(Color.parseColor("#FCA5A5"))
                        background = FileViewUi.ripplePill("#7F1D1D", d(10).toFloat())
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        )
                        setOnClickListener { disconnectTunnel() }
                    })
                    fileListContainer.addView(card)
                }
            }
        }
    }

    private fun openRemoteDirectory(relPath: String) {
        currentRemotePath = relPath
        if (searchInput.text.isNotEmpty()) searchInput.setText("")
        loadRemoteList(currentRemotePath)
    }

    private fun renderRemoteEntries() {
        val q = searchQuery.trim().lowercase(Locale.US)
        val filtered = if (q.isEmpty()) currentEntries else currentEntries.filter {
            it.name.lowercase(Locale.US).contains(q)
        }

        val sorted = filtered.sortedWith(Comparator { a, b ->
            if (a.type != b.type) {
                return@Comparator if (a.type == "dir") -1 else 1
            }
            when (sortMode) {
                "newest" -> b.mtimeMs.compareTo(a.mtimeMs)
                "size" -> b.size.compareTo(a.size)
                else -> a.name.lowercase(Locale.US).compareTo(b.name.lowercase(Locale.US))
            }
        })

        val validNames = currentEntries.map { it.name }.toSet()
        selectedRemoteNames.retainAll(validNames)
        syncMultiSelectBar()

        val displayItems = sorted.map { entry ->
            val rel = joinRel(currentRemotePath, entry.name)
            val isDir = (entry.type == "dir")
            val isSelected = isMultiSelectMode && selectedRemoteNames.contains(entry.name)
            val downloadUrl = if (isDir) {
                "$fileShareUrl/api/download-zip?path=" + Uri.encode(rel)
            } else {
                "$fileShareUrl/api/download?path=" + Uri.encode(rel)
            }

            val detailButtons = mutableListOf<Pair<String, () -> Unit>>()
            if (isDir) {
                detailButtons.add("Open" to { openRemoteDirectory(rel) })
                detailButtons.add(".zip" to { queueDownload(downloadUrl) })
            } else {
                detailButtons.add("Download" to { queueDownload(downloadUrl) })
            }
            detailButtons.add("Actions ▾" to { showEntryActions(entry) })

            val lowName = entry.name.lowercase(Locale.US)
            val isRemoteThumbImg = !isDir && entry.size in 1L..(8L * 1024L * 1024L) && (
                lowName.endsWith(".jpg") || lowName.endsWith(".jpeg") ||
                    lowName.endsWith(".png") || lowName.endsWith(".webp") || lowName.endsWith(".gif")
                )
            val remoteThumbKey = if (isRemoteThumbImg) "remote:$connectedHost:$rel:${entry.size}" else null
            val remoteThumbLoader: (() -> android.graphics.Bitmap?)? = if (isRemoteThumbImg) {
                {
                    FileViewUi.decodeScaledBitmap({
                        val conn = (URL(downloadUrl).openConnection() as HttpURLConnection).apply {
                            connectTimeout = 5000
                            readTimeout = 8000
                        }
                        if (conn.responseCode in 200..299) conn.inputStream else null
                    })
                }
            } else {
                null
            }

            DisplayFileItem(
                name = entry.name,
                isDir = isDir,
                sizeBytes = entry.size,
                mtimeMs = entry.mtimeMs,
                isApk = entry.isApk,
                icon = iconForEntry(entry),
                typeLabel = typeLabelFor(entry.name, isDir, entry.isApk),
                detailSubline = "Remote: /$rel",
                primaryLabel = if (isDir) ".zip" else "Download",
                primaryBgHex = if (isDir) "#15803D" else "#16A34A",
                primaryIconResId = R.drawable.ic_download_tray,
                primaryShowTextWithIcon = isDir,
                showMoreButton = !isMultiSelectMode,
                thumbKey = remoteThumbKey,
                thumbLoader = remoteThumbLoader,
                selectable = isMultiSelectMode,
                selected = isSelected,
                onToggleSelect = { toggleRemoteSelection(entry.name) },
                onLongPressSelect = { enterMultiSelectWithRemote(entry.name) },
                onTap = {
                    if (isMultiSelectMode) {
                        toggleRemoteSelection(entry.name)
                    } else if (isDir) {
                        openRemoteDirectory(rel)
                    } else if (!entry.isApk && FilePreviewUi.isPreviewable(entry.name, "")) {
                        openRemotePreview(rel, entry)
                    } else {
                        showEntryActions(entry)
                    }
                },
                onPrimaryClick = if (isMultiSelectMode) null else { { queueDownload(downloadUrl) } },
                onMoreClick = { showEntryActions(entry) },
                detailButtons = detailButtons,
            )
        }

        val emptyMsg = if (currentEntries.isEmpty()) "Folder is empty." else "No matching files."
        FileViewUi.renderFileItems(this, fileListContainer, displayItems, viewMode, emptyMsg)
        prependAudioFolderBannerIfNeeded()
    }

    private fun showEntryActions(entry: RemoteEntry) {
        val rel = joinRel(currentRemotePath, entry.name)
        val isDir = (entry.type == "dir")
        val actions = mutableListOf<SheetAction>()

        if (isDir) {
            actions.add(
                SheetAction(
                    icon = "📂",
                    title = "Open Folder",
                    subtitle = "Browse remote folder /$rel",
                    onClick = { openRemoteDirectory(rel) },
                ),
            )
            actions.add(
                SheetAction(
                    icon = "➕",
                    title = "Add Folder to Playlist",
                    subtitle = "Add audio files in ${entry.name} to a playlist",
                    onClick = {
                        Toast.makeText(this, "Scanning ${entry.name}...", Toast.LENGTH_SHORT).show()
                        thread {
                            val tracks = runCatching {
                                LibraryUi.collectRemoteFolderAudioTracks(fileShareUrl, connectedHost, rel)
                            }.getOrElse { emptyList() }
                            runOnUiThread {
                                if (isFinishing || isDestroyed) return@runOnUiThread
                                if (tracks.isEmpty()) {
                                    Toast.makeText(this, "No audio files found in ${entry.name}", Toast.LENGTH_SHORT).show()
                                } else {
                                    LibraryUi.showAddToPlaylistSheet(this, tracks, entry.name)
                                }
                            }
                        }
                    },
                ),
            )
            val remoteBmSc = LibraryStore.makeRemoteShortcut(
                connectedHost,
                rel,
                formatRemoteBreadcrumb(rel),
                entry.name,
            )
            val isRemoteBm = LibraryStore.isBookmarked(applicationContext, remoteBmSc.id)
            actions.add(
                SheetAction(
                    icon = if (isRemoteBm) "★" else "⭐",
                    title = if (isRemoteBm) "Remove Bookmark" else "Bookmark Folder",
                    subtitle = "/$rel",
                    isSelected = isRemoteBm,
                    onClick = {
                        val added = LibraryStore.toggleBookmark(applicationContext, remoteBmSc)
                        Toast.makeText(
                            this,
                            if (added) "Bookmarked ${entry.name}" else "Removed bookmark",
                            Toast.LENGTH_SHORT,
                        ).show()
                    },
                ),
            )
            actions.add(
                SheetAction(
                    icon = "📁",
                    iconResId = R.drawable.ic_download_tray,
                    iconBgHex = "#2563EB",
                    title = "Download Folder",
                    subtitle = "Download all files & subfolders (no .zip)",
                    accentHex = "#0B1D39",
                    strokeHex = "#3B82F6",
                    onClick = { queueRemoteFolderDownload(rel, entry.name) },
                ),
            )
            actions.add(
                SheetAction(
                    icon = "🗜️",
                    iconResId = R.drawable.ic_download_tray,
                    iconBgHex = "#10B981",
                    title = "Download as .zip",
                    subtitle = "Archive and queue download to device",
                    accentHex = "#0B291E",
                    strokeHex = "#10B981",
                    onClick = { queueDownload("$fileShareUrl/api/download-zip?path=" + Uri.encode(rel)) },
                ),
            )
        } else {
            if (!entry.isApk && FilePreviewUi.isPreviewable(entry.name, "")) {
                val isAudio = FilePreviewUi.isAudioFile(entry.name)
                val isMedia = FilePreviewUi.detectKind(entry.name, "") == PreviewKind.MEDIA
                actions.add(
                    SheetAction(
                        icon = when {
                            isAudio -> "🎵"
                            isMedia -> "🎬"
                            else -> "👁️"
                        },
                        title = when {
                            isAudio -> "Play Audio"
                            isMedia -> "Play Video"
                            else -> "Preview"
                        },
                        subtitle = when {
                            isAudio -> "Stream in background audio player"
                            isMedia -> "Stream in p2pbeam video player"
                            else -> "View before saving to device"
                        },
                        accentHex = "#0F172A",
                        strokeHex = "#38BDF8",
                        onClick = { openRemotePreview(rel, entry) },
                    ),
                )
                if (isAudio) {
                    actions.add(
                        SheetAction(
                            icon = "➕",
                            title = "Add to Playlist",
                            subtitle = "Save ${entry.name} to a custom playlist",
                            onClick = {
                                val item = SavedTrackItem(
                                    id = "remote:$connectedHost:$rel",
                                    title = entry.name,
                                    subtitle = "$connectedHost · ${formatRemoteBreadcrumb(currentRemotePath)}",
                                    isRemote = true,
                                    hostName = connectedHost,
                                    remoteRelPath = rel,
                                    fileSize = entry.size,
                                )
                                LibraryUi.showAddToPlaylistSheet(this, listOf(item), entry.name)
                            },
                        ),
                    )
                }
            }
            val dlSubtitle = if (entry.isApk) {
                "Queue download & prompt SHA-256 install check"
            } else {
                "Queue 3-channel download to ${LocalStorageManager.getActiveDestination(applicationContext).displayPath}"
            }
            actions.add(
                SheetAction(
                    icon = "↓",
                    iconResId = R.drawable.ic_download_tray,
                    iconBgHex = "#10B981",
                    title = "Download File",
                    subtitle = dlSubtitle,
                    accentHex = "#0B291E",
                    strokeHex = "#10B981",
                    onClick = { queueDownload("$fileShareUrl/api/download?path=" + Uri.encode(rel)) },
                ),
            )
        }

        if (currentAccessMode == "full") {
            actions.add(
                SheetAction(
                    icon = "✂️",
                    title = "Move",
                    subtitle = "Move on remote peer",
                    onClick = {
                        remoteClipboard = RemoteClipboard(FileClipboardOp.MOVE, listOf(rel), currentRemotePath)
                        syncClipboardBar()
                        Toast.makeText(this, "Navigate to destination folder and tap Paste Here", Toast.LENGTH_SHORT).show()
                    },
                ),
            )
            actions.add(
                SheetAction(
                    icon = "📋",
                    title = "Copy",
                    subtitle = "Copy on remote peer",
                    onClick = {
                        remoteClipboard = RemoteClipboard(FileClipboardOp.COPY, listOf(rel), currentRemotePath)
                        syncClipboardBar()
                        Toast.makeText(this, "Navigate to destination folder and tap Paste Here", Toast.LENGTH_SHORT).show()
                    },
                ),
            )
            actions.add(
                SheetAction(
                    icon = "✏️",
                    title = "Rename",
                    subtitle = "Rename on remote peer",
                    onClick = { showRenameDialog(entry) },
                ),
            )
            actions.add(
                SheetAction(
                    icon = "🗑️",
                    title = "Delete",
                    subtitle = "Permanently delete on remote peer",
                    accentHex = "#2A1215",
                    strokeHex = "#7F1D1D",
                    titleColorHex = "#FCA5A5",
                    onClick = { confirmDeleteEntry(entry) },
                ),
            )
        }
        actions.add(
            SheetAction(
                icon = "ℹ️",
                title = "Details",
                subtitle = "Inspect remote path, size and date",
                onClick = { showRemoteDetailsDialog(entry, rel) },
            ),
        )

        val subtitle = if (isDir) {
            "Remote Folder • /$rel"
        } else {
            val d = formatEpochDate(entry.mtimeMs)
            if (d.isNotEmpty()) "${TransferManager.fmtBytes(entry.size)} • $d" else TransferManager.fmtBytes(entry.size)
        }
        FileViewUi.showActionBottomSheet(
            context = this,
            icon = iconForEntry(entry),
            title = entry.name,
            subtitle = subtitle,
            actions = actions,
        )
    }

    private fun openFullAudioPlayer(startPage: Int = 0) {
        AudioPlayerUi.showFullPlayer(
            activity = this,
            startPage = startPage,
            onOpenMyPlaylists = { openMyPlaylistsSheet() },
            onBrowseAddToPlaylist = { plId, onSynced ->
                LibraryUi.showBrowseAudioToAddSheet(
                    activity = this,
                    playlistId = plId,
                    connectedHost = connectedHost,
                    isConnected = isConnectedSession,
                    fileShareUrl = fileShareUrl,
                    initialLocalLocation = currentLocalLocation,
                    initialRemotePath = currentRemotePath,
                    preferRemote = (activeTab == FileTab.REMOTE && isConnectedSession),
                ) {
                    val updated = LibraryStore.findPlaylist(this, plId)
                    if (updated != null) {
                        val (resolved, _) = LibraryStore.resolvePlayableTracks(
                            updated.tracks,
                            connectedHost,
                            isConnectedSession,
                            fileShareUrl,
                        )
                        AudioPlayerManager.syncTracksFromPlaylist(resolved)
                    }
                    onSynced()
                }
            },
            onSaveQueueAsPlaylist = { tracks, onSaved ->
                LibraryUi.promptTextDialog(this, "Save as Playlist", "", "Playlist name") { name ->
                    val created = LibraryStore.createPlaylist(
                        this,
                        name,
                        tracks.map { LibraryStore.fromAudioTrack(it) },
                    )
                    AudioPlayerManager.attachPlaylist(created.id, created.name)
                    Toast.makeText(this, "Saved ${created.name}", Toast.LENGTH_SHORT).show()
                    onSaved(created)
                }
            },
        ) { track ->
            val dl = track.downloadUrl ?: return@showFullPlayer
            queueDownload(dl)
            Toast.makeText(this, "Queued ${track.title} for download", Toast.LENGTH_SHORT).show()
        }
    }

    private fun openRemotePreview(relPath: String, entry: RemoteEntry) {
        if (FilePreviewUi.isAudioFile(entry.name)) {
            val folderLabel = "$connectedHost · ${formatRemoteBreadcrumb(currentRemotePath)}"
            val tracks = currentEntries
                .filter { it.type != "dir" && FilePreviewUi.isAudioFile(it.name) }
                .sortedWith(compareBy { it.name.lowercase(Locale.ROOT) })
                .map { item ->
                    val itemRel = joinRel(currentRemotePath, item.name)
                    val dlUrl = "$fileShareUrl/api/download?path=" + Uri.encode(itemRel)
                    val segs = itemRel.split('/').filter { it.isNotEmpty() }.joinToString("/") { Uri.encode(it) }
                    AudioTrack(
                        id = "remote:$connectedHost:$itemRel",
                        title = item.name,
                        subtitle = folderLabel,
                        uri = Uri.parse("$fileShareUrl/dav/$segs"),
                        fallbackUri = Uri.parse(dlUrl),
                        isRemote = true,
                        fileSize = item.size,
                        downloadUrl = dlUrl,
                        hostName = connectedHost,
                        remoteRelPath = itemRel,
                    )
                }
            if (tracks.isNotEmpty()) {
                val startIdx = tracks.indexOfFirst { it.title == entry.name }.coerceAtLeast(0)
                val wasMiniActive = AudioPlayerManager.getState().currentTrack != null
                AudioPlayerManager.playPlaylist(applicationContext, tracks, startIdx)
                if (!wasMiniActive) openFullAudioPlayer()
                return
            }
        }
        if (FilePreviewUi.isVideoFile(entry.name)) {
            val folderLabel = "$connectedHost · ${formatRemoteBreadcrumb(currentRemotePath)}"
            val videos = currentEntries
                .filter { it.type != "dir" && FilePreviewUi.isVideoFile(it.name) }
                .sortedWith(compareBy { it.name.lowercase(Locale.ROOT) })
                .map { item ->
                    val itemRel = joinRel(currentRemotePath, item.name)
                    val dlUrl = "$fileShareUrl/api/download?path=" + Uri.encode(itemRel)
                    val segs = itemRel.split('/').filter { it.isNotEmpty() }.joinToString("/") { Uri.encode(it) }
                    VideoItem(
                        id = "remote:$connectedHost:$itemRel",
                        title = item.name,
                        subtitle = folderLabel,
                        uri = Uri.parse("$fileShareUrl/dav/$segs"),
                        fallbackUri = Uri.parse(dlUrl),
                        isRemote = true,
                        fileSize = item.size,
                        downloadUrl = dlUrl,
                    )
                }
            if (videos.isNotEmpty()) {
                val startIdx = videos.indexOfFirst { it.title == entry.name }.coerceAtLeast(0)
                try {
                    VideoPlayerUi.showPlayer(this, videos, startIdx) { item ->
                        val dl = item.downloadUrl ?: return@showPlayer
                        queueDownload(dl)
                        Toast.makeText(this, "Queued ${item.title} for download", Toast.LENGTH_SHORT).show()
                    }
                } catch (e: Exception) {
                    Toast.makeText(this, "Video error: ${e.javaClass.simpleName}: ${e.message}", Toast.LENGTH_LONG).show()
                }
                return
            }
        }
        val downloadUrl = "$fileShareUrl/api/download?path=" + Uri.encode(relPath)
        val davSegs = relPath.split('/').filter { it.isNotEmpty() }.joinToString("/") { Uri.encode(it) }
        val streamUrl = "$fileShareUrl/dav/$davSegs"
        FilePreviewUi.openPreview(
            context = this,
            source = PreviewSource.Remote(
                displayName = entry.name,
                fileSize = entry.size,
                mimeType = "",
                relPath = relPath,
                downloadUrl = downloadUrl,
                streamUrl = streamUrl,
                mtimeMs = entry.mtimeMs,
            ),
            callbacks = PreviewCallbacks(
                onSaveRemoteToDevice = { onFinished ->
                    queueDownload(downloadUrl)
                    Toast.makeText(this, "Queued ${entry.name} for download", Toast.LENGTH_SHORT).show()
                    onFinished(null)
                },
            ),
        )
    }

    private fun resolveLocalMediaUri(entry: LocalEntry): Uri? {
        val path = entry.filePath?.takeIf { it.isNotBlank() }
        if (path != null) {
            val f = File(path)
            if (f.isFile) return Uri.fromFile(f)
        }
        return try {
            LocalStorageManager.getSharableUri(this, entry)
        } catch (_: Exception) {
            entry.contentUri
        }
    }

    private fun openLocalPreview(entry: LocalEntry) {
        if (FilePreviewUi.isAudioFile(entry.name, entry.mimeType)) {
            val folderLabel = "Local · ${currentLocalLocation?.displayPath ?: "Device"}"
            val tracks = currentLocalEntries
                .filter { !it.isDir && FilePreviewUi.isAudioFile(it.name, it.mimeType) }
                .sortedWith(compareBy { it.name.lowercase(Locale.ROOT) })
                .mapNotNull { item ->
                    val uri = resolveLocalMediaUri(item) ?: return@mapNotNull null
                    val idKey = item.filePath ?: item.contentUri?.toString() ?: item.name
                    AudioTrack(
                        id = "local:$idKey",
                        title = item.name,
                        subtitle = folderLabel,
                        uri = uri,
                        isRemote = false,
                        fileSize = item.size,
                        localFilePath = item.filePath.orEmpty(),
                    )
                }
            if (tracks.isNotEmpty()) {
                val startIdx = tracks.indexOfFirst { it.title == entry.name }.coerceAtLeast(0)
                val wasMiniActive = AudioPlayerManager.getState().currentTrack != null
                AudioPlayerManager.playPlaylist(applicationContext, tracks, startIdx)
                if (!wasMiniActive) openFullAudioPlayer()
                return
            }
        }
        if (FilePreviewUi.isVideoFile(entry.name, entry.mimeType)) {
            val folderLabel = "Local · ${currentLocalLocation?.displayPath ?: "Device"}"
            val videos = currentLocalEntries
                .filter { !it.isDir && FilePreviewUi.isVideoFile(it.name, it.mimeType) }
                .sortedWith(compareBy { it.name.lowercase(Locale.ROOT) })
                .mapNotNull { item ->
                    val uri = resolveLocalMediaUri(item) ?: return@mapNotNull null
                    val idKey = item.filePath ?: item.contentUri?.toString() ?: item.name
                    VideoItem(
                        id = "local:$idKey",
                        title = item.name,
                        subtitle = folderLabel,
                        uri = uri,
                        isRemote = false,
                        fileSize = item.size,
                        openExternalAction = { openLocalEntry(item) },
                    )
                }
            if (videos.isNotEmpty()) {
                val startIdx = videos.indexOfFirst { it.title == entry.name }.coerceAtLeast(0)
                try {
                    VideoPlayerUi.showPlayer(this, videos, startIdx)
                } catch (e: Exception) {
                    Toast.makeText(this, "Video error: ${e.javaClass.simpleName}: ${e.message}", Toast.LENGTH_LONG).show()
                }
                return
            }
        }
        FilePreviewUi.openPreview(
            context = this,
            source = PreviewSource.Local(entry = entry),
        )
    }

    private fun fileSharePostJson(path: String, body: JSONObject): Pair<Int, JSONObject> {
        var lastErr: Exception? = null
        for (attempt in 0 until 4) {
            try {
                val conn = (URL("$fileShareUrl$path").openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 5000
                    readTimeout = 15000
                    setRequestProperty("Content-Type", "application/json")
                    setRequestProperty("Connection", "close")
                    doOutput = true
                    outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
                }
                val code = conn.responseCode
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                val text = stream?.bufferedReader()?.readText().orEmpty()
                val json = try { JSONObject(text) } catch (_: Exception) { JSONObject() }
                return code to json
            } catch (e: Exception) {
                lastErr = e
                Thread.sleep(300L * (attempt + 1))
            }
        }
        throw lastErr ?: IllegalStateException("Request failed")
    }

    private fun showNewFolderDialog() {
        FileViewUi.showTextInputDialog(
            context = this,
            title = "New Folder",
            subtitle = "Create inside /${currentRemotePath}",
            hint = "Folder name",
            positiveLabel = "Create",
        ) { name ->
            if (name.isBlank()) return@showTextInputDialog
            val target = joinRel(currentRemotePath, name)
            sessionStatusText.text = "Creating folder..."
            thread {
                try {
                    val (code, json) = fileSharePostJson("/api/mkdir", JSONObject().put("path", target))
                    runOnUiThread {
                        if (code == 200 && json.optBoolean("ok")) {
                            Toast.makeText(this, "Created $name", Toast.LENGTH_SHORT).show()
                            loadRemoteList(currentRemotePath)
                        } else {
                            val err = json.optString("error", "HTTP $code")
                            sessionStatusText.text = "Create failed: $err"
                            Toast.makeText(this, "Failed: $err", Toast.LENGTH_LONG).show()
                        }
                    }
                } catch (e: Exception) {
                    runOnUiThread {
                        sessionStatusText.text = "Create error: ${e.message}"
                        Toast.makeText(this, "Error: ${e.message}", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }

    private fun showRenameDialog(entry: RemoteEntry) {
        FileViewUi.showTextInputDialog(
            context = this,
            title = "Rename",
            initial = entry.name,
            hint = "New name",
            positiveLabel = "Rename",
            selectAll = true,
        ) { newName ->
            if (newName.isBlank() || newName == entry.name) return@showTextInputDialog
            val fromRel = joinRel(currentRemotePath, entry.name)
            val toRel = joinRel(currentRemotePath, newName)
            sessionStatusText.text = "Renaming..."
            thread {
                try {
                    val (code, json) = fileSharePostJson(
                        "/api/rename",
                        JSONObject().put("from", fromRel).put("to", toRel)
                    )
                    runOnUiThread {
                        if (code == 200 && json.optBoolean("ok")) {
                            Toast.makeText(this, "Renamed to $newName", Toast.LENGTH_SHORT).show()
                            loadRemoteList(currentRemotePath)
                        } else {
                            val err = json.optString("error", "HTTP $code")
                            sessionStatusText.text = "Rename failed: $err"
                            Toast.makeText(this, "Rename failed: $err", Toast.LENGTH_LONG).show()
                        }
                    }
                } catch (e: Exception) {
                    runOnUiThread {
                        sessionStatusText.text = "Rename error: ${e.message}"
                        Toast.makeText(this, "Error: ${e.message}", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }

    private fun confirmDeleteEntry(entry: RemoteEntry) {
        val rel = joinRel(currentRemotePath, entry.name)
        val kind = if (entry.type == "dir") "folder and all its contents" else "file"
        AlertDialog.Builder(this)
            .setTitle("Delete ${entry.name}?")
            .setMessage("Permanently delete this $kind on $connectedHost?")
            .setPositiveButton("Delete") { _, _ ->
                sessionStatusText.text = "Deleting ${entry.name}..."
                thread {
                    try {
                        val (code, json) = fileSharePostJson("/api/delete", JSONObject().put("path", rel))
                        runOnUiThread {
                            if (code == 200 && json.optBoolean("ok")) {
                                Toast.makeText(this, "Deleted ${entry.name}", Toast.LENGTH_SHORT).show()
                                loadRemoteList(currentRemotePath)
                            } else {
                                val err = json.optString("error", "HTTP $code")
                                sessionStatusText.text = "Delete failed: $err"
                                Toast.makeText(this, "Delete failed: $err", Toast.LENGTH_LONG).show()
                            }
                        }
                    } catch (e: Exception) {
                        runOnUiThread {
                            sessionStatusText.text = "Delete error: ${e.message}"
                            Toast.makeText(this, "Error: ${e.message}", Toast.LENGTH_LONG).show()
                        }
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // === Native 3-Channel Parallel Upload ===

    // === Tunnel Console API ===

    private fun apiCall(method: String, path: String, body: JSONObject? = null, token: String? = authToken, readTimeoutMs: Int = 15000): Pair<Int, JSONObject> {
        val conn = (URL("$baseUrl$path").openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 5000
            readTimeout = readTimeoutMs
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("Connection", "close")
            if (!token.isNullOrBlank()) setRequestProperty("Authorization", "Bearer $token")
            if (body != null) {
                doOutput = true
                outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            }
        }
        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val text = stream?.bufferedReader()?.readText().orEmpty()
        val json = try { JSONObject(text) } catch (_: Exception) { JSONObject() }
        return code to json
    }

    private fun checkLocalStatus() {
        thread {
            refreshRuntimeToken()
            val externalRunning = try {
                val (code, _) = apiCall("GET", "/api/status")
                code == 200 || code == 401
            } catch (_: Exception) { false }

            if (!externalRunning) {
                runOnUiThread {
                    statusText.text = "Starting embedded p2pbeam runtime..."
                    startBeamService()
                }
                for (i in 0 until 45) {
                    Thread.sleep(400)
                    val err = NodeRuntimeBridge.getLastError(this@MainActivity)
                    if (err != null) {
                        runOnUiThread { statusText.text = "Runtime error: $err" }
                        return@thread
                    }
                    val rt = File(filesDir, ".p2pbeam/android-runtime.json")
                    if (rt.exists()) {
                        try {
                            val obj = JSONObject(rt.readText())
                            authToken = obj.optString("token", authToken)
                        } catch (_: Exception) {}
                    }
                    try {
                        val (c, j) = apiCall("GET", "/api/status")
                        if (c == 200 && j.optBoolean("ok")) break
                    } catch (_: Exception) {}
                }
            }

            val finalErr = NodeRuntimeBridge.getLastError(this@MainActivity)
            if (finalErr != null) {
                runOnUiThread { statusText.text = "Runtime error: $finalErr" }
                return@thread
            }

            try {
                var (code, json) = apiCall("GET", "/api/status")
                if (code == 401) {
                    refreshRuntimeToken()
                    val retry = apiCall("GET", "/api/status")
                    code = retry.first
                    json = retry.second
                }
                runOnUiThread {
                    if (code == 200 && json.optBoolean("ok")) {
                        val pk = json.optString("publicKeyHex", "")
                        if (pk.isNotBlank()) {
                            devicePublicKeyHex = pk
                        }
                        val state = json.optString("state", "idle")
                        val ae = json.optJSONObject("authError")
                        val shareActive = json.optBoolean("shareActive", false)
                        if (state == "connected" || shareActive) {
                            startBeamService()
                        }
                        pinRow.visibility = View.GONE
                        if (state == "declined" && ae != null) {
                            BeamService.setSessionState(applicationContext, false)
                            statusText.text = "⛔ ${ae.optString("title", "Access Declined")}: ${ae.optString("message", "")}"
                        } else if (state == "connected") {
                            val host = json.optString("hostName", "Peer")
                            var targets = connectedTargets
                            if (targets.isBlank()) {
                                val arr = json.optJSONArray("tunnels")
                                if (arr != null && arr.length() > 0) {
                                    val parts = mutableListOf<String>()
                                    for (i in 0 until arr.length()) {
                                        val t = arr.optJSONObject(i) ?: continue
                                        val nm = t.optString("name", "")
                                        val lp = t.optInt("localPort", 0)
                                        if (nm.isNotBlank() && lp > 0) parts.add("$nm:$lp")
                                    }
                                    targets = parts.joinToString(", ")
                                }
                            }
                            showSessionPage(host, targets)
                        } else {
                            BeamService.setSessionState(applicationContext, false)
                            statusText.text = "Ready. Tap a saved device or scan QR code."
                        }
                        if (shareActive) {
                            refreshShareStatus(silent = true)
                        } else if (isSharingActive) {
                            isSharingActive = false
                            shareQrRevealed = false
                            activeShareExpiresAtMs = 0L
                            activeSharePairCode = ""
                            activeShareQrBitmap = null
                            BeamService.setShareState(applicationContext, false, null)
                        }
                        updateHomeLivePill()
                        updateBottomNavUi()
                        updateShareCardUi()
                    } else if (code == 401) {
                        pinRow.visibility = View.VISIBLE
                        statusText.text = "External client detected: enter 6-digit PIN."
                    }
                }
            } catch (_: Exception) {
                runOnUiThread {
                    statusText.text = "Embedded runtime starting..."
                }
            }
        }
    }

    private fun loginWithPin(pin: String) {
        if (pin.isBlank()) return
        statusText.text = "Logging in..."
        thread {
            try {
                val (code, json) = apiCall("POST", "/api/login", JSONObject().put("pin", pin), token = null)
                runOnUiThread {
                    if (code == 200 && json.optBoolean("ok")) {
                        authToken = json.getString("token")
                        getSharedPreferences("p2pbeam", MODE_PRIVATE).edit().putString("token", authToken).apply()
                        pinRow.visibility = View.GONE
                        statusText.text = "Ready to scan QR code."
                    } else {
                        statusText.text = "Login failed: ${json.optString("error", "HTTP $code")}"
                    }
                }
            } catch (e: Exception) {
                runOnUiThread { statusText.text = "Cannot reach :18888 (${e.message})" }
            }
        }
    }

    private fun refreshRuntimeToken(): String? {
        val rt = File(filesDir, ".p2pbeam/android-runtime.json")
        if (rt.exists()) {
            try {
                val t = JSONObject(rt.readText()).optString("token", "")
                if (t.isNotBlank()) {
                    authToken = t
                    return t
                }
            } catch (_: Exception) {}
        }
        return authToken
    }

    // === Phone P2P Share Mode (Android -> Android / PC) ===

    private fun isPrivateLanIpv4Address(addr: Inet4Address): Boolean {
        if (addr.isLoopbackAddress || addr.isLinkLocalAddress || addr.isAnyLocalAddress) return false
        val b = addr.address
        if (b.size != 4) return false
        val a = b[0].toInt() and 0xFF
        val c = b[1].toInt() and 0xFF
        return a == 10 ||
            (a == 172 && c in 16..31) ||
            (a == 192 && c == 168) ||
            (a == 100 && c in 64..127)
    }

    private fun getDeviceLanIpv4s(): JSONArray {
        val out = LinkedHashSet<String>()
        try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            val net = cm?.activeNetwork
            val lp = if (net != null) cm.getLinkProperties(net) else null
            lp?.linkAddresses?.forEach { la ->
                val a = la.address
                if (a is Inet4Address && isPrivateLanIpv4Address(a)) {
                    a.hostAddress?.let { out.add(it) }
                }
            }
        } catch (_: Exception) {}
        try {
            val ifaces = NetworkInterface.getNetworkInterfaces()
            while (ifaces != null && ifaces.hasMoreElements()) {
                val iface = ifaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val a = addrs.nextElement()
                    if (a is Inet4Address && isPrivateLanIpv4Address(a)) {
                        a.hostAddress?.let { out.add(it) }
                    }
                }
            }
        } catch (_: Exception) {}
        return JSONArray().apply {
            out.take(12).forEach { put(it) }
        }
    }

    @Suppress("DEPRECATION")
    private fun resolveDefaultShareDir(): String {
        if (LocalStorageManager.hasAllFilesPermission(this)) {
            val defDir = LocalStorageManager.defaultAllFilesDir().apply { mkdirs() }
            if (defDir.isDirectory) return defDir.absolutePath
            val dl = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            if (dl.isDirectory) return dl.absolutePath
        }
        val appExt = getExternalFilesDir(null)?.apply { mkdirs() }
        if (appExt != null && appExt.isDirectory) return appExt.absolutePath
        return File(filesDir, "shared").apply { mkdirs() }.absolutePath
    }

    private fun needsFullStorageAccessForDir(dirPath: String): Boolean {
        if (LocalStorageManager.hasAllFilesPermission(this)) return false
        val clean = dirPath.trimEnd('/')
        val ownExtDirs = getExternalFilesDirs(null).orEmpty().mapNotNull { it?.absolutePath?.trimEnd('/') }
        if (ownExtDirs.any { clean == it || clean.startsWith("$it/") }) return false
        val appInternal = filesDir.absolutePath.trimEnd('/')
        if (clean == appInternal || clean.startsWith("$appInternal/")) return false
        val root = LocalStorageManager.storageRootDir().absolutePath.trimEnd('/')
        return clean == root || clean.startsWith("$root/") || clean.startsWith("/storage/")
    }

    @Suppress("DEPRECATION")
    private fun isSensitiveShareDir(path: String): Boolean {
        val clean = path.trimEnd('/')
        val root = LocalStorageManager.storageRootDir().absolutePath.trimEnd('/')
        val dcim = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM).absolutePath.trimEnd('/')
        val dcimCam = "$dcim/Camera"
        val isRemovableRoot = Regex("^/storage/[^/]+$").matches(clean) &&
            !clean.equals("/storage/emulated", ignoreCase = true) &&
            !clean.equals("/storage/self", ignoreCase = true)
        return clean == root || isRemovableRoot || clean == dcim || clean == dcimCam
    }

    private fun confirmFullModeAndApply(path: String, onConfirm: () -> Unit) {
        AlertDialog.Builder(this)
            .setTitle("Enable Full Access?")
            .setMessage("Full mode allows connected peers to rename or permanently delete files inside:\n${formatShareShortLabel(path)}\n($path)\n\nContinue?")
            .setPositiveButton("Enable Full") { _, _ -> onConfirm() }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun formatShareShortLabel(path: String): String {
        if (path.isBlank()) return "Select folder"
        val clean = path.trimEnd('/')
        val display = LocalStorageManager.formatAllFilesDisplayPath(File(clean)).trimEnd('/')
        val icon = when {
            display == "SD Card" || display.startsWith("SD Card/") || display.startsWith("SD Card (") -> "💾"
            display.contains("DCIM/Camera") -> "📷"
            display.contains("DCIM") || display.contains("Pictures") -> "🖼️"
            display.contains("Download") -> "📥"
            display == "Internal Storage" -> "📱"
            else -> "📁"
        }
        val pretty = if (display == "Internal Storage") "Internal Storage (/)" else display
        return "$icon $pretty"
    }

    private fun updateShareCardUi() {
        if (!::shareFolderText.isInitialized) return
        val d = { v: Int -> FileViewUi.dp(this, v) }
        btnShareGrantAccess.visibility = if (LocalStorageManager.hasAllFilesPermission(this)) View.GONE else View.VISIBLE
        updateBackgroundWarningUi()
        shareFolderText.text = formatShareShortLabel(selectedShareDir)

        fun styleModeChip(tv: TextView, active: Boolean) {
            tv.background = FileViewUi.ripplePill(if (active) "#2563EB" else "#1E293B", d(9).toFloat())
            tv.setTextColor(if (active) Color.WHITE else Color.parseColor("#94A3B8"))
        }
        styleModeChip(btnShareModeRo, selectedShareMode == "readonly")
        styleModeChip(btnShareModeUp, selectedShareMode == "upload")
        styleModeChip(btnShareModeFull, selectedShareMode == "full")

        if (::btnTtl15.isInitialized) {
            styleModeChip(btnTtl15, securityPrefs.autoStopMinutes == 15)
            styleModeChip(btnTtl30, securityPrefs.autoStopMinutes == 30)
            styleModeChip(btnTtl60, securityPrefs.autoStopMinutes == 60)
            styleModeChip(btnTtlOff, securityPrefs.autoStopMinutes == 0)
        }

        if (::sharePcHintTv.isInitialized) {
            sharePcHintTv.text = if (isConnectedSession && allowPcAirDrive) {
                "Connected to $connectedHost: Server Console → Live Clients → 🌐 Web View / 💿 Map Drive"
            } else {
                "PC Air-Drive: paste code in Client Console (Map Drive) or p2pbeam mount <code> Z:"
            }
        }
        updateSessionShareButton()
        if (::chkAllowPcAirDrive.isInitialized && chkAllowPcAirDrive.isChecked != allowPcAirDrive) {
            ignorePcAirDriveCheckChange = true
            chkAllowPcAirDrive.isChecked = allowPcAirDrive
            ignorePcAirDriveCheckChange = false
        }
        if (::shareStartingRow.isInitialized) {
            shareStartingRow.visibility = if (isStartingShare) View.VISIBLE else View.GONE
            if (isStartingShare && ::shareStartingText.isInitialized) {
                shareStartingText.text = shareStartingLabel
            }
        }
        if (isStartingShare) {
            shareStatusPill.text = if (isSharingActive) "UPDATING…" else "STARTING…"
            shareStatusPill.setTextColor(Color.parseColor("#FDE68A"))
            shareStatusPill.background = pillBg("#3A260C")
            setPulseAnim(shareStatusPill, true)
            shareActiveBox.visibility = if (isSharingActive) View.VISIBLE else View.GONE
            btnStartPhoneShare.visibility = View.VISIBLE
            btnStartPhoneShare.isEnabled = false
            btnStartPhoneShare.text = "⏳ $shareStartingLabel"
        } else if (isSharingActive) {
            setPulseAnim(shareStatusPill, false)
            val rem = AuthGuardUi.formatRemainingTime(activeShareExpiresAtMs)
            shareStatusPill.text = if (rem.isNotBlank()) {
                "LIVE • ${activeShareMode.uppercase(Locale.US)} • $rem"
            } else {
                "LIVE • ${activeShareMode.uppercase(Locale.US)}"
            }
            shareStatusPill.setTextColor(Color.parseColor("#86EFAC"))
            shareStatusPill.background = pillBg("#166534")
            shareActiveBox.visibility = View.VISIBLE
            val showQr = !securityPrefs.requireAuthToShare || shareQrRevealed
            shareQrLockedCover.visibility = if (showQr) View.GONE else View.VISIBLE
            shareQrCard.visibility = if (showQr) View.VISIBLE else View.GONE
            shareQrHint.visibility = if (showQr) View.VISIBLE else View.GONE
            shareCodeText.visibility = if (showQr) View.VISIBLE else View.GONE
            if (activeShareQrBitmap != null) {
                shareQrImage.setImageBitmap(activeShareQrBitmap)
            }
            shareCodeText.text = activeSharePairCode
            val remTag = if (rem.isNotBlank()) " · ⏱ $rem" else ""
            val baseStat = if (activeShareTransferCount > 0) {
                val tail = if (activeShareLastTransfer.isNotBlank()) " · $activeShareLastTransfer" else ""
                "Live ($activeShareMode) · $activeShareTransferCount transfer(s)$tail$remTag"
            } else {
                "Waiting for peer… (${formatShareShortLabel(activeShareDir)})$remTag"
            }
            shareStatsText.text = baseStat
            val configDiffers = activeShareDir != selectedShareDir || activeShareMode != selectedShareMode
            btnStartPhoneShare.visibility = if (configDiffers) View.VISIBLE else View.GONE
            btnStartPhoneShare.isEnabled = true
            btnStartPhoneShare.text = "↻ Update Active Share"
        } else {
            setPulseAnim(shareStatusPill, false)
            shareStatusPill.text = "OFF"
            shareStatusPill.setTextColor(Color.parseColor("#94A3B8"))
            shareStatusPill.background = pillBg("#1E293B")
            shareActiveBox.visibility = View.GONE
            btnStartPhoneShare.visibility = View.VISIBLE
            btnStartPhoneShare.isEnabled = true
            btnStartPhoneShare.text = "📡 Start Sharing (Show QR)"
        }
    }

    private fun renderQrBitmap(qrRows: JSONArray?, sizePx: Int = 560): Bitmap? {
        if (qrRows == null || qrRows.length() == 0) return null
        val n = qrRows.length()
        val margin = 2
        val total = n + margin * 2
        val scale = maxOf(2, sizePx / total)
        val dim = total * scale
        val bmp = Bitmap.createBitmap(dim, dim, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(Color.WHITE)
        val paint = Paint().apply {
            color = Color.BLACK
            style = Paint.Style.FILL
            isAntiAlias = false
        }
        for (y in 0 until n) {
            val row = qrRows.optString(y, "")
            val len = minOf(n, row.length)
            for (x in 0 until len) {
                if (row[x] == '1') {
                    val left = ((x + margin) * scale).toFloat()
                    val top = ((y + margin) * scale).toFloat()
                    canvas.drawRect(left, top, left + scale, top + scale, paint)
                }
            }
        }
        return bmp
    }

    @Suppress("DEPRECATION")
    private fun showShareFolderPickerSheet(
        onPickedOverride: ((File) -> Unit)? = null,
        initialSelectedPath: String? = null,
    ) {
        val defBeam = LocalStorageManager.defaultAllFilesDir()
        val root = LocalStorageManager.storageRootDir()
        val dcim = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM)
        val dcimCam = File(dcim, "Camera")
        val dl = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        val pics = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES)
        val actions = mutableListOf<SheetAction>()
        val highlightPath = (initialSelectedPath ?: selectedShareDir).trimEnd('/')

        fun applySelectedFolder(dir: File) {
            if (!dir.exists()) dir.mkdirs()
            if (onPickedOverride != null) {
                onPickedOverride(dir)
                return
            }
            val commit = {
                selectedShareDir = dir.absolutePath
                getSharedPreferences("p2pbeam", MODE_PRIVATE).edit().putString("share_dir", selectedShareDir).apply()
                updateShareCardUi()
                if (isSharingActive) {
                    updateActivePhoneShare(selectedShareDir, selectedShareMode, openQrDialog = false)
                }
            }
            if (isSharingActive && dir.absolutePath != activeShareDir) {
                requireShareAuth(
                    title = "Change Shared Folder",
                    subtitle = "Verify identity to share ${formatShareShortLabel(dir.absolutePath)}",
                ) { commit() }
            } else {
                commit()
            }
        }

        val seenDirs = mutableSetOf<String>()

        fun addPreset(icon: String, title: String, dir: File) {
            val clean = dir.absolutePath.trimEnd('/')
            if (!seenDirs.add(clean)) return
            actions.add(
                SheetAction(
                    icon = icon,
                    title = title,
                    subtitle = dir.absolutePath,
                    isSelected = (highlightPath == clean),
                    onClick = {
                        if (onPickedOverride == null && isSharingActive && selectedShareMode == "full" && isSensitiveShareDir(dir.absolutePath)) {
                            confirmFullModeAndApply(dir.absolutePath) { applySelectedFolder(dir) }
                        } else {
                            applySelectedFolder(dir)
                        }
                    },
                ),
            )
        }

        if (!LocalStorageManager.hasAllFilesPermission(this)) {
            actions.add(
                SheetAction(
                    icon = "🔓",
                    title = "Grant Full Storage Access",
                    subtitle = "Recommended to share Camera photos, Downloads, or SD Card folders",
                    accentHex = "#3A260C",
                    strokeHex = "#92400E",
                    titleColorHex = "#FDE68A",
                    onClick = { requestAllFilesPermission() },
                ),
            )
        }

        val extVolumes = LocalStorageManager.listStorageVolumes(this).filter { !it.isPrimary }
        val standardPaths = buildSet {
            extVolumes.forEach { vol ->
                add(vol.rootDir.absolutePath.trimEnd('/'))
                add(File(vol.rootDir, "DCIM").absolutePath.trimEnd('/'))
                add(File(vol.rootDir, "Download").absolutePath.trimEnd('/'))
            }
            add(defBeam.absolutePath.trimEnd('/'))
            add(dcimCam.absolutePath.trimEnd('/'))
            add(dcim.absolutePath.trimEnd('/'))
            add(dl.absolutePath.trimEnd('/'))
            add(pics.absolutePath.trimEnd('/'))
            add(root.absolutePath.trimEnd('/'))
        }

        val curLocalDir = LocalStorageManager.resolveRealDirForLocation(this, currentLocalLocation)
        if (curLocalDir != null && curLocalDir.isDirectory && curLocalDir.absolutePath.trimEnd('/') !in standardPaths) {
            addPreset("📁", "Current Local Folder", curLocalDir)
        }

        extVolumes.forEach { vol ->
            addPreset("💾", vol.label, vol.rootDir)
            val sdDcim = File(vol.rootDir, "DCIM")
            if (sdDcim.isDirectory) addPreset("🖼️", "${vol.label} / DCIM", sdDcim)
            val sdDl = File(vol.rootDir, "Download")
            if (sdDl.isDirectory) addPreset("📥", "${vol.label} / Download", sdDl)
        }

        addPreset("📥", "p2pbeam (Download/p2pbeam)", defBeam)
        addPreset("📷", "Camera Photos", dcimCam)
        addPreset("🖼️", "All Photos (DCIM)", dcim)
        addPreset("📥", "Downloads", dl)
        addPreset("🖼️", "Pictures", pics)
        addPreset("📱", "Internal Storage Root", root)

        actions.add(
            SheetAction(
                icon = "✏️",
                title = "Custom Folder Path…",
                subtitle = "Enter any folder path on storage",
                onClick = { showCustomShareFolderDialog(onPickedOverride, initialSelectedPath) },
            ),
        )

        FileViewUi.showActionBottomSheet(
            context = this,
            icon = "📡",
            title = "Select Folder to Share",
            subtitle = "Current: ${formatShareShortLabel(highlightPath)}",
            actions = actions,
        )
    }

    private fun showCustomShareFolderDialog(
        onPickedOverride: ((File) -> Unit)? = null,
        initialPath: String? = null,
    ) {
        FileViewUi.showTextInputDialog(
            context = this,
            title = "Share Folder Path",
            initial = initialPath ?: selectedShareDir,
            hint = "/storage/emulated/0/...",
            positiveLabel = "Select",
        ) { path ->
            val f = File(path)
            if (path.isNotBlank() && f.isDirectory) {
                if (onPickedOverride != null) {
                    onPickedOverride(f)
                    return@showTextInputDialog
                }
                val commitCustom = {
                    selectedShareDir = f.absolutePath
                    getSharedPreferences("p2pbeam", MODE_PRIVATE).edit().putString("share_dir", selectedShareDir).apply()
                    updateShareCardUi()
                    if (isSharingActive) {
                        updateActivePhoneShare(selectedShareDir, selectedShareMode, openQrDialog = false)
                    }
                }
                if (isSharingActive && f.absolutePath != activeShareDir) {
                    requireShareAuth(
                        title = "Change Shared Folder",
                        subtitle = "Verify identity to share ${formatShareShortLabel(f.absolutePath)}",
                    ) { commitCustom() }
                } else {
                    commitCustom()
                }
            } else {
                Toast.makeText(this, "Folder not found: $path", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun showShareCurrentLocalFolderSheet() {
        val loc = currentLocalLocation ?: LocalStorageManager.getActiveDestination(applicationContext)
        val dir = LocalStorageManager.resolveRealDirForLocation(this, loc)
        openUnifiedAirDriveSheet(preferCurrentLocalDir = (dir != null && dir.isDirectory))
    }

    private fun updateActivePhoneShare(
        dirPath: String,
        accessMode: String,
        openQrDialog: Boolean = false,
        ttlMinsOverride: Int? = null,
    ) {
        val targetDir = dirPath.trim().ifBlank { resolveDefaultShareDir() }
        val dirFile = File(targetDir)
        if (!dirFile.isDirectory) {
            Toast.makeText(this, "Folder not found: $targetDir", Toast.LENGTH_LONG).show()
            return
        }
        if (needsFullStorageAccessForDir(targetDir)) {
            AlertDialog.Builder(this)
                .setTitle("Storage Permission Needed")
                .setMessage("Grant Full Storage Access so peers can read files inside:\n$targetDir")
                .setPositiveButton("Grant Access") { _, _ -> requestAllFilesPermission() }
                .setNegativeButton("Cancel", null)
                .show()
            return
        }
        if (isStartingShare) return
        selectedShareDir = dirFile.absolutePath
        selectedShareMode = accessMode
        getSharedPreferences("p2pbeam", MODE_PRIVATE).edit()
            .putString("share_dir", selectedShareDir)
            .putString("share_mode", selectedShareMode)
            .apply()
        setShareBusy(true, "Updating Active Share…")
        thread {
            try {
                refreshRuntimeToken()
                val payload = JSONObject()
                    .put("dir", dirFile.absolutePath)
                    .put("accessMode", accessMode)
                    .put("allowPcAirDrive", allowPcAirDrive)
                    .put("lanHosts", getDeviceLanIpv4s())
                if (ttlMinsOverride != null) {
                    payload.put("ttl", ShareSecurityPrefs.autoStopTtlParam(ttlMinsOverride))
                }
                var (code, json) = apiCall("POST", "/api/share/update", payload)
                if (code == 401) {
                    refreshRuntimeToken()
                    val retry = apiCall("POST", "/api/share/update", payload)
                    code = retry.first
                    json = retry.second
                }
                runOnUiThread {
                    if (code == 409) {
                        isStartingShare = false
                        startPhoneShare(dirFile.absolutePath, accessMode, openQrDialog = openQrDialog)
                    } else if (code == 200 && json.optBoolean("ok") && json.optBoolean("active")) {
                        applyShareObject(json.optJSONObject("share"))
                        BeamService.setShareState(
                            applicationContext,
                            true,
                            formatShareShortLabel(activeShareDir),
                            activeShareExpiresAtMs,
                            activeShareTransferCount,
                        )
                        setShareBusy(false)
                        Toast.makeText(
                            this,
                            "Updated folder (same QR — peer can tap Refresh)",
                            Toast.LENGTH_SHORT,
                        ).show()
                        if (openQrDialog) showFullscreenQrDialog()
                    } else {
                        setShareBusy(false)
                        Toast.makeText(
                            this,
                            "Update failed: ${json.optString("error", "HTTP $code")}",
                            Toast.LENGTH_LONG,
                        ).show()
                    }
                }
            } catch (e: Exception) {
                runOnUiThread {
                    setShareBusy(false)
                    Toast.makeText(this, "Update error: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun startPhoneShare(dirPath: String, accessMode: String, openQrDialog: Boolean = false, rotate: Boolean = false) {
        if (isStartingShare) return
        val targetDir = dirPath.trim().ifBlank { resolveDefaultShareDir() }
        val dirFile = File(targetDir)
        if (!dirFile.exists() && targetDir == LocalStorageManager.defaultAllFilesDir().absolutePath) {
            dirFile.mkdirs()
        }
        if (!dirFile.isDirectory) {
            Toast.makeText(this, "Folder not found: $targetDir", Toast.LENGTH_LONG).show()
            return
        }

        if (needsFullStorageAccessForDir(targetDir)) {
            AlertDialog.Builder(this)
                .setTitle("Storage Permission Needed")
                .setMessage("Grant Full Storage Access so peers can read files inside:\n$targetDir")
                .setPositiveButton("Grant Access") { _, _ -> requestAllFilesPermission() }
                .setNegativeButton("Cancel", null)
                .show()
            return
        }

        selectedShareDir = dirFile.absolutePath
        selectedShareMode = accessMode
        getSharedPreferences("p2pbeam", MODE_PRIVATE).edit()
            .putString("share_dir", selectedShareDir)
            .putString("share_mode", selectedShareMode)
            .apply()

        startBeamService()
        setShareBusy(
            true,
            if (isConnectedSession) "Starting Phone Air-Drive…" else "Starting P2P Share…",
        )

        thread {
            try {
                refreshRuntimeToken()
                if (authToken.isNullOrBlank()) {
                    for (i in 0 until 25) {
                        Thread.sleep(400)
                        if (!refreshRuntimeToken().isNullOrBlank()) break
                    }
                }
                val ttlParam = ShareSecurityPrefs.autoStopTtlParam(securityPrefs.autoStopMinutes)
                val payload = JSONObject()
                    .put("dir", dirFile.absolutePath)
                    .put("accessMode", accessMode)
                    .put("hostName", Build.MODEL.ifBlank { "Android" }.take(20))
                    .put("allowPcAirDrive", allowPcAirDrive)
                    .put("lanHosts", getDeviceLanIpv4s())
                    .put("freshCode", securityPrefs.freshCodeEverySession)
                    .put("ttl", ttlParam)
                    .put("rotate", rotate)
                var (code, json) = apiCall("POST", "/api/share/start", payload, readTimeoutMs = 30000)
                if (code == 401) {
                    refreshRuntimeToken()
                    val retry = apiCall("POST", "/api/share/start", payload, readTimeoutMs = 30000)
                    code = retry.first
                    json = retry.second
                }
                runOnUiThread {
                    if (code == 200 && json.optBoolean("ok") && json.optBoolean("active")) {
                        val sh = json.optJSONObject("share")
                        shareQrRevealed = true
                        applyShareObject(sh)
                        BeamService.setShareState(
                            applicationContext,
                            true,
                            formatShareShortLabel(activeShareDir),
                            activeShareExpiresAtMs,
                            activeShareTransferCount,
                        )
                        startShareWatcher()
                        setShareBusy(false)
                        if (openQrDialog) showFullscreenQrDialog()
                    } else {
                        setShareBusy(false)
                        val err = json.optString("error", "HTTP $code")
                        Toast.makeText(this, "Share start failed: $err", Toast.LENGTH_LONG).show()
                    }
                }
            } catch (e: Exception) {
                runOnUiThread {
                    setShareBusy(false)
                    Toast.makeText(this, "Share error: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun applyShareObject(sh: JSONObject?) {
        if (sh == null) {
            isSharingActive = false
            activeSharePairCode = ""
            activeShareQrBitmap = null
            activeShareExpiresAtMs = 0L
            return
        }
        isSharingActive = true
        activeShareDir = sh.optString("shareDir", selectedShareDir)
        activeShareMode = sh.optString("accessMode", selectedShareMode)
        activeShareExpiresAtMs = AuthGuardUi.parseIsoEpochMs(sh.optString("expiresAt", ""))
        val newPair = sh.optString("displayPair", "")
        if (newPair.isNotBlank() && (newPair != activeSharePairCode || activeShareQrBitmap == null)) {
            activeSharePairCode = newPair
            activeShareQrBitmap = renderQrBitmap(sh.optJSONArray("qrRows"), 600)
        }
        activeShareTransferCount = sh.optInt("transferCount", 0)
        val recent = sh.optJSONArray("recentTransfers")
        activeShareLastTransfer = if (recent != null && recent.length() > 0) {
            val last = recent.getJSONObject(recent.length() - 1)
            val act = last.optString("action", "transfer")
            val fn = last.optString("path", "").substringAfterLast('/')
            val sz = TransferManager.fmtBytes(last.optLong("size", 0L))
            if (fn.isNotBlank()) "$act $fn ($sz)" else act
        } else {
            ""
        }
    }

    private fun updateSessionShareButton() {
        val rad = FileViewUi.dp(this, 11).toFloat()
        if (::btnLocalShare.isInitialized) {
            val localRad = FileViewUi.dp(this, 12).toFloat()
            when {
                isStartingShare -> {
                    btnLocalShare.isEnabled = false
                    btnLocalShare.text = "⏳ Starting…"
                    btnLocalShare.setTextColor(Color.parseColor("#FDE68A"))
                    btnLocalShare.background = FileViewUi.ripplePill("#3A260C", localRad)
                    setPulseAnim(btnLocalShare, true)
                }
                isSharingActive -> {
                    setPulseAnim(btnLocalShare, false)
                    btnLocalShare.isEnabled = true
                    btnLocalShare.text = "📡 LIVE"
                    btnLocalShare.setTextColor(Color.parseColor("#86EFAC"))
                    btnLocalShare.background = FileViewUi.ripplePill("#166534", localRad)
                }
                else -> {
                    setPulseAnim(btnLocalShare, false)
                    btnLocalShare.isEnabled = true
                    btnLocalShare.text = "📡 Share"
                    btnLocalShare.setTextColor(Color.parseColor("#042F2E"))
                    btnLocalShare.background = FileViewUi.ripplePill("#10B981", localRad)
                }
            }
        }
        if (!::btnSessionShare.isInitialized) return
        if (!isConnectedSession && !isStartingShare) {
            setPulseAnim(btnSessionShare, false)
            btnSessionShare.visibility = View.GONE
            return
        }
        btnSessionShare.visibility = View.VISIBLE
        when {
            isStartingShare -> {
                btnSessionShare.isEnabled = false
                btnSessionShare.text = "⏳ Starting…"
                btnSessionShare.setTextColor(Color.parseColor("#FDE68A"))
                btnSessionShare.background = FileViewUi.ripplePill("#3A260C", rad)
                setPulseAnim(btnSessionShare, true)
            }
            isSharingActive -> {
                setPulseAnim(btnSessionShare, false)
                btnSessionShare.isEnabled = true
                btnSessionShare.text = "📡 LIVE"
                btnSessionShare.setTextColor(Color.parseColor("#86EFAC"))
                btnSessionShare.background = FileViewUi.ripplePill("#166534", rad)
            }
            else -> {
                setPulseAnim(btnSessionShare, false)
                btnSessionShare.isEnabled = true
                btnSessionShare.text = "📡"
                btnSessionShare.setTextColor(Color.parseColor("#CBD5E1"))
                btnSessionShare.background = FileViewUi.ripplePill("#1E293B", rad)
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun openUnifiedAirDriveSheet(preferCurrentLocalDir: Boolean) {
        val curLocalReal = LocalStorageManager.resolveRealDirForLocation(this, currentLocalLocation)
        val initDir = when {
            preferCurrentLocalDir && curLocalReal != null && curLocalReal.isDirectory -> curLocalReal.absolutePath
            isSharingActive && activeShareDir.isNotBlank() -> activeShareDir
            else -> selectedShareDir.ifBlank { resolveDefaultShareDir() }
        }
        val initMode = if (isSharingActive) activeShareMode else selectedShareMode
        val dlDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS).absolutePath
        val camDir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM), "Camera").absolutePath
        val volumes = LocalStorageManager.listStorageVolumes(this)

        AirDriveSheetUi.show(
            context = this,
            config = AirDriveSheetConfig(
                isSharingActive = isSharingActive,
                isConnectedSession = isConnectedSession,
                connectedHost = connectedHost,
                initialDir = initDir,
                initialMode = initMode,
                initialAutoStopMins = securityPrefs.autoStopMinutes,
                initialAllowPcAirDrive = allowPcAirDrive,
                activeShareDir = activeShareDir,
                activeShareMode = activeShareMode,
                activeShareExpiresAtMs = activeShareExpiresAtMs,
                currentLocalDir = curLocalReal?.absolutePath,
                hasAllFilesPermission = LocalStorageManager.hasAllFilesPermission(this),
                volumes = volumes,
                downloadsDir = dlDir,
                cameraDir = camDir,
                formatDirLabel = { p -> formatShareShortLabel(p) },
                onGrantAllFiles = { requestAllFilesPermission() },
                onPickMoreFolder = { currentDraftDir, onPicked ->
                    showShareFolderPickerSheet(
                        onPickedOverride = { file -> onPicked(file.absolutePath) },
                        initialSelectedPath = currentDraftDir,
                    )
                },
                onStartShare = { dir, mode, ttlMins, allowPc ->
                    val runStart = {
                        requireShareAuth(
                            title = if (isConnectedSession) "Start Phone Air-Drive" else "Start Phone Share",
                            subtitle = "Verify identity to share ${formatShareShortLabel(dir)} ($mode)",
                        ) {
                            securityPrefs = securityPrefs.copy(autoStopMinutes = ttlMins)
                            securityPrefs.save(this)
                            allowPcAirDrive = allowPc
                            getSharedPreferences("p2pbeam", MODE_PRIVATE).edit()
                                .putBoolean("share_allow_pc_airdrive", allowPc)
                                .apply()
                            if (::chkAllowPcAirDrive.isInitialized) {
                                ignorePcAirDriveCheckChange = true
                                chkAllowPcAirDrive.isChecked = allowPc
                                ignorePcAirDriveCheckChange = false
                            }
                            startPhoneShare(dir, mode, openQrDialog = !isConnectedSession)
                        }
                    }
                    if (mode == "full" && isSensitiveShareDir(dir)) {
                        confirmFullModeAndApply(dir, runStart)
                    } else {
                        runStart()
                    }
                },
                onApplyChanges = { dir, mode, ttlMins, allowPc ->
                    val dirChanged = dir.trimEnd('/') != activeShareDir.trimEnd('/')
                    val modeElevated = mode != activeShareMode && mode != "readonly"
                    val pcBroadcastEnabled = allowPc && !allowPcAirDrive
                    val risky = dirChanged || modeElevated || pcBroadcastEnabled

                    val commitApply = {
                        val timerChanged = ttlMins != securityPrefs.autoStopMinutes
                        val folderOrModeChanged = dirChanged || mode != activeShareMode
                        val pcChanged = allowPc != allowPcAirDrive

                        securityPrefs = securityPrefs.copy(autoStopMinutes = ttlMins)
                        securityPrefs.save(this)
                        allowPcAirDrive = allowPc
                        getSharedPreferences("p2pbeam", MODE_PRIVATE).edit()
                            .putBoolean("share_allow_pc_airdrive", allowPc)
                            .apply()
                        if (::chkAllowPcAirDrive.isInitialized) {
                            ignorePcAirDriveCheckChange = true
                            chkAllowPcAirDrive.isChecked = allowPc
                            ignorePcAirDriveCheckChange = false
                        }

                        if (folderOrModeChanged || pcChanged) {
                            if (timerChanged) {
                                activeShareExpiresAtMs = if (ttlMins > 0) System.currentTimeMillis() + ttlMins * 60_000L else 0L
                            }
                            updateActivePhoneShare(
                                dirPath = dir,
                                accessMode = mode,
                                openQrDialog = false,
                                ttlMinsOverride = if (timerChanged) ttlMins else null,
                            )
                        } else if (timerChanged) {
                            setAutoStopMinutes(ttlMins)
                        }
                    }

                    val checkSensitive = {
                        if (mode == "full" && (mode != activeShareMode || dirChanged) && isSensitiveShareDir(dir)) {
                            confirmFullModeAndApply(dir, commitApply)
                        } else {
                            commitApply()
                        }
                    }

                    if (risky) {
                        requireShareAuth(
                            title = "Update Active Share",
                            subtitle = "Verify identity to share ${formatShareShortLabel(dir)} ($mode)",
                        ) { checkSensitive() }
                    } else {
                        checkSensitive()
                    }
                },
                onStopShare = { stopPhoneShare() },
                onShowQr = { revealShareQrAndThen { showFullscreenQrDialog() } },
                onOpenSecurity = { showShareSecuritySheet() },
            ),
        )
    }

    private fun showSessionAirDriveSheet() {
        openUnifiedAirDriveSheet(preferCurrentLocalDir = false)
    }

    private fun stopPhoneShare() {
        stopShareWatcher()
        isSharingActive = false
        shareQrRevealed = false
        activeShareExpiresAtMs = 0L
        activeSharePairCode = ""
        activeShareQrBitmap = null
        activeShareTransferCount = 0
        activeShareLastTransfer = ""
        shareDialog?.dismiss()
        shareDialog = null
        BeamService.setShareState(applicationContext, false, null)
        updateHomeLivePill()
        updateBottomNavUi()
        updateShareCardUi()
        thread {
            try {
                refreshRuntimeToken()
                apiCall("POST", "/api/share/stop", JSONObject())
            } catch (_: Exception) {
            }
        }
    }

    private fun refreshShareStatus(silent: Boolean = true) {
        thread {
            try {
                refreshRuntimeToken()
                val (code, json) = apiCall("GET", "/api/share/status")
                if (code == 200 && json.optBoolean("ok")) {
                    val active = json.optBoolean("active", false)
                    val sh = if (active) json.optJSONObject("share") else null
                    runOnUiThread {
                        val wasActive = isSharingActive
                        val prevExpiry = activeShareExpiresAtMs
                        applyShareObject(sh)
                        if (isSharingActive) {
                            BeamService.setShareState(
                                applicationContext,
                                true,
                                formatShareShortLabel(activeShareDir),
                                activeShareExpiresAtMs,
                                activeShareTransferCount,
                            )
                            if (!wasActive) startShareWatcher()
                        } else if (wasActive) {
                            stopShareWatcher()
                            shareQrRevealed = false
                            activeShareExpiresAtMs = 0L
                            BeamService.setShareState(applicationContext, false, null)
                            val expiredByTimer = prevExpiry > 0L && System.currentTimeMillis() >= (prevExpiry - 5_000L)
                            Toast.makeText(
                                this,
                                if (expiredByTimer) "Phone Share auto-stopped (timer expired)" else "Phone Share stopped",
                                Toast.LENGTH_SHORT,
                            ).show()
                        }
                        updateHomeLivePill()
                        updateBottomNavUi()
                        updateShareCardUi()
                    }
                }
            } catch (_: Exception) {
                if (!silent) {
                    runOnUiThread { Toast.makeText(this, "Unable to refresh share status", Toast.LENGTH_SHORT).show() }
                }
            }
        }
    }

    private fun startShareWatcher() {
        if (shareWatcherActive) return
        shareWatcherActive = true
        uiHandler.removeCallbacks(shareWatchRunnable)
        uiHandler.postDelayed(shareWatchRunnable, 3000L)
    }

    private fun stopShareWatcher() {
        shareWatcherActive = false
        uiHandler.removeCallbacks(shareWatchRunnable)
    }

    private fun showFullscreenQrDialog() {
        if (!isSharingActive || activeShareQrBitmap == null) return
        shareDialog?.dismiss()
        val d = { v: Int -> FileViewUi.dp(this, v) }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(d(20), d(16), d(20), d(12))
        }
        val meta = TextView(this).apply {
            text = "${formatShareShortLabel(activeShareDir)} • ${activeShareMode.uppercase(Locale.US)}"
            textSize = 13f
            gravity = Gravity.CENTER_HORIZONTAL
            setTextColor(Color.parseColor("#93C5FD"))
            setPadding(0, 0, 0, d(12))
        }
        val qrFrame = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                cornerRadius = d(18).toFloat()
                setColor(Color.WHITE)
            }
            setPadding(d(16), d(16), d(16), d(16))
        }
        val bigQr = ImageView(this).apply {
            setImageBitmap(activeShareQrBitmap)
            layoutParams = LinearLayout.LayoutParams(d(270), d(270))
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        qrFrame.addView(bigQr)
        val codeTv = TextView(this).apply {
            text = activeSharePairCode
            textSize = 11.5f
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
            setTextColor(Color.parseColor("#E8EEFC"))
            setPadding(0, d(12), 0, d(4))
        }
        box.addView(meta)
        box.addView(qrFrame)
        box.addView(codeTv)

        shareDialog = AlertDialog.Builder(this)
            .setTitle("Scan to Connect (${Build.MODEL.ifBlank { "Android" }.take(16)})")
            .setView(box)
            .setPositiveButton("Copy Code") { _, _ ->
                if (activeSharePairCode.isNotBlank()) copyToClipboard("Pairing code", activeSharePairCode)
            }
            .setNeutralButton("Stop Share") { _, _ -> stopPhoneShare() }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun openUsbTetheringSettings() {
        val candidates = listOf(
            Intent().setClassName("com.android.settings", "com.android.settings.TetherSettings"),
            Intent(Settings.ACTION_WIRELESS_SETTINGS),
            Intent(Settings.ACTION_SETTINGS),
        )
        for (intent in candidates) {
            try {
                startActivity(intent)
                return
            } catch (_: Exception) {
            }
        }
        Toast.makeText(
            this,
            "Open Settings > Hotspot & Tethering > USB Tethering",
            Toast.LENGTH_LONG,
        ).show()
    }

    private fun openPcAudioSheet(initialUrl: String? = null, autoStart: Boolean = false) {
        PcAudioUi.showPcAudioSheet(
            activity = this,
            connectedHost = connectedHost,
            isConnected = isConnectedSession,
            fileShareUrl = fileShareUrl,
            initialUrl = initialUrl,
            autoStart = autoStart,
            onAutoConnectP2p = { hostName, channelName ->
                val peers = loadSavedPeers()
                val peer = peers.firstOrNull { it.hostName.equals(hostName, ignoreCase = true) }
                    ?: if (peers.size == 1) peers.first() else null
                if (peer == null) {
                    false
                } else {
                    pendingPcAudioChannel = peer.hostName to channelName
                    Toast.makeText(
                        this,
                        "Connecting to ${peer.hostName} for '$channelName'...",
                        Toast.LENGTH_SHORT,
                    ).show()
                    connectTunnel(peer.pairInput, peer.hostName, peer.targetsSummary)
                    true
                }
            },
            onOpenUsbTethering = { openUsbTetheringSettings() },
        ) {
            ensureCameraAndScan()
        }
    }

    private fun previewPairing(raw: String) {
        if (PcAudioReceiver.parseStreamUrl(raw) != null) {
            openPcAudioSheet(initialUrl = raw, autoStart = true)
            return
        }
        statusText.text = "Reading pairing details..."
        thread {
            try {
                refreshRuntimeToken()
                if (authToken.isNullOrBlank()) {
                    for (i in 0 until 15) {
                        Thread.sleep(300)
                        if (!refreshRuntimeToken().isNullOrBlank()) break
                    }
                }
                if (authToken.isNullOrBlank()) {
                    runOnUiThread {
                        val err = NodeRuntimeBridge.getLastError(this@MainActivity)
                        val msg = if (err != null) "Runtime error: $err" else "Runtime is still starting, please try again."
                        statusText.text = msg
                        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                    }
                    return@thread
                }

                var (code, json) = apiCall("POST", "/api/preview", JSONObject().put("input", raw))
                if (code == 401) {
                    refreshRuntimeToken()
                    val retry = apiCall("POST", "/api/preview", JSONObject().put("input", raw))
                    code = retry.first
                    json = retry.second
                }
                runOnUiThread {
                    if (code == 200 && json.optBoolean("ok")) {
                        val host = json.optString("hostName", "Server")
                        val targets = json.optJSONArray("targets")
                        val names = mutableListOf<String>()
                        if (targets != null) {
                            for (i in 0 until targets.length()) {
                                val t = targets.getJSONObject(i)
                                names.add("${t.getString("name")}:${t.getInt("localPort")}")
                            }
                        }
                        val summary = names.joinToString(" • ")
                        statusText.text = "Confirm connection to $host"
                        val pd = { v: Int -> FileViewUi.dp(this, v) }
                        val dlgBox = LinearLayout(this).apply {
                            orientation = LinearLayout.VERTICAL
                            setPadding(pd(22), pd(12), pd(22), pd(4))
                        }
                        dlgBox.addView(TextView(this).apply {
                            text = "Targets:\n" + names.joinToString("\n") { "  • $it" }
                            textSize = 14f
                            setTextColor(Color.parseColor("#E8EEFC"))
                            setPadding(0, 0, 0, pd(12))
                        })
                        val cbSave = CheckBox(this).apply {
                            text = "Save to My Devices (permanent PC / NAS)"
                            isChecked = !raw.trim().startsWith("B2.")
                            setTextColor(Color.parseColor("#CBD5E1"))
                        }
                        dlgBox.addView(cbSave)
                        AlertDialog.Builder(this)
                            .setTitle("Connect to $host?")
                            .setView(dlgBox)
                            .setPositiveButton("Connect") { _, _ ->
                                if (cbSave.isChecked) savePeer(host, raw, summary)
                                connectTunnel(raw, host, summary)
                            }
                            .setNegativeButton("Cancel") { _, _ -> statusText.text = "Ready to scan QR code." }
                            .show()
                    } else {
                        val msg = "Preview error: ${json.optString("error", "HTTP $code")}"
                        statusText.text = msg
                        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                    }
                }
            } catch (e: Exception) {
                runOnUiThread {
                    val msg = "Preview failed: ${e.message}"
                    statusText.text = msg
                    Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun connectTunnel(raw: String, host: String, targetsSummary: String) {
        if (raw.isBlank()) return
        connectedPairInput = raw
        currentAuthError = null
        startBeamService()
        statusText.text = "Connecting to $host..."
        thread {
            try {
                refreshRuntimeToken()
                if (authToken.isNullOrBlank()) {
                    for (i in 0 until 15) {
                        Thread.sleep(300)
                        if (!refreshRuntimeToken().isNullOrBlank()) break
                    }
                }
                var (code, json) = apiCall("POST", "/api/connect", JSONObject().put("input", raw))
                if (code == 401) {
                    refreshRuntimeToken()
                    val retry = apiCall("POST", "/api/connect", JSONObject().put("input", raw))
                    code = retry.first
                    json = retry.second
                }
                runOnUiThread {
                    if (code == 200 && json.optBoolean("ok")) {
                        statusText.text = "Connected"
                        showSessionPage(host, targetsSummary)
                    } else {
                        val err = json.optString("error", "HTTP $code")
                        statusText.text = "Connect failed: $err"
                        Toast.makeText(this, "Connect failed: $err", Toast.LENGTH_LONG).show()
                    }
                }
            } catch (e: Exception) {
                runOnUiThread {
                    statusText.text = "Connect error: ${e.message}"
                    Toast.makeText(this, "Connect error: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun formatLogTime(iso: String): String {
        return try {
            val parser = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }
            val d = parser.parse(iso.take(19))
            if (d != null) {
                SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(d)
            } else iso.take(19).replace("T", " ")
        } catch (_: Exception) {
            iso.take(19).replace("T", " ")
        }
    }

    private fun fetchNodeClientLogs(): JSONObject? {
        return try {
            refreshRuntimeToken()
            var (code, json) = apiCall("GET", "/api/logs")
            if (code == 401) {
                refreshRuntimeToken()
                val retry = apiCall("GET", "/api/logs")
                code = retry.first
                json = retry.second
            }
            if (code in 200..299) json else null
        } catch (_: Exception) {
            null
        }
    }

    private fun buildCurrentDebugReportAsync(onReady: (String) -> Unit) {
        val dest = LocalStorageManager.getActiveDestination(applicationContext)
        val summary = buildString {
            appendLine("Session   : connected=$isConnectedSession host=$connectedHost lanDirect=$isLanDirectSession access=$currentAccessMode")
            appendLine("Share     : active=$isSharingActive")
            append("Download  : ${dest.displayPath} (${LocalStorageManager.getBackendBadge(dest.backend)})")
        }
        Toast.makeText(this, "Collecting debug logs...", Toast.LENGTH_SHORT).show()
        thread {
            val nodeLogs = fetchNodeClientLogs()
            val report = DebugLogManager.buildDebugReport(applicationContext, nodeLogs, summary)
            runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    onReady(report)
                }
            }
        }
    }

    private fun showDebugLoggingSheet() {
        val enabled = DebugLogManager.isEnabled(applicationContext)
        val sizeStr = FilePreviewUi.formatBytes(DebugLogManager.getTotalLogBytes(applicationContext))
        val crashNote = if (DebugLogManager.hasCrashLog(applicationContext)) " · Crash log captured!" else ""
        FileViewUi.showActionBottomSheet(
            context = this,
            icon = "🐞",
            title = "Debug Logging",
            subtitle = "Status: ${if (enabled) "ON" else "OFF"} · $sizeStr$crashNote",
            actions = listOf(
                SheetAction(
                    icon = if (enabled) "✅" else "⚪",
                    title = if (enabled) "Debug Mode: ON (Tap to turn OFF)" else "Debug Mode: OFF (Tap to turn ON)",
                    subtitle = if (enabled) {
                        "Recording network, transfer, player & lifecycle logs"
                    } else {
                        "Turn ON to record detailed events for troubleshooting"
                    },
                    isSelected = enabled,
                    onClick = {
                        val next = !enabled
                        DebugLogManager.setEnabled(applicationContext, next)
                        Toast.makeText(
                            this,
                            if (next) "Debug Logging enabled" else "Debug Logging disabled",
                            Toast.LENGTH_SHORT,
                        ).show()
                        showDebugLoggingSheet()
                    },
                ),
                SheetAction(
                    icon = "📤",
                    title = "Share Debug Log (.log)",
                    subtitle = "Export sanitized log bundle via Share Sheet",
                    accentHex = "#0C2340",
                    strokeHex = "#2563EB",
                    onClick = {
                        buildCurrentDebugReportAsync { report ->
                            DebugLogManager.shareDebugReport(this, report) { suppressNextAppLock = true }
                        }
                    },
                ),
                SheetAction(
                    icon = "👁️",
                    title = "View Debug Log",
                    subtitle = "Inspect full report, crash trace & Node logs",
                    onClick = {
                        buildCurrentDebugReportAsync { report ->
                            DebugLogManager.showDebugLogViewerDialog(this, report) { suppressNextAppLock = true }
                        }
                    },
                ),
                SheetAction(
                    icon = "💾",
                    title = "Save .log to Download Folder",
                    subtitle = "Write p2pbeam-debug-*.log for PC / Explorer access",
                    onClick = {
                        buildCurrentDebugReportAsync { report ->
                            thread {
                                val res = DebugLogManager.exportDebugReportToDownloads(this, report)
                                runOnUiThread {
                                    if (!isFinishing && !isDestroyed) {
                                        res.onSuccess { label ->
                                            Toast.makeText(this, "Saved: $label", Toast.LENGTH_LONG).show()
                                        }.onFailure { err ->
                                            Toast.makeText(this, "Save failed: ${err.message}", Toast.LENGTH_LONG).show()
                                        }
                                    }
                                }
                            }
                        }
                    },
                ),
                SheetAction(
                    icon = "🗑️",
                    title = "Clear All Logs",
                    subtitle = "Delete stored debug, crash & diagnostic logs ($sizeStr)",
                    accentHex = "#2A1215",
                    strokeHex = "#7F1D1D",
                    titleColorHex = "#FCA5A5",
                    onClick = {
                        val freed = DebugLogManager.clearLogs(applicationContext)
                        Toast.makeText(
                            this,
                            "Cleared ${FilePreviewUi.formatBytes(freed)} of logs",
                            Toast.LENGTH_SHORT,
                        ).show()
                    },
                ),
            ),
        )
    }

    private fun showTransferLogs() {
        sessionStatusText.text = "Loading logs..."
        thread {
            val transferPart = try {
                var body = ""
                var lastErr: Exception? = null
                for (attempt in 0 until 2) {
                    try {
                        val conn = (URL("$fileShareUrl/api/logs").openConnection() as HttpURLConnection).apply {
                            connectTimeout = 5000
                            readTimeout = 10000
                            setRequestProperty("Connection", "close")
                        }
                        body = conn.inputStream.bufferedReader().readText()
                        lastErr = null
                        break
                    } catch (e: Exception) {
                        lastErr = e
                        Thread.sleep(250)
                    }
                }
                if (lastErr != null) throw lastErr
                val arr = JSONObject(body).optJSONArray("logs")
                if (arr == null || arr.length() == 0) {
                    "No file transfers recorded yet."
                } else {
                    val lines = mutableListOf<String>()
                    for (i in arr.length() - 1 downTo 0) {
                        val o = arr.getJSONObject(i)
                        val act = o.optString("action", "transfer").uppercase()
                        val icon = when (act) {
                            "UPLOAD" -> "↑"
                            "MKDIR" -> "+"
                            "RENAME" -> "✎"
                            "DELETE" -> "✕"
                            else -> "↓"
                        }
                        val p = o.optString("path", "")
                        val sz = TransferManager.fmtBytes(o.optLong("size", 0L))
                        val tm = formatLogTime(o.optString("time", ""))
                        lines.add("$icon [$act] $p ($sz)\n   $tm")
                    }
                    lines.joinToString("\n\n")
                }
            } catch (e: Exception) {
                TransferManager.appendClientLog(applicationContext, "Failed to load transfer logs: ${e.message}")
                "Transfer logs unavailable: ${e.message}"
            }
            val diag = TransferManager.readClientLogTail(applicationContext, 25)
            val fullText = if (diag.isBlank()) {
                transferPart
            } else {
                "$transferPart\n\n--- Client Diagnostic Logs ---\n$diag"
            }
            runOnUiThread {
                sessionStatusText.text = "Ready"
                val d = { v: Int -> FileViewUi.dp(this, v) }
                val root = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(d(18), d(18), d(18), d(16))
                }
                var dlg: Dialog? = null
                val header = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                header.addView(
                    TextView(this).apply {
                        text = "Transfer & Diagnostic Logs"
                        textSize = 17f
                        setTypeface(null, Typeface.BOLD)
                        setTextColor(Color.parseColor("#F8FAFC"))
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    },
                )
                header.addView(
                    FileViewUi.pillButton(
                        context = this,
                        text = "✕",
                        bgHex = "#1E293B",
                        textColorHex = "#94A3B8",
                        textSizeSp = 13f,
                        padHDp = 10,
                        padVDp = 5,
                        radiusDp = 999,
                        bold = true,
                    ) { dlg?.dismiss() },
                )
                root.addView(header)

                val codeBox = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    background = GradientDrawable().apply {
                        cornerRadius = d(12).toFloat()
                        setColor(Color.parseColor("#090E1A"))
                        setStroke(d(1), Color.parseColor("#1E293B"))
                    }
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { topMargin = d(12) }
                }
                val maxScrollPx = (resources.displayMetrics.heightPixels * 0.54f).toInt().coerceAtLeast(d(220))
                val scroll = FileViewUi.boundedScrollView(this, maxScrollPx).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    )
                }
                val logTv = TextView(this).apply {
                    text = fullText
                    textSize = 11.5f
                    typeface = Typeface.MONOSPACE
                    setTextColor(Color.parseColor("#CBD5E1"))
                    setTextIsSelectable(true)
                    setPadding(d(12), d(12), d(12), d(12))
                }
                scroll.addView(logTv)
                codeBox.addView(scroll)
                root.addView(codeBox)

                val btnRow = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.END
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { topMargin = d(14) }
                }
                btnRow.addView(
                    FileViewUi.pillButton(
                        context = this,
                        text = "📋 Copy",
                        bgHex = "#1E293B",
                        textColorHex = "#CBD5E1",
                        textSizeSp = 12.5f,
                        padHDp = 12,
                        padVDp = 9,
                        radiusDp = 10,
                        bold = true,
                    ) {
                        val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
                        cm.setPrimaryClip(android.content.ClipData.newPlainText("p2pbeam logs", fullText))
                        Toast.makeText(this, "Logs copied", Toast.LENGTH_SHORT).show()
                    }.apply {
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                        ).apply { marginEnd = d(8) }
                    },
                )
                btnRow.addView(
                    FileViewUi.pillButton(
                        context = this,
                        text = "📤 Share .log",
                        bgHex = "#2563EB",
                        textColorHex = "#FFFFFF",
                        textSizeSp = 12.5f,
                        padHDp = 14,
                        padVDp = 9,
                        radiusDp = 10,
                        bold = true,
                    ) {
                        dlg?.dismiss()
                        buildCurrentDebugReportAsync { report ->
                            DebugLogManager.shareDebugReport(this, report) { suppressNextAppLock = true }
                        }
                    }.apply {
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                        ).apply { marginEnd = d(8) }
                    },
                )
                btnRow.addView(
                    FileViewUi.pillButton(
                        context = this,
                        text = "Close",
                        bgHex = "#1E293B",
                        textColorHex = "#CBD5E1",
                        textSizeSp = 12.5f,
                        padHDp = 14,
                        padVDp = 9,
                        radiusDp = 10,
                        bold = true,
                    ) { dlg?.dismiss() },
                )
                root.addView(btnRow)

                dlg = FileViewUi.createDarkCardDialog(this, root)
                dlg.show()
            }
        }
    }

    private fun localEntryKey(entry: LocalEntry): String {
        return entry.filePath?.takeIf { it.isNotBlank() }
            ?: entry.contentUri?.toString()?.takeIf { it.isNotBlank() }
            ?: "${entry.name}:${entry.size}:${entry.mtimeMs}"
    }

    private fun toggleMultiSelectMode() {
        if (isMultiSelectMode) {
            exitMultiSelectMode()
        } else {
            isMultiSelectMode = true
            selectedRemoteNames.clear()
            selectedLocalKeys.clear()
            applyTabVisibility()
            refreshCurrentFileListView()
        }
    }

    private fun exitMultiSelectMode() {
        isMultiSelectMode = false
        selectedRemoteNames.clear()
        selectedLocalKeys.clear()
        applyTabVisibility()
        refreshCurrentFileListView()
    }

    private fun enterMultiSelectWithRemote(name: String) {
        if (!isMultiSelectMode) {
            isMultiSelectMode = true
            selectedRemoteNames.clear()
            selectedLocalKeys.clear()
        }
        if (!selectedRemoteNames.add(name)) {
            selectedRemoteNames.remove(name)
        }
        applyTabVisibility()
        refreshCurrentFileListView()
    }

    private fun toggleRemoteSelection(name: String) {
        if (!isMultiSelectMode) isMultiSelectMode = true
        if (!selectedRemoteNames.add(name)) {
            selectedRemoteNames.remove(name)
        }
        syncMultiSelectBar()
        refreshCurrentFileListView()
    }

    private fun enterMultiSelectWithLocal(key: String) {
        if (!isMultiSelectMode) {
            isMultiSelectMode = true
            selectedRemoteNames.clear()
            selectedLocalKeys.clear()
        }
        if (!selectedLocalKeys.add(key)) {
            selectedLocalKeys.remove(key)
        }
        applyTabVisibility()
        refreshCurrentFileListView()
    }

    private fun toggleLocalSelection(key: String) {
        if (!isMultiSelectMode) isMultiSelectMode = true
        if (!selectedLocalKeys.add(key)) {
            selectedLocalKeys.remove(key)
        }
        syncMultiSelectBar()
        refreshCurrentFileListView()
    }

    private fun refreshCurrentFileListView() {
        if (sessionPage.visibility != View.VISIBLE) return
        if (activeTab == FileTab.REMOTE) {
            renderRemoteEntries()
        } else {
            renderLocalEntries()
        }
    }

    private fun selectAllVisibleInCurrentTab() {
        if (activeTab == FileTab.REMOTE) {
            val allNames = currentEntries.map { it.name }
            if (allNames.isNotEmpty() && selectedRemoteNames.containsAll(allNames)) {
                selectedRemoteNames.clear()
            } else {
                selectedRemoteNames.clear()
                selectedRemoteNames.addAll(allNames)
            }
            renderRemoteEntries()
        } else {
            val allKeys = currentLocalEntries.map { localEntryKey(it) }
            if (allKeys.isNotEmpty() && selectedLocalKeys.containsAll(allKeys)) {
                selectedLocalKeys.clear()
            } else {
                selectedLocalKeys.clear()
                selectedLocalKeys.addAll(allKeys)
            }
            renderLocalEntries()
        }
    }

    private fun syncMultiSelectBar() {
        if (!::multiSelectBar.isInitialized || !::btnSelectMode.isInitialized) return
        val rad = FileViewUi.dp(this, 10).toFloat()
        btnSelectMode.background = FileViewUi.ripplePill(
            if (isMultiSelectMode) "#2563EB" else "#1E293B",
            rad,
        )
        btnSelectMode.setTextColor(
            if (isMultiSelectMode) Color.WHITE else Color.parseColor("#E8EEFC"),
        )
        if (!isMultiSelectMode) {
            multiSelectBar.visibility = View.GONE
            return
        }
        multiSelectBar.visibility = View.VISIBLE
        val pillRad = FileViewUi.dp(this, 9).toFloat()
        if (activeTab == FileTab.REMOTE) {
            val count = selectedRemoteNames.size
            multiSelectCountTv.text = "$count sel"
            btnMultiPrimaryAction.text = "Download"
            val canDl = count > 0
            btnMultiPrimaryAction.alpha = if (canDl) 1f else 0.45f
            btnMultiPrimaryAction.isEnabled = canDl
            val canDel = count > 0 && currentAccessMode == "full"
            btnMultiDeleteAction.visibility = if (currentAccessMode == "full") View.VISIBLE else View.GONE
            btnMultiDeleteAction.alpha = if (canDel) 1f else 0.45f
            btnMultiDeleteAction.isEnabled = canDel
            btnMultiMoveAction.visibility = if (currentAccessMode == "full") View.VISIBLE else View.GONE
            btnMultiMoveAction.alpha = if (canDel) 1f else 0.45f
            btnMultiMoveAction.isEnabled = canDel
            btnMultiCopyAction.visibility = if (currentAccessMode == "full") View.VISIBLE else View.GONE
            btnMultiCopyAction.alpha = if (canDel) 1f else 0.45f
            btnMultiCopyAction.isEnabled = canDel
            btnMultiZipAction.visibility = View.GONE
            btnMultiPrimaryAction.background = FileViewUi.ripplePill("#16A34A", pillRad)
        } else {
            val count = selectedLocalKeys.size
            multiSelectCountTv.text = "$count sel"
            btnMultiPrimaryAction.text = "Upload"
            val canUp = count > 0 && isConnectedSession && currentAccessMode != "readonly"
            btnMultiPrimaryAction.alpha = if (canUp) 1f else 0.45f
            btnMultiPrimaryAction.isEnabled = canUp
            btnMultiPrimaryAction.background = FileViewUi.ripplePill("#0EA5E9", pillRad)
            val canDelLocal = count > 0
            btnMultiDeleteAction.visibility = View.VISIBLE
            btnMultiDeleteAction.alpha = if (canDelLocal) 1f else 0.45f
            btnMultiDeleteAction.isEnabled = canDelLocal
            btnMultiMoveAction.visibility = View.VISIBLE
            btnMultiMoveAction.alpha = if (canDelLocal) 1f else 0.45f
            btnMultiMoveAction.isEnabled = canDelLocal
            btnMultiCopyAction.visibility = View.VISIBLE
            btnMultiCopyAction.alpha = if (canDelLocal) 1f else 0.45f
            btnMultiCopyAction.isEnabled = canDelLocal
            btnMultiZipAction.visibility = View.VISIBLE
            btnMultiZipAction.alpha = if (canDelLocal) 1f else 0.45f
            btnMultiZipAction.isEnabled = canDelLocal
        }
    }

    private fun syncClipboardBar() {
        if (!::clipboardBar.isInitialized) return
        if (activeTab == FileTab.LOCAL) {
            val clip = localClipboard
            if (clip == null || clip.entries.isEmpty()) {
                clipboardBar.visibility = View.GONE
                return
            }
            val opLabel = if (clip.op == FileClipboardOp.MOVE) "✂️ Move" else "📋 Copy"
            clipboardTextTv.text = "$opLabel ${clip.entries.size} item(s)"
            btnClipboardPaste.visibility = View.VISIBLE
            clipboardBar.visibility = View.VISIBLE
        } else {
            val clip = remoteClipboard
            if (clip == null || clip.relPaths.isEmpty() || currentAccessMode != "full") {
                clipboardBar.visibility = View.GONE
                return
            }
            val opLabel = if (clip.op == FileClipboardOp.MOVE) "✂️ Move" else "📋 Copy"
            clipboardTextTv.text = "$opLabel ${clip.relPaths.size} item(s)"
            btnClipboardPaste.visibility = View.VISIBLE
            clipboardBar.visibility = View.VISIBLE
        }
    }

    private fun runMultiClipboardAction(op: FileClipboardOp) {
        if (activeTab == FileTab.LOCAL) {
            val loc = currentLocalLocation ?: return
            val chosen = currentLocalEntries.filter { selectedLocalKeys.contains(localEntryKey(it)) }
            if (chosen.isEmpty()) {
                Toast.makeText(this, "Select at least one item", Toast.LENGTH_SHORT).show()
                return
            }
            localClipboard = LocalClipboard(op, chosen, loc)
            exitMultiSelectMode()
            syncClipboardBar()
            Toast.makeText(this, "Navigate to destination folder and tap Paste Here", Toast.LENGTH_SHORT).show()
        } else {
            if (currentAccessMode != "full") {
                Toast.makeText(this, "Full access mode required", Toast.LENGTH_SHORT).show()
                return
            }
            val chosen = currentEntries.filter { selectedRemoteNames.contains(it.name) }
            if (chosen.isEmpty()) {
                Toast.makeText(this, "Select at least one item", Toast.LENGTH_SHORT).show()
                return
            }
            val rels = chosen.map { joinRel(currentRemotePath, it.name) }
            remoteClipboard = RemoteClipboard(op, rels, currentRemotePath)
            exitMultiSelectMode()
            syncClipboardBar()
            Toast.makeText(this, "Navigate to destination folder and tap Paste Here", Toast.LENGTH_SHORT).show()
        }
    }

    private fun pasteClipboardHere() {
        if (activeTab == FileTab.LOCAL) {
            val clip = localClipboard ?: return
            val dest = currentLocalLocation ?: return
            btnClipboardPaste.isEnabled = false
            Toast.makeText(
                this,
                if (clip.op == FileClipboardOp.MOVE) "Moving ${clip.entries.size} item(s)..." else "Copying ${clip.entries.size} item(s)...",
                Toast.LENGTH_SHORT,
            ).show()
            thread {
                val res = LocalStorageManager.copyOrMoveEntries(
                    applicationContext,
                    clip.entries,
                    dest,
                    isMove = (clip.op == FileClipboardOp.MOVE),
                )
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    btnClipboardPaste.isEnabled = true
                    if (res.succeeded > 0 || clip.op == FileClipboardOp.MOVE) {
                        localClipboard = null
                    }
                    syncClipboardBar()
                    val msg = buildString {
                        append(if (clip.op == FileClipboardOp.MOVE) "Moved" else "Copied")
                        append(" ${res.succeeded}")
                        if (res.skipped > 0) append(", skipped ${res.skipped}")
                        if (res.failed > 0) append(", failed ${res.failed}")
                        if (!res.lastError.isNullOrBlank()) append(" (${res.lastError})")
                    }
                    Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                    loadLocalList()
                }
            }
        } else {
            val clip = remoteClipboard ?: return
            if (currentAccessMode != "full") {
                Toast.makeText(this, "Remote peer is not in Full Access mode", Toast.LENGTH_SHORT).show()
                return
            }
            btnClipboardPaste.isEnabled = false
            val endpoint = if (clip.op == FileClipboardOp.MOVE) "/api/move" else "/api/copy"
            val toDir = currentRemotePath
            thread {
                try {
                    val payload = JSONObject().apply {
                        put("items", org.json.JSONArray(clip.relPaths))
                        put("toDir", toDir)
                        put("conflict", "rename")
                    }
                    val conn = (java.net.URL("$fileShareUrl$endpoint").openConnection() as java.net.HttpURLConnection).apply {
                        requestMethod = "POST"
                        doOutput = true
                        connectTimeout = 10000
                        readTimeout = 30000
                        setRequestProperty("Content-Type", "application/json")
                    }
                    conn.outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }
                    val code = conn.responseCode
                    val bodyStr = runCatching {
                        (if (code in 200..299) conn.inputStream else conn.errorStream)
                            ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                    }.getOrDefault("")
                    val json = runCatching { JSONObject(bodyStr) }.getOrNull()
                    val doneArr = json?.optJSONArray(if (clip.op == FileClipboardOp.MOVE) "moved" else "copied")
                    val skippedArr = json?.optJSONArray("skipped")
                    val errArr = json?.optJSONArray("errors")
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        btnClipboardPaste.isEnabled = true
                        if (code in 200..299 && json?.optBoolean("ok", false) == true) {
                            remoteClipboard = null
                            syncClipboardBar()
                            val okCount = doneArr?.length() ?: 0
                            val skipCount = skippedArr?.length() ?: 0
                            val errCount = errArr?.length() ?: 0
                            val msg = buildString {
                                append(if (clip.op == FileClipboardOp.MOVE) "Moved" else "Copied")
                                append(" $okCount")
                                if (skipCount > 0) append(", skipped $skipCount")
                                if (errCount > 0) append(", errors $errCount")
                            }
                            Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                            loadRemoteList(currentRemotePath)
                        } else {
                            val err = json?.optString("error")?.ifBlank { null } ?: "HTTP $code"
                            Toast.makeText(this, "Paste failed: $err", Toast.LENGTH_LONG).show()
                        }
                    }
                } catch (e: Exception) {
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        btnClipboardPaste.isEnabled = true
                        Toast.makeText(this, "Paste failed: ${e.message}", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }

    private fun runLocalExtractZip(entry: LocalEntry, createSubfolder: Boolean) {
        val loc = currentLocalLocation ?: return
        Toast.makeText(this, "Extracting ${entry.name}...", Toast.LENGTH_SHORT).show()
        thread {
            val res = LocalStorageManager.extractZip(applicationContext, entry, loc, createSubfolder)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                res.onSuccess { count ->
                    Toast.makeText(this, "Extracted $count file(s) from ${entry.name}", Toast.LENGTH_LONG).show()
                    loadLocalList()
                }.onFailure { err ->
                    Toast.makeText(this, "Extract failed: ${err.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun showMultiCompressZipDialog() {
        val loc = currentLocalLocation ?: return
        val chosen = currentLocalEntries.filter { selectedLocalKeys.contains(localEntryKey(it)) }
        if (chosen.isEmpty()) {
            Toast.makeText(this, "Select at least one item", Toast.LENGTH_SHORT).show()
            return
        }
        val dateStamp = java.text.SimpleDateFormat("yyyyMMdd", java.util.Locale.US).format(java.util.Date())
        val input = EditText(this).apply {
            setText("archive-$dateStamp.zip")
            selectAll()
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#64748B"))
        }
        android.app.AlertDialog.Builder(this)
            .setTitle("Compress ${chosen.size} item(s) to .zip")
            .setView(input)
            .setPositiveButton("Compress") { _, _ ->
                val name = input.text.toString().trim().ifEmpty { "archive-$dateStamp.zip" }
                Toast.makeText(this, "Compressing to $name...", Toast.LENGTH_SHORT).show()
                thread {
                    val res = LocalStorageManager.compressToZip(applicationContext, chosen, loc, name)
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        res.onSuccess { finalName ->
                            Toast.makeText(this, "Created $finalName", Toast.LENGTH_LONG).show()
                            exitMultiSelectMode()
                            loadLocalList()
                        }.onFailure { err ->
                            Toast.makeText(this, "Compress failed: ${err.message}", Toast.LENGTH_LONG).show()
                        }
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showLocalDetailsDialog(entry: LocalEntry, loc: LocalLocation) {
        val fullPath = entry.filePath ?: entry.contentUri?.toString() ?: "${loc.displayPath}/${entry.name}"
        val d = formatEpochDate(entry.mtimeMs).ifEmpty { "-" }
        val infoTv = TextView(this).apply {
            setTextColor(Color.parseColor("#E2E8F0"))
            textSize = 13f
            setPadding(FileViewUi.dp(context, 18), FileViewUi.dp(context, 12), FileViewUi.dp(context, 18), FileViewUi.dp(context, 8))
            setTextIsSelectable(true)
            text = buildString {
                appendLine("Name: ${entry.name}")
                appendLine("Type: ${if (entry.isDir) "Folder" else entry.mimeType.ifBlank { "File" }}")
                if (!entry.isDir) appendLine("Size: ${TransferManager.fmtBytes(entry.size)} (${entry.size} bytes)")
                appendLine("Modified: $d")
                appendLine("Path: $fullPath")
            }.trimEnd()
        }
        val builder = android.app.AlertDialog.Builder(this)
            .setTitle("Details")
            .setView(infoTv)
            .setNegativeButton("Close", null)
            .setNeutralButton("Copy Path") { _, _ ->
                val cm = getSystemService(android.content.ClipboardManager::class.java)
                cm?.setPrimaryClip(android.content.ClipData.newPlainText("path", fullPath))
                Toast.makeText(this, "Path copied", Toast.LENGTH_SHORT).show()
            }
        if (!entry.isDir) {
            builder.setPositiveButton("Calculate SHA-256") { _, _ ->
                Toast.makeText(this, "Calculating SHA-256...", Toast.LENGTH_SHORT).show()
                thread {
                    val res = LocalStorageManager.computeSha256(applicationContext, entry)
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        res.onSuccess { sha ->
                            android.app.AlertDialog.Builder(this)
                                .setTitle("SHA-256: ${entry.name}")
                                .setMessage(sha)
                                .setPositiveButton("Copy Hash") { _, _ ->
                                    val cm = getSystemService(android.content.ClipboardManager::class.java)
                                    cm?.setPrimaryClip(android.content.ClipData.newPlainText("sha256", sha))
                                    Toast.makeText(this, "SHA-256 copied", Toast.LENGTH_SHORT).show()
                                }
                                .setNegativeButton("Close", null)
                                .show()
                        }.onFailure { err ->
                            Toast.makeText(this, "SHA-256 failed: ${err.message}", Toast.LENGTH_LONG).show()
                        }
                    }
                }
            }
        }
        builder.show()
    }

    private fun showRemoteDetailsDialog(entry: RemoteEntry, rel: String) {
        val d = formatEpochDate(entry.mtimeMs).ifEmpty { "-" }
        val remotePath = "/$rel"
        val text = buildString {
            appendLine("Name: ${entry.name}")
            appendLine("Type: ${if (entry.type == "dir") "Remote Folder" else "Remote File"}")
            if (entry.type != "dir") appendLine("Size: ${TransferManager.fmtBytes(entry.size)} (${entry.size} bytes)")
            appendLine("Modified: $d")
            appendLine("Path: $remotePath")
        }.trimEnd()
        android.app.AlertDialog.Builder(this)
            .setTitle("Remote Details")
            .setMessage(text)
            .setPositiveButton("Copy Path") { _, _ ->
                val cm = getSystemService(android.content.ClipboardManager::class.java)
                cm?.setPrimaryClip(android.content.ClipData.newPlainText("remote-path", remotePath))
                Toast.makeText(this, "Path copied", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun runMultiPrimaryAction() {
        if (activeTab == FileTab.REMOTE) {
            val chosen = currentEntries.filter { selectedRemoteNames.contains(it.name) }
            if (chosen.isEmpty()) {
                Toast.makeText(this, "Select at least one item", Toast.LENGTH_SHORT).show()
                return
            }
            for (entry in chosen) {
                val rel = joinRel(currentRemotePath, entry.name)
                if (entry.type == "dir") {
                    queueRemoteFolderDownload(rel, entry.name)
                } else {
                    queueDownload("$fileShareUrl/api/download?path=" + Uri.encode(rel))
                }
            }
            exitMultiSelectMode()
        } else {
            if (!isConnectedSession) {
                Toast.makeText(this, "Connect to a peer first", Toast.LENGTH_SHORT).show()
                return
            }
            if (currentAccessMode == "readonly") {
                Toast.makeText(this, "Remote peer is Read-Only", Toast.LENGTH_SHORT).show()
                return
            }
            val chosenFiles = currentLocalEntries.filter { !it.isDir && selectedLocalKeys.contains(localEntryKey(it)) }
            if (chosenFiles.isEmpty()) {
                Toast.makeText(this, "Select one or more local files to upload", Toast.LENGTH_SHORT).show()
                return
            }
            var queuedCount = 0
            val safUris = ArrayList<Uri>()
            for (entry in chosenFiles) {
                if (entry.backend == LocalBackend.ALL_FILES && !entry.filePath.isNullOrBlank()) {
                    TransferManager.enqueueLocalFileUpload(
                        applicationContext,
                        File(entry.filePath),
                        fileShareUrl,
                        currentRemotePath,
                    )
                    queuedCount += 1
                } else if (entry.contentUri != null) {
                    safUris.add(entry.contentUri)
                }
            }
            if (safUris.isNotEmpty()) {
                queuedCount += TransferManager.enqueueUploads(
                    applicationContext,
                    safUris,
                    fileShareUrl,
                    currentRemotePath,
                ).size
            }
            val destLabel = if (currentRemotePath.isEmpty()) "/" else "/$currentRemotePath"
            Toast.makeText(this, "Queued $queuedCount upload(s) -> $destLabel", Toast.LENGTH_SHORT).show()
            exitMultiSelectMode()
        }
    }

    private fun runMultiDeleteAction() {
        if (activeTab == FileTab.REMOTE) {
            if (currentAccessMode != "full") {
                Toast.makeText(this, "Full access required to delete", Toast.LENGTH_SHORT).show()
                return
            }
            val chosen = currentEntries.filter { selectedRemoteNames.contains(it.name) }
            if (chosen.isEmpty()) {
                Toast.makeText(this, "Select at least one item", Toast.LENGTH_SHORT).show()
                return
            }
            AlertDialog.Builder(this)
                .setTitle("Delete ${chosen.size} remote item(s)?")
                .setMessage("Permanently delete selected items on $connectedHost?")
                .setPositiveButton("Delete") { _, _ ->
                    sessionStatusText.text = "Deleting ${chosen.size} item(s)..."
                    thread {
                        var okCount = 0
                        var failCount = 0
                        for (entry in chosen) {
                            val rel = joinRel(currentRemotePath, entry.name)
                            try {
                                val (code, json) = fileSharePostJson("/api/delete", JSONObject().put("path", rel))
                                if (code == 200 && json.optBoolean("ok")) okCount += 1 else failCount += 1
                            } catch (_: Exception) {
                                failCount += 1
                            }
                        }
                        runOnUiThread {
                            Toast.makeText(
                                this,
                                "Deleted $okCount/${chosen.size} remote item(s)" + if (failCount > 0) " ($failCount failed)" else "",
                                Toast.LENGTH_LONG,
                            ).show()
                            exitMultiSelectMode()
                            loadRemoteList(currentRemotePath)
                        }
                    }
                }
                .setNegativeButton("Cancel", null)
                .show()
        } else {
            val chosen = currentLocalEntries.filter { selectedLocalKeys.contains(localEntryKey(it)) }
            if (chosen.isEmpty()) {
                Toast.makeText(this, "Select at least one item", Toast.LENGTH_SHORT).show()
                return
            }
            AlertDialog.Builder(this)
                .setTitle("Delete ${chosen.size} local item(s)?")
                .setMessage("Permanently delete selected items from device?")
                .setPositiveButton("Delete") { _, _ ->
                    thread {
                        var okCount = 0
                        var failCount = 0
                        for (entry in chosen) {
                            val res = LocalStorageManager.deleteEntry(applicationContext, entry)
                            if (res.isSuccess) okCount += 1 else failCount += 1
                        }
                        runOnUiThread {
                            Toast.makeText(
                                this,
                                "Deleted $okCount/${chosen.size} local item(s)" + if (failCount > 0) " ($failCount failed)" else "",
                                Toast.LENGTH_LONG,
                            ).show()
                            exitMultiSelectMode()
                            loadLocalList()
                        }
                    }
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
    }

    private fun handleIncomingShareIntent(incomingIntent: Intent?) {
        val act = incomingIntent?.action ?: return
        if (act != Intent.ACTION_SEND && act != Intent.ACTION_SEND_MULTIPLE) return
        val extracted = ArrayList<Uri>()
        if (act == Intent.ACTION_SEND) {
            val singleUri: Uri? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                incomingIntent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            } else {
                @Suppress("DEPRECATION")
                incomingIntent.getParcelableExtra(Intent.EXTRA_STREAM) as? Uri
            }
            if (singleUri != null) extracted.add(singleUri)
        } else {
            val multiList: ArrayList<Uri>? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                incomingIntent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
            } else {
                @Suppress("DEPRECATION")
                incomingIntent.getParcelableArrayListExtra(Intent.EXTRA_STREAM)
            }
            if (multiList != null) {
                for (u in multiList) {
                    extracted.add(u)
                }
            }
        }
        incomingIntent.removeExtra(Intent.EXTRA_STREAM)
        if (extracted.isEmpty()) return

        val canUploadNow = isConnectedSession && currentAccessMode != "readonly"
        if (!canUploadNow) {
            pendingShareUris = extracted
            val hintMsg = if (!isConnectedSession) {
                "Received ${extracted.size} shared item(s). Connect to a peer with + Upload / Full to send."
            } else {
                "Received ${extracted.size} shared item(s). Switch peer to + Upload / Full to send."
            }
            Toast.makeText(this, hintMsg, Toast.LENGTH_LONG).show()
            return
        }

        pendingShareUris = emptyList()
        if (pendingShareDialogShown) return
        pendingShareDialogShown = true
        showShareSheetUploadConfirmDialog(extracted) {
            pendingShareDialogShown = false
        }
    }

    private fun describeIncomingUris(uris: List<Uri>): String {
        val resolver = contentResolver
        val lines = ArrayList<String>()
        val limit = minOf(uris.size, 8)
        for (i in 0 until limit) {
            val uri = uris[i]
            var displayName: String? = null
            var sizeBytes = -1L
            try {
                resolver.query(
                    uri,
                    arrayOf(android.provider.OpenableColumns.DISPLAY_NAME, android.provider.OpenableColumns.SIZE),
                    null,
                    null,
                    null,
                )?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val nameIdx = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                        if (nameIdx >= 0 && !cursor.isNull(nameIdx)) {
                            displayName = cursor.getString(nameIdx)
                        }
                        val sizeIdx = cursor.getColumnIndex(android.provider.OpenableColumns.SIZE)
                        if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                            sizeBytes = cursor.getLong(sizeIdx)
                        }
                    }
                }
            } catch (_: Exception) {}
            val nameStr = displayName?.takeIf { it.isNotBlank() }
                ?: uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
                ?: "shared_${i + 1}"
            val sizeStr = if (sizeBytes >= 0L) " (${TransferManager.fmtBytes(sizeBytes)})" else ""
            lines.add("• $nameStr$sizeStr")
        }
        if (uris.size > limit) {
            lines.add("• …and ${uris.size - limit} more")
        }
        return lines.joinToString("\n")
    }

    private fun showShareSheetUploadConfirmDialog(uris: List<Uri>, onDismissed: () -> Unit) {
        val d = { v: Int -> FileViewUi.dp(this, v) }
        val remoteLabel = if (currentRemotePath.isEmpty()) "/" else "/$currentRemotePath"
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(d(18), d(18), d(18), d(16))
        }
        root.addView(TextView(this).apply {
            text = "Send ${uris.size} file(s) to $connectedHost$remoteLabel?"
            textSize = 17f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#F8FAFC"))
        })
        root.addView(TextView(this).apply {
            text = describeIncomingUris(uris)
            textSize = 12.5f
            setTextColor(Color.parseColor("#CBD5E1"))
            setPadding(0, d(10), 0, d(14))
        })

        var dlg: Dialog? = null
        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        btnRow.addView(
            FileViewUi.pillButton(
                context = this,
                text = "Cancel",
                bgHex = "#1E293B",
                textColorHex = "#CBD5E1",
                textSizeSp = 12.5f,
                padHDp = 14,
                padVDp = 9,
                radiusDp = 10,
                bold = true,
            ) { dlg?.dismiss() }.apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { marginEnd = d(8) }
            },
        )
        btnRow.addView(
            FileViewUi.pillButton(
                context = this,
                text = "Upload",
                bgHex = "#0EA5E9",
                textColorHex = "#FFFFFF",
                textSizeSp = 12.5f,
                padHDp = 16,
                padVDp = 9,
                radiusDp = 10,
                bold = true,
            ) {
                val queued = TransferManager.enqueueUploads(
                    applicationContext,
                    uris,
                    fileShareUrl,
                    currentRemotePath,
                )
                Toast.makeText(
                    this,
                    "Queued ${queued.size} upload(s) -> $remoteLabel",
                    Toast.LENGTH_SHORT,
                ).show()
                dlg?.dismiss()
            },
        )
        root.addView(btnRow)

        dlg = FileViewUi.createDarkCardDialog(this, root).apply {
            setOnDismissListener { onDismissed() }
        }
        dlg.show()
    }

    private fun confirmDisconnect() {
        val active = TransferManager.getActiveCount()
        val msg = if (active > 0) {
            "There are $active active/queued transfer(s). Cancel them and close P2P tunnel to $connectedHost?"
        } else {
            "Close P2P tunnel to $connectedHost?"
        }
        AlertDialog.Builder(this)
            .setTitle("Disconnect?")
            .setMessage(msg)
            .setPositiveButton("Disconnect") { _, _ -> disconnectTunnel() }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun disconnectTunnel() {
        isConnectedSession = false
        lastShareGeneration = -1
        lastShareLabel = ""
        stopSessionWatcher()
        TransferManager.cancelAll(applicationContext)
        AudioPlayerManager.stopIfRemote(applicationContext)
        BeamService.setSessionState(applicationContext, false)
        sessionStatusText.text = "Disconnecting..."
        thread {
            try {
                apiCall("POST", "/api/disconnect", JSONObject())
            } catch (_: Exception) {}
            runOnUiThread {
                currentEntries = emptyList()
                fileListContainer.removeAllViews()
                currentRemotePath = ""
                statusText.text = "Disconnected. Tap a saved device or scan QR."
                showConnectPage()
            }
        }
    }

    private fun ensureCameraAndScan() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            launchScanner()
        } else {
            suppressNextAppLock = true
            cameraPermLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    private fun launchScanner() {
        suppressNextAppLock = true
        scanLauncher.launch(Intent(this, ScanQrActivity::class.java))
    }

    private fun startBeamService() {
        try {
            val intent = Intent(this, BeamService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(intent)
            } else {
                startService(intent)
            }
        } catch (t: Throwable) {
            statusText.text = "Service start failed: ${t.javaClass.simpleName}: ${t.message}"
        }
    }

    private fun isRemoteKeyboardEnabled(): Boolean =
        getSharedPreferences(P2pbeamImeService.PREFS_NAME, MODE_PRIVATE)
            .getBoolean(P2pbeamImeService.PREF_REMOTE_KB_ENABLED, false)

    private fun setRemoteKeyboardEnabled(enabled: Boolean) {
        getSharedPreferences(P2pbeamImeService.PREFS_NAME, MODE_PRIVATE)
            .edit()
            .putBoolean(P2pbeamImeService.PREF_REMOTE_KB_ENABLED, enabled)
            .apply()
        updateQuickTypeButtonUi()
    }

    private fun updateQuickTypeButtonUi() {
        if (!::btnQuickType.isInitialized) return
        val enabled = isRemoteKeyboardEnabled()
        btnQuickType.background = FileViewUi.ripplePill(
            if (enabled) "#16A34A" else "#1E293B",
            FileViewUi.dp(this, 8).toFloat(),
        )
        btnQuickType.setTextColor(Color.parseColor(if (enabled) "#FFFFFF" else "#E2E8F0"))
    }

    private fun pushKeyboardPresenceAsync(enabled: Boolean, onDone: ((Boolean) -> Unit)? = null) {
        if (!isConnectedSession) {
            onDone?.invoke(false)
            return
        }
        val dev = android.os.Build.MODEL ?: "Android"
        thread {
            val ok = try {
                val (code, json) = fileSharePostJson(
                    "/api/keyboard/presence",
                    JSONObject()
                        .put("device", dev)
                        .put("deviceKey", devicePublicKeyHex)
                        .put("enabled", enabled),
                )
                code in 200..299 && json.optBoolean("ok", true)
            } catch (_: Exception) {
                false
            }
            if (onDone != null) {
                runOnUiThread { onDone(ok) }
            }
        }
    }

    private fun showRemoteKeyboardSetupDialog() {
        val imm = getSystemService(INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager
        val imeId = "$packageName/${P2pbeamImeService::class.java.name}"
        val shortImeId = "$packageName/.P2pbeamImeService"
        val isEnabledInSettings = runCatching {
            imm?.enabledInputMethodList?.any {
                it.packageName == packageName &&
                    (it.serviceName == P2pbeamImeService::class.java.name || it.id == imeId || it.id == shortImeId)
            } == true
        }.getOrDefault(false)
        val defaultIme = runCatching {
            android.provider.Settings.Secure.getString(
                contentResolver,
                android.provider.Settings.Secure.DEFAULT_INPUT_METHOD,
            ).orEmpty()
        }.getOrDefault("")
        val isActiveKeyboard = defaultIme == imeId || defaultIme == shortImeId ||
            defaultIme.startsWith("$packageName/")

        val d = { v: Int -> FileViewUi.dp(this, v) }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(d(20), d(10), d(20), d(8))
        }
        val intro = TextView(this).apply {
            text = "Type Thai or English on your PC (p2pbeam Console -> Keyboard tab) and send it directly into any app on this phone."
            textSize = 13f
            setTextColor(Color.parseColor("#CBD5E1"))
        }
        container.addView(intro)

        val toggleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(d(12), d(10), d(12), d(10))
            background = FileViewUi.ripplePill("#1E293B", d(10).toFloat())
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = d(12) }
        }
        val toggleLabel = TextView(this).apply {
            text = "Allow PC Remote Typing (ON / OFF)"
            textSize = 13.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#F8FAFC"))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val toggleStatus = TextView(this).apply {
            textSize = 11.5f
            setTextColor(Color.parseColor("#94A3B8"))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = d(6) }
        }
        val sw = androidx.appcompat.widget.SwitchCompat(this).apply {
            isChecked = isRemoteKeyboardEnabled()
        }
        fun refreshToggleStatus(enabled: Boolean, note: String = "") {
            val base = if (enabled) {
                "● Status: ON (Waiting for PC)"
            } else {
                "○ Status: OFF (Paused)"
            }
            toggleStatus.text = if (note.isNotEmpty()) "$base · $note" else base
            toggleStatus.setTextColor(Color.parseColor(if (enabled) "#4ADE80" else "#FBBF24"))
        }
        refreshToggleStatus(sw.isChecked)
        sw.setOnCheckedChangeListener { _, checked ->
            setRemoteKeyboardEnabled(checked)
            if (isConnectedSession) {
                refreshToggleStatus(checked, "Syncing...")
                pushKeyboardPresenceAsync(checked) { ok ->
                    if (!isFinishing && !isDestroyed) {
                        refreshToggleStatus(
                            checked,
                            if (ok) "PC notified" else "Will sync when keyboard opens",
                        )
                    }
                }
            } else {
                refreshToggleStatus(checked, "Connect PC to send")
            }
        }
        toggleRow.addView(toggleLabel)
        toggleRow.addView(sw)
        container.addView(toggleRow)
        container.addView(toggleStatus)

        val checklist = TextView(this).apply {
            val c1 = if (isEnabledInSettings) "✓ Enabled in System Settings" else "○ Not enabled in System Settings yet"
            val c2 = if (isActiveKeyboard) "✓ Currently Active Keyboard" else "○ Not active keyboard yet (tap 2. Switch Keyboard)"
            text = "Live Checklist:\n$c1\n$c2\nDevice Name: ${android.os.Build.MODEL ?: "Android"}"
            textSize = 12.5f
            setTextColor(Color.parseColor("#E2E8F0"))
            setPadding(0, d(12), 0, d(4))
        }
        container.addView(checklist)

        AlertDialog.Builder(this)
            .setTitle("⌨️ Remote PC Keyboard")
            .setView(container)
            .setPositiveButton("1. Enable Keyboard") { _, _ ->
                suppressNextAppLock = true
                runCatching { startActivity(Intent(android.provider.Settings.ACTION_INPUT_METHOD_SETTINGS)) }
                    .onFailure { Toast.makeText(this, "Open Settings > Language & input > Manage keyboards", Toast.LENGTH_LONG).show() }
            }
            .setNeutralButton("2. Switch Keyboard") { _, _ ->
                imm?.showInputMethodPicker()
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun showBackupRestoreDialog() {
        val stamp = java.text.SimpleDateFormat("yyyyMMdd", Locale.US).format(java.util.Date())
        AlertDialog.Builder(this)
            .setTitle("Backup / Restore Data")
            .setMessage(
                "Export or restore your Saved Devices, Playlists, Audio Bookmarks, Saved PC Audio Channels, and Photo Backup settings.\n\n" +
                    "Auth tokens and private identity keys are never exported.",
            )
            .setPositiveButton("Export (.json)") { _, _ ->
                suppressNextAppLock = true
                exportBackupLauncher.launch("p2pbeam-backup-$stamp.json")
            }
            .setNeutralButton("Import (.json)") { _, _ ->
                suppressNextAppLock = true
                importBackupLauncher.launch(arrayOf("application/json", "*/*"))
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun showClipboardSyncDialog() {
        val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
        val localClip = runCatching { cm.primaryClip?.getItemAt(0)?.text?.toString().orEmpty() }.getOrDefault("")

        val dialog = com.google.android.material.bottomsheet.BottomSheetDialog(this)
        val hd = { v: Int -> FileViewUi.dp(this, v) }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0F172A"))
            setPadding(hd(18), hd(14), hd(18), hd(24))
        }

        // Header row
        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = hd(10) }
        }
        headerRow.addView(TextView(this).apply {
            text = "📋 Clipboard Sync"
            textSize = 18f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#F8FAFC"))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        val btnClear = TextView(this).apply {
            text = "Clear"
            textSize = 12.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#FCA5A5"))
            setPadding(hd(10), hd(6), hd(10), hd(6))
            background = FileViewUi.ripplePill("#2A1215", hd(8).toFloat())
            isClickable = true
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = hd(8) }
        }
        val btnRefresh = TextView(this).apply {
            text = "↻ Refresh"
            textSize = 12.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#38BDF8"))
            setPadding(hd(10), hd(6), hd(10), hd(6))
            background = FileViewUi.ripplePill("#1E293B", hd(8).toFloat())
            isClickable = true
            isFocusable = true
        }
        headerRow.addView(btnClear)
        headerRow.addView(btnRefresh)
        root.addView(headerRow)

        val inputEt = EditText(this).apply {
            hint = "Type or paste text / link to send to PC..."
            setText(localClip)
            minLines = 2
            maxLines = 4
            textSize = 13.5f
            setTextColor(Color.parseColor("#F1F5F9"))
            setHintTextColor(Color.parseColor("#64748B"))
            setPadding(hd(12), hd(10), hd(12), hd(10))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.parseColor("#1E293B"))
                setStroke(hd(1), Color.parseColor("#334155"))
                cornerRadius = hd(10).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = hd(10) }
        }
        root.addView(inputEt)

        val btnSend = FileViewUi.pillButton(
            context = this,
            text = "Send to PC",
            bgHex = "#2563EB",
            textColorHex = "#FFFFFF",
            textSizeSp = 13.5f,
            padHDp = 14,
            padVDp = 10,
            radiusDp = 10,
            bold = true,
        ) {}
        btnSend.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = hd(14) }
        root.addView(btnSend)

        root.addView(TextView(this).apply {
            text = "Recent History (Last 10)"
            textSize = 12.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#94A3B8"))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = hd(8) }
        })

        val historyContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val historyLoading = TextView(this).apply {
            text = "Loading history..."
            textSize = 12.5f
            setTextColor(Color.parseColor("#64748B"))
        }
        historyContainer.addView(historyLoading)
        root.addView(historyContainer)

        fun loadHistory() {
            thread {
                val res = runCatching {
                    val devParam = java.net.URLEncoder.encode(Build.MODEL ?: "Android", "UTF-8")
                    val devKeyParam = java.net.URLEncoder.encode(devicePublicKeyHex, "UTF-8")
                    val conn = (URL("$fileShareUrl/api/clipboard?device=$devParam&deviceKey=$devKeyParam").openConnection() as HttpURLConnection).apply {
                        connectTimeout = 5000
                        readTimeout = 8000
                        setRequestProperty("Connection", "close")
                    }
                    val code = conn.responseCode
                    val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                    val body = stream?.bufferedReader()?.readText().orEmpty()
                    conn.disconnect()
                    code to body
                }
                runOnUiThread {
                    if (!dialog.isShowing) return@runOnUiThread
                    historyContainer.removeAllViews()
                    val pair = res.getOrNull()
                    if (pair == null || pair.first !in 200..299) {
                        val errTxt = pair?.let { "HTTP ${it.first}" } ?: (res.exceptionOrNull()?.message ?: "network error")
                        historyContainer.addView(TextView(this).apply {
                            text = "Could not load clipboard history ($errTxt)"
                            textSize = 12.5f
                            setTextColor(Color.parseColor("#F87171"))
                        })
                        return@runOnUiThread
                    }
                    val items = runCatching { JSONObject(pair.second).optJSONArray("items") }.getOrNull()
                    val count = minOf(items?.length() ?: 0, 10)
                    if (items == null || count == 0) {
                        historyContainer.addView(TextView(this).apply {
                            text = "No synced notes yet. Send one above or from PC."
                            textSize = 12.5f
                            setTextColor(Color.parseColor("#64748B"))
                        })
                        return@runOnUiThread
                    }
                    for (i in 0 until count) {
                        val obj = items.optJSONObject(i) ?: continue
                        val itemId = obj.optString("id")
                        val txt = obj.optString("text")
                        val sender = obj.optString("sender", "peer")
                        val num = i + 1
                        val row = LinearLayout(this).apply {
                            orientation = LinearLayout.VERTICAL
                            setPadding(hd(12), hd(9), hd(12), hd(9))
                            background = android.graphics.drawable.GradientDrawable().apply {
                                setColor(Color.parseColor("#1E293B"))
                                setStroke(hd(1), Color.parseColor("#334155"))
                                cornerRadius = hd(10).toFloat()
                            }
                            layoutParams = LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.WRAP_CONTENT,
                            ).apply { bottomMargin = hd(6) }
                            isClickable = true
                            isFocusable = true
                            setOnClickListener {
                                copyToClipboard("Synced Note #$num", txt)
                            }
                        }
                        val metaRow = LinearLayout(this).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.CENTER_VERTICAL
                        }
                        metaRow.addView(TextView(this).apply {
                            text = "#$num"
                            textSize = 11.5f
                            setTypeface(null, Typeface.BOLD)
                            setTextColor(Color.parseColor("#38BDF8"))
                            setPadding(0, 0, hd(8), 0)
                        })
                        metaRow.addView(TextView(this).apply {
                            text = sender
                            textSize = 11.5f
                            setTextColor(Color.parseColor("#10B981"))
                            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                        })
                        metaRow.addView(TextView(this).apply {
                            text = "Tap to copy"
                            textSize = 11f
                            setTextColor(Color.parseColor("#64748B"))
                            setPadding(0, 0, hd(8), 0)
                        })
                        if (itemId.isNotBlank()) {
                            metaRow.addView(TextView(this).apply {
                                text = "✕"
                                textSize = 12f
                                setTypeface(null, Typeface.BOLD)
                                setTextColor(Color.parseColor("#FCA5A5"))
                                setPadding(hd(8), hd(2), hd(8), hd(2))
                                background = FileViewUi.ripplePill("#2A1215", hd(6).toFloat())
                                isClickable = true
                                isFocusable = true
                                setOnClickListener {
                                    thread {
                                        val delRes = runCatching {
                                            fileSharePostJson("/api/clipboard/delete", JSONObject().put("id", itemId))
                                        }
                                        runOnUiThread {
                                            val pair = delRes.getOrNull()
                                            if (pair != null && pair.first in 200..299 && pair.second.optBoolean("ok", true)) {
                                                Toast.makeText(this@MainActivity, "Deleted #$num", Toast.LENGTH_SHORT).show()
                                                loadHistory()
                                            } else {
                                                val err = pair?.let { it.second.optString("error", "HTTP ${it.first}") }
                                                    ?: (delRes.exceptionOrNull()?.message ?: "network error")
                                                Toast.makeText(this@MainActivity, "Delete failed: $err", Toast.LENGTH_LONG).show()
                                            }
                                        }
                                    }
                                }
                            })
                        }
                        val preview = if (txt.length > 180) txt.take(180) + "..." else txt
                        row.addView(metaRow)
                        row.addView(TextView(this).apply {
                            text = preview
                            textSize = 13f
                            setTextColor(Color.parseColor("#E2E8F0"))
                            setPadding(0, hd(4), 0, 0)
                        })
                        historyContainer.addView(row)
                    }
                }
            }
        }

        btnRefresh.setOnClickListener { loadHistory() }
        btnClear.setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle("Clear clipboard history?")
                .setMessage("Remove all synced notes from PC and phone?")
                .setPositiveButton("Clear All") { _, _ ->
                    thread {
                        val clrRes = runCatching {
                            fileSharePostJson("/api/clipboard/clear", JSONObject())
                        }
                        runOnUiThread {
                            val pair = clrRes.getOrNull()
                            if (pair != null && pair.first in 200..299 && pair.second.optBoolean("ok", true)) {
                                Toast.makeText(this, "Clipboard history cleared", Toast.LENGTH_SHORT).show()
                                loadHistory()
                            } else {
                                val err = pair?.let { it.second.optString("error", "HTTP ${it.first}") }
                                    ?: (clrRes.exceptionOrNull()?.message ?: "network error")
                                Toast.makeText(this, "Clear failed: $err", Toast.LENGTH_LONG).show()
                            }
                        }
                    }
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
        btnSend.setOnClickListener {
            val text = inputEt.text?.toString().orEmpty()
            if (text.isBlank()) {
                Toast.makeText(this, "Enter text first", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            btnSend.isEnabled = false
            thread {
                val res = runCatching {
                    val payload = JSONObject()
                        .put("text", text)
                        .put("sender", Build.MODEL ?: "Android")
                        .put("deviceKey", devicePublicKeyHex)
                    fileSharePostJson("/api/clipboard", payload)
                }
                runOnUiThread {
                    btnSend.isEnabled = true
                    val pair = res.getOrNull()
                    if (pair != null && pair.first in 200..299 && pair.second.optBoolean("ok", true)) {
                        Toast.makeText(this, "Sent note to PC", Toast.LENGTH_SHORT).show()
                        inputEt.setText("")
                        loadHistory()
                    } else {
                        val err = pair?.let { it.second.optString("error", "HTTP ${it.first}") }
                            ?: (res.exceptionOrNull()?.message ?: "network error")
                        Toast.makeText(this, "Failed to send note: $err", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }

        val scroll = android.widget.ScrollView(this).apply {
            addView(root)
        }
        dialog.setContentView(scroll)
        dialog.show()
        loadHistory()
    }

    private fun showPhotoBackupDialog() {
        val cfg = PhotoBackupManager.getConfig(applicationContext)
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(FileViewUi.dp(this@MainActivity, 18), FileViewUi.dp(this@MainActivity, 12), FileViewUi.dp(this@MainActivity, 18), 0)
        }
        val srcInput = EditText(this).apply {
            hint = "Local source folder path"
            setText(cfg.sourcePath)
            isSingleLine = true
            setTextColor(Color.parseColor("#F1F5F9"))
        }
        val dstInput = EditText(this).apply {
            hint = "Remote folder (e.g. PhoneBackup/MyPhone)"
            setText(cfg.remoteDir)
            isSingleLine = true
            setTextColor(Color.parseColor("#F1F5F9"))
        }
        val autoSwitch = android.widget.CheckBox(this).apply {
            text = "Auto-backup when connected (incremental)"
            isChecked = cfg.enabled
            setTextColor(Color.parseColor("#E2E8F0"))
        }
        container.addView(TextView(this).apply { text = "Local folder:"; textSize = 12f; setTextColor(Color.parseColor("#94A3B8")) })
        container.addView(srcInput)
        container.addView(TextView(this).apply { text = "Remote PC folder:"; textSize = 12f; setTextColor(Color.parseColor("#94A3B8")); setPadding(0, 12, 0, 0) })
        container.addView(dstInput)
        container.addView(autoSwitch)

        AlertDialog.Builder(this)
            .setTitle("📸 Photo / Folder Backup")
            .setView(container)
            .setPositiveButton("Backup Now") { _, _ ->
                PhotoBackupManager.saveConfig(
                    applicationContext,
                    autoSwitch.isChecked,
                    srcInput.text?.toString().orEmpty(),
                    dstInput.text?.toString().orEmpty(),
                )
                if (!isConnectedSession || currentAccessMode == "readonly") {
                    Toast.makeText(this, "Saved! Connect to PC (upload/full mode) to run backup.", Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                Toast.makeText(this, "Scanning for new files...", Toast.LENGTH_SHORT).show()
                thread {
                    val res = PhotoBackupManager.runIncrementalBackup(applicationContext, fileShareUrl)
                    runOnUiThread {
                        res.onSuccess { r ->
                            Toast.makeText(
                                this,
                                "Backup: ${r.queued} queued, ${r.skippedAlreadyExists} already on PC (${r.remoteDir})",
                                Toast.LENGTH_LONG,
                            ).show()
                        }.onFailure { err ->
                            Toast.makeText(this, "Backup failed: ${err.message}", Toast.LENGTH_LONG).show()
                        }
                    }
                }
            }
            .setNeutralButton("Save Only") { _, _ ->
                PhotoBackupManager.saveConfig(
                    applicationContext,
                    autoSwitch.isChecked,
                    srcInput.text?.toString().orEmpty(),
                    dstInput.text?.toString().orEmpty(),
                )
                Toast.makeText(this, "Backup settings saved", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun confirmApkInstall(apkFile: File, sha256: String) {
        if (!BuildConfig.ENABLE_IN_APP_UPDATER) {
            AlertDialog.Builder(this)
                .setTitle("APK Saved")
                .setMessage(
                    "File: ${apkFile.name}\nPath: ${apkFile.absolutePath}\nSHA-256: $sha256\n\n" +
                        "Verify this checksum matches the sender. To install this APK, open it from your device's Files app.",
                )
                .setNeutralButton("📂 Open in Files") { _, _ ->
                    suppressNextAppLock = true
                    val opened = runCatching {
                        startActivity(Intent(android.app.DownloadManager.ACTION_VIEW_DOWNLOADS))
                    }.isSuccess
                    if (!opened) {
                        Toast.makeText(this, "Open your Files app > Download/p2pbeam", Toast.LENGTH_LONG).show()
                    }
                }
                .setPositiveButton("OK", null)
                .show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Install APK?")
            .setMessage("File: ${apkFile.name}\nSHA-256: $sha256\n\nVerify this checksum matches the sender before installing.")
            .setPositiveButton("Install") { _, _ ->
                val uri = FileProvider.getUriForFile(this, "${packageName}.fileprovider", apkFile)
                val install = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, "application/vnd.android.package-archive")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                suppressNextAppLock = true
                startActivity(install)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }
}
