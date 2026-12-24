package dev.p2pbeam.app

import android.Manifest
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

enum class LocalBackend {
    ALL_FILES,
    SAF_TREE,
    MEDIASTORE,
}

data class StorageVolumeInfo(
    val id: String,
    val label: String,
    val rootDir: File,
    val isPrimary: Boolean,
    val isRemovable: Boolean,
    val freeBytes: Long,
)

data class LocalLocation(
    val backend: LocalBackend,
    val displayPath: String,
    val fileDir: File? = null,
    val treeUri: Uri? = null,
    val docId: String? = null,
    val mediaRelPath: String = LocalStorageManager.DEFAULT_MEDIA_REL,
)

data class LocalEntry(
    val name: String,
    val isDir: Boolean,
    val size: Long,
    val mtimeMs: Long,
    val mimeType: String,
    val isApk: Boolean,
    val backend: LocalBackend,
    val filePath: String? = null,
    val contentUri: Uri? = null,
    val docId: String? = null,
    val mediaSubPath: String? = null,
)

class DownloadTarget(
    val outputStream: OutputStream,
    val finalName: String,
    val savedLabel: String,
    val directFile: File?,
    val contentUri: Uri?,
    val backend: LocalBackend,
    private val cleanupFn: () -> Unit,
) {
    fun cleanupOnError() {
        try {
            cleanupFn()
        } catch (_: Exception) {}
    }
}

/**
 * Unified local file manager and destination folder store supporting:
 * - ALL_FILES: direct File API (Android 11+ MANAGE_EXTERNAL_STORAGE, or Android 8-9 WRITE_EXTERNAL_STORAGE)
 * - SAF_TREE: user-picked DocumentsProvider folder tree (OpenDocumentTree)
 * - MEDIASTORE: zero-permission default Download/p2pbeam scoped storage (Android 10+)
 */
object LocalStorageManager {

    private const val PREFS_NAME = "p2pbeam_storage"
    private const val KEY_MODE = "pref_mode"
    private const val KEY_ALL_FILES_DIR = "pref_all_files_dir"
    private const val KEY_SAF_TREE_URI = "pref_saf_tree_uri"
    private const val KEY_SAF_DOC_ID = "pref_saf_doc_id"
    private const val KEY_SAF_LABEL = "pref_saf_label"
    private const val KEY_MEDIA_SUBPATH = "pref_media_subpath"
    private const val KEY_VIRTUAL_DIRS = "pref_virtual_dirs"

    val DEFAULT_MEDIA_REL: String
        get() = Environment.DIRECTORY_DOWNLOADS + "/p2pbeam"

    private val virtualDirLock = Any()

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun hasAllFilesPermission(context: Context): Boolean {
        return when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R -> Environment.isExternalStorageManager()
            Build.VERSION.SDK_INT == Build.VERSION_CODES.Q -> false
            else -> ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.WRITE_EXTERNAL_STORAGE,
            ) == PackageManager.PERMISSION_GRANTED
        }
    }

    fun storageRootDir(): File = Environment.getExternalStorageDirectory()

    private fun isStorageVolumeRoot(dir: File): Boolean {
        val full = dir.absolutePath.trimEnd('/')
        val primaryRoot = storageRootDir().absolutePath.trimEnd('/')
        return full == primaryRoot || Regex("^/storage/[^/]+$").matches(full)
    }

    fun listStorageVolumes(context: Context): List<StorageVolumeInfo> {
        val appContext = context.applicationContext
        val out = mutableListOf<StorageVolumeInfo>()
        val seenPaths = HashSet<String>()

        val primaryDir = storageRootDir()
        val primaryCanon = primaryDir.absolutePath.trimEnd('/')
        seenPaths.add(primaryCanon)
        out.add(
            StorageVolumeInfo(
                id = "primary",
                label = "Internal Storage",
                rootDir = primaryDir,
                isPrimary = true,
                isRemovable = false,
                freeBytes = runCatching { primaryDir.usableSpace }.getOrDefault(0L),
            ),
        )

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val sm = appContext.getSystemService(Context.STORAGE_SERVICE) as? StorageManager
            sm?.storageVolumes?.forEach { vol ->
                if (vol.isPrimary || vol.state != Environment.MEDIA_MOUNTED) return@forEach
                val dir = vol.directory ?: return@forEach
                val clean = dir.absolutePath.trimEnd('/')
                if (clean.isBlank() || seenPaths.contains(clean)) return@forEach
                if (!dir.isDirectory || !dir.canRead()) return@forEach
                seenPaths.add(clean)
                val desc = vol.getDescription(appContext)?.trim()?.takeIf { it.isNotBlank() } ?: "SD Card"
                val vid = vol.uuid?.takeIf { it.isNotBlank() } ?: dir.name
                val finalLabel = if (vid != "SD Card" && !desc.contains(vid, ignoreCase = true) && desc.equals("SD card", ignoreCase = true)) {
                    "SD Card ($vid)"
                } else {
                    desc
                }
                out.add(
                    StorageVolumeInfo(
                        id = vid,
                        label = finalLabel,
                        rootDir = dir,
                        isPrimary = false,
                        isRemovable = vol.isRemovable,
                        freeBytes = runCatching { dir.usableSpace }.getOrDefault(0L),
                    ),
                )
            }
        }

        // Supplement / API 26-29 fallback via app external dirs
        val extDirs = appContext.getExternalFilesDirs(null)
        val regex = Regex("^(/storage/[^/]+)/Android/")
        extDirs?.forEach { ext ->
            val p = ext?.absolutePath ?: return@forEach
            val m = regex.find(p) ?: return@forEach
            val volPath = m.groupValues[1]
            if (volPath == "/storage/emulated" || volPath == "/storage/self") return@forEach
            val volDir = File(volPath)
            val clean = volDir.absolutePath.trimEnd('/')
            if (seenPaths.contains(clean) || !volDir.isDirectory || !volDir.canRead()) return@forEach
            seenPaths.add(clean)
            out.add(
                StorageVolumeInfo(
                    id = volDir.name,
                    label = "SD Card (${volDir.name})",
                    rootDir = volDir,
                    isPrimary = false,
                    isRemovable = true,
                    freeBytes = runCatching { volDir.usableSpace }.getOrDefault(0L),
                ),
            )
        }
        return out
    }

    fun resolveRealDirForLocation(context: Context, loc: LocalLocation?): File? {
        if (loc == null) return null
        val direct = loc.fileDir
        if (direct != null && direct.isDirectory && direct.canRead()) return direct
        if (loc.backend == LocalBackend.SAF_TREE && hasAllFilesPermission(context)) {
            val docId = loc.docId?.trim().orEmpty()
            if (docId.contains(':')) {
                val volId = docId.substringBefore(':').trim()
                val rel = docId.substringAfter(':').trim('/')
                val baseDir = if (volId.equals("primary", ignoreCase = true)) {
                    storageRootDir()
                } else {
                    listStorageVolumes(context).firstOrNull {
                        it.id.equals(volId, ignoreCase = true) || it.rootDir.name.equals(volId, ignoreCase = true)
                    }?.rootDir ?: File("/storage/$volId")
                }
                val candidate = if (rel.isEmpty()) baseDir else File(baseDir, rel)
                if (candidate.isDirectory && candidate.canRead()) return candidate
            }
        }
        return null
    }

    @Suppress("DEPRECATION")
    fun defaultAllFilesDir(): File = File(
        Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
        "p2pbeam",
    )

    fun getBackendBadge(backend: LocalBackend): String = when (backend) {
        LocalBackend.ALL_FILES -> "Full Access"
        LocalBackend.SAF_TREE -> "SAF Folder"
        LocalBackend.MEDIASTORE -> "Standard"
    }

    fun getActiveDestination(context: Context): LocalLocation {
        val appContext = context.applicationContext
        val p = prefs(appContext)
        val mode = p.getString(KEY_MODE, "auto") ?: "auto"

        if (mode == "saf") {
            val uriStr = p.getString(KEY_SAF_TREE_URI, null)
            val savedDocId = p.getString(KEY_SAF_DOC_ID, null)
            if (!uriStr.isNullOrBlank()) {
                val treeUri = Uri.parse(uriStr)
                if (isSafUriValid(appContext, treeUri)) {
                    val docId = savedDocId ?: safeTreeDocId(treeUri)
                    if (docId != null) {
                        val label = p.getString(KEY_SAF_LABEL, null)?.ifBlank { null }
                            ?: formatSafDisplayPath(appContext, treeUri, docId)
                        return LocalLocation(
                            backend = LocalBackend.SAF_TREE,
                            displayPath = label,
                            treeUri = treeUri,
                            docId = docId,
                        )
                    }
                }
            }
        }

        if (hasAllFilesPermission(appContext)) {
            val savedPath = p.getString(KEY_ALL_FILES_DIR, null)
            val dir = if (!savedPath.isNullOrBlank()) File(savedPath) else defaultAllFilesDir()
            if (!dir.exists()) dir.mkdirs()
            if (dir.exists() && dir.isDirectory && dir.canWrite()) {
                return LocalLocation(
                    backend = LocalBackend.ALL_FILES,
                    displayPath = formatAllFilesDisplayPath(dir),
                    fileDir = dir,
                )
            }
            val fallback = defaultAllFilesDir().apply { mkdirs() }
            if (fallback.exists() && fallback.canWrite()) {
                return LocalLocation(
                    backend = LocalBackend.ALL_FILES,
                    displayPath = formatAllFilesDisplayPath(fallback),
                    fileDir = fallback,
                )
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val savedRel = normalizeMediaRelPath(p.getString(KEY_MEDIA_SUBPATH, DEFAULT_MEDIA_REL))
            return LocalLocation(
                backend = LocalBackend.MEDIASTORE,
                displayPath = savedRel,
                mediaRelPath = savedRel,
            )
        }

        val appDownloads = File(
            appContext.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: appContext.filesDir,
            "p2pbeam",
        ).apply { mkdirs() }
        return LocalLocation(
            backend = LocalBackend.ALL_FILES,
            displayPath = "App/Downloads/p2pbeam",
            fileDir = appDownloads,
        )
    }

    fun setDestinationFromLocation(context: Context, location: LocalLocation) {
        when (location.backend) {
            LocalBackend.ALL_FILES -> {
                location.fileDir?.let { setAllFilesDestination(context, it) }
            }
            LocalBackend.SAF_TREE -> {
                if (location.treeUri != null && location.docId != null) {
                    setSafDestination(context, location.treeUri, location.docId, location.displayPath)
                }
            }
            LocalBackend.MEDIASTORE -> {
                setMediaStoreDestination(context, location.mediaRelPath)
            }
        }
    }

    fun setAllFilesDestination(context: Context, dir: File) {
        if (!dir.exists()) dir.mkdirs()
        prefs(context).edit()
            .putString(KEY_MODE, "all_files")
            .putString(KEY_ALL_FILES_DIR, dir.absolutePath)
            .remove(KEY_SAF_TREE_URI)
            .remove(KEY_SAF_DOC_ID)
            .remove(KEY_SAF_LABEL)
            .apply()
    }

    fun setSafDestination(
        context: Context,
        treeUri: Uri,
        docId: String? = null,
        displayLabel: String? = null,
    ) {
        val appContext = context.applicationContext
        try {
            val takeFlags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            appContext.contentResolver.takePersistableUriPermission(treeUri, takeFlags)
        } catch (_: Exception) {}

        val resolvedDocId = docId ?: safeTreeDocId(treeUri)
        val label = displayLabel?.ifBlank { null }
            ?: if (resolvedDocId != null) formatSafDisplayPath(appContext, treeUri, resolvedDocId) else "Selected Folder"
        prefs(appContext).edit()
            .putString(KEY_MODE, "saf")
            .putString(KEY_SAF_TREE_URI, treeUri.toString())
            .putString(KEY_SAF_DOC_ID, resolvedDocId)
            .putString(KEY_SAF_LABEL, label)
            .apply()
    }

    fun setMediaStoreDestination(context: Context, relPath: String) {
        val norm = normalizeMediaRelPath(relPath)
        prefs(context).edit()
            .putString(KEY_MODE, "mediastore")
            .putString(KEY_MEDIA_SUBPATH, norm)
            .apply()
    }

    fun resetToDefaultDestination(context: Context) {
        val defAll = defaultAllFilesDir()
        prefs(context).edit()
            .putString(KEY_MODE, "auto")
            .putString(KEY_ALL_FILES_DIR, defAll.absolutePath)
            .putString(KEY_MEDIA_SUBPATH, DEFAULT_MEDIA_REL)
            .remove(KEY_SAF_TREE_URI)
            .remove(KEY_SAF_DOC_ID)
            .remove(KEY_SAF_LABEL)
            .apply()
    }

    fun isSameLocation(a: LocalLocation?, b: LocalLocation?): Boolean {
        if (a == null || b == null) return false
        if (a.backend != b.backend) return false
        return when (a.backend) {
            LocalBackend.ALL_FILES -> a.fileDir?.absolutePath == b.fileDir?.absolutePath
            LocalBackend.SAF_TREE -> a.treeUri == b.treeUri && a.docId == b.docId
            LocalBackend.MEDIASTORE -> normalizeMediaRelPath(a.mediaRelPath) == normalizeMediaRelPath(b.mediaRelPath)
        }
    }

    fun listEntries(context: Context, location: LocalLocation): List<LocalEntry> {
        val appContext = context.applicationContext
        return when (location.backend) {
            LocalBackend.ALL_FILES -> listAllFiles(location.fileDir)
            LocalBackend.SAF_TREE -> listSafTree(appContext, location.treeUri, location.docId)
            LocalBackend.MEDIASTORE -> listMediaStore(appContext, location.mediaRelPath)
        }
    }

    fun canNavigateUp(location: LocalLocation, safStackDepth: Int): Boolean {
        return when (location.backend) {
            LocalBackend.ALL_FILES -> {
                val cur = location.fileDir ?: return false
                if (isStorageVolumeRoot(cur)) return false
                val parent = cur.parentFile ?: return false
                parent.canRead()
            }
            LocalBackend.SAF_TREE -> {
                if (safStackDepth > 0) return true
                val tree = location.treeUri ?: return false
                val rootId = safeTreeDocId(tree) ?: return false
                location.docId != null && location.docId != rootId
            }
            LocalBackend.MEDIASTORE -> {
                val norm = normalizeMediaRelPath(location.mediaRelPath)
                norm != DEFAULT_MEDIA_REL && norm.startsWith("$DEFAULT_MEDIA_REL/")
            }
        }
    }

    fun buildChildLocation(context: Context, parent: LocalLocation, folder: LocalEntry): LocalLocation? {
        if (!folder.isDir) return null
        return when (parent.backend) {
            LocalBackend.ALL_FILES -> {
                val child = folder.filePath?.let { File(it) } ?: return null
                LocalLocation(
                    backend = LocalBackend.ALL_FILES,
                    displayPath = formatAllFilesDisplayPath(child),
                    fileDir = child,
                )
            }
            LocalBackend.SAF_TREE -> {
                val tree = parent.treeUri ?: return null
                val childId = folder.docId ?: return null
                LocalLocation(
                    backend = LocalBackend.SAF_TREE,
                    displayPath = "${parent.displayPath.trimEnd('/')}/${folder.name}",
                    treeUri = tree,
                    docId = childId,
                )
            }
            LocalBackend.MEDIASTORE -> {
                val sub = normalizeMediaRelPath(folder.mediaSubPath ?: "${parent.mediaRelPath}/${folder.name}")
                LocalLocation(
                    backend = LocalBackend.MEDIASTORE,
                    displayPath = sub,
                    mediaRelPath = sub,
                )
            }
        }
    }

    fun parentLocation(context: Context, current: LocalLocation, safStack: ArrayDeque<LocalLocation>): LocalLocation? {
        return when (current.backend) {
            LocalBackend.ALL_FILES -> {
                val cur = current.fileDir ?: return null
                if (isStorageVolumeRoot(cur)) return null
                val p = cur.parentFile ?: return null
                if (!p.canRead() && !hasAllFilesPermission(context)) return null
                LocalLocation(
                    backend = LocalBackend.ALL_FILES,
                    displayPath = formatAllFilesDisplayPath(p),
                    fileDir = p,
                )
            }
            LocalBackend.SAF_TREE -> {
                if (safStack.isNotEmpty()) return safStack.removeLast()
                val tree = current.treeUri ?: return null
                val rootId = safeTreeDocId(tree) ?: return null
                if (current.docId == rootId) return null
                LocalLocation(
                    backend = LocalBackend.SAF_TREE,
                    displayPath = formatSafDisplayPath(context, tree, rootId),
                    treeUri = tree,
                    docId = rootId,
                )
            }
            LocalBackend.MEDIASTORE -> {
                val norm = normalizeMediaRelPath(current.mediaRelPath)
                if (norm == DEFAULT_MEDIA_REL || !norm.startsWith("$DEFAULT_MEDIA_REL/")) return null
                val parentRel = norm.substringBeforeLast('/').ifBlank { DEFAULT_MEDIA_REL }
                LocalLocation(
                    backend = LocalBackend.MEDIASTORE,
                    displayPath = parentRel,
                    mediaRelPath = parentRel,
                )
            }
        }
    }

    fun createFolder(context: Context, location: LocalLocation, rawName: String): Result<String> {
        val clean = sanitizeFolderName(rawName)
            ?: return Result.failure(IllegalArgumentException("Invalid folder name"))
        val appContext = context.applicationContext
        return try {
            when (location.backend) {
                LocalBackend.ALL_FILES -> {
                    val parent = location.fileDir
                        ?: return Result.failure(IllegalStateException("Folder unavailable"))
                    val target = File(parent, clean)
                    if (target.exists()) {
                        return Result.failure(IllegalStateException("Folder '$clean' already exists"))
                    }
                    if (!target.mkdirs()) {
                        return Result.failure(IllegalStateException("Could not create folder '$clean'"))
                    }
                    Result.success(clean)
                }
                LocalBackend.SAF_TREE -> {
                    val tree = location.treeUri
                        ?: return Result.failure(IllegalStateException("SAF folder missing"))
                    val docId = location.docId
                        ?: return Result.failure(IllegalStateException("SAF document ID missing"))
                    val parentUri = DocumentsContract.buildDocumentUriUsingTree(tree, docId)
                    val existing = listSafChildNames(appContext, tree, docId)
                    if (existing.any { it.equals(clean, ignoreCase = true) }) {
                        return Result.failure(IllegalStateException("Folder '$clean' already exists"))
                    }
                    val created = DocumentsContract.createDocument(
                        appContext.contentResolver,
                        parentUri,
                        DocumentsContract.Document.MIME_TYPE_DIR,
                        clean,
                    ) ?: return Result.failure(IllegalStateException("Provider rejected folder creation"))
                    val actualName = querySafDisplayName(appContext, created) ?: clean
                    Result.success(actualName)
                }
                LocalBackend.MEDIASTORE -> {
                    val fullRel = "${normalizeMediaRelPath(location.mediaRelPath)}/$clean"
                    addVirtualDir(appContext, fullRel)
                    Result.success(clean)
                }
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun renameEntry(context: Context, entry: LocalEntry, rawNewName: String): Result<Unit> {
        val clean = sanitizeFolderName(rawNewName)
            ?: return Result.failure(IllegalArgumentException("Invalid name"))
        if (clean == entry.name) return Result.success(Unit)
        val appContext = context.applicationContext

        return try {
            when (entry.backend) {
                LocalBackend.ALL_FILES -> {
                    val src = entry.filePath?.let { File(it) }
                        ?: return Result.failure(IllegalStateException("File missing"))
                    val dst = File(src.parentFile, clean)
                    if (dst.exists()) {
                        return Result.failure(IllegalStateException("'$clean' already exists"))
                    }
                    if (!src.renameTo(dst)) {
                        return Result.failure(IllegalStateException("Rename failed"))
                    }
                    notifyMediaScan(appContext, dst)
                    Result.success(Unit)
                }
                LocalBackend.SAF_TREE -> {
                    val uri = entry.contentUri
                        ?: return Result.failure(IllegalStateException("Document URI missing"))
                    val renamed = DocumentsContract.renameDocument(appContext.contentResolver, uri, clean)
                        ?: return Result.failure(IllegalStateException("Rename failed"))
                    Result.success(Unit).also { renamed.toString() }
                }
                LocalBackend.MEDIASTORE -> {
                    if (entry.isDir) {
                        val oldRel = normalizeMediaRelPath(entry.mediaSubPath ?: return Result.failure(IllegalStateException("Folder path missing")))
                        val parentRel = oldRel.substringBeforeLast('/')
                        val newRel = "$parentRel/$clean"
                        renameVirtualDir(appContext, oldRel, newRel)
                        // If active destination was inside oldRel, migrate it too.
                        val savedRel = normalizeMediaRelPath(prefs(appContext).getString(KEY_MEDIA_SUBPATH, DEFAULT_MEDIA_REL))
                        if (savedRel == oldRel || savedRel.startsWith("$oldRel/")) {
                            val updatedDest = newRel + savedRel.removePrefix(oldRel)
                            setMediaStoreDestination(appContext, updatedDest)
                        }
                        Result.success(Unit)
                    } else {
                        val uri = entry.contentUri
                            ?: return Result.failure(IllegalStateException("File URI missing"))
                        val cv = ContentValues().apply {
                            put(MediaStore.Downloads.DISPLAY_NAME, clean)
                        }
                        val count = appContext.contentResolver.update(uri, cv, null, null)
                        if (count <= 0) {
                            Result.failure(IllegalStateException("Could not rename file"))
                        } else {
                            Result.success(Unit)
                        }
                    }
                }
            }
        } catch (se: SecurityException) {
            Result.failure(
                IllegalStateException(
                    "Android denied permission on this item. Grant Full Storage Access in Storage settings to edit files created by other apps.",
                    se,
                ),
            )
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun deleteEntry(context: Context, entry: LocalEntry): Result<Unit> {
        val appContext = context.applicationContext
        return try {
            when (entry.backend) {
                LocalBackend.ALL_FILES -> {
                    val f = entry.filePath?.let { File(it) }
                        ?: return Result.failure(IllegalStateException("File missing"))
                    if (!f.exists()) return Result.success(Unit)
                    val ok = if (f.isDirectory) f.deleteRecursively() else f.delete()
                    if (!ok) Result.failure(IllegalStateException("Delete failed")) else Result.success(Unit)
                }
                LocalBackend.SAF_TREE -> {
                    val uri = entry.contentUri
                        ?: return Result.failure(IllegalStateException("Document URI missing"))
                    val ok = DocumentsContract.deleteDocument(appContext.contentResolver, uri)
                    if (!ok) Result.failure(IllegalStateException("Delete failed")) else Result.success(Unit)
                }
                LocalBackend.MEDIASTORE -> {
                    if (entry.isDir) {
                        val rel = normalizeMediaRelPath(entry.mediaSubPath ?: return Result.failure(IllegalStateException("Folder path missing")))
                        removeVirtualDir(appContext, rel)
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            val children = listMediaStoreFilesUnder(appContext, rel)
                            for (u in children) {
                                appContext.contentResolver.delete(u, null, null)
                            }
                        }
                        val savedRel = normalizeMediaRelPath(prefs(appContext).getString(KEY_MEDIA_SUBPATH, DEFAULT_MEDIA_REL))
                        if (savedRel == rel || savedRel.startsWith("$rel/")) {
                            setMediaStoreDestination(appContext, DEFAULT_MEDIA_REL)
                        }
                        Result.success(Unit)
                    } else {
                        val uri = entry.contentUri
                            ?: return Result.failure(IllegalStateException("File URI missing"))
                        val deleted = appContext.contentResolver.delete(uri, null, null)
                        if (deleted <= 0) {
                            Result.failure(IllegalStateException("Could not delete file"))
                        } else {
                            Result.success(Unit)
                        }
                    }
                }
            }
        } catch (se: SecurityException) {
            Result.failure(
                IllegalStateException(
                    "Android denied deletion on a file owned by another app. Grant Full Storage Access in Storage settings to delete it.",
                    se,
                ),
            )
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun getSharableUri(context: Context, entry: LocalEntry): Uri? {
        return when (entry.backend) {
            LocalBackend.ALL_FILES -> {
                val f = entry.filePath?.let { File(it) } ?: return null
                FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", f)
            }
            LocalBackend.SAF_TREE, LocalBackend.MEDIASTORE -> entry.contentUri
        }
    }

    fun prepareApkForInstall(context: Context, entry: LocalEntry): Pair<File, String> {
        val appContext = context.applicationContext
        val digest = MessageDigest.getInstance("SHA-256")
        if (entry.backend == LocalBackend.ALL_FILES && !entry.filePath.isNullOrBlank()) {
            val f = File(entry.filePath)
            f.inputStream().use { inp ->
                val buf = ByteArray(65536)
                while (true) {
                    val n = inp.read(buf)
                    if (n <= 0) break
                    digest.update(buf, 0, n)
                }
            }
            val sha = digest.digest().joinToString("") { "%02x".format(it) }
            return f to sha
        }

        val srcUri = entry.contentUri
            ?: throw IllegalStateException("APK URI unavailable")
        val dir = File(appContext.filesDir, "downloads").apply { mkdirs() }
        val safeName = sanitizeApkCacheName(entry.name)
        val outFile = File(dir, safeName)
        appContext.contentResolver.openInputStream(srcUri)?.use { inp ->
            outFile.outputStream().use { out ->
                val buf = ByteArray(65536)
                while (true) {
                    val n = inp.read(buf)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                    digest.update(buf, 0, n)
                }
            }
        } ?: throw IllegalStateException("Cannot read APK stream")
        val sha = digest.digest().joinToString("") { "%02x".format(it) }
        return outFile to sha
    }

    private fun sanitizeSubdirSegments(relativeSubdir: String): List<String> {
        if (relativeSubdir.isBlank()) return emptyList()
        val out = mutableListOf<String>()
        for (rawSeg in relativeSubdir.split('/', '\\')) {
            val cleaned = rawSeg
                .trim()
                .replace(Regex("[\\x00-\\x1f<>:\"|?*]"), "_")
                .trim('.')
                .trim()
            if (cleaned.isNotEmpty() && cleaned != "." && cleaned != "..") {
                out.add(cleaned)
            }
        }
        return out
    }

    private fun resolveOrCreateSafSubdir(
        context: Context,
        treeUri: Uri,
        rootDocId: String,
        segments: List<String>,
    ): String {
        var curDocId = rootDocId
        for (seg in segments) {
            var foundId: String? = null
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, curDocId)
            try {
                context.contentResolver.query(
                    childrenUri,
                    arrayOf(
                        DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                        DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                        DocumentsContract.Document.COLUMN_MIME_TYPE,
                    ),
                    null,
                    null,
                    null,
                )?.use { c ->
                    val idIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                    val nameIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                    val mimeIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                    while (c.moveToNext()) {
                        val name = if (nameIdx >= 0) c.getString(nameIdx) else null
                        val mime = if (mimeIdx >= 0) c.getString(mimeIdx) else null
                        val id = if (idIdx >= 0) c.getString(idIdx) else null
                        if (id != null && name != null &&
                            mime == DocumentsContract.Document.MIME_TYPE_DIR &&
                            name.equals(seg, ignoreCase = true)
                        ) {
                            foundId = id
                            break
                        }
                    }
                }
            } catch (_: Exception) {}

            curDocId = foundId ?: run {
                val parentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, curDocId)
                val created = DocumentsContract.createDocument(
                    context.contentResolver,
                    parentUri,
                    DocumentsContract.Document.MIME_TYPE_DIR,
                    seg,
                ) ?: throw IllegalStateException("Cannot create subfolder $seg")
                DocumentsContract.getDocumentId(created)
            }
        }
        return curDocId
    }

    fun openDownloadTarget(
        context: Context,
        safeName: String,
        isApk: Boolean,
        relativeSubdir: String = "",
    ): DownloadTarget {
        val appContext = context.applicationContext
        val dest = getActiveDestination(appContext)
        val mime = guessMimeType(safeName, isApk)
        return createDownloadTarget(appContext, dest, safeName, mime, relativeSubdir)
    }

    private fun createDownloadTarget(
        context: Context,
        dest: LocalLocation,
        safeName: String,
        mime: String,
        relativeSubdir: String = "",
    ): DownloadTarget {
        val appContext = context.applicationContext
        val subdirSegments = sanitizeSubdirSegments(relativeSubdir)
        val subdirSuffix = if (subdirSegments.isEmpty()) "" else "/" + subdirSegments.joinToString("/")

        when (dest.backend) {
            LocalBackend.ALL_FILES -> {
                var dir = (dest.fileDir ?: defaultAllFilesDir()).apply { mkdirs() }
                for (seg in subdirSegments) {
                    dir = File(dir, seg).apply { mkdirs() }
                }
                val finalFile = resolveUniqueFile(dir, safeName)
                val stream = finalFile.outputStream()
                val label = "${formatAllFilesDisplayPath(dir)}/${finalFile.name}"
                return DownloadTarget(
                    outputStream = stream,
                    finalName = finalFile.name,
                    savedLabel = label,
                    directFile = finalFile,
                    contentUri = null,
                    backend = LocalBackend.ALL_FILES,
                    cleanupFn = {
                        if (finalFile.exists()) finalFile.delete()
                    },
                )
            }
            LocalBackend.SAF_TREE -> {
                val tree = dest.treeUri ?: throw IllegalStateException("SAF folder unavailable")
                val rootDocId = dest.docId ?: throw IllegalStateException("SAF docId unavailable")
                val docId = if (subdirSegments.isEmpty()) {
                    rootDocId
                } else {
                    resolveOrCreateSafSubdir(appContext, tree, rootDocId, subdirSegments)
                }
                val parentUri = DocumentsContract.buildDocumentUriUsingTree(tree, docId)
                val existing = listSafChildNames(appContext, tree, docId)
                val uniqueName = resolveUniqueNameAgainst(safeName) { candidate ->
                    existing.any { it.equals(candidate, ignoreCase = true) }
                }
                val docUri = DocumentsContract.createDocument(
                    appContext.contentResolver,
                    parentUri,
                    mime,
                    uniqueName,
                ) ?: throw IllegalStateException("Cannot create document in selected folder")
                val actualName = querySafDisplayName(appContext, docUri) ?: uniqueName
                val stream = try {
                    appContext.contentResolver.openOutputStream(docUri, "w")
                        ?: throw IllegalStateException("Cannot open SAF output stream")
                } catch (e: Exception) {
                    try {
                        DocumentsContract.deleteDocument(appContext.contentResolver, docUri)
                    } catch (_: Exception) {}
                    throw e
                }
                val label = "${dest.displayPath.trimEnd('/')}$subdirSuffix/$actualName"
                return DownloadTarget(
                    outputStream = stream,
                    finalName = actualName,
                    savedLabel = label,
                    directFile = null,
                    contentUri = docUri,
                    backend = LocalBackend.SAF_TREE,
                    cleanupFn = {
                        DocumentsContract.deleteDocument(appContext.contentResolver, docUri)
                    },
                )
            }
            LocalBackend.MEDIASTORE -> {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                    throw IllegalStateException("MediaStore requires Android 10+")
                }
                val baseRel = normalizeMediaRelPath(dest.mediaRelPath)
                val rel = if (subdirSegments.isEmpty()) {
                    baseRel
                } else {
                    normalizeMediaRelPath("$baseRel/${subdirSegments.joinToString("/")}")
                }
                val finalName = resolveUniqueMediaName(appContext, rel, safeName)
                val cv = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, finalName)
                    put(MediaStore.Downloads.MIME_TYPE, mime)
                    put(MediaStore.Downloads.RELATIVE_PATH, rel)
                }
                val uri = appContext.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv)
                    ?: throw IllegalStateException("Cannot create download entry in $rel")
                val stream = try {
                    appContext.contentResolver.openOutputStream(uri)
                        ?: throw IllegalStateException("Cannot open download stream")
                } catch (e: Exception) {
                    try {
                        appContext.contentResolver.delete(uri, null, null)
                    } catch (_: Exception) {}
                    throw e
                }
                val label = "$rel/$finalName"
                return DownloadTarget(
                    outputStream = stream,
                    finalName = finalName,
                    savedLabel = label,
                    directFile = null,
                    contentUri = uri,
                    backend = LocalBackend.MEDIASTORE,
                    cleanupFn = {
                        appContext.contentResolver.delete(uri, null, null)
                    },
                )
            }
        }
    }

    fun notifyMediaScan(context: Context, file: File) {
        try {
            MediaScannerConnection.scanFile(
                context.applicationContext,
                arrayOf(file.absolutePath),
                null,
                null,
            )
        } catch (_: Exception) {}
    }

    private fun listAllFiles(dir: File?): List<LocalEntry> {
        if (dir == null || !dir.exists() || !dir.isDirectory) return emptyList()
        val files = dir.listFiles() ?: return emptyList()
        return files.mapNotNull { f ->
            val name = f.name
            if (name.startsWith(".part-") || name.startsWith("dl-") && name.endsWith(".part")) {
                return@mapNotNull null
            }
            val isDir = f.isDirectory
            val isApk = !isDir && name.endsWith(".apk", ignoreCase = true)
            val mime = if (isDir) DocumentsContract.Document.MIME_TYPE_DIR else guessMimeType(name, isApk)
            LocalEntry(
                name = name,
                isDir = isDir,
                size = if (isDir) 0L else f.length(),
                mtimeMs = f.lastModified(),
                mimeType = mime,
                isApk = isApk,
                backend = LocalBackend.ALL_FILES,
                filePath = f.absolutePath,
            )
        }
    }

    private fun listSafTree(context: Context, treeUri: Uri?, docId: String?): List<LocalEntry> {
        if (treeUri == null || docId.isNullOrBlank()) return emptyList()
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, docId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
        )
        val out = mutableListOf<LocalEntry>()
        try {
            context.contentResolver.query(childrenUri, projection, null, null, null)?.use { c ->
                val idIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val nameIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val mimeIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                val sizeIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
                val modIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
                while (c.moveToNext()) {
                    val childId = if (idIdx >= 0) c.getString(idIdx) else continue
                    val name = (if (nameIdx >= 0) c.getString(nameIdx) else null) ?: continue
                    val mime = (if (mimeIdx >= 0) c.getString(mimeIdx) else null) ?: "application/octet-stream"
                    val isDir = mime == DocumentsContract.Document.MIME_TYPE_DIR
                    val size = if (!isDir && sizeIdx >= 0 && !c.isNull(sizeIdx)) c.getLong(sizeIdx) else 0L
                    val mtime = if (modIdx >= 0 && !c.isNull(modIdx)) c.getLong(modIdx) else 0L
                    val isApk = !isDir && name.endsWith(".apk", ignoreCase = true)
                    val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, childId)
                    out.add(
                        LocalEntry(
                            name = name,
                            isDir = isDir,
                            size = size,
                            mtimeMs = mtime,
                            mimeType = if (isDir) mime else guessMimeType(name, isApk, mime),
                            isApk = isApk,
                            backend = LocalBackend.SAF_TREE,
                            contentUri = docUri,
                            docId = childId,
                        ),
                    )
                }
            }
        } catch (_: Exception) {}
        return out
    }

    private fun listMediaStore(context: Context, relPath: String): List<LocalEntry> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return emptyList()
        val targetRel = normalizeMediaRelPath(relPath)
        val entries = mutableListOf<LocalEntry>()
        val childFolderNames = linkedSetOf<String>()

        val proj = arrayOf(
            MediaStore.Downloads._ID,
            MediaStore.Downloads.DISPLAY_NAME,
            MediaStore.Downloads.RELATIVE_PATH,
            MediaStore.Downloads.MIME_TYPE,
            MediaStore.Downloads.SIZE,
            MediaStore.Downloads.DATE_MODIFIED,
            MediaStore.MediaColumns.IS_PENDING,
        )
        val sel = "${MediaStore.Downloads.RELATIVE_PATH} LIKE ?"
        val args = arrayOf("$DEFAULT_MEDIA_REL%")

        try {
            context.contentResolver.query(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                proj,
                sel,
                args,
                null,
            )?.use { c ->
                val idIdx = c.getColumnIndexOrThrow(MediaStore.Downloads._ID)
                val nameIdx = c.getColumnIndex(MediaStore.Downloads.DISPLAY_NAME)
                val relIdx = c.getColumnIndex(MediaStore.Downloads.RELATIVE_PATH)
                val mimeIdx = c.getColumnIndex(MediaStore.Downloads.MIME_TYPE)
                val sizeIdx = c.getColumnIndex(MediaStore.Downloads.SIZE)
                val modIdx = c.getColumnIndex(MediaStore.Downloads.DATE_MODIFIED)
                val pendIdx = c.getColumnIndex(MediaStore.MediaColumns.IS_PENDING)

                while (c.moveToNext()) {
                    if (pendIdx >= 0 && c.getInt(pendIdx) != 0) continue
                    val rowRelRaw = if (relIdx >= 0) c.getString(relIdx) else continue
                    val rowRel = normalizeMediaRelPath(rowRelRaw)
                    if (rowRel == targetRel) {
                        val id = c.getLong(idIdx)
                        val name = (if (nameIdx >= 0) c.getString(nameIdx) else null) ?: continue
                        val mime = (if (mimeIdx >= 0) c.getString(mimeIdx) else null) ?: "application/octet-stream"
                        val size = if (sizeIdx >= 0) c.getLong(sizeIdx) else 0L
                        val mtimeMs = if (modIdx >= 0) c.getLong(modIdx) * 1000L else 0L
                        val isApk = name.endsWith(".apk", ignoreCase = true)
                        val contentUri = ContentUris.withAppendedId(
                            MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                            id,
                        )
                        entries.add(
                            LocalEntry(
                                name = name,
                                isDir = false,
                                size = size,
                                mtimeMs = mtimeMs,
                                mimeType = guessMimeType(name, isApk, mime),
                                isApk = isApk,
                                backend = LocalBackend.MEDIASTORE,
                                contentUri = contentUri,
                            ),
                        )
                    } else if (rowRel.startsWith("$targetRel/")) {
                        val firstChild = rowRel.removePrefix("$targetRel/").substringBefore('/')
                        if (firstChild.isNotBlank()) childFolderNames.add(firstChild)
                    }
                }
            }
        } catch (_: Exception) {}

        // Merge user-created virtual folders so empty newly created folders are visible.
        for (vDir in getVirtualDirs(context)) {
            if (vDir.startsWith("$targetRel/")) {
                val firstChild = vDir.removePrefix("$targetRel/").substringBefore('/')
                if (firstChild.isNotBlank()) childFolderNames.add(firstChild)
            }
        }

        val folderEntries = childFolderNames.map { folderName ->
            LocalEntry(
                name = folderName,
                isDir = true,
                size = 0L,
                mtimeMs = 0L,
                mimeType = DocumentsContract.Document.MIME_TYPE_DIR,
                isApk = false,
                backend = LocalBackend.MEDIASTORE,
                mediaSubPath = "$targetRel/$folderName",
            )
        }
        return folderEntries + entries
    }

    private fun listMediaStoreFilesUnder(context: Context, relPrefix: String): List<Uri> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return emptyList()
        val norm = normalizeMediaRelPath(relPrefix)
        val uris = mutableListOf<Uri>()
        val proj = arrayOf(MediaStore.Downloads._ID, MediaStore.Downloads.RELATIVE_PATH)
        val sel = "${MediaStore.Downloads.RELATIVE_PATH} LIKE ?"
        val args = arrayOf("$norm%")
        try {
            context.contentResolver.query(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                proj,
                sel,
                args,
                null,
            )?.use { c ->
                val idIdx = c.getColumnIndexOrThrow(MediaStore.Downloads._ID)
                val relIdx = c.getColumnIndex(MediaStore.Downloads.RELATIVE_PATH)
                while (c.moveToNext()) {
                    val rowRel = normalizeMediaRelPath(if (relIdx >= 0) c.getString(relIdx) else "")
                    if (rowRel == norm || rowRel.startsWith("$norm/")) {
                        uris.add(ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, c.getLong(idIdx)))
                    }
                }
            }
        } catch (_: Exception) {}
        return uris
    }

    private fun getVirtualDirs(context: Context): Set<String> = synchronized(virtualDirLock) {
        val raw = prefs(context).getStringSet(KEY_VIRTUAL_DIRS, emptySet()) ?: emptySet()
        raw.map { normalizeMediaRelPath(it) }.toSet()
    }

    private fun addVirtualDir(context: Context, relPath: String) = synchronized(virtualDirLock) {
        val norm = normalizeMediaRelPath(relPath)
        val cur = getVirtualDirs(context).toMutableSet()
        cur.add(norm)
        prefs(context).edit().putStringSet(KEY_VIRTUAL_DIRS, cur).apply()
    }

    private fun renameVirtualDir(context: Context, oldRel: String, newRel: String) = synchronized(virtualDirLock) {
        val oldNorm = normalizeMediaRelPath(oldRel)
        val newNorm = normalizeMediaRelPath(newRel)
        val cur = getVirtualDirs(context)
        val next = cur.map { v ->
            when {
                v == oldNorm -> newNorm
                v.startsWith("$oldNorm/") -> newNorm + v.removePrefix(oldNorm)
                else -> v
            }
        }.toMutableSet()
        next.add(newNorm)
        prefs(context).edit().putStringSet(KEY_VIRTUAL_DIRS, next).apply()
    }

    private fun removeVirtualDir(context: Context, rel: String) = synchronized(virtualDirLock) {
        val norm = normalizeMediaRelPath(rel)
        val next = getVirtualDirs(context).filterNot { it == norm || it.startsWith("$norm/") }.toSet()
        prefs(context).edit().putStringSet(KEY_VIRTUAL_DIRS, next).apply()
    }

    private fun isSafUriValid(context: Context, treeUri: Uri): Boolean {
        val perms = context.contentResolver.persistedUriPermissions
        if (!perms.any { it.uri == treeUri && it.isReadPermission && it.isWritePermission }) {
            return false
        }
        val docId = safeTreeDocId(treeUri) ?: return false
        val probe = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
        return querySafDisplayName(context, probe) != null
    }

    private fun safeTreeDocId(treeUri: Uri): String? = try {
        DocumentsContract.getTreeDocumentId(treeUri)
    } catch (_: Exception) {
        null
    }

    private fun listSafChildNames(context: Context, treeUri: Uri, docId: String): List<String> {
        val out = mutableListOf<String>()
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, docId)
        try {
            context.contentResolver.query(
                childrenUri,
                arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                null,
                null,
                null,
            )?.use { c ->
                val idx = c.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                while (c.moveToNext()) {
                    if (idx >= 0) c.getString(idx)?.let { out.add(it) }
                }
            }
        } catch (_: Exception) {}
        return out
    }

    private fun querySafDisplayName(context: Context, docUri: Uri): String? {
        return try {
            context.contentResolver.query(
                docUri,
                arrayOf(OpenableColumns.DISPLAY_NAME),
                null,
                null,
                null,
            )?.use { c ->
                if (c.moveToFirst()) {
                    val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) c.getString(idx) else null
                } else {
                    null
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    data class LocalBatchOpResult(
        val succeeded: Int,
        val skipped: Int,
        val failed: Int,
        val lastError: String? = null,
    )

    fun copyOrMoveEntries(
        context: Context,
        entries: List<LocalEntry>,
        destLocation: LocalLocation,
        isMove: Boolean,
    ): LocalBatchOpResult {
        var succeeded = 0
        var skipped = 0
        var failed = 0
        var lastError: String? = null

        val destRealDir = resolveRealDirForLocation(context, destLocation)
        val destCanon = destRealDir?.let { runCatching { it.canonicalPath }.getOrNull() }

        for (entry in entries) {
            try {
                // Guard: prevent moving/copying a directory into itself or a subfolder
                val srcFile = entry.filePath?.let { File(it) }
                if (entry.isDir && srcFile != null && destCanon != null) {
                    val srcCanon = runCatching { srcFile.canonicalPath }.getOrNull()
                    if (srcCanon != null && (destCanon == srcCanon || destCanon.startsWith(srcCanon + File.separator))) {
                        failed++
                        lastError = "Cannot ${if (isMove) "move" else "copy"} folder into itself: ${entry.name}"
                        continue
                    }
                }
                // Guard: same directory move is a no-op skip
                if (isMove && srcFile != null && destCanon != null) {
                    val srcParentCanon = runCatching { srcFile.parentFile?.canonicalPath }.getOrNull()
                    if (srcParentCanon != null && srcParentCanon == destCanon) {
                        skipped++
                        continue
                    }
                }

                val ok = when {
                    srcFile != null && srcFile.exists() && destRealDir != null && destRealDir.isDirectory -> {
                        val target = resolveUniqueFile(destRealDir, entry.name)
                        if (isMove) {
                            if (srcFile.renameTo(target)) {
                                notifyMediaScan(context, target)
                                notifyMediaScan(context, srcFile)
                                true
                            } else {
                                copyFileOrDirRecursive(srcFile, target)
                                deleteFileOrDirRecursive(srcFile)
                                notifyMediaScan(context, target)
                                true
                            }
                        } else {
                            copyFileOrDirRecursive(srcFile, target)
                            notifyMediaScan(context, target)
                            true
                        }
                    }
                    else -> {
                        if (entry.isDir) {
                            // Cross-backend directory copy/move is only supported on direct File paths
                            failed++
                            lastError = "Folder ${if (isMove) "move" else "copy"} requires direct file access: ${entry.name}"
                            continue
                        }
                        val srcUri = entry.contentUri
                        if (srcUri == null) {
                            failed++
                            lastError = "Source unavailable: ${entry.name}"
                            continue
                        }
                        val mime = entry.mimeType.ifBlank { "application/octet-stream" }
                        val target = createDownloadTarget(context, destLocation, entry.name, mime)
                        try {
                            context.contentResolver.openInputStream(srcUri)?.use { input ->
                                copyStreamBuffered(input, target.outputStream)
                            } ?: throw IllegalStateException("Cannot open source stream")
                            target.outputStream.flush()
                            target.outputStream.close()
                            target.directFile?.let { notifyMediaScan(context, it) }
                            if (isMove) {
                                deleteEntry(context, entry)
                            }
                            true
                        } catch (e: Exception) {
                            runCatching { target.outputStream.close() }
                            target.cleanupOnError()
                            throw e
                        }
                    }
                }
                if (ok) succeeded++ else failed++
            } catch (e: Exception) {
                failed++
                lastError = e.message ?: "Operation failed for ${entry.name}"
            }
        }
        return LocalBatchOpResult(succeeded, skipped, failed, lastError)
    }

    fun extractZip(
        context: Context,
        entry: LocalEntry,
        destLocation: LocalLocation,
        createSubfolder: Boolean,
    ): Result<Int> = runCatching {
        val baseDir = resolveRealDirForLocation(context, destLocation)
        val folderName = entry.name.removeSuffix(".zip").removeSuffix(".ZIP").trim().ifEmpty { "extracted" }
        val inputStream: InputStream = when {
            entry.filePath != null && File(entry.filePath).isFile -> FileInputStream(File(entry.filePath))
            entry.contentUri != null -> context.contentResolver.openInputStream(entry.contentUri)
                ?: error("Cannot open zip stream")
            else -> error("Zip file is unavailable")
        }

        val targetRootDir = if (baseDir != null && baseDir.isDirectory) {
            if (createSubfolder) resolveUniqueFile(baseDir, folderName).apply { mkdirs() } else baseDir
        } else {
            null
        }
        val targetRootCanon = targetRootDir?.canonicalPath

        var extractedCount = 0
        inputStream.use { raw ->
            ZipInputStream(raw.buffered(65536)).use { zis ->
                var zipEntry: ZipEntry? = zis.nextEntry
                while (zipEntry != null) {
                    val rawName = zipEntry.name.replace('\\', '/')
                    // Zip Slip guard: reject absolute paths and any '..' segment
                    if (rawName.startsWith("/") || rawName.contains(":") || rawName.split('/').any { it == ".." }) {
                        throw SecurityException("Unsafe zip entry blocked: $rawName")
                    }
                    val cleanRel = rawName.trim('/').split('/').filter { it.isNotBlank() && it != "." }.joinToString("/")
                    if (cleanRel.isNotEmpty()) {
                        if (targetRootDir != null && targetRootCanon != null) {
                            val outFile = File(targetRootDir, cleanRel)
                            val outCanon = outFile.canonicalPath
                            if (outCanon != targetRootCanon && !outCanon.startsWith(targetRootCanon + File.separator)) {
                                throw SecurityException("Zip Slip blocked: $rawName")
                            }
                            if (zipEntry.isDirectory) {
                                outFile.mkdirs()
                            } else {
                                outFile.parentFile?.mkdirs()
                                FileOutputStream(outFile).use { fos ->
                                    copyStreamBuffered(zis, fos)
                                }
                                notifyMediaScan(context, outFile)
                                extractedCount++
                            }
                        } else if (!zipEntry.isDirectory) {
                            val flatName = cleanRel.substringAfterLast('/')
                            val mime = guessMimeType(flatName, flatName.endsWith(".apk", ignoreCase = true))
                            val target = createDownloadTarget(context, destLocation, flatName, mime)
                            try {
                                copyStreamBuffered(zis, target.outputStream)
                                target.outputStream.flush()
                                target.outputStream.close()
                                target.directFile?.let { notifyMediaScan(context, it) }
                                extractedCount++
                            } catch (e: Exception) {
                                runCatching { target.outputStream.close() }
                                target.cleanupOnError()
                                throw e
                            }
                        }
                    }
                    zis.closeEntry()
                    zipEntry = zis.nextEntry
                }
            }
        }
        extractedCount
    }

    fun compressToZip(
        context: Context,
        entries: List<LocalEntry>,
        destLocation: LocalLocation,
        zipFileName: String,
    ): Result<String> = runCatching {
        val cleanBase = zipFileName.trim().ifEmpty { "archive" }.let {
            if (it.endsWith(".zip", ignoreCase = true)) it else "$it.zip"
        }
        val destDir = resolveRealDirForLocation(context, destLocation)
        val outFile: File?
        val target: DownloadTarget?
        val finalName: String
        val rawOut: OutputStream

        if (destDir != null && destDir.isDirectory) {
            outFile = resolveUniqueFile(destDir, cleanBase)
            finalName = outFile.name
            rawOut = FileOutputStream(outFile)
            target = null
        } else {
            outFile = null
            target = createDownloadTarget(context, destLocation, cleanBase, "application/zip")
            finalName = target.finalName
            rawOut = target.outputStream
        }

        try {
            ZipOutputStream(rawOut.buffered(65536)).use { zos ->
                for (entry in entries) {
                    val srcFile = entry.filePath?.let { File(it) }
                    if (srcFile != null && srcFile.exists()) {
                        addFileToZip(zos, srcFile, srcFile.name)
                    } else if (!entry.isDir && entry.contentUri != null) {
                        context.contentResolver.openInputStream(entry.contentUri)?.use { input ->
                            zos.putNextEntry(ZipEntry(entry.name))
                            copyStreamBuffered(input, zos)
                            zos.closeEntry()
                        }
                    }
                }
            }
            outFile?.let { notifyMediaScan(context, it) }
            target?.directFile?.let { notifyMediaScan(context, it) }
        } catch (e: Exception) {
            runCatching { rawOut.close() }
            outFile?.delete()
            target?.cleanupOnError()
            throw e
        }
        finalName
    }

    fun computeSha256(context: Context, entry: LocalEntry): Result<String> = runCatching {
        val digest = MessageDigest.getInstance("SHA-256")
        val input: InputStream = when {
            entry.filePath != null && File(entry.filePath).isFile -> FileInputStream(File(entry.filePath))
            entry.contentUri != null -> context.contentResolver.openInputStream(entry.contentUri)
                ?: error("Cannot open file stream")
            else -> error("File is unavailable")
        }
        input.use { stream ->
            val buf = ByteArray(65536)
            while (true) {
                val n = stream.read(buf)
                if (n <= 0) break
                digest.update(buf, 0, n)
            }
        }
        digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun copyStreamBuffered(input: InputStream, output: OutputStream) {
        val buf = ByteArray(65536)
        while (true) {
            val n = input.read(buf)
            if (n <= 0) break
            output.write(buf, 0, n)
        }
    }

    private fun copyFileOrDirRecursive(src: File, dst: File) {
        if (src.isDirectory) {
            if (!dst.exists()) dst.mkdirs()
            src.listFiles()?.forEach { child ->
                copyFileOrDirRecursive(child, File(dst, child.name))
            }
        } else {
            dst.parentFile?.mkdirs()
            FileInputStream(src).use { input ->
                FileOutputStream(dst).use { output ->
                    copyStreamBuffered(input, output)
                }
            }
        }
    }

    private fun deleteFileOrDirRecursive(target: File) {
        if (target.isDirectory) {
            target.listFiles()?.forEach { deleteFileOrDirRecursive(it) }
        }
        target.delete()
    }

    private fun addFileToZip(zos: ZipOutputStream, file: File, entryPath: String) {
        if (file.isDirectory) {
            val dirEntry = if (entryPath.endsWith("/")) entryPath else "$entryPath/"
            val children = file.listFiles()
            if (children.isNullOrEmpty()) {
                zos.putNextEntry(ZipEntry(dirEntry))
                zos.closeEntry()
            } else {
                children.forEach { child ->
                    addFileToZip(zos, child, "$dirEntry${child.name}")
                }
            }
        } else {
            zos.putNextEntry(ZipEntry(entryPath))
            FileInputStream(file).use { input ->
                copyStreamBuffered(input, zos)
            }
            zos.closeEntry()
        }
    }

    private fun resolveUniqueFile(dir: File, baseName: String): File {
        var out = File(dir, baseName)
        if (!out.exists()) return out
        val (stem, extPart) = splitStemExt(baseName)
        for (idx in 1..100) {
            out = File(dir, "$stem ($idx)$extPart")
            if (!out.exists()) return out
        }
        return File(dir, "${stem}_${System.currentTimeMillis()}$extPart")
    }

    private fun resolveUniqueMediaName(context: Context, relPath: String, baseName: String): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return baseName
        val normRel = normalizeMediaRelPath(relPath)
        return resolveUniqueNameAgainst(baseName) { candidate ->
            try {
                context.contentResolver.query(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    arrayOf(MediaStore.Downloads._ID, MediaStore.Downloads.RELATIVE_PATH),
                    "${MediaStore.Downloads.DISPLAY_NAME} = ? AND ${MediaStore.Downloads.RELATIVE_PATH} LIKE ?",
                    arrayOf(candidate, "$normRel%"),
                    null,
                )?.use { c ->
                    val relIdx = c.getColumnIndex(MediaStore.Downloads.RELATIVE_PATH)
                    while (c.moveToNext()) {
                        val rowRel = if (relIdx >= 0) normalizeMediaRelPath(c.getString(relIdx)) else normRel
                        if (rowRel == normRel) return@use true
                    }
                    false
                } ?: false
            } catch (_: Exception) {
                false
            }
        }
    }

    private fun resolveUniqueNameAgainst(baseName: String, existsFn: (String) -> Boolean): String {
        if (!existsFn(baseName)) return baseName
        val (stem, extPart) = splitStemExt(baseName)
        for (idx in 1..50) {
            val candidate = "$stem ($idx)$extPart"
            if (!existsFn(candidate)) return candidate
        }
        return "${stem}_${System.currentTimeMillis()}$extPart"
    }

    private fun splitStemExt(baseName: String): Pair<String, String> {
        val dot = baseName.lastIndexOf('.')
        val stem = if (dot > 0) baseName.substring(0, dot) else baseName
        val extPart = if (dot > 0) baseName.substring(dot) else ""
        return stem to extPart
    }

    private fun guessMimeType(name: String, isApk: Boolean, fallback: String? = null): String {
        if (isApk) return "application/vnd.android.package-archive"
        val ext = name.substringAfterLast('.', "").lowercase(Locale.US)
        if (ext.isNotEmpty()) {
            val mapped = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
            if (!mapped.isNullOrBlank()) return mapped
        }
        return fallback?.takeIf { it.isNotBlank() && it != "application/octet-stream" }
            ?: "application/octet-stream"
    }

    private fun normalizeMediaRelPath(raw: String?): String {
        val trimmed = raw.orEmpty().replace('\\', '/').trim('/')
        if (trimmed.isEmpty()) return DEFAULT_MEDIA_REL
        val parts = trimmed.split('/').filter { it.isNotBlank() && it != "." && it != ".." }
        val joined = parts.joinToString("/")
        if (joined == DEFAULT_MEDIA_REL || joined.startsWith("$DEFAULT_MEDIA_REL/")) {
            return joined
        }
        return DEFAULT_MEDIA_REL
    }

    private fun sanitizeFolderName(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed == "." || trimmed == "..") return null
        if (Regex("[\\x00-\\x1f<>:\"/\\\\|?*]").containsMatchIn(trimmed)) return null
        return trimmed
    }

    private fun sanitizeApkCacheName(raw: String): String {
        val cleaned = raw
            .replace(Regex("[\\x00-\\x1f<>:\"/\\\\|?*]"), "_")
            .trim()
            .trimStart('.')
            .trim()
        if (cleaned.isEmpty() || cleaned == "." || cleaned == "..") return "install.apk"
        if (cleaned.toByteArray(Charsets.UTF_8).size <= 200) return cleaned
        val ext = if (cleaned.endsWith(".apk", ignoreCase = true)) cleaned.takeLast(4) else ".apk"
        val stemMax = (200 - ext.toByteArray(Charsets.UTF_8).size).coerceAtLeast(16)
        val stemSrc = if (cleaned.endsWith(".apk", ignoreCase = true)) cleaned.dropLast(4) else cleaned
        val sb = StringBuilder()
        var bytes = 0
        var i = 0
        while (i < stemSrc.length) {
            val cp = Character.codePointAt(stemSrc, i)
            val count = Character.charCount(cp)
            val slice = stemSrc.substring(i, i + count)
            val sliceBytes = slice.toByteArray(Charsets.UTF_8).size
            if (bytes + sliceBytes > stemMax) break
            sb.append(slice)
            bytes += sliceBytes
            i += count
        }
        val stem = sb.toString().trimEnd().ifEmpty { "install" }
        return stem + ext
    }

    fun formatAllFilesDisplayPath(dir: File): String {
        val root = storageRootDir().absolutePath.trimEnd('/')
        val full = dir.absolutePath.trimEnd('/')
        if (full == root) return "Internal Storage/"
        if (full.startsWith("$root/")) return full.removePrefix("$root/")
        val storageMatch = Regex("^/storage/([^/]+)(?:/(.*))?$").matchEntire(full)
        if (storageMatch != null) {
            val volName = storageMatch.groupValues[1]
            if (volName != "emulated" && volName != "self") {
                val rel = storageMatch.groupValues[2].trim('/')
                return if (rel.isEmpty()) "SD Card/" else "SD Card/$rel"
            }
        }
        return dir.absolutePath
    }

    private fun formatSafDisplayPath(context: Context, treeUri: Uri, docId: String): String {
        val afterColon = docId.substringAfter(':', "")
        if (afterColon.isNotBlank()) return "SAF: $afterColon"
        if (docId.endsWith(':')) return "SAF: Internal Storage"
        val name = querySafDisplayName(context, DocumentsContract.buildDocumentUriUsingTree(treeUri, docId))
        return if (!name.isNullOrBlank()) "SAF: $name" else "SAF Folder"
    }
}
