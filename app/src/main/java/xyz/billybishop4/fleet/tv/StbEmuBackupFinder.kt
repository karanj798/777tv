package xyz.billybishop4.fleet.tv

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream

/**
 * Finding the user's own StbEmu backup on this device (plan §4).
 * StbEmu and 777tv live on the same TV, so the common case needs no
 * file handling at all: scan the two known locations — the
 * shared-storage root for `stbemu.backup-*.zip` (1.1.9) and the
 * public Download folder for `stbemu.back*.json` (2.x) plus the ZIP
 * fallback 1.1.9 uses when the root is unmounted — newest first.
 * Reading another app's shared-storage files needs the legacy
 * storage permission on older Android/Fire OS (declared with a
 * maxSdkVersion cap, requested in context); on newer systems scoped
 * storage blocks the scan and the system file picker (where the TV
 * ships one) or paste-text takes over. The backup is read into
 * memory with a size cap and never copied or logged.
 */

/** True where the legacy storage permission can still grant the scan (the manifest caps the declaration to match). */
internal fun stbEmuStoragePermissionApplies(): Boolean = Build.VERSION.SDK_INT <= 32

internal fun stbEmuStoragePermissionGranted(context: Context): Boolean =
    // Pre-API 23 the permission is install-time granted and
    // Context.checkSelfPermission does not exist yet.
    Build.VERSION.SDK_INT < 23 ||
        context.checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED

/** Candidate backup files in both known locations, newest first. Unreadable directories simply yield nothing. */
internal fun stbEmuBackupCandidates(): List<File> {
    val found = mutableListOf<File>()
    fun scan(dir: File?, matches: (String) -> Boolean) {
        val files = try { dir?.listFiles() } catch (_: Exception) { null } ?: return
        files.filter { it.isFile && matches(it.name.lowercase(java.util.Locale.ROOT)) }
            .forEach { found += it }
    }
    @Suppress("DEPRECATION")
    scan(Environment.getExternalStorageDirectory()) {
        it.startsWith("stbemu.backup-") && it.endsWith(".zip")
    }
    @Suppress("DEPRECATION")
    scan(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)) {
        (it.startsWith("stbemu.back") && it.endsWith(".json")) ||
            (it.startsWith("stbemu.backup-") && it.endsWith(".zip"))
    }
    return found.sortedByDescending { it.lastModified() }
}

/** Reads a stream fully with the backup size cap enforced while reading; null when it exceeds the cap or cannot be read. */
internal fun readStbEmuBackupStream(input: InputStream): ByteArray? {
    return try {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        var total = 0
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            total += read
            if (total > STBEMU_MAX_FILE_BYTES) return null
            out.write(buffer, 0, read)
        }
        out.toByteArray()
    } catch (_: Exception) {
        null
    }
}

/** The newest readable backup on this device, or null when none is found/readable. */
internal fun findStbEmuBackupBytes(): ByteArray? {
    for (candidate in stbEmuBackupCandidates()) {
        val bytes = try {
            candidate.inputStream().use { readStbEmuBackupStream(it) }
        } catch (_: Exception) {
            null
        }
        if (bytes != null) return bytes
    }
    return null
}

/** The system document-picker intent for choosing a backup file; backup MIME types are unreliable, so any file may be chosen and the parser judges. */
internal fun stbEmuPickerIntent(): Intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
    addCategory(Intent.CATEGORY_OPENABLE)
    type = "*/*"
}

/** True when this TV ships a document picker that can answer; many Android TV builds do not, and the UI must not dead-end on one. */
internal fun stbEmuPickerAvailable(context: Context): Boolean =
    stbEmuPickerIntent().resolveActivity(context.packageManager) != null

/** Reads a picked backup through the content resolver, capped; null when unreadable or oversized. */
internal fun readStbEmuBackupUri(context: Context, uri: Uri): ByteArray? = try {
    context.contentResolver.openInputStream(uri)?.use { readStbEmuBackupStream(it) }
} catch (_: Exception) {
    null
}
