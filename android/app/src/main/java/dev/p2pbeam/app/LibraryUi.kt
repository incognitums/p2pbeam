package dev.p2pbeam.app

import android.annotation.SuppressLint
import android.app.Activity
import androidx.appcompat.app.AlertDialog
import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.provider.Settings
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.widget.NestedScrollView
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.Collections
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

internal data class PlaylistRowItem(
    val id: String,
    val title: String,
    val meta: String,
    val isActive: Boolean = false,
)

internal class DraggableTrackList(
    private val activity: Activity,
    private val onTapIndex: (Int) -> Unit,
    private val onRemoveIndex: (Int) -> Unit,
    private val onCommitOrder: (List<String>) -> Unit,
    private val onDragStateChanged: ((Boolean) -> Unit)? = null,
) {
    private val items = mutableListOf<PlaylistRowItem>()
    private var isDragging = false
    private var dragMoved = false

    private fun dp(v: Int): Int = FileViewUi.dp(activity, v)

    private fun cardBg(isActive: Boolean, isDragged: Boolean): GradientDrawable {
        return GradientDrawable().apply {
            setColor(
                Color.parseColor(
                    when {
                        isDragged -> "#1E3A5F"
                        isActive -> "#172554"
                        else -> "#11192B"
                    },
                ),
            )
            setStroke(
                dp(if (isDragged) 2 else 1),
                Color.parseColor(
                    when {
                        isDragged -> "#60A5FA"
                        isActive -> "#38BDF8"
                        else -> "#1E293B"
                    },
                ),
            )
            cornerRadius = dp(12).toFloat()
        }
    }

    private inner class Holder(
        val card: LinearLayout,
        val badgeTv: TextView,
        val titleTv: TextView,
        val metaTv: TextView,
        val handleTv: TextView,
        val removeTv: TextView,
    ) : RecyclerView.ViewHolder(card)

    private lateinit var touchHelper: ItemTouchHelper

    private val adapter = object : RecyclerView.Adapter<Holder>() {
        override fun getItemCount(): Int = items.size

        @SuppressLint("ClickableViewAccessibility")
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val card = LinearLayout(parent.context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(10), dp(10), dp(8), dp(10))
                isClickable = true
                isFocusable = true
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = dp(7) }
            }
            val badgeTv = TextView(parent.context).apply {
                setTypeface(typeface, Typeface.BOLD)
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(dp(32), dp(32)).apply { marginEnd = dp(10) }
            }
            val titleTv = TextView(parent.context).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.MIDDLE
            }
            val metaTv = TextView(parent.context).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            }
            val textCol = LinearLayout(parent.context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(6)
                }
                addView(titleTv)
                addView(metaTv)
            }
            val handleTv = TextView(parent.context).apply {
                text = "⠿"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
                setTextColor(Color.parseColor("#64748B"))
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(dp(28), dp(34)).apply { leftMargin = dp(2) }
            }
            val removeTv = TextView(parent.context).apply {
                text = "✕"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(Color.parseColor("#FCA5A5"))
                gravity = Gravity.CENTER
                background = FileViewUi.ripplePill("#1E293B", dp(8).toFloat())
                isClickable = true
                isFocusable = true
                layoutParams = LinearLayout.LayoutParams(dp(28), dp(30)).apply { leftMargin = dp(4) }
            }

            card.addView(badgeTv)
            card.addView(textCol)
            card.addView(handleTv)
            card.addView(removeTv)

            val holder = Holder(card, badgeTv, titleTv, metaTv, handleTv, removeTv)
            card.setOnClickListener {
                val pos = holder.adapterPosition
                if (pos != RecyclerView.NO_POSITION) onTapIndex(pos)
            }
            removeTv.setOnClickListener {
                val pos = holder.adapterPosition
                if (pos != RecyclerView.NO_POSITION) onRemoveIndex(pos)
            }
            handleTv.setOnTouchListener { _, event ->
                if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                    recyclerView.parent?.requestDisallowInterceptTouchEvent(true)
                    touchHelper.startDrag(holder)
                }
                true
            }
            return holder
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val row = items[position]
            holder.card.background = cardBg(row.isActive, isDragged = false)
            holder.card.scaleX = 1f
            holder.card.scaleY = 1f
            holder.card.alpha = 1f
            holder.card.elevation = 0f

            holder.badgeTv.text = if (row.isActive) "▶" else String.format(Locale.US, "%02d", position + 1)
            holder.badgeTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, if (row.isActive) 13f else 11.5f)
            holder.badgeTv.setTextColor(Color.parseColor(if (row.isActive) "#FFFFFF" else "#94A3B8"))
            holder.badgeTv.background = GradientDrawable().apply {
                setColor(Color.parseColor(if (row.isActive) "#2563EB" else "#1E293B"))
                cornerRadius = dp(8).toFloat()
            }

            holder.titleTv.text = row.title
            holder.titleTv.setTypeface(null, if (row.isActive) Typeface.BOLD else Typeface.NORMAL)
            holder.titleTv.setTextColor(Color.parseColor(if (row.isActive) "#FFFFFF" else "#E2E8F0"))

            if (row.meta.isNotEmpty()) {
                holder.metaTv.visibility = View.VISIBLE
                holder.metaTv.text = row.meta
                holder.metaTv.setTextColor(Color.parseColor(if (row.isActive) "#38BDF8" else "#64748B"))
            } else {
                holder.metaTv.visibility = View.GONE
            }
        }
    }

    private val layoutManager = LinearLayoutManager(activity)

    val recyclerView: RecyclerView = RecyclerView(activity).apply {
        layoutManager = this@DraggableTrackList.layoutManager
        adapter = this@DraggableTrackList.adapter
        clipToPadding = false
        overScrollMode = View.OVER_SCROLL_ALWAYS
    }

    init {
        val callback = object : ItemTouchHelper.SimpleCallback(
            ItemTouchHelper.UP or ItemTouchHelper.DOWN,
            0,
        ) {
            override fun isLongPressDragEnabled(): Boolean = true
            override fun isItemViewSwipeEnabled(): Boolean = false

            override fun onMove(
                rv: RecyclerView,
                source: RecyclerView.ViewHolder,
                target: RecyclerView.ViewHolder,
            ): Boolean {
                val from = source.adapterPosition
                val to = target.adapterPosition
                if (from == RecyclerView.NO_POSITION || to == RecyclerView.NO_POSITION || from == to) {
                    return false
                }
                if (from < to) {
                    for (i in from until to) Collections.swap(items, i, i + 1)
                } else {
                    for (i in from downTo to + 1) Collections.swap(items, i, i - 1)
                }
                dragMoved = true
                adapter.notifyItemMoved(from, to)
                return true
            }

            override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) {}

            override fun onSelectedChanged(viewHolder: RecyclerView.ViewHolder?, actionState: Int) {
                super.onSelectedChanged(viewHolder, actionState)
                if (actionState == ItemTouchHelper.ACTION_STATE_DRAG && viewHolder is Holder) {
                    isDragging = true
                    dragMoved = false
                    recyclerView.parent?.requestDisallowInterceptTouchEvent(true)
                    onDragStateChanged?.invoke(true)
                    viewHolder.itemView.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                    val pos = viewHolder.adapterPosition
                    val isActive = pos in items.indices && items[pos].isActive
                    viewHolder.card.background = cardBg(isActive, isDragged = true)
                    viewHolder.card.scaleX = 1.02f
                    viewHolder.card.scaleY = 1.02f
                    viewHolder.card.alpha = 0.95f
                    viewHolder.card.elevation = dp(8).toFloat()
                } else if (actionState == ItemTouchHelper.ACTION_STATE_IDLE) {
                    recyclerView.parent?.requestDisallowInterceptTouchEvent(false)
                }
            }

            override fun clearView(rv: RecyclerView, viewHolder: RecyclerView.ViewHolder) {
                super.clearView(rv, viewHolder)
                if (viewHolder is Holder) {
                    val pos = viewHolder.adapterPosition
                    val isActive = pos in items.indices && items[pos].isActive
                    viewHolder.card.background = cardBg(isActive, isDragged = false)
                    viewHolder.card.scaleX = 1f
                    viewHolder.card.scaleY = 1f
                    viewHolder.card.alpha = 1f
                    viewHolder.card.elevation = 0f
                }
                isDragging = false
                recyclerView.parent?.requestDisallowInterceptTouchEvent(false)
                onDragStateChanged?.invoke(false)
                if (dragMoved) {
                    dragMoved = false
                    adapter.notifyItemRangeChanged(0, items.size)
                    onCommitOrder(items.map { it.id })
                }
            }
        }
        touchHelper = ItemTouchHelper(callback).apply { attachToRecyclerView(recyclerView) }
    }

    @SuppressLint("NotifyDataSetChanged")
    fun submit(newItems: List<PlaylistRowItem>) {
        if (isDragging || items == newItems) return
        items.clear()
        items.addAll(newItems)
        adapter.notifyDataSetChanged()
    }

    fun scrollToIndex(index: Int) {
        if (index !in items.indices) return
        recyclerView.post {
            layoutManager.scrollToPositionWithOffset(index, dp(24))
        }
    }
}

object LibraryUi {

    private fun dp(context: Context, v: Int): Int = FileViewUi.dp(context, v)

    private fun resolveLocalMediaUri(context: Context, entry: LocalEntry): Uri? {
        val path = entry.filePath?.takeIf { it.isNotBlank() }
        if (path != null) {
            val f = File(path)
            if (f.isFile) return Uri.fromFile(f)
        }
        return runCatching { LocalStorageManager.getSharableUri(context, entry) }.getOrNull() ?: entry.contentUri
    }

    private fun toLocalSavedTrack(context: Context, loc: LocalLocation, entry: LocalEntry): SavedTrackItem? {
        val uri = resolveLocalMediaUri(context, entry) ?: return null
        val idKey = entry.filePath ?: entry.contentUri?.toString() ?: entry.name
        return SavedTrackItem(
            id = "local:$idKey",
            title = entry.name,
            subtitle = "Local · ${loc.displayPath}",
            isRemote = false,
            localUri = uri.toString(),
            localFilePath = entry.filePath.orEmpty(),
            fileSize = entry.size,
        )
    }

    private fun joinRel(base: String, name: String): String {
        val b = base.trim('/')
        return if (b.isEmpty()) name else "$b/$name"
    }

    private fun toRemoteSavedTrack(hostName: String, folderRel: String, entry: RemoteEntry): SavedTrackItem {
        val itemRel = joinRel(folderRel, entry.name)
        val cleanFolder = folderRel.trim('/')
        val folderLabel = "$hostName · ${if (cleanFolder.isEmpty()) "/" else "/$cleanFolder"}"
        return SavedTrackItem(
            id = "remote:$hostName:$itemRel",
            title = entry.name,
            subtitle = folderLabel,
            isRemote = true,
            hostName = hostName,
            remoteRelPath = itemRel,
            fileSize = entry.size,
        )
    }

    fun collectLocalFolderAudioTracks(
        context: Context,
        location: LocalLocation,
        maxTracks: Int = 500,
    ): List<SavedTrackItem> {
        val out = ArrayList<SavedTrackItem>()
        val directEntries = LocalStorageManager.listEntries(context, location)
        val directAudio = directEntries
            .filter { !it.isDir && FilePreviewUi.isAudioFile(it.name, it.mimeType) }
            .sortedBy { it.name.lowercase(Locale.ROOT) }
        for (item in directAudio) {
            toLocalSavedTrack(context, location, item)?.let {
                out.add(it)
                if (out.size >= maxTracks) return out
            }
        }
        if (out.isNotEmpty()) return out

        fun scanSubdirs(curLoc: LocalLocation, entries: List<LocalEntry>, depth: Int) {
            if (depth > 3 || out.size >= maxTracks) return
            val dirs = entries.filter { it.isDir }.sortedBy { it.name.lowercase(Locale.ROOT) }
            for (dir in dirs) {
                if (out.size >= maxTracks) return
                val childLoc = LocalStorageManager.buildChildLocation(context, curLoc, dir) ?: continue
                val childEntries = LocalStorageManager.listEntries(context, childLoc)
                val audio = childEntries
                    .filter { !it.isDir && FilePreviewUi.isAudioFile(it.name, it.mimeType) }
                    .sortedBy { it.name.lowercase(Locale.ROOT) }
                for (item in audio) {
                    toLocalSavedTrack(context, childLoc, item)?.let {
                        out.add(it)
                        if (out.size >= maxTracks) return
                    }
                }
                if (depth < 3 && out.size < maxTracks) {
                    scanSubdirs(childLoc, childEntries, depth + 1)
                }
            }
        }
        scanSubdirs(location, directEntries, 1)
        return out
    }

    fun fetchRemoteListEntries(fileShareUrl: String, remotePath: String): List<RemoteEntry> {
        val cleanBase = fileShareUrl.trimEnd('/')
        if (cleanBase.isBlank()) return emptyList()
        val u = "$cleanBase/api/list?path=" + Uri.encode(remotePath.trim('/'))
        val conn = (URL(u).openConnection() as HttpURLConnection).apply {
            connectTimeout = 5000
            readTimeout = 20000
            setRequestProperty("Connection", "close")
        }
        try {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader()?.readText().orEmpty()
            val json = JSONObject(body)
            if (code !in 200..299 || !json.optBoolean("ok")) {
                throw IllegalStateException(json.optString("error", "HTTP $code"))
            }
            val arr = json.optJSONArray("entries") ?: JSONArray()
            val parsed = ArrayList<RemoteEntry>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                parsed.add(
                    RemoteEntry(
                        name = o.optString("name", ""),
                        type = o.optString("type", "file"),
                        size = o.optLong("size", 0L),
                        mtimeMs = o.optLong("mtimeMs", 0L),
                        isApk = o.optBoolean("isApk", false),
                    ),
                )
            }
            return parsed
        } finally {
            runCatching { conn.disconnect() }
        }
    }

    fun collectRemoteFolderAudioTracks(
        fileShareUrl: String,
        hostName: String,
        remotePath: String,
        maxTracks: Int = 500,
    ): List<SavedTrackItem> {
        val cleanPath = remotePath.trim('/')
        val out = ArrayList<SavedTrackItem>()
        val directEntries = fetchRemoteListEntries(fileShareUrl, cleanPath)
        val directAudio = directEntries
            .filter { it.type != "dir" && FilePreviewUi.isAudioFile(it.name) }
            .sortedBy { it.name.lowercase(Locale.ROOT) }
        for (item in directAudio) {
            out.add(toRemoteSavedTrack(hostName, cleanPath, item))
            if (out.size >= maxTracks) return out
        }
        if (out.isNotEmpty()) return out

        val dirs = directEntries
            .filter { it.type == "dir" }
            .sortedBy { it.name.lowercase(Locale.ROOT) }
            .take(20)
        for (dir in dirs) {
            if (out.size >= maxTracks) return out
            val childPath = joinRel(cleanPath, dir.name)
            val childEntries = runCatching { fetchRemoteListEntries(fileShareUrl, childPath) }.getOrNull() ?: continue
            val audio = childEntries
                .filter { it.type != "dir" && FilePreviewUi.isAudioFile(it.name) }
                .sortedBy { it.name.lowercase(Locale.ROOT) }
            for (item in audio) {
                out.add(toRemoteSavedTrack(hostName, childPath, item))
                if (out.size >= maxTracks) return out
            }
        }
        return out
    }

    private fun createSheetBase(
        activity: Activity,
        title: String,
        subtitle: String,
        headerExtra: View? = null,
    ): Triple<BottomSheetDialog, LinearLayout, LinearLayout> {
        val d = { v: Int -> dp(activity, v) }
        val dlg = BottomSheetDialog(activity)
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = FileViewUi.topRoundedBg("#0F172A", "#24324D", d(22).toFloat())
            setPadding(d(16), d(10), d(16), d(16))
        }
        root.addView(View(activity).apply {
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#475569"))
                cornerRadius = d(3).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(d(42), d(4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = d(12)
            }
        })

        val hdrRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(d(4), 0, d(4), d(12))
        }
        val hdrCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = d(8)
            }
        }
        hdrCol.addView(TextView(activity).apply {
            text = title
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16.5f)
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#F1F5F9"))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        if (subtitle.isNotBlank()) {
            hdrCol.addView(TextView(activity).apply {
                text = subtitle
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setTextColor(Color.parseColor("#94A3B8"))
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.MIDDLE
            })
        }
        hdrRow.addView(hdrCol)
        if (headerExtra != null) {
            hdrRow.addView(headerExtra)
        }
        hdrRow.addView(
            FileViewUi.pillButton(
                context = activity,
                text = "✕",
                bgHex = "#1E293B",
                textColorHex = "#E2E8F0",
                textSizeSp = 13f,
                padHDp = 10,
                padVDp = 6,
                radiusDp = 16,
                bold = true,
            ) { dlg.dismiss() },
        )
        root.addView(hdrRow)

        val maxH = (activity.resources.displayMetrics.heightPixels * 0.68f).toInt()
        val scroll = NestedScrollView(activity).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        val contentCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        scroll.addView(contentCol)
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, maxH))
        dlg.setOnShowListener {
            dlg.behavior.skipCollapsed = true
            dlg.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        }
        return Triple(dlg, root, contentCol)
    }

    private fun sectionHeader(context: Context, text: String, rightAction: View? = null): LinearLayout {
        val d = { v: Int -> dp(context, v) }
        return LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(d(4), d(10), d(4), d(6))
            addView(TextView(context).apply {
                this.text = text
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(Color.parseColor("#94A3B8"))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            if (rightAction != null) addView(rightAction)
        }
    }

    fun showBookmarksHistorySheet(
        activity: Activity,
        currentShortcut: FolderShortcut?,
        connectedHost: String,
        isConnected: Boolean,
        onOpenShortcut: (FolderShortcut) -> Unit,
        onOpenPlaylists: (() -> Unit)? = null,
    ) {
        val d = { v: Int -> dp(activity, v) }
        val bookmarks = LibraryStore.listBookmarks(activity)
        val history = LibraryStore.listHistory(activity)
        val sub = if (currentShortcut != null) {
            "Current: ${currentShortcut.displayPath}"
        } else {
            "Jump quickly to saved or recent folders"
        }
        var headerPlaylistsBtn: View? = null
        val (dlg, root, col) = createSheetBase(
            activity,
            "Folders & Bookmarks",
            sub,
            headerPlaylistsBtn,
        )
        if (onOpenPlaylists != null) {
            val playlistsBtn = FileViewUi.pillButton(
                context = activity,
                text = "🎵 Playlists",
                bgHex = "#1E293B",
                textColorHex = "#E2E8F0",
                textSizeSp = 12f,
                padHDp = 10,
                padVDp = 6,
                radiusDp = 12,
                bold = true,
            ) {
                dlg.dismiss()
                onOpenPlaylists()
            }.apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { marginEnd = d(6) }
            }
            val hdrRow = root.getChildAt(1) as? LinearLayout
            hdrRow?.addView(playlistsBtn, (hdrRow.childCount - 1).coerceAtLeast(0))
        }

        if (currentShortcut != null) {
            val isBm = bookmarks.any { it.id == currentShortcut.id }
            val toggleBtn = FileViewUi.pillButton(
                context = activity,
                text = if (isBm) "★ Bookmarked — Tap to remove" else "⭐ Bookmark Current Folder",
                bgHex = if (isBm) "#1E3A5F" else "#1E293B",
                textColorHex = if (isBm) "#FDE68A" else "#E2E8F0",
                textSizeSp = 13f,
                padHDp = 14,
                padVDp = 10,
                radiusDp = 12,
                bold = true,
            ) {
                val added = LibraryStore.toggleBookmark(activity, currentShortcut)
                Toast.makeText(
                    activity,
                    if (added) "Bookmarked ${currentShortcut.label}" else "Removed bookmark",
                    Toast.LENGTH_SHORT,
                ).show()
                dlg.dismiss()
                showBookmarksHistorySheet(activity, currentShortcut, connectedHost, isConnected, onOpenShortcut)
            }.apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = d(8) }
            }
            col.addView(toggleBtn)
        }

        fun shortcutCard(sc: FolderShortcut, showRemove: Boolean): LinearLayout {
            val hostTag = if (sc.isRemote) "Remote: ${sc.hostName.ifBlank { "Peer" }}" else "Local"
            val remoteReachable = !sc.isRemote || (isConnected && (sc.hostName.isBlank() || sc.hostName == connectedHost))
            val card = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(d(12), d(10), d(10), d(10))
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#11192B"))
                    setStroke(d(1), Color.parseColor("#1E293B"))
                    cornerRadius = d(12).toFloat()
                }
                isClickable = true
                isFocusable = true
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = d(6) }
                setOnClickListener {
                    if (!remoteReachable) {
                        Toast.makeText(activity, "Connect to ${sc.hostName.ifBlank { "peer" }} first", Toast.LENGTH_SHORT).show()
                        return@setOnClickListener
                    }
                    dlg.dismiss()
                    onOpenShortcut(sc)
                }
            }
            card.addView(TextView(activity).apply {
                text = if (sc.isRemote) "☁️" else "📁"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
                setPadding(0, 0, d(10), 0)
            })
            val textCol = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            textCol.addView(TextView(activity).apply {
                text = sc.label
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(Color.parseColor(if (remoteReachable) "#F1F5F9" else "#64748B"))
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
            textCol.addView(TextView(activity).apply {
                text = "$hostTag · ${sc.displayPath}"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                setTextColor(Color.parseColor("#94A3B8"))
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.MIDDLE
            })
            card.addView(textCol)
            if (showRemove) {
                card.addView(
                    FileViewUi.pillButton(
                        context = activity,
                        text = "✕",
                        bgHex = "#1E293B",
                        textColorHex = "#94A3B8",
                        textSizeSp = 12f,
                        padHDp = 9,
                        padVDp = 6,
                        radiusDp = 8,
                        bold = true,
                    ) {
                        LibraryStore.removeBookmark(activity, sc.id)
                        dlg.dismiss()
                        showBookmarksHistorySheet(activity, currentShortcut, connectedHost, isConnected, onOpenShortcut)
                    }.apply {
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                        ).apply { leftMargin = d(8) }
                    },
                )
            }
            return card
        }

        col.addView(sectionHeader(activity, "⭐ Bookmarks (${bookmarks.size})"))
        if (bookmarks.isEmpty()) {
            col.addView(TextView(activity).apply {
                text = "No bookmarks yet. Tap 'Bookmark Current Folder' above."
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                setTextColor(Color.parseColor("#64748B"))
                setPadding(d(6), d(2), d(6), d(10))
            })
        } else {
            bookmarks.forEach { col.addView(shortcutCard(it, showRemove = true)) }
        }

        val clearBtn = if (history.isNotEmpty()) {
            FileViewUi.pillButton(
                context = activity,
                text = "Clear",
                bgHex = "#1E293B",
                textColorHex = "#94A3B8",
                textSizeSp = 11f,
                padHDp = 8,
                padVDp = 4,
                radiusDp = 8,
                bold = true,
            ) {
                LibraryStore.clearHistory(activity)
                dlg.dismiss()
                showBookmarksHistorySheet(activity, currentShortcut, connectedHost, isConnected, onOpenShortcut)
            }
        } else null

        col.addView(sectionHeader(activity, "🕒 Recent Folders (${history.size})", clearBtn))
        if (history.isEmpty()) {
            col.addView(TextView(activity).apply {
                text = "Opened folders will appear here automatically."
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                setTextColor(Color.parseColor("#64748B"))
                setPadding(d(6), d(2), d(6), d(10))
            })
        } else {
            history.forEach { col.addView(shortcutCard(it, showRemove = false)) }
        }

        dlg.setContentView(root)
        dlg.show()
    }

    fun showAddToPlaylistSheet(
        activity: Activity,
        tracksToAdd: List<SavedTrackItem>,
        itemLabel: String,
    ) {
        if (tracksToAdd.isEmpty()) {
            Toast.makeText(activity, "No audio tracks found to add", Toast.LENGTH_SHORT).show()
            return
        }
        val playlists = LibraryStore.listPlaylists(activity)
        val actions = mutableListOf<SheetAction>()
        actions.add(
            SheetAction(
                icon = "➕",
                title = "New Playlist",
                subtitle = "Create playlist & add ${tracksToAdd.size} track(s)",
                accentHex = "#0C2340",
                strokeHex = "#2563EB",
                onClick = {
                    promptTextDialog(activity, "New Playlist", "", "Playlist name") { name ->
                        val pl = LibraryStore.createPlaylist(activity, name, tracksToAdd)
                        Toast.makeText(activity, "Added ${pl.tracks.size} track(s) to ${pl.name}", Toast.LENGTH_SHORT).show()
                    }
                },
            ),
        )
        for (pl in playlists) {
            actions.add(
                SheetAction(
                    icon = "🎵",
                    title = pl.name,
                    subtitle = "${pl.tracks.size} track(s)",
                    onClick = {
                        val added = LibraryStore.addTracksToPlaylist(activity, pl.id, tracksToAdd)
                        val msg = if (added > 0) "Added $added track(s) to ${pl.name}" else "Already in ${pl.name}"
                        Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show()
                    },
                ),
            )
        }
        FileViewUi.showActionBottomSheet(
            context = activity,
            icon = "➕",
            title = "Add to Playlist",
            subtitle = itemLabel,
            actions = actions,
        )
    }

    fun showSortPickerSheet(
        activity: Activity,
        onPick: (PlaylistSortMode) -> Unit,
    ) {
        FileViewUi.showActionBottomSheet(
            context = activity,
            icon = "⇅",
            title = "Sort Playlist",
            subtitle = "Choose track order",
            actions = listOf(
                SheetAction(
                    icon = "🔤",
                    title = "Name (A → Z)",
                    subtitle = "Natural order: 1, 2, 10...",
                    onClick = { onPick(PlaylistSortMode.NAME_ASC) },
                ),
                SheetAction(
                    icon = "🔡",
                    title = "Name (Z → A)",
                    subtitle = "Reverse natural order",
                    onClick = { onPick(PlaylistSortMode.NAME_DESC) },
                ),
                SheetAction(
                    icon = "📦",
                    title = "Size (Largest first)",
                    subtitle = "Biggest audio files first",
                    onClick = { onPick(PlaylistSortMode.SIZE_DESC) },
                ),
                SheetAction(
                    icon = "🪶",
                    title = "Size (Smallest first)",
                    subtitle = "Smallest audio files first",
                    onClick = { onPick(PlaylistSortMode.SIZE_ASC) },
                ),
                SheetAction(
                    icon = "↕️",
                    title = "Reverse Current Order",
                    subtitle = "Flip track sequence top-to-bottom",
                    onClick = { onPick(PlaylistSortMode.REVERSE) },
                ),
            ),
        )
    }

    fun showMyPlaylistsSheet(
        activity: Activity,
        connectedHost: String,
        isConnected: Boolean,
        fileShareUrl: String,
        onPlayTracks: (List<AudioTrack>, Int, String?, String?) -> Unit,
        initialLocalLocation: LocalLocation? = null,
        initialRemotePath: String = "",
        preferRemote: Boolean = false,
    ) {
        val d = { v: Int -> dp(activity, v) }
        val playlists = LibraryStore.listPlaylists(activity)
        lateinit var dlgRef: BottomSheetDialog
        val newBtn = FileViewUi.pillButton(
            context = activity,
            text = "+ New",
            bgHex = "#2563EB",
            textColorHex = "#FFFFFF",
            textSizeSp = 12f,
            padHDp = 10,
            padVDp = 6,
            radiusDp = 10,
            bold = true,
        ) {
            promptTextDialog(activity, "New Playlist", "", "Playlist name") { name ->
                dlgRef.dismiss()
                val created = LibraryStore.createPlaylist(activity, name)
                showPlaylistDetailSheet(
                    activity,
                    created.id,
                    connectedHost,
                    isConnected,
                    fileShareUrl,
                    onPlayTracks,
                    initialLocalLocation = initialLocalLocation,
                    initialRemotePath = initialRemotePath,
                    preferRemote = preferRemote,
                ) {
                    showMyPlaylistsSheet(
                        activity,
                        connectedHost,
                        isConnected,
                        fileShareUrl,
                        onPlayTracks,
                        initialLocalLocation,
                        initialRemotePath,
                        preferRemote,
                    )
                }
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = d(6) }
        }

        val (dlg, root, col) = createSheetBase(
            activity,
            "My Playlists (${playlists.size})",
            "Play saved Local & Remote audio collections",
            newBtn,
        )
        dlgRef = dlg

        if (playlists.isEmpty()) {
            col.addView(TextView(activity).apply {
                text = "No playlists yet.\nTap '+ New' or use '⋮ -> Add to Playlist' on any audio file or folder."
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setTextColor(Color.parseColor("#94A3B8"))
                setPadding(d(6), d(16), d(6), d(16))
            })
        } else {
            for (pl in playlists) {
                val card = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(d(12), d(11), d(10), d(11))
                    background = GradientDrawable().apply {
                        setColor(Color.parseColor("#11192B"))
                        setStroke(d(1), Color.parseColor("#1E293B"))
                        cornerRadius = d(12).toFloat()
                    }
                    isClickable = true
                    isFocusable = true
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { bottomMargin = d(8) }
                    setOnClickListener {
                        dlg.dismiss()
                        showPlaylistDetailSheet(
                            activity,
                            pl.id,
                            connectedHost,
                            isConnected,
                            fileShareUrl,
                            onPlayTracks,
                            initialLocalLocation = initialLocalLocation,
                            initialRemotePath = initialRemotePath,
                            preferRemote = preferRemote,
                        ) {
                            showMyPlaylistsSheet(
                                activity,
                                connectedHost,
                                isConnected,
                                fileShareUrl,
                                onPlayTracks,
                                initialLocalLocation,
                                initialRemotePath,
                                preferRemote,
                            )
                        }
                    }
                }
                card.addView(TextView(activity).apply {
                    text = "🎵"
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
                    setPadding(0, 0, d(10), 0)
                })
                val textCol = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
                textCol.addView(TextView(activity).apply {
                    text = pl.name
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
                    setTypeface(typeface, Typeface.BOLD)
                    setTextColor(Color.parseColor("#F1F5F9"))
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                })
                val playbackState = LibraryStore.getPlaylistPlaybackState(activity, pl.id)
                val resumeIdx = if (playbackState != null) {
                    pl.tracks.indexOfFirst { it.id == playbackState.lastTrackId }
                } else {
                    -1
                }
                val remoteCount = pl.tracks.count { it.isRemote }
                val localCount = pl.tracks.size - remoteCount
                val mixTag = when {
                    pl.tracks.isEmpty() -> "Empty playlist"
                    remoteCount > 0 && localCount > 0 -> "${pl.tracks.size} tracks · Local & Remote"
                    remoteCount > 0 -> "${pl.tracks.size} tracks · Remote"
                    else -> "${pl.tracks.size} tracks · Local"
                }
                textCol.addView(TextView(activity).apply {
                    text = mixTag
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    setTextColor(Color.parseColor("#94A3B8"))
                })
                if (playbackState != null && resumeIdx >= 0) {
                    val posText = AudioPlayerManager.formatTimeMs(playbackState.lastPositionMs)
                    val posDur = if (playbackState.lastDurationMs > 0) {
                        "$posText / ${AudioPlayerManager.formatTimeMs(playbackState.lastDurationMs)}"
                    } else {
                        posText
                    }
                    textCol.addView(TextView(activity).apply {
                        text = "▶ Resume: ${playbackState.lastTrackTitle} · $posDur"
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                        setTextColor(Color.parseColor("#60A5FA"))
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                        setPadding(0, d(2), 0, 0)
                    })
                }
                card.addView(textCol)

                if (pl.tracks.isNotEmpty()) {
                    card.addView(
                        FileViewUi.pillButton(
                            context = activity,
                            text = "▶",
                            bgHex = "#2563EB",
                            textColorHex = "#FFFFFF",
                            textSizeSp = 12f,
                            padHDp = 11,
                            padVDp = 7,
                            radiusDp = 9,
                            bold = true,
                        ) {
                            playPlaylistItems(
                                activity,
                                pl.tracks,
                                if (resumeIdx >= 0) resumeIdx else 0,
                                connectedHost,
                                isConnected,
                                fileShareUrl,
                                pl.id,
                                pl.name,
                                onPlayTracks,
                            )
                            dlg.dismiss()
                        }.apply {
                            layoutParams = LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.WRAP_CONTENT,
                                ViewGroup.LayoutParams.WRAP_CONTENT,
                            ).apply { leftMargin = d(6) }
                        },
                    )
                }
                card.addView(
                    FileViewUi.pillButton(
                        context = activity,
                        text = "⋮",
                        bgHex = "#1E293B",
                        textColorHex = "#CBD5E1",
                        textSizeSp = 14f,
                        padHDp = 9,
                        padVDp = 6,
                        radiusDp = 9,
                        bold = true,
                    ) {
                        dlg.dismiss()
                        showPlaylistManageActions(activity, pl) {
                            showMyPlaylistsSheet(
                                activity,
                                connectedHost,
                                isConnected,
                                fileShareUrl,
                                onPlayTracks,
                                initialLocalLocation,
                                initialRemotePath,
                                preferRemote,
                            )
                        }
                    }.apply {
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                        ).apply { leftMargin = d(6) }
                    },
                )
                col.addView(card)
            }
        }
        dlg.setContentView(root)
        dlg.show()
    }

    private fun showPlaylistDetailSheet(
        activity: Activity,
        playlistId: String,
        connectedHost: String,
        isConnected: Boolean,
        fileShareUrl: String,
        onPlayTracks: (List<AudioTrack>, Int, String?, String?) -> Unit,
        initialLocalLocation: LocalLocation? = null,
        initialRemotePath: String = "",
        preferRemote: Boolean = false,
        onBackToList: () -> Unit,
    ) {
        val initialPl = LibraryStore.findPlaylist(activity, playlistId)
        if (initialPl == null) {
            onBackToList()
            return
        }
        val d = { v: Int -> dp(activity, v) }
        val dialog = Dialog(activity, android.R.style.Theme_Black_NoTitleBar)
        var returnOnDismiss = true

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#090D16"))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }

        val topBar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(d(16), d(10), d(16), d(8))
        }
        val btnBack = FileViewUi.pillButton(
            context = activity,
            text = "←",
            bgHex = "#162036",
            textColorHex = "#E2E8F0",
            textSizeSp = 18f,
            padHDp = 10,
            padVDp = 5,
            radiusDp = 12,
            bold = true,
            minWidthDp = 40,
            minHeightDp = 40,
        ) {
            returnOnDismiss = true
            dialog.dismiss()
        }
        val titleTv = TextView(activity).apply {
            text = initialPl.name
            setTextColor(Color.parseColor("#F8FAFC"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16.5f)
            setTypeface(typeface, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val subTv = TextView(activity).apply {
            text = "${initialPl.tracks.size} track(s)"
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            maxLines = 1
        }
        val titleCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = d(12)
                marginEnd = d(8)
            }
            addView(titleTv)
            addView(subTv)
        }

        lateinit var renderTracks: () -> Unit

        val btnManage = FileViewUi.pillButton(
            context = activity,
            text = "⋮",
            bgHex = "#162036",
            textColorHex = "#E2E8F0",
            textSizeSp = 17f,
            padHDp = 10,
            padVDp = 5,
            radiusDp = 12,
            bold = true,
            minWidthDp = 40,
            minHeightDp = 40,
        ) {
            val latest = LibraryStore.findPlaylist(activity, playlistId) ?: return@pillButton
            showPlaylistManageActions(activity, latest) {
                val after = LibraryStore.findPlaylist(activity, playlistId)
                if (after == null) {
                    returnOnDismiss = true
                    dialog.dismiss()
                } else {
                    titleTv.text = after.name
                    if (AudioPlayerManager.getState().activePlaylistId == after.id) {
                        AudioPlayerManager.attachPlaylist(after.id, after.name)
                    }
                    renderTracks()
                }
            }
        }
        topBar.addView(btnBack)
        topBar.addView(titleCol)
        topBar.addView(btnManage)
        root.addView(topBar)

        fun syncActivePlayerIfMatched(updatedPl: CustomPlaylist) {
            val st = AudioPlayerManager.getState()
            if (st.activePlaylistId == updatedPl.id) {
                val (resolved, _) = LibraryStore.resolvePlayableTracks(
                    updatedPl.tracks,
                    connectedHost,
                    isConnected,
                    fileShareUrl,
                )
                AudioPlayerManager.syncTracksFromPlaylist(resolved)
            }
        }

        fun openBrowsePicker() {
            showBrowseAudioToAddSheet(
                activity = activity,
                playlistId = playlistId,
                connectedHost = connectedHost,
                isConnected = isConnected,
                fileShareUrl = fileShareUrl,
                initialLocalLocation = initialLocalLocation,
                initialRemotePath = initialRemotePath,
                preferRemote = preferRemote,
            ) {
                LibraryStore.findPlaylist(activity, playlistId)?.let { syncActivePlayerIfMatched(it) }
                renderTracks()
            }
        }

        val btnAddTop = FileViewUi.pillButton(
            context = activity,
            text = "+ Add",
            bgHex = "#166534",
            textColorHex = "#FFFFFF",
            textSizeSp = 12f,
            padHDp = 12,
            padVDp = 7,
            radiusDp = 10,
            bold = true,
        ) { openBrowsePicker() }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = d(6) }
        }
        val btnSortTop = FileViewUi.pillButton(
            context = activity,
            text = "⇅ Sort",
            bgHex = "#1E293B",
            textColorHex = "#E2E8F0",
            textSizeSp = 12f,
            padHDp = 12,
            padVDp = 7,
            radiusDp = 10,
            bold = true,
        ) {
            showSortPickerSheet(activity) { mode ->
                LibraryStore.sortPlaylist(activity, playlistId, mode)
                LibraryStore.findPlaylist(activity, playlistId)?.let { syncActivePlayerIfMatched(it) }
                renderTracks()
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = d(6) }
        }
        val btnPlayAllTop = FileViewUi.pillButton(
            context = activity,
            text = "▶ Play All",
            bgHex = "#2563EB",
            textColorHex = "#FFFFFF",
            textSizeSp = 12f,
            padHDp = 12,
            padVDp = 7,
            radiusDp = 10,
            bold = true,
        ) {
            val latest = LibraryStore.findPlaylist(activity, playlistId) ?: return@pillButton
            returnOnDismiss = false
            playPlaylistItems(
                activity,
                latest.tracks,
                0,
                connectedHost,
                isConnected,
                fileShareUrl,
                latest.id,
                latest.name,
                onPlayTracks,
            )
            dialog.dismiss()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = d(6) }
        }

        var currentResumeIdx: Int
        var currentActiveOrResumeIdx = -1

        val btnResumeTop = FileViewUi.pillButton(
            context = activity,
            text = "▶ Resume",
            bgHex = "#1D4ED8",
            textColorHex = "#FFFFFF",
            textSizeSp = 12f,
            padHDp = 12,
            padVDp = 7,
            radiusDp = 10,
            bold = true,
        ) {
            val latest = LibraryStore.findPlaylist(activity, playlistId) ?: return@pillButton
            val pb = LibraryStore.getPlaylistPlaybackState(activity, playlistId) ?: return@pillButton
            val idx = latest.tracks.indexOfFirst { it.id == pb.lastTrackId }
            if (idx < 0) {
                Toast.makeText(activity, "Last track is no longer in this playlist", Toast.LENGTH_SHORT).show()
                return@pillButton
            }
            returnOnDismiss = false
            playPlaylistItems(
                activity,
                latest.tracks,
                idx,
                connectedHost,
                isConnected,
                fileShareUrl,
                latest.id,
                latest.name,
                onPlayTracks,
            )
            dialog.dismiss()
        }.apply {
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = d(6) }
        }

        val btnHistoryTop = FileViewUi.pillButton(
            context = activity,
            text = "🕒 History",
            bgHex = "#1E293B",
            textColorHex = "#E2E8F0",
            textSizeSp = 12f,
            padHDp = 12,
            padVDp = 7,
            radiusDp = 10,
            bold = true,
        ) {
            val latest = LibraryStore.findPlaylist(activity, playlistId) ?: return@pillButton
            val pb = LibraryStore.getPlaylistPlaybackState(activity, playlistId) ?: return@pillButton
            if (pb.recent.isEmpty()) return@pillButton
            showPlaylistPlaybackHistorySheet(
                activity = activity,
                playlistName = latest.name,
                entries = pb.recent,
            ) { trackId ->
                val fresh = LibraryStore.findPlaylist(activity, playlistId) ?: return@showPlaylistPlaybackHistorySheet
                val idx = fresh.tracks.indexOfFirst { it.id == trackId }
                if (idx < 0) {
                    Toast.makeText(activity, "Track was removed from this playlist", Toast.LENGTH_SHORT).show()
                } else {
                    returnOnDismiss = false
                    playPlaylistItems(
                        activity,
                        fresh.tracks,
                        idx,
                        connectedHost,
                        isConnected,
                        fileShareUrl,
                        fresh.id,
                        fresh.name,
                        onPlayTracks,
                    )
                    dialog.dismiss()
                }
            }
        }.apply {
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = d(6) }
        }

        lateinit var trackListRef: DraggableTrackList
        val btnJumpCurrent = FileViewUi.pillButton(
            context = activity,
            text = "⌖ Current",
            bgHex = "#1E293B",
            textColorHex = "#93C5FD",
            textSizeSp = 12f,
            padHDp = 12,
            padVDp = 7,
            radiusDp = 10,
            bold = true,
        ) {
            if (currentActiveOrResumeIdx >= 0) {
                trackListRef.scrollToIndex(currentActiveOrResumeIdx)
            }
        }.apply {
            visibility = View.GONE
        }

        val actionBar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(d(16), d(2), d(16), d(10))
            addView(btnAddTop)
            addView(btnSortTop)
            addView(btnPlayAllTop)
            addView(btnResumeTop)
            addView(btnHistoryTop)
            addView(btnJumpCurrent)
        }
        val actionScroll = HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            addView(actionBar)
        }
        root.addView(actionScroll)

        val emptyWrap = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(d(16), d(12), d(16), d(16))
            visibility = View.GONE
            addView(TextView(activity).apply {
                text = "This playlist is empty.\nBrowse Local or Remote folders to add audio files or entire folders."
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                setTextColor(Color.parseColor("#94A3B8"))
                setPadding(d(4), d(8), d(4), d(16))
            })
            addView(
                FileViewUi.pillButton(
                    context = activity,
                    text = "➕ Browse Local / Remote to Add",
                    bgHex = "#2563EB",
                    textColorHex = "#FFFFFF",
                    textSizeSp = 13.5f,
                    padHDp = 16,
                    padVDp = 12,
                    radiusDp = 12,
                    bold = true,
                ) { openBrowsePicker() }.apply {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    )
                },
            )
        }
        root.addView(emptyWrap)

        val trackList = DraggableTrackList(
            activity = activity,
            onTapIndex = { idx ->
                val pl = LibraryStore.findPlaylist(activity, playlistId) ?: return@DraggableTrackList
                if (idx !in pl.tracks.indices) return@DraggableTrackList
                returnOnDismiss = false
                playPlaylistItems(
                    activity,
                    pl.tracks,
                    idx,
                    connectedHost,
                    isConnected,
                    fileShareUrl,
                    pl.id,
                    pl.name,
                    onPlayTracks,
                )
                dialog.dismiss()
            },
            onRemoveIndex = { idx ->
                val pl = LibraryStore.findPlaylist(activity, playlistId) ?: return@DraggableTrackList
                val target = pl.tracks.getOrNull(idx) ?: return@DraggableTrackList
                LibraryStore.removeTrackFromPlaylist(activity, playlistId, target.id)
                LibraryStore.findPlaylist(activity, playlistId)?.let { syncActivePlayerIfMatched(it) }
                renderTracks()
            },
            onCommitOrder = { orderedIds ->
                val pl = LibraryStore.findPlaylist(activity, playlistId) ?: return@DraggableTrackList
                val byId = pl.tracks.associateBy { it.id }
                val reordered = orderedIds.mapNotNull { byId[it] }
                if (reordered.isNotEmpty()) {
                    LibraryStore.replacePlaylistTracks(activity, playlistId, reordered)
                    LibraryStore.findPlaylist(activity, playlistId)?.let { syncActivePlayerIfMatched(it) }
                    renderTracks()
                }
            },
        )
        trackListRef = trackList
        trackList.recyclerView.setPadding(d(16), d(2), d(16), d(16))
        root.addView(
            trackList.recyclerView,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f),
        )

        var didInitialScroll = false
        renderTracks = {
            val pl = LibraryStore.findPlaylist(activity, playlistId)
            if (pl == null) {
                returnOnDismiss = true
                dialog.dismiss()
            } else {
                val playerState = AudioPlayerManager.getState()
                val pbState = LibraryStore.getPlaylistPlaybackState(activity, playlistId)
                val activePlayingId = if (playerState.activePlaylistId == pl.id) {
                    playerState.currentTrack?.id
                } else {
                    null
                }
                val resumeTrackId = pbState?.lastTrackId
                currentResumeIdx = if (resumeTrackId != null) {
                    pl.tracks.indexOfFirst { it.id == resumeTrackId }
                } else {
                    -1
                }
                val activeOrResumeId = activePlayingId ?: resumeTrackId
                currentActiveOrResumeIdx = if (activeOrResumeId != null) {
                    pl.tracks.indexOfFirst { it.id == activeOrResumeId }
                } else {
                    -1
                }

                titleTv.text = pl.name
                subTv.text = if (pl.tracks.size > 1) {
                    "${pl.tracks.size} track(s) · Hold & drag to reorder"
                } else {
                    "${pl.tracks.size} track(s)"
                }
                btnSortTop.visibility = if (pl.tracks.size > 1) View.VISIBLE else View.GONE
                btnPlayAllTop.visibility = if (pl.tracks.isNotEmpty()) View.VISIBLE else View.GONE
                btnResumeTop.visibility = if (currentResumeIdx >= 0) View.VISIBLE else View.GONE
                btnHistoryTop.visibility = if (pbState?.recent?.isNotEmpty() == true) View.VISIBLE else View.GONE
                btnJumpCurrent.visibility = if (pl.tracks.size > 8 && currentActiveOrResumeIdx >= 0) View.VISIBLE else View.GONE

                if (pl.tracks.isEmpty()) {
                    emptyWrap.visibility = View.VISIBLE
                    trackList.recyclerView.visibility = View.GONE
                    trackList.submit(emptyList())
                } else {
                    emptyWrap.visibility = View.GONE
                    trackList.recyclerView.visibility = View.VISIBLE
                    val rows = pl.tracks.map { item ->
                        val srcTag = if (item.isRemote) "Remote: ${item.hostName.ifBlank { "Peer" }}" else "Local"
                        val sizeTag = if (item.fileSize > 0L) " · ${FilePreviewUi.formatBytes(item.fileSize)}" else ""
                        val isHighlighted = item.id == activePlayingId || (activePlayingId == null && item.id == resumeTrackId)
                        PlaylistRowItem(
                            id = item.id,
                            title = item.title,
                            meta = "$srcTag$sizeTag",
                            isActive = isHighlighted,
                        )
                    }
                    trackList.submit(rows)
                    if (!didInitialScroll && currentActiveOrResumeIdx >= 0) {
                        didInitialScroll = true
                        trackList.recyclerView.post {
                            trackList.scrollToIndex(currentActiveOrResumeIdx)
                        }
                    }
                }
            }
        }

        renderTracks()

        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val sys = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            v.setPadding(sys.left, sys.top, sys.right, sys.bottom)
            insets
        }
        dialog.setOnDismissListener {
            if (returnOnDismiss) onBackToList()
        }
        dialog.setContentView(root)
        FileViewUi.configureDarkFullscreenDialog(dialog, Color.parseColor("#090D16"))
        dialog.show()
        FileViewUi.finalizeDarkFullscreenDialog(dialog)
        ViewCompat.requestApplyInsets(root)
    }

    fun showBrowseAudioToAddSheet(
        activity: Activity,
        playlistId: String,
        connectedHost: String,
        isConnected: Boolean,
        fileShareUrl: String,
        initialLocalLocation: LocalLocation?,
        initialRemotePath: String,
        preferRemote: Boolean,
        onDone: () -> Unit,
    ) {
        val pl = LibraryStore.findPlaylist(activity, playlistId)
        if (pl == null) {
            onDone()
            return
        }
        val d = { v: Int -> dp(activity, v) }
        val remoteAvailable = isConnected && fileShareUrl.isNotBlank()
        var useRemote = preferRemote && remoteAvailable
        var curLocalLoc = initialLocalLocation ?: LocalStorageManager.getActiveDestination(activity)
        val safStack = ArrayDeque<LocalLocation>()
        var curRemotePath = initialRemotePath.trim('/')

        val existingIds = pl.tracks.mapTo(HashSet()) { it.id }
        val selectedTracks = LinkedHashMap<String, SavedTrackItem>()
        var currentFolderAudio: List<SavedTrackItem> = emptyList()
        val reqSeq = AtomicInteger(0)

        val dlg = Dialog(activity, android.R.style.Theme_Black_NoTitleBar)
        var finished = false
        fun finishAndReturn() {
            if (finished) return
            finished = true
            runCatching { if (dlg.isShowing) dlg.dismiss() }
            onDone()
        }
        dlg.setOnDismissListener { finishAndReturn() }
        dlg.setOnCancelListener { finishAndReturn() }

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#090D16"))
            setPadding(d(16), d(10), d(16), d(12))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }

        val subtitleView = TextView(activity).apply {
            text = "${existingIds.size} track(s) in playlist"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(Color.parseColor("#94A3B8"))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.MIDDLE
        }
        fun updatePlaylistCount() {
            subtitleView.text = "${existingIds.size} track(s) in playlist"
        }

        val hdrRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, d(10))
        }
        hdrRow.addView(
            FileViewUi.pillButton(
                context = activity,
                text = "←",
                bgHex = "#162036",
                textColorHex = "#E2E8F0",
                textSizeSp = 18f,
                padHDp = 10,
                padVDp = 5,
                radiusDp = 12,
                bold = true,
                minWidthDp = 40,
                minHeightDp = 40,
            ) { finishAndReturn() }.apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { marginEnd = d(10) }
            },
        )
        hdrRow.addView(LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = d(8)
            }
            addView(TextView(activity).apply {
                text = "Add to ${pl.name}"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(Color.parseColor("#F1F5F9"))
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
            addView(subtitleView)
        })
        hdrRow.addView(
            FileViewUi.pillButton(
                context = activity,
                text = "✓ Done",
                bgHex = "#2563EB",
                textColorHex = "#FFFFFF",
                textSizeSp = 12.5f,
                padHDp = 12,
                padVDp = 6,
                radiusDp = 12,
                bold = true,
            ) { finishAndReturn() },
        )
        root.addView(hdrRow)

        val btnLocalTab = FileViewUi.pillButton(
            context = activity,
            text = "📁 Local",
            bgHex = "#2563EB",
            textColorHex = "#FFFFFF",
            textSizeSp = 12.5f,
            padHDp = 12,
            padVDp = 7,
            radiusDp = 10,
            bold = true,
        ).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = d(6)
            }
        }
        val btnRemoteTab = FileViewUi.pillButton(
            context = activity,
            text = if (remoteAvailable) "☁️ Remote ($connectedHost)" else "☁️ Remote (Offline)",
            bgHex = "#1E293B",
            textColorHex = if (remoteAvailable) "#CBD5E1" else "#64748B",
            textSizeSp = 12.5f,
            padHDp = 12,
            padVDp = 7,
            radiusDp = 10,
            bold = true,
        ).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        root.addView(LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = d(8) }
            addView(btnLocalTab)
            addView(btnRemoteTab)
        })

        val volumesRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val volumesScroll = HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = d(8) }
            addView(volumesRow)
        }
        root.addView(volumesScroll)

        lateinit var loadCurrentFolder: () -> Unit

        fun refreshTabStyles() {
            btnLocalTab.background = FileViewUi.ripplePill(if (!useRemote) "#2563EB" else "#1E293B", d(10).toFloat())
            btnLocalTab.setTextColor(Color.parseColor(if (!useRemote) "#FFFFFF" else "#CBD5E1"))
            btnRemoteTab.background = FileViewUi.ripplePill(if (useRemote) "#2563EB" else "#1E293B", d(10).toFloat())
            btnRemoteTab.setTextColor(
                Color.parseColor(
                    when {
                        useRemote -> "#FFFFFF"
                        remoteAvailable -> "#CBD5E1"
                        else -> "#64748B"
                    },
                ),
            )
            volumesRow.removeAllViews()
            if (!useRemote && LocalStorageManager.hasAllFilesPermission(activity)) {
                val vols = LocalStorageManager.listStorageVolumes(activity)
                if (vols.size > 1) {
                    volumesScroll.visibility = View.VISIBLE
                    for (vol in vols) {
                        val active = curLocalLoc.backend == LocalBackend.ALL_FILES &&
                            curLocalLoc.fileDir?.absolutePath?.startsWith(vol.rootDir.absolutePath) == true
                        volumesRow.addView(
                            FileViewUi.pillButton(
                                context = activity,
                                text = vol.label,
                                bgHex = if (active) "#0F291E" else "#1E293B",
                                textColorHex = if (active) "#4ADE80" else "#CBD5E1",
                                textSizeSp = 11.5f,
                                padHDp = 10,
                                padVDp = 5,
                                radiusDp = 9,
                                bold = active,
                            ) {
                                safStack.clear()
                                curLocalLoc = LocalLocation(
                                    backend = LocalBackend.ALL_FILES,
                                    displayPath = LocalStorageManager.formatAllFilesDisplayPath(vol.rootDir),
                                    fileDir = vol.rootDir,
                                )
                                loadCurrentFolder()
                            }.apply {
                                layoutParams = LinearLayout.LayoutParams(
                                    ViewGroup.LayoutParams.WRAP_CONTENT,
                                    ViewGroup.LayoutParams.WRAP_CONTENT,
                                ).apply { marginEnd = d(6) }
                            },
                        )
                    }
                } else {
                    volumesScroll.visibility = View.GONE
                }
            } else {
                volumesScroll.visibility = View.GONE
            }
        }

        val btnUp = FileViewUi.pillButton(
            context = activity,
            text = "↑",
            bgHex = "#1E293B",
            textColorHex = "#E2E8F0",
            textSizeSp = 14f,
            padHDp = 10,
            padVDp = 5,
            radiusDp = 8,
            bold = true,
        ).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = d(8) }
        }
        fun showChangeBrowsePathSheet() {
            val actions = mutableListOf<SheetAction>()
            if (!useRemote) {
                if (LocalStorageManager.hasAllFilesPermission(activity)) {
                    val vols = LocalStorageManager.listStorageVolumes(activity)
                    for (vol in vols) {
                        actions.add(
                            SheetAction(
                                icon = "💾",
                                title = vol.label,
                                subtitle = vol.rootDir.absolutePath,
                                onClick = {
                                    safStack.clear()
                                    curLocalLoc = LocalLocation(
                                        backend = LocalBackend.ALL_FILES,
                                        displayPath = LocalStorageManager.formatAllFilesDisplayPath(vol.rootDir),
                                        fileDir = vol.rootDir,
                                    )
                                    loadCurrentFolder()
                                },
                            ),
                        )
                    }
                    actions.add(
                        SheetAction(
                            icon = "✏️",
                            title = "Enter Folder Path",
                            subtitle = curLocalLoc.fileDir?.absolutePath ?: "/storage/emulated/0",
                            onClick = {
                                val initial = curLocalLoc.fileDir?.absolutePath ?: "/storage/emulated/0"
                                FileViewUi.showTextInputDialog(
                                    context = activity,
                                    title = "Local Folder Path",
                                    initial = initial,
                                    hint = "/storage/emulated/0/Music",
                                    positiveLabel = "Open",
                                    selectAll = false,
                                ) { raw ->
                                    val dir = File(raw.trim())
                                    if (!dir.isDirectory) {
                                        Toast.makeText(activity, "Folder not found: ${raw.trim()}", Toast.LENGTH_SHORT).show()
                                    } else {
                                        safStack.clear()
                                        curLocalLoc = LocalLocation(
                                            backend = LocalBackend.ALL_FILES,
                                            displayPath = LocalStorageManager.formatAllFilesDisplayPath(dir),
                                            fileDir = dir,
                                        )
                                        loadCurrentFolder()
                                    }
                                }
                            },
                        ),
                    )
                } else {
                    actions.add(
                        SheetAction(
                            icon = "🔓",
                            title = "Enable Full Storage Access",
                            subtitle = "Allow browsing all folders on device & SD card",
                            onClick = {
                                val opened = runCatching {
                                    activity.startActivity(
                                        Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
                                            data = Uri.parse("package:${activity.packageName}")
                                        },
                                    )
                                }.isSuccess
                                if (!opened) {
                                    runCatching {
                                        activity.startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                                    }.onFailure {
                                        Toast.makeText(activity, "Unable to open Storage Access settings", Toast.LENGTH_SHORT).show()
                                    }
                                }
                            },
                        ),
                    )
                }
                val localShortcuts = (LibraryStore.listBookmarks(activity) + LibraryStore.listHistory(activity))
                    .filter { !it.isRemote }
                    .distinctBy { it.id }
                    .take(10)
                for (sc in localShortcuts) {
                    val loc = LibraryStore.toLocalLocation(sc) ?: continue
                    actions.add(
                        SheetAction(
                            icon = "📁",
                            title = sc.label,
                            subtitle = sc.displayPath,
                            onClick = {
                                safStack.clear()
                                curLocalLoc = loc
                                loadCurrentFolder()
                            },
                        ),
                    )
                }
            } else {
                actions.add(
                    SheetAction(
                        icon = "🏠",
                        title = "Remote Root (/)",
                        subtitle = connectedHost.ifBlank { "Peer root folder" },
                        onClick = {
                            curRemotePath = ""
                            loadCurrentFolder()
                        },
                    ),
                )
                actions.add(
                    SheetAction(
                        icon = "✏️",
                        title = "Enter Remote Path",
                        subtitle = if (curRemotePath.isBlank()) "/" else "/$curRemotePath",
                        onClick = {
                            FileViewUi.showTextInputDialog(
                                context = activity,
                                title = "Remote Folder Path",
                                initial = curRemotePath,
                                hint = "Music/Album",
                                positiveLabel = "Open",
                                selectAll = false,
                            ) { raw ->
                                curRemotePath = raw.trim().trim('/')
                                loadCurrentFolder()
                            }
                        },
                    ),
                )
                val remoteShortcuts = (LibraryStore.listBookmarks(activity) + LibraryStore.listHistory(activity))
                    .filter { it.isRemote && (it.hostName.isBlank() || it.hostName == connectedHost) }
                    .distinctBy { it.id }
                    .take(10)
                for (sc in remoteShortcuts) {
                    actions.add(
                        SheetAction(
                            icon = "☁️",
                            title = sc.label,
                            subtitle = sc.displayPath,
                            onClick = {
                                curRemotePath = sc.remotePath.trim('/')
                                loadCurrentFolder()
                            },
                        ),
                    )
                }
            }
            if (actions.isEmpty()) {
                Toast.makeText(activity, "No alternate paths available yet", Toast.LENGTH_SHORT).show()
                return
            }
            FileViewUi.showActionBottomSheet(
                context = activity,
                icon = "📂",
                title = if (useRemote) "Change Remote Path" else "Change Local Path",
                subtitle = if (useRemote) "Jump to root, path, or saved folders" else "Switch storage, path, or saved folders",
                actions = actions,
            )
        }

        val pathLabel = TextView(activity).apply {
            textSize = 12.5f
            setTextColor(Color.parseColor("#E2E8F0"))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.START
            isClickable = true
            isFocusable = true
            setOnClickListener { showChangeBrowsePathSheet() }
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val btnChangePath = FileViewUi.pillButton(
            context = activity,
            text = "📂 Path",
            bgHex = "#1E293B",
            textColorHex = "#93C5FD",
            textSizeSp = 11.5f,
            padHDp = 9,
            padVDp = 5,
            radiusDp = 8,
            bold = true,
        ) {
            showChangeBrowsePathSheet()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = d(8) }
        }
        root.addView(LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#11192B"))
                setStroke(d(1), Color.parseColor("#1E293B"))
                cornerRadius = d(10).toFloat()
            }
            setPadding(d(8), d(6), d(8), d(6))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = d(8) }
            addView(btnUp)
            addView(pathLabel)
            addView(btnChangePath)
        })

        val actionBar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = d(8) }
        }
        root.addView(actionBar)

        val listCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        val scroll = ScrollView(activity).apply {
            addView(listCol)
        }
        root.addView(
            scroll,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f),
        )

        lateinit var renderCurrentList: (List<LocalEntry>?, List<RemoteEntry>?, String?) -> Unit
        var lastLocalEntries: List<LocalEntry>? = null
        var lastRemoteEntries: List<RemoteEntry>? = null
        var lastLoadError: String? = null

        fun addTracksAndNotify(items: List<SavedTrackItem>, sourceLabel: String) {
            if (items.isEmpty()) {
                Toast.makeText(activity, "No audio files in $sourceLabel", Toast.LENGTH_SHORT).show()
                return
            }
            val added = LibraryStore.addTracksToPlaylist(activity, playlistId, items)
            items.forEach { existingIds.add(it.id) }
            selectedTracks.keys.removeAll(existingIds)
            updatePlaylistCount()
            val msg = if (added > 0) "Added $added track(s) to ${pl.name}" else "Already in ${pl.name}"
            Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show()
            renderCurrentList(lastLocalEntries, lastRemoteEntries, lastLoadError)
        }

        fun updateActionBar() {
            actionBar.removeAllViews()
            if (selectedTracks.isNotEmpty()) {
                actionBar.visibility = View.VISIBLE
                actionBar.addView(
                    FileViewUi.pillButton(
                        context = activity,
                        text = "➕ Add Selected (${selectedTracks.size})",
                        bgHex = "#2563EB",
                        textColorHex = "#FFFFFF",
                        textSizeSp = 12.5f,
                        padHDp = 12,
                        padVDp = 8,
                        radiusDp = 10,
                        bold = true,
                    ) {
                        val toAdd = selectedTracks.values.toList()
                        selectedTracks.clear()
                        addTracksAndNotify(toAdd, "selection")
                    }.apply {
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                            marginEnd = d(6)
                        }
                    },
                )
                actionBar.addView(
                    FileViewUi.pillButton(
                        context = activity,
                        text = "Clear",
                        bgHex = "#1E293B",
                        textColorHex = "#CBD5E1",
                        textSizeSp = 12.5f,
                        padHDp = 12,
                        padVDp = 8,
                        radiusDp = 10,
                        bold = true,
                    ) {
                        selectedTracks.clear()
                        renderCurrentList(lastLocalEntries, lastRemoteEntries, lastLoadError)
                    },
                )
            } else if (currentFolderAudio.isNotEmpty()) {
                actionBar.visibility = View.VISIBLE
                actionBar.addView(
                    FileViewUi.pillButton(
                        context = activity,
                        text = "➕ Add All Audio in This Folder (${currentFolderAudio.size})",
                        bgHex = "#166534",
                        textColorHex = "#FFFFFF",
                        textSizeSp = 12.5f,
                        padHDp = 12,
                        padVDp = 8,
                        radiusDp = 10,
                        bold = true,
                    ) {
                        addTracksAndNotify(currentFolderAudio, "this folder")
                    }.apply {
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                        )
                    },
                )
            } else {
                actionBar.visibility = View.GONE
            }
        }

        fun addFolderRow(name: String, subtitle: String, onOpen: () -> Unit, onQuickAdd: () -> Unit) {
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(d(12), d(10), d(10), d(10))
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#11192B"))
                    setStroke(d(1), Color.parseColor("#1E293B"))
                    cornerRadius = d(12).toFloat()
                }
                isClickable = true
                isFocusable = true
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = d(7) }
                setOnClickListener { onOpen() }
            }
            row.addView(TextView(activity).apply {
                text = "📁"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
                setPadding(0, 0, d(10), 0)
            })
            row.addView(LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                addView(TextView(activity).apply {
                    text = name
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                    setTypeface(typeface, Typeface.BOLD)
                    setTextColor(Color.parseColor("#F1F5F9"))
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                })
                addView(TextView(activity).apply {
                    text = subtitle
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                    setTextColor(Color.parseColor("#94A3B8"))
                    maxLines = 1
                })
            })
            row.addView(
                FileViewUi.pillButton(
                    context = activity,
                    text = "+ Add",
                    bgHex = "#166534",
                    textColorHex = "#FFFFFF",
                    textSizeSp = 11.5f,
                    padHDp = 10,
                    padVDp = 6,
                    radiusDp = 9,
                    bold = true,
                ) { onQuickAdd() }.apply {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { leftMargin = d(8) }
                },
            )
            listCol.addView(row)
        }

        fun addAudioRow(item: SavedTrackItem) {
            val alreadyInPlaylist = existingIds.contains(item.id)
            val isSelected = selectedTracks.containsKey(item.id)
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(d(12), d(10), d(10), d(10))
                background = GradientDrawable().apply {
                    setColor(
                        Color.parseColor(
                            when {
                                isSelected -> "#172554"
                                alreadyInPlaylist -> "#0F1D18"
                                else -> "#11192B"
                            },
                        ),
                    )
                    setStroke(
                        d(1),
                        Color.parseColor(
                            when {
                                isSelected -> "#2563EB"
                                alreadyInPlaylist -> "#166534"
                                else -> "#1E293B"
                            },
                        ),
                    )
                    cornerRadius = d(12).toFloat()
                }
                isClickable = !alreadyInPlaylist
                isFocusable = !alreadyInPlaylist
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = d(7) }
                if (!alreadyInPlaylist) {
                    setOnClickListener {
                        if (selectedTracks.containsKey(item.id)) {
                            selectedTracks.remove(item.id)
                        } else {
                            selectedTracks[item.id] = item
                        }
                        renderCurrentList(lastLocalEntries, lastRemoteEntries, lastLoadError)
                    }
                }
            }
            row.addView(TextView(activity).apply {
                text = when {
                    alreadyInPlaylist -> "✓"
                    isSelected -> "☑"
                    else -> "☐"
                }
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                setTextColor(
                    Color.parseColor(
                        when {
                            alreadyInPlaylist -> "#4ADE80"
                            isSelected -> "#60A5FA"
                            else -> "#94A3B8"
                        },
                    ),
                )
                setPadding(0, 0, d(10), 0)
            })
            row.addView(LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                addView(TextView(activity).apply {
                    text = item.title
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                    setTextColor(Color.parseColor(if (alreadyInPlaylist) "#94A3B8" else "#E2E8F0"))
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.MIDDLE
                })
                val sizeTag = if (item.fileSize > 0L) FilePreviewUi.formatBytes(item.fileSize) else "Audio file"
                addView(TextView(activity).apply {
                    text = if (alreadyInPlaylist) "$sizeTag · In playlist" else sizeTag
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                    setTextColor(Color.parseColor(if (alreadyInPlaylist) "#4ADE80" else "#64748B"))
                })
            })
            listCol.addView(row)
        }

        renderCurrentList = { localEntries, remoteEntries, errorMsg ->
            lastLocalEntries = localEntries
            lastRemoteEntries = remoteEntries
            lastLoadError = errorMsg
            listCol.removeAllViews()
            if (errorMsg != null) {
                currentFolderAudio = emptyList()
                listCol.addView(TextView(activity).apply {
                    text = errorMsg
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                    setTextColor(Color.parseColor("#FCA5A5"))
                    setPadding(d(6), d(16), d(6), d(16))
                })
            } else if (!useRemote && localEntries != null) {
                val dirs = localEntries.filter { it.isDir }.sortedBy { it.name.lowercase(Locale.ROOT) }
                val tracks = localEntries
                    .filter { !it.isDir && FilePreviewUi.isAudioFile(it.name, it.mimeType) }
                    .sortedBy { it.name.lowercase(Locale.ROOT) }
                    .mapNotNull { toLocalSavedTrack(activity, curLocalLoc, it) }
                currentFolderAudio = tracks
                if (dirs.isEmpty() && tracks.isEmpty()) {
                    listCol.addView(TextView(activity).apply {
                        text = "No folders or audio files here."
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                        setTextColor(Color.parseColor("#94A3B8"))
                        setPadding(d(6), d(16), d(6), d(16))
                    })
                } else {
                    for (dir in dirs) {
                        addFolderRow(
                            name = dir.name,
                            subtitle = "Tap to open · '+ Add' to add folder audio",
                            onOpen = {
                                val childLoc = LocalStorageManager.buildChildLocation(activity, curLocalLoc, dir)
                                if (childLoc != null) {
                                    if (curLocalLoc.backend == LocalBackend.SAF_TREE) safStack.addLast(curLocalLoc)
                                    curLocalLoc = childLoc
                                    loadCurrentFolder()
                                }
                            },
                            onQuickAdd = {
                                val childLoc = LocalStorageManager.buildChildLocation(activity, curLocalLoc, dir)
                                    ?: return@addFolderRow
                                Toast.makeText(activity, "Scanning ${dir.name}...", Toast.LENGTH_SHORT).show()
                                thread {
                                    val found = collectLocalFolderAudioTracks(activity, childLoc)
                                    activity.runOnUiThread {
                                        if (!activity.isFinishing && !activity.isDestroyed && dlg.isShowing) {
                                            addTracksAndNotify(found, dir.name)
                                        }
                                    }
                                }
                            },
                        )
                    }
                    tracks.forEach { addAudioRow(it) }
                }
            } else if (useRemote && remoteEntries != null) {
                val dirs = remoteEntries.filter { it.type == "dir" }.sortedBy { it.name.lowercase(Locale.ROOT) }
                val tracks = remoteEntries
                    .filter { it.type != "dir" && FilePreviewUi.isAudioFile(it.name) }
                    .sortedBy { it.name.lowercase(Locale.ROOT) }
                    .map { toRemoteSavedTrack(connectedHost, curRemotePath, it) }
                currentFolderAudio = tracks
                if (dirs.isEmpty() && tracks.isEmpty()) {
                    listCol.addView(TextView(activity).apply {
                        text = "No folders or audio files here."
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                        setTextColor(Color.parseColor("#94A3B8"))
                        setPadding(d(6), d(16), d(6), d(16))
                    })
                } else {
                    for (dir in dirs) {
                        val childRel = joinRel(curRemotePath, dir.name)
                        addFolderRow(
                            name = dir.name,
                            subtitle = "Tap to open · '+ Add' to add folder audio",
                            onOpen = {
                                curRemotePath = childRel
                                loadCurrentFolder()
                            },
                            onQuickAdd = {
                                Toast.makeText(activity, "Scanning ${dir.name}...", Toast.LENGTH_SHORT).show()
                                thread {
                                    val found = runCatching {
                                        collectRemoteFolderAudioTracks(fileShareUrl, connectedHost, childRel)
                                    }.getOrElse { emptyList() }
                                    activity.runOnUiThread {
                                        if (!activity.isFinishing && !activity.isDestroyed && dlg.isShowing) {
                                            addTracksAndNotify(found, dir.name)
                                        }
                                    }
                                }
                            },
                        )
                    }
                    tracks.forEach { addAudioRow(it) }
                }
            }
            updateActionBar()
        }

        loadCurrentFolder = {
            refreshTabStyles()
            val myReq = reqSeq.incrementAndGet()
            currentFolderAudio = emptyList()
            lastLocalEntries = null
            lastRemoteEntries = null
            lastLoadError = null
            updateActionBar()

            if (useRemote) {
                pathLabel.text = "$connectedHost · ${if (curRemotePath.isEmpty()) "/" else "/$curRemotePath"}"
                btnUp.visibility = if (curRemotePath.isNotEmpty()) View.VISIBLE else View.GONE
            } else {
                pathLabel.text = curLocalLoc.displayPath
                btnUp.visibility = if (LocalStorageManager.canNavigateUp(curLocalLoc, safStack.size)) View.VISIBLE else View.GONE
            }

            listCol.removeAllViews()
            listCol.addView(LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(d(12), d(18), d(12), d(18))
                addView(ProgressBar(activity).apply {
                    isIndeterminate = true
                    layoutParams = LinearLayout.LayoutParams(d(22), d(22)).apply { marginEnd = d(10) }
                })
                addView(TextView(activity).apply {
                    text = "Loading folder..."
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                    setTextColor(Color.parseColor("#94A3B8"))
                })
            })

            val snapRemote = useRemote
            val snapLocalLoc = curLocalLoc
            val snapRemotePath = curRemotePath
            thread {
                if (snapRemote) {
                    val res = runCatching { fetchRemoteListEntries(fileShareUrl, snapRemotePath) }
                    activity.runOnUiThread {
                        if (reqSeq.get() != myReq || activity.isFinishing || activity.isDestroyed || !dlg.isShowing) return@runOnUiThread
                        res.onSuccess { entries ->
                            renderCurrentList(null, entries, null)
                        }.onFailure { err ->
                            renderCurrentList(null, null, "Failed to load remote folder: ${err.message ?: "Error"}")
                        }
                    }
                } else {
                    val res = runCatching { LocalStorageManager.listEntries(activity, snapLocalLoc) }
                    activity.runOnUiThread {
                        if (reqSeq.get() != myReq || activity.isFinishing || activity.isDestroyed || !dlg.isShowing) return@runOnUiThread
                        res.onSuccess { entries ->
                            renderCurrentList(entries, null, null)
                        }.onFailure { err ->
                            renderCurrentList(null, null, "Failed to load local folder: ${err.message ?: "Error"}")
                        }
                    }
                }
            }
        }

        btnLocalTab.setOnClickListener {
            if (useRemote) {
                useRemote = false
                loadCurrentFolder()
            }
        }
        btnRemoteTab.setOnClickListener {
            if (!remoteAvailable) {
                Toast.makeText(activity, "Connect to a peer first", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (!useRemote) {
                useRemote = true
                loadCurrentFolder()
            }
        }
        btnUp.setOnClickListener {
            if (useRemote) {
                if (curRemotePath.isNotEmpty()) {
                    val idx = curRemotePath.lastIndexOf('/')
                    curRemotePath = if (idx > 0) curRemotePath.substring(0, idx) else ""
                    loadCurrentFolder()
                }
            } else {
                val parent = LocalStorageManager.parentLocation(activity, curLocalLoc, safStack)
                if (parent != null) {
                    curLocalLoc = parent
                    loadCurrentFolder()
                }
            }
        }

        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val sys = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            v.setPadding(d(16) + sys.left, d(10) + sys.top, d(16) + sys.right, d(12) + sys.bottom)
            insets
        }
        dlg.setContentView(root)
        FileViewUi.configureDarkFullscreenDialog(dlg, Color.parseColor("#090D16"))
        dlg.show()
        FileViewUi.finalizeDarkFullscreenDialog(dlg)
        ViewCompat.requestApplyInsets(root)
        loadCurrentFolder()
    }

    private fun playPlaylistItems(
        activity: Activity,
        items: List<SavedTrackItem>,
        startRawIdx: Int,
        connectedHost: String,
        isConnected: Boolean,
        fileShareUrl: String,
        playlistId: String? = null,
        playlistName: String? = null,
        onPlayTracks: (List<AudioTrack>, Int, String?, String?) -> Unit,
    ) {
        val targetId = items.getOrNull(startRawIdx)?.id
        val (tracks, skipped) = LibraryStore.resolvePlayableTracks(
            items,
            connectedHost,
            isConnected,
            fileShareUrl,
        )
        if (tracks.isEmpty()) {
            val msg = if (skipped > 0) {
                "Connect to the peer hosting these remote tracks first"
            } else {
                "No playable tracks in playlist"
            }
            Toast.makeText(activity, msg, Toast.LENGTH_LONG).show()
            return
        }
        if (skipped > 0) {
            Toast.makeText(activity, "Skipped $skipped offline remote track(s)", Toast.LENGTH_SHORT).show()
        }
        val playIdx = if (targetId != null) tracks.indexOfFirst { it.id == targetId }.coerceAtLeast(0) else 0
        onPlayTracks(tracks, playIdx, playlistId, playlistName)
    }

    private fun showPlaylistPlaybackHistorySheet(
        activity: Activity,
        playlistName: String,
        entries: List<PlaylistHistoryEntry>,
        onPickTrackId: (String) -> Unit,
    ) {
        val d = { v: Int -> dp(activity, v) }
        val (dlg, root, col) = createSheetBase(
            activity,
            "Playback History",
            "$playlistName · Last ${entries.size} track(s)",
        )
        val dateFmt = java.text.SimpleDateFormat("MMM d, HH:mm", Locale.getDefault())
        for (entry in entries) {
            val card = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(d(12), d(10), d(12), d(10))
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#11192B"))
                    setStroke(d(1), Color.parseColor("#1E293B"))
                    cornerRadius = d(12).toFloat()
                }
                isClickable = true
                isFocusable = true
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = d(8) }
                setOnClickListener {
                    dlg.dismiss()
                    onPickTrackId(entry.trackId)
                }
            }
            card.addView(TextView(activity).apply {
                text = "🕒"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                setPadding(0, 0, d(10), 0)
            })
            val textCol = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            textCol.addView(TextView(activity).apply {
                text = entry.title.ifBlank { entry.trackId }
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(Color.parseColor("#F1F5F9"))
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
            val posText = AudioPlayerManager.formatTimeMs(entry.positionMs)
            val posDur = if (entry.durationMs > 0) {
                "$posText / ${AudioPlayerManager.formatTimeMs(entry.durationMs)}"
            } else {
                posText
            }
            val whenText = if (entry.playedAtMs > 0L) {
                " · ${dateFmt.format(java.util.Date(entry.playedAtMs))}"
            } else {
                ""
            }
            textCol.addView(TextView(activity).apply {
                text = "Paused at $posDur$whenText"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                setTextColor(Color.parseColor("#94A3B8"))
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
            card.addView(textCol)
            card.addView(TextView(activity).apply {
                text = "▶"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setTextColor(Color.parseColor("#60A5FA"))
                setPadding(d(8), 0, 0, 0)
            })
            col.addView(card)
        }
        dlg.setContentView(root)
        dlg.show()
    }

    private fun showPlaylistManageActions(
        activity: Activity,
        pl: CustomPlaylist,
        onRefresh: () -> Unit,
    ) {
        val actions = mutableListOf(
            SheetAction(
                icon = "✏️",
                title = "Rename Playlist",
                onClick = {
                    promptTextDialog(activity, "Rename Playlist", pl.name, "Playlist name") { newName ->
                        LibraryStore.renamePlaylist(activity, pl.id, newName)
                        onRefresh()
                    }
                },
            ),
        )
        if (LibraryStore.getPlaylistPlaybackState(activity, pl.id) != null) {
            actions.add(
                SheetAction(
                    icon = "🧹",
                    title = "Clear Playback History",
                    onClick = {
                        LibraryStore.clearPlaylistPlaybackHistory(activity, pl.id)
                        Toast.makeText(activity, "Cleared playback history for ${pl.name}", Toast.LENGTH_SHORT).show()
                        onRefresh()
                    },
                ),
            )
        }
        actions.add(
            SheetAction(
                icon = "🗑️",
                title = "Delete Playlist",
                accentHex = "#2A1215",
                strokeHex = "#7F1D1D",
                titleColorHex = "#FCA5A5",
                onClick = {
                    LibraryStore.deletePlaylist(activity, pl.id)
                    Toast.makeText(activity, "Deleted ${pl.name}", Toast.LENGTH_SHORT).show()
                    onRefresh()
                },
            ),
        )
        FileViewUi.showActionBottomSheet(
            context = activity,
            icon = "🎵",
            title = pl.name,
            subtitle = "${pl.tracks.size} track(s)",
            actions = actions,
        )
    }

    fun promptTextDialog(
        activity: Activity,
        title: String,
        initial: String,
        hint: String,
        onConfirm: (String) -> Unit,
    ) {
        FileViewUi.showTextInputDialog(
            context = activity,
            title = title,
            initial = initial,
            hint = hint,
            positiveLabel = "Save",
            selectAll = initial.isNotEmpty(),
        ) { v ->
            if (v.isNotEmpty()) onConfirm(v)
        }
    }
}
