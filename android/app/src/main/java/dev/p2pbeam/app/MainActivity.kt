package dev.p2pbeam.app

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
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

class MainActivity : AppCompatActivity(), TransferManager.Listener {

    private lateinit var connectPage: ScrollView
    private lateinit var sessionPage: LinearLayout

    private lateinit var statusText: TextView
    private lateinit var pinRow: LinearLayout
    private lateinit var pinInput: EditText
    private lateinit var myDevicesCard: LinearLayout
    private lateinit var myDevicesList: LinearLayout
    private lateinit var pairInput: EditText

    private lateinit var sessionHostText: TextView
    private lateinit var accessBadge: TextView
    private lateinit var sessionTargetsText: TextView
    private lateinit var btnBackOffline: TextView
    private lateinit var btnQueue: TextView
    private lateinit var btnToggleSearch: TextView
    private lateinit var quickBar: LinearLayout
    private lateinit var quickDestText: TextView
    private lateinit var btnQuickLogs: TextView
    private lateinit var btnQuickDisconnect: TextView
    private lateinit var tabBar: LinearLayout
    private lateinit var btnTabRemote: TextView
    private lateinit var btnTabLocal: TextView
    private lateinit var btnUpDir: TextView
    private lateinit var pathBreadcrumb: TextView
    private lateinit var btnViewMode: TextView
    private lateinit var btnSort: TextView
    private lateinit var btnZipDir: TextView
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

    private var queueDialog: AlertDialog? = null
    private var queueListLayout: LinearLayout? = null
    private var queueDialogSummary: TextView? = null
    private var wasTransferring: Boolean = false
    @Volatile
    private var isUiActive: Boolean = false
    private val promptedApkJobIds = mutableSetOf<String>()
    private var lastKnownUploadDoneCount: Int = 0
    private var lastKnownDownloadDoneCount: Int = 0

    private var isConnectedSession: Boolean = false
    private var showQuickBar: Boolean = false
    private var isSearchVisible: Boolean = false
    private var activeTab: FileTab = FileTab.REMOTE
    private var currentLocalLocation: LocalLocation? = null
    private val safNavStack = ArrayDeque<LocalLocation>()
    private var currentLocalEntries: List<LocalEntry> = emptyList()

    private var authToken: String? = null
    private var devicePublicKeyHex: String = ""
    private var connectedPairInput: String = ""
    private var currentAuthError: JSONObject? = null
    private lateinit var connectKeyText: TextView
    private val uiHandler = Handler(Looper.getMainLooper())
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
        } else if (showDeniedToast) {
            Toast.makeText(this, "Storage permission denied", Toast.LENGTH_SHORT).show()
        }
    }

    private val scanLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        if (res.resultCode == RESULT_OK) {
            val qr = res.data?.getStringExtra(ScanQrActivity.EXTRA_QR_TEXT).orEmpty()
            if (qr.isNotBlank()) {
                pairInput.setText(qr)
                previewPairing(qr)
            }
        }
    }

    private val cameraPermLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) launchScanner() else statusText.text = "Camera permission required to scan QR."
    }

    private val notifPermLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { _ -> }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val prefs = getSharedPreferences("p2pbeam", MODE_PRIVATE)
        authToken = prefs.getString("token", null)
        viewMode = FileViewMode.fromKey(prefs.getString("file_view_mode", "list"))
        sortMode = prefs.getString("file_sort_mode", "name") ?: "name"
        showQuickBar = prefs.getBoolean("show_quick_bar", false)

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

        // === PAGE 1: CONNECT SCREEN ===
        connectPage = ScrollView(this).apply {
            isFillViewport = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        val connectCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 56, 48, 48)
        }

        val title = TextView(this).apply {
            text = "p2pbeam"
            textSize = 28f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#E8EEFC"))
        }
        statusText = TextView(this).apply {
            text = "Starting embedded runtime..."
            textSize = 14f
            setTextColor(Color.parseColor("#8B9DC3"))
            setPadding(0, 8, 0, 24)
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
            setPadding(36, 36, 36, 36)
        }
        val scanPrompt = TextView(this).apply {
            text = "Pair New Device"
            textSize = 18f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#E8EEFC"))
        }
        val scanDesc = TextView(this).apply {
            text = "Scan the QR code from p2pbeam Console to connect directly over P2P."
            textSize = 14f
            setTextColor(Color.parseColor("#8B9DC3"))
            setPadding(0, 8, 0, 24)
        }
        val btnScan = Button(this).apply {
            text = "Scan QR Code"
            textSize = 16f
            setTextColor(Color.WHITE)
            background = pillBg("#2563EB")
            setPadding(32, 26, 32, 26)
            setOnClickListener { ensureCameraAndScan() }
        }
        scanCard.addView(scanPrompt)
        scanCard.addView(scanDesc)
        scanCard.addView(btnScan)

        val manualCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg("#11192B", "#1F2B45")
            setPadding(36, 28, 36, 28)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = 24 }
        }
        val manualLabel = TextView(this).apply {
            text = "Or paste pairing code"
            textSize = 14f
            setTextColor(Color.parseColor("#8B9DC3"))
            setPadding(0, 0, 0, 8)
        }
        pairInput = EditText(this).apply {
            hint = "BEAM1.xxxxx"
            setTextColor(Color.parseColor("#E8EEFC"))
            setHintTextColor(Color.parseColor("#64748B"))
            minLines = 2
            maxLines = 4
        }
        val btnManualConnect = Button(this).apply {
            text = "Preview & Connect"
            setTextColor(Color.parseColor("#E8EEFC"))
            background = pillBg("#24324D")
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = 14 }
            setOnClickListener {
                val raw = pairInput.text.toString().trim()
                if (raw.isNotBlank()) previewPairing(raw)
            }
        }
        manualCard.addView(manualLabel)
        manualCard.addView(pairInput)
        manualCard.addView(btnManualConnect)

        val btnManageLocal = Button(this).apply {
            text = "📁 Manage Local Downloads"
            isAllCaps = false
            textSize = 14f
            setTextColor(Color.parseColor("#E8EEFC"))
            background = cardBg("#11192B", "#1F2B45")
            setPadding(28, 22, 28, 22)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = 20 }
            setOnClickListener { openOfflineLocalManager() }
        }

        connectKeyText = TextView(this).apply {
            text = "🔑 Device Key: loading..."
            textSize = 12f
            gravity = Gravity.CENTER_HORIZONTAL
            setTextColor(Color.parseColor("#93C5FD"))
            background = FileViewUi.ripplePill("#11192B", FileViewUi.dp(this@MainActivity, 10).toFloat())
            setPadding(24, 14, 24, 14)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = 14 }
            setOnClickListener { showDeviceKeyDialog() }
        }

        val connectSpacer = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        val connectFooter = TextView(this).apply {
            text = "p2pbeam $verName"
            textSize = 12f
            gravity = Gravity.CENTER_HORIZONTAL
            setTextColor(Color.parseColor("#64748B"))
            setPadding(0, 24, 0, 8)
        }

        connectCol.addView(title)
        connectCol.addView(statusText)
        connectCol.addView(pinRow)
        connectCol.addView(myDevicesCard)
        connectCol.addView(scanCard)
        connectCol.addView(manualCard)
        connectCol.addView(btnManageLocal)
        connectCol.addView(connectKeyText)
        connectCol.addView(connectSpacer)
        connectCol.addView(connectFooter)
        connectPage.addView(connectCol)

        // === PAGE 2: NATIVE FILE MANAGER SESSION SCREEN ===
        sessionPage = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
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
        val btnMoreMenu = FileViewUi.pillButton(
            context = this,
            text = "⋯",
            bgHex = "#24324D",
            textSizeSp = 18f,
            padHDp = 10,
            padVDp = 7,
            radiusDp = 11,
            bold = true,
            minWidthDp = 42,
            minHeightDp = 40,
        ) { showHeaderOverflowSheet() }

        headerTopRow.addView(btnBackOffline)
        headerTopRow.addView(headerTitleCol)
        headerTopRow.addView(btnQueue)
        headerTopRow.addView(btnRefresh)
        headerTopRow.addView(btnToggleSearch)
        headerTopRow.addView(btnMoreMenu)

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
        quickBtnRow.addView(btnQuickLogs)
        quickBtnRow.addView(btnQuickStorage)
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
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = d(6) }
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
        btnZipDir = FileViewUi.pillButton(
            context = this,
            text = ".zip",
            bgHex = "#1E293B",
            textSizeSp = 13f,
            padHDp = 11,
            padVDp = 6,
            radiusDp = 10,
            bold = true,
            minWidthDp = 44,
            minHeightDp = 36,
        ) {
            val u = "$fileShareUrl/api/download-zip?path=" + Uri.encode(currentRemotePath)
            queueDownload(u)
        }
        btnLocalActionChip = FileViewUi.pillButton(
            context = this,
            text = "⚙",
            bgHex = "#1E293B",
            textSizeSp = 14f,
            padHDp = 11,
            padVDp = 6,
            radiusDp = 10,
            bold = true,
            minWidthDp = 42,
            minHeightDp = 36,
        ) {
            val cur = currentLocalLocation
            val activeDest = LocalStorageManager.getActiveDestination(applicationContext)
            if (cur != null && !LocalStorageManager.isSameLocation(cur, activeDest)) {
                setCurrentLocalAsTarget()
            } else {
                showDestinationSettingsDialog()
            }
        }.apply {
            visibility = View.GONE
        }

        navRow.addView(btnUpDir)
        navRow.addView(pathBreadcrumb)
        navRow.addView(btnViewMode)
        navRow.addView(btnSort)
        navRow.addView(btnZipDir)
        navRow.addView(btnLocalActionChip)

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
        val btnUploadFiles = FileViewUi.pillButton(
            context = this,
            text = "+ Upload Files",
            bgHex = "#2563EB",
            textColorHex = "#FFFFFF",
            textSizeSp = 13f,
            padHDp = 12,
            padVDp = 9,
            radiusDp = 12,
            bold = true,
        ) { multiFilePickerLauncher.launch(arrayOf("*/*")) }.apply {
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
            text = "📂 Change Folder",
            bgHex = "#2563EB",
            textColorHex = "#FFFFFF",
            textSizeSp = 13f,
            padHDp = 12,
            padVDp = 9,
            radiusDp = 12,
            bold = true,
        ) { showDestinationSettingsDialog() }.apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.2f)
        }
        localActionBar.addView(btnLocalNewFolder)
        localActionBar.addView(btnLocalStorage)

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

        sessionPage.addView(headerCard)
        sessionPage.addView(toolbar)
        sessionPage.addView(fileScroll)
        sessionPage.addView(bottomActionBar)
        sessionPage.addView(localActionBar)
        sessionPage.addView(transferBar)
        sessionPage.addView(sessionBottom)

        rootContainer.addView(connectPage)
        rootContainer.addView(sessionPage)
        setContentView(rootContainer)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (sessionPage.visibility == View.VISIBLE) {
                    if (isSearchVisible) {
                        toggleSearchBar(false)
                    } else if (activeTab == FileTab.LOCAL) {
                        val cur = currentLocalLocation
                        if (cur != null && LocalStorageManager.canNavigateUp(cur, safNavStack.size)) {
                            navigateLocalUp()
                        } else if (isConnectedSession) {
                            switchTab(FileTab.REMOTE)
                        } else {
                            showConnectPage()
                        }
                    } else if (currentRemotePath.isNotEmpty()) {
                        navigateUpFolder()
                    } else {
                        confirmDisconnect()
                    }
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })

        renderSavedPeers()
        checkLocalStatus()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED &&
            !prefs.getBoolean("notif_asked", false)
        ) {
            prefs.edit().putBoolean("notif_asked", true).apply()
            notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    override fun onStart() {
        super.onStart()
        isUiActive = true
        TransferManager.addListener(this)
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

        if (isConnectedSession && currentAuthError == null) {
            startSessionWatcher()
        }
        maybeOpenQueueFromIntent(intent)
    }

    override fun onStop() {
        isUiActive = false
        stopSessionWatcher()
        val jobs = TransferManager.getJobsSnapshot()
        lastKnownUploadDoneCount = jobs.count {
            it.direction == TransferDirection.UPLOAD && it.state == TransferState.DONE
        }
        lastKnownDownloadDoneCount = jobs.count {
            it.direction == TransferDirection.DOWNLOAD && it.state == TransferState.DONE
        }
        TransferManager.removeListener(this)
        super.onStop()
    }

    override fun onDestroy() {
        queueDialog?.dismiss()
        queueDialog = null
        queueListLayout = null
        queueDialogSummary = null
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        maybeOpenQueueFromIntent(intent)
    }

    private fun maybeOpenQueueFromIntent(intent: Intent?) {
        if (intent?.getBooleanExtra(BeamService.EXTRA_OPEN_QUEUE, false) == true) {
            intent.removeExtra(BeamService.EXTRA_OPEN_QUEUE)
            if (queueDialog?.isShowing != true) {
                showTransferQueueDialog()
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
        val wrapper = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#090D16"))
            setPadding(24, 18, 24, 8)
        }
        val summaryTv = TextView(this).apply {
            textSize = 13f
            setTextColor(Color.parseColor("#8B9DC3"))
            setPadding(4, 0, 4, 12)
        }
        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        val listLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        scroll.addView(listLayout)
        wrapper.addView(summaryTv)
        wrapper.addView(scroll)

        queueDialogSummary = summaryTv
        queueListLayout = listLayout

        val dlg = AlertDialog.Builder(this)
            .setTitle("Transfer Queue")
            .setView(wrapper)
            .setPositiveButton("Close", null)
            .setNeutralButton("Clear Done", null)
            .setNegativeButton("Cancel All", null)
            .setOnDismissListener {
                queueDialog = null
                queueListLayout = null
                queueDialogSummary = null
            }
            .create()

        dlg.setOnShowListener {
            dlg.getButton(AlertDialog.BUTTON_NEUTRAL)?.setOnClickListener {
                TransferManager.clearFinished(applicationContext)
            }
            dlg.getButton(AlertDialog.BUTTON_NEGATIVE)?.setOnClickListener {
                TransferManager.cancelAll(applicationContext)
            }
            updateQueueDialogContent(TransferManager.getJobsSnapshot())
        }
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

        queueDialog?.getButton(AlertDialog.BUTTON_NEUTRAL)?.isEnabled = jobs.any { it.isTerminal() }
        queueDialog?.getButton(AlertDialog.BUTTON_NEGATIVE)?.isEnabled = (runningCount + queuedCount) > 0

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
        val arrow = if (job.direction == TransferDirection.DOWNLOAD) "↓" else "↑"
        val titleTv = TextView(this).apply {
            text = "$arrow ${job.fileName}"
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

    private fun showHeaderOverflowSheet() {
        val dest = LocalStorageManager.getActiveDestination(applicationContext)
        val actions = mutableListOf<SheetAction>()
        if (isConnectedSession) {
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
                icon = "🔑",
                title = "My Device Public Key",
                subtitle = if (devicePublicKeyHex.length >= 20) {
                    "${devicePublicKeyHex.take(12)}…${devicePublicKeyHex.takeLast(8)} (Tap to copy)"
                } else {
                    "View & copy key for server approval"
                },
                onClick = { showDeviceKeyDialog() },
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
        val (label, bg) = when (mode) {
            "full" -> "Full" to "#166534"
            "readonly" -> "Read-Only" to "#475569"
            else -> "Upload" to "#1D4ED8"
        }
        accessBadge.text = label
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
        isConnectedSession = false
        stopSessionWatcher()
        sessionPage.visibility = View.GONE
        connectPage.visibility = View.VISIBLE
        updateConnectKeyChip()
        renderSavedPeers()
    }

    private fun updateConnectKeyChip() {
        if (!::connectKeyText.isInitialized) return
        if (devicePublicKeyHex.length >= 20) {
            connectKeyText.text = "🔑 Device Key: ${devicePublicKeyHex.take(12)}…${devicePublicKeyHex.takeLast(8)}  (Tap to copy)"
        }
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
            .setNegativeButton("Close", null)
            .show()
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
                runOnUiThread { updateConnectKeyChip() }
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
        val title = ae.optString("title", "Access Declined")
        val message = ae.optString("message", "Server rejected this device.")
        val code = ae.optString("code", "REVOKED")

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
        currentAuthError = null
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
        btnQuickDisconnect.text = "Disconnect"
        btnQuickDisconnect.background = FileViewUi.ripplePill("#991B1B", FileViewUi.dp(this, 8).toFloat())
        activeTab = FileTab.REMOTE
        currentLocalLocation = null
        safNavStack.clear()
        updateAccessBadge("upload")
        applyTabVisibility()
        refreshDestinationStrip()
        connectPage.visibility = View.GONE
        sessionPage.visibility = View.VISIBLE
        startSessionWatcher()
        loadRemoteList("")
    }

    private fun openOfflineLocalManager() {
        isConnectedSession = false
        searchQuery = ""
        toggleSearchBar(false)
        btnBackOffline.visibility = View.VISIBLE
        sessionHostText.text = "📁 Local"
        sessionHostText.setTextColor(Color.parseColor("#60A5FA"))
        sessionTargetsText.text = "Offline file & destination manager"
        tabBar.visibility = View.GONE
        quickBar.visibility = if (showQuickBar) View.VISIBLE else View.GONE
        btnQuickLogs.visibility = View.GONE
        btnQuickDisconnect.text = "← Back"
        btnQuickDisconnect.background = FileViewUi.ripplePill("#24324D", FileViewUi.dp(this, 8).toFloat())
        safNavStack.clear()
        currentLocalLocation = LocalStorageManager.getActiveDestination(applicationContext)
        activeTab = FileTab.LOCAL
        applyTabVisibility()
        refreshDestinationStrip()
        connectPage.visibility = View.GONE
        sessionPage.visibility = View.VISIBLE
        updateTransferUi(TransferManager.getJobsSnapshot(), TransferManager.getActiveJob())
        loadLocalList()
    }

    private fun switchTab(tab: FileTab) {
        if (activeTab == tab) return
        activeTab = tab
        if (searchInput.text.isNotEmpty()) {
            searchInput.setText("")
            searchQuery = ""
        }
        applyTabVisibility()
        refreshDestinationStrip()
        if (tab == FileTab.REMOTE) {
            pathBreadcrumb.text = "/" + currentRemotePath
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
            if (currentLocalLocation == null) {
                safNavStack.clear()
                currentLocalLocation = LocalStorageManager.getActiveDestination(applicationContext)
            }
            loadLocalList()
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
        btnLocalActionChip.visibility = if (isLocal) View.VISIBLE else View.GONE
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
            btnLocalActionChip.visibility = View.VISIBLE
            if (same) {
                pathBreadcrumb.text = "✓ ${cur.displayPath}"
                pathBreadcrumb.setTextColor(Color.parseColor("#4ADE80"))
                btnLocalActionChip.text = "⚙"
                btnLocalActionChip.background = FileViewUi.ripplePill("#1E293B", chipRad)
                btnLocalActionChip.setTextColor(Color.parseColor("#E8EEFC"))
            } else {
                pathBreadcrumb.text = cur.displayPath
                pathBreadcrumb.setTextColor(Color.parseColor("#E8EEFC"))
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

        val canQuickUpload = isConnectedSession && currentAccessMode != "readonly"
        val displayItems = sorted.map { entry ->
            val lowName = entry.name.lowercase(Locale.US)
            val isThumbImage = !entry.isDir && (
                lowName.endsWith(".jpg") || lowName.endsWith(".jpeg") ||
                    lowName.endsWith(".png") || lowName.endsWith(".webp") || lowName.endsWith(".gif")
                )
            val thumbKey = if (isThumbImage) {
                entry.filePath ?: entry.contentUri?.toString()
            } else {
                null
            }
            val thumbLoader: (() -> android.graphics.Bitmap?)? = if (thumbKey != null) {
                {
                    FileViewUi.decodeScaledBitmap({
                        when {
                            entry.filePath != null -> File(entry.filePath).inputStream()
                            entry.contentUri != null -> contentResolver.openInputStream(entry.contentUri)
                            else -> null
                        }
                    })
                }
            } else {
                null
            }

            val primaryPair: Pair<String?, String> = when {
                entry.isDir -> null to "#24324D"
                canQuickUpload -> "↑" to "#2563EB"
                entry.isApk -> "Install" to "#16A34A"
                else -> "Open" to "#24324D"
            }

            val detailButtons = mutableListOf<Pair<String, () -> Unit>>()
            if (entry.isDir) {
                detailButtons.add("Open" to { openLocalDirectory(loc, entry) })
            } else {
                if (canQuickUpload) {
                    detailButtons.add("↑ Upload" to { uploadLocalEntryToRemote(entry) })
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
                showMoreButton = true,
                thumbKey = thumbKey,
                thumbLoader = thumbLoader,
                onTap = {
                    if (entry.isDir) {
                        openLocalDirectory(loc, entry)
                    } else {
                        showLocalEntryActions(entry)
                    }
                },
                onPrimaryClick = if (entry.isDir) null else {
                    {
                        when {
                            canQuickUpload -> uploadLocalEntryToRemote(entry)
                            entry.isApk -> installLocalApk(entry)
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
                        title = "Upload to Remote",
                        subtitle = "Queue upload to $remoteLabel",
                        accentHex = "#172554",
                        strokeHex = "#2563EB",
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
        val input = EditText(this).apply {
            hint = "Folder name"
            setSingleLine(true)
        }
        AlertDialog.Builder(this)
            .setTitle("New Local Folder")
            .setView(input)
            .setPositiveButton("Create") { _, _ ->
                val name = input.text.toString().trim()
                if (name.isEmpty()) return@setPositiveButton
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
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showLocalRenameDialog(entry: LocalEntry) {
        val input = EditText(this).apply {
            setText(entry.name)
            setSingleLine(true)
            setSelection(0, entry.name.length)
        }
        AlertDialog.Builder(this)
            .setTitle("Rename")
            .setView(input)
            .setPositiveButton("Rename") { _, _ ->
                val newName = input.text.toString().trim()
                if (newName.isEmpty() || newName == entry.name) return@setPositiveButton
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
            .setNegativeButton("Cancel", null)
            .show()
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

        actions.add(
            SheetAction(
                icon = "📂",
                title = "Pick Custom Folder (SAF)",
                subtitle = "Choose any folder or SD card via system picker",
                isSelected = (dest.backend == LocalBackend.SAF_TREE),
                onClick = { openTreeLauncher.launch(null) },
            ),
        )

        if (!hasAllFiles) {
            actions.add(
                SheetAction(
                    icon = "🔓",
                    title = "Enable Full Storage Access",
                    subtitle = "Browse & manage all folders in Internal Storage",
                    onClick = { requestAllFilesPermission() },
                ),
            )
        } else {
            actions.add(
                SheetAction(
                    icon = "📱",
                    title = "Browse Internal Storage Root",
                    subtitle = "Jump to /storage/emulated/0",
                    isSelected = (dest.backend == LocalBackend.ALL_FILES && activeTab == FileTab.LOCAL &&
                        currentLocalLocation?.fileDir?.absolutePath == LocalStorageManager.storageRootDir().absolutePath),
                    onClick = {
                        safNavStack.clear()
                        val root = LocalStorageManager.storageRootDir()
                        currentLocalLocation = LocalLocation(
                            backend = LocalBackend.ALL_FILES,
                            displayPath = "Internal Storage/",
                            fileDir = root,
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

        val curLoc = currentLocalLocation
        if (activeTab == FileTab.LOCAL && curLoc != null &&
            !LocalStorageManager.isSameLocation(curLoc, dest)
        ) {
            actions.add(
                SheetAction(
                    icon = "🎯",
                    title = "Set Current Folder as Target",
                    subtitle = "Save future downloads into ${curLoc.displayPath}",
                    accentHex = "#0F291E",
                    strokeHex = "#166534",
                    onClick = { setCurrentLocalAsTarget() },
                ),
            )
        }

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
                    allFilesSettingsLauncher.launch(intent)
                } catch (_: Exception) {
                    try {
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

    private fun loadRemoteList(path: String) {
        currentRemotePath = path.trim('/')
        runOnUiThread {
            if (activeTab == FileTab.REMOTE) {
                pathBreadcrumb.text = "/" + currentRemotePath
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
                        currentAuthError = null
                        currentEntries = parsed
                        currentAccessMode = mode
                        if (isConnectedSession) {
                            sessionHostText.text = "● $connectedHost"
                            sessionHostText.setTextColor(Color.parseColor("#22C55E"))
                            startSessionWatcher()
                        }
                        if (activeTab == FileTab.REMOTE) {
                            updateAccessBadge(mode)
                            renderRemoteEntries()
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
                    Thread.sleep(500L * (attempt + 1))
                }
            }
            val finalAe = fetchClientAuthError()
            if (finalAe != null) {
                TransferManager.appendClientLog(applicationContext, "Access declined ($currentRemotePath): ${finalAe.optString("code")}")
                runOnUiThread { handleAuthDeclined(finalAe) }
                return@thread
            }
            val errMsg = lastErr?.message ?: "Connection failed"
            TransferManager.appendClientLog(applicationContext, "List error ($currentRemotePath): $errMsg")
            runOnUiThread {
                if (activeTab == FileTab.REMOTE) {
                    sessionStatusText.text = "Load error: $errMsg"
                    fileListContainer.removeAllViews()
                    fileListContainer.addView(TextView(this).apply {
                        text = "Failed to load folder: $errMsg\n\nTap Refresh to retry."
                        textSize = 14f
                        setTextColor(Color.parseColor("#FCA5A5"))
                        setPadding(16, 24, 16, 24)
                    })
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

        val displayItems = sorted.map { entry ->
            val rel = joinRel(currentRemotePath, entry.name)
            val isDir = (entry.type == "dir")
            val downloadUrl = if (isDir) {
                "$fileShareUrl/api/download-zip?path=" + Uri.encode(rel)
            } else {
                "$fileShareUrl/api/download?path=" + Uri.encode(rel)
            }

            val detailButtons = mutableListOf<Pair<String, () -> Unit>>()
            if (isDir) {
                detailButtons.add("Open" to { openRemoteDirectory(rel) })
                detailButtons.add("🗜️ .zip" to { queueDownload(downloadUrl) })
            } else {
                detailButtons.add("↓ Download" to { queueDownload(downloadUrl) })
            }
            detailButtons.add("Actions ▾" to { showEntryActions(entry) })

            DisplayFileItem(
                name = entry.name,
                isDir = isDir,
                sizeBytes = entry.size,
                mtimeMs = entry.mtimeMs,
                isApk = entry.isApk,
                icon = iconForEntry(entry),
                typeLabel = typeLabelFor(entry.name, isDir, entry.isApk),
                detailSubline = "Remote: /$rel",
                primaryLabel = if (isDir) ".zip" else "↓",
                primaryBgHex = if (isDir) "#24324D" else "#2563EB",
                showMoreButton = true,
                onTap = {
                    if (isDir) {
                        openRemoteDirectory(rel)
                    } else {
                        showEntryActions(entry)
                    }
                },
                onPrimaryClick = { queueDownload(downloadUrl) },
                onMoreClick = { showEntryActions(entry) },
                detailButtons = detailButtons,
            )
        }

        val emptyMsg = if (currentEntries.isEmpty()) "Folder is empty." else "No matching files."
        FileViewUi.renderFileItems(this, fileListContainer, displayItems, viewMode, emptyMsg)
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
                    icon = "🗜️",
                    title = "Download as .zip",
                    subtitle = "Archive and queue download to device",
                    accentHex = "#172554",
                    strokeHex = "#2563EB",
                    onClick = { queueDownload("$fileShareUrl/api/download-zip?path=" + Uri.encode(rel)) },
                ),
            )
        } else {
            val dlSubtitle = if (entry.isApk) {
                "Queue download & prompt SHA-256 install check"
            } else {
                "Queue 3-channel download to ${LocalStorageManager.getActiveDestination(applicationContext).displayPath}"
            }
            actions.add(
                SheetAction(
                    icon = "↓",
                    title = "Download File",
                    subtitle = dlSubtitle,
                    accentHex = "#172554",
                    strokeHex = "#2563EB",
                    onClick = { queueDownload("$fileShareUrl/api/download?path=" + Uri.encode(rel)) },
                ),
            )
        }

        if (currentAccessMode == "full") {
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
        val input = EditText(this).apply {
            hint = "Folder name"
            setSingleLine(true)
        }
        AlertDialog.Builder(this)
            .setTitle("New Folder")
            .setMessage("Create inside /${currentRemotePath}")
            .setView(input)
            .setPositiveButton("Create") { _, _ ->
                val name = input.text.toString().trim()
                if (name.isBlank()) return@setPositiveButton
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
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showRenameDialog(entry: RemoteEntry) {
        val input = EditText(this).apply {
            setText(entry.name)
            setSingleLine(true)
            setSelection(entry.name.length)
        }
        AlertDialog.Builder(this)
            .setTitle("Rename")
            .setView(input)
            .setPositiveButton("Rename") { _, _ ->
                val newName = input.text.toString().trim()
                if (newName.isBlank() || newName == entry.name) return@setPositiveButton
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
            .setNegativeButton("Cancel", null)
            .show()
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

    private fun apiCall(method: String, path: String, body: JSONObject? = null, token: String? = authToken): Pair<Int, JSONObject> {
        val conn = (URL("$baseUrl$path").openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 5000
            readTimeout = 15000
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
                val (code, json) = apiCall("GET", "/api/status")
                runOnUiThread {
                    if (code == 200 && json.optBoolean("ok")) {
                        val pk = json.optString("publicKeyHex", "")
                        if (pk.isNotBlank()) {
                            devicePublicKeyHex = pk
                            updateConnectKeyChip()
                        }
                        val state = json.optString("state", "idle")
                        val ae = json.optJSONObject("authError")
                        pinRow.visibility = View.GONE
                        if (state == "declined" && ae != null) {
                            statusText.text = "⛔ ${ae.optString("title", "Access Declined")}: ${ae.optString("message", "")}"
                        } else if (state == "connected") {
                            val host = json.optString("hostName", "Peer")
                            showSessionPage(host, connectedTargets)
                        } else {
                            statusText.text = "Ready. Tap a saved device or scan QR code."
                        }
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

    private fun previewPairing(raw: String) {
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
                        AlertDialog.Builder(this)
                            .setTitle("Connect to $host?")
                            .setMessage("Targets:\n" + names.joinToString("\n") { "  • $it" })
                            .setPositiveButton("Connect") { _, _ ->
                                savePeer(host, raw, summary)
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
                AlertDialog.Builder(this)
                    .setTitle("Transfer & Diagnostic Logs")
                    .setMessage(fullText)
                    .setNeutralButton("Copy Logs") { _, _ ->
                        val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
                        cm.setPrimaryClip(android.content.ClipData.newPlainText("p2pbeam logs", fullText))
                        Toast.makeText(this, "Logs copied", Toast.LENGTH_SHORT).show()
                    }
                    .setPositiveButton("Close", null)
                    .show()
            }
        }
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
        stopSessionWatcher()
        TransferManager.cancelAll(applicationContext)
        sessionStatusText.text = "Disconnecting..."
        thread {
            try {
                apiCall("POST", "/api/disconnect", JSONObject())
            } catch (_: Exception) {}
            runOnUiThread {
                currentEntries = emptyList()
                fileListContainer.removeAllViews()
                currentRemotePath = ""
                pairInput.setText("")
                statusText.text = "Disconnected. Tap a saved device or scan QR."
                showConnectPage()
            }
        }
    }

    private fun ensureCameraAndScan() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            launchScanner()
        } else {
            cameraPermLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    private fun launchScanner() {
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

    private fun confirmApkInstall(apkFile: File, sha256: String) {
        AlertDialog.Builder(this)
            .setTitle("Install APK?")
            .setMessage("File: ${apkFile.name}\nSHA-256: $sha256\n\nVerify this checksum matches the sender before installing.")
            .setPositiveButton("Install") { _, _ ->
                val uri = FileProvider.getUriForFile(this, "${packageName}.fileprovider", apkFile)
                val install = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, "application/vnd.android.package-archive")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                startActivity(install)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }
}
