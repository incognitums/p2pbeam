package dev.p2pbeam.app

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.google.android.material.bottomsheet.BottomSheetDialog
import java.util.Locale

object LibraryUi {

    private fun dp(context: Context, v: Int): Int = FileViewUi.dp(context, v)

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

        val maxH = (activity.resources.displayMetrics.heightPixels * 0.65f).toInt()
        val scroll = ScrollView(activity).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        val contentCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        scroll.addView(contentCol)
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, maxH))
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
    ) {
        val d = { v: Int -> dp(activity, v) }
        val bookmarks = LibraryStore.listBookmarks(activity)
        val history = LibraryStore.listHistory(activity)
        val sub = if (currentShortcut != null) {
            "Current: ${currentShortcut.displayPath}"
        } else {
            "Jump quickly to saved or recent folders"
        }
        val (dlg, root, col) = createSheetBase(activity, "Folders & Bookmarks", sub)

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

    fun showMyPlaylistsSheet(
        activity: Activity,
        connectedHost: String,
        isConnected: Boolean,
        fileShareUrl: String,
        onPlayTracks: (List<AudioTrack>, Int) -> Unit,
    ) {
        val d = { v: Int -> dp(activity, v) }
        val playlists = LibraryStore.listPlaylists(activity)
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
                LibraryStore.createPlaylist(activity, name)
                showMyPlaylistsSheet(activity, connectedHost, isConnected, fileShareUrl, onPlayTracks)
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
                        ) {
                            showMyPlaylistsSheet(activity, connectedHost, isConnected, fileShareUrl, onPlayTracks)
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
                            playPlaylistItems(activity, pl.tracks, 0, connectedHost, isConnected, fileShareUrl, onPlayTracks)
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
                            showMyPlaylistsSheet(activity, connectedHost, isConnected, fileShareUrl, onPlayTracks)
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
        onPlayTracks: (List<AudioTrack>, Int) -> Unit,
        onBackToList: () -> Unit,
    ) {
        val pl = LibraryStore.findPlaylist(activity, playlistId)
        if (pl == null) {
            onBackToList()
            return
        }
        val d = { v: Int -> dp(activity, v) }
        val playAllBtn = if (pl.tracks.isNotEmpty()) {
            FileViewUi.pillButton(
                context = activity,
                text = "▶ Play All",
                bgHex = "#2563EB",
                textColorHex = "#FFFFFF",
                textSizeSp = 12f,
                padHDp = 10,
                padVDp = 6,
                radiusDp = 10,
                bold = true,
            ) {
                playPlaylistItems(activity, pl.tracks, 0, connectedHost, isConnected, fileShareUrl, onPlayTracks)
            }.apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { marginEnd = d(6) }
            }
        } else null

        val (dlg, root, col) = createSheetBase(
            activity,
            pl.name,
            "${pl.tracks.size} track(s)",
            playAllBtn,
        )

        if (pl.tracks.isEmpty()) {
            col.addView(TextView(activity).apply {
                text = "This playlist is empty. Add audio files from Remote or Local folders."
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setTextColor(Color.parseColor("#94A3B8"))
                setPadding(d(6), d(16), d(6), d(16))
            })
        } else {
            pl.tracks.forEachIndexed { idx, item ->
                val card = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(d(10), d(10), d(10), d(10))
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
                    setOnClickListener {
                        playPlaylistItems(activity, pl.tracks, idx, connectedHost, isConnected, fileShareUrl, onPlayTracks)
                        dlg.dismiss()
                    }
                }
                card.addView(TextView(activity).apply {
                    text = String.format(Locale.US, "%02d", idx + 1)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    setTypeface(typeface, Typeface.BOLD)
                    setTextColor(Color.parseColor("#94A3B8"))
                    gravity = Gravity.CENTER
                    background = GradientDrawable().apply {
                        setColor(Color.parseColor("#1E293B"))
                        cornerRadius = d(9).toFloat()
                    }
                    layoutParams = LinearLayout.LayoutParams(d(32), d(32)).apply { marginEnd = d(10) }
                })
                val textCol = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
                textCol.addView(TextView(activity).apply {
                    text = item.title
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                    setTextColor(Color.parseColor("#E2E8F0"))
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.MIDDLE
                })
                val srcTag = if (item.isRemote) "Remote: ${item.hostName.ifBlank { "Peer" }}" else "Local"
                val sizeTag = if (item.fileSize > 0L) " · ${FilePreviewUi.formatBytes(item.fileSize)}" else ""
                textCol.addView(TextView(activity).apply {
                    text = "$srcTag$sizeTag"
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                    setTextColor(Color.parseColor("#64748B"))
                })
                card.addView(textCol)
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
                        LibraryStore.removeTrackFromPlaylist(activity, playlistId, item.id)
                        dlg.dismiss()
                        showPlaylistDetailSheet(activity, playlistId, connectedHost, isConnected, fileShareUrl, onPlayTracks, onBackToList)
                    }.apply {
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                        ).apply { leftMargin = d(8) }
                    },
                )
                col.addView(card)
            }
        }
        dlg.setContentView(root)
        dlg.show()
    }

    private fun playPlaylistItems(
        activity: Activity,
        items: List<SavedTrackItem>,
        startRawIdx: Int,
        connectedHost: String,
        isConnected: Boolean,
        fileShareUrl: String,
        onPlayTracks: (List<AudioTrack>, Int) -> Unit,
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
        onPlayTracks(tracks, playIdx)
    }

    private fun showPlaylistManageActions(
        activity: Activity,
        pl: CustomPlaylist,
        onRefresh: () -> Unit,
    ) {
        FileViewUi.showActionBottomSheet(
            context = activity,
            icon = "🎵",
            title = pl.name,
            subtitle = "${pl.tracks.size} track(s)",
            actions = listOf(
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
            ),
        )
    }

    private fun promptTextDialog(
        activity: Activity,
        title: String,
        initial: String,
        hint: String,
        onConfirm: (String) -> Unit,
    ) {
        val input = EditText(activity).apply {
            setText(initial)
            this.hint = hint
            setSingleLine(true)
            setSelection(0, initial.length)
        }
        AlertDialog.Builder(activity)
            .setTitle(title)
            .setView(input)
            .setPositiveButton("Save") { _, _ ->
                val v = input.text.toString().trim()
                if (v.isNotEmpty()) onConfirm(v)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }
}
