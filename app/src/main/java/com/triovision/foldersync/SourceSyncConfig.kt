package com.triovision.foldersync

import android.content.Context
import android.os.Environment
import java.io.File

object SourceSyncConfig {
    private fun prefs(c: Context) = c.getSharedPreferences("settings", Context.MODE_PRIVATE)

    fun defaultSourcePath(): String =
        File(Environment.getExternalStorageDirectory(), "DCIM").absolutePath

    fun getSourcePath(c: Context): String =
        prefs(c).getString("source_path", defaultSourcePath()).orEmpty().trim()

    fun setSourcePath(c: Context, path: String) {
        prefs(c).edit().putString("source_path", path.trim()).apply()
    }

    fun isAutoSyncEnabled(c: Context): Boolean =
        prefs(c).getBoolean("auto_sync_enabled", false)

    fun setAutoSyncEnabled(c: Context, enabled: Boolean) {
        prefs(c).edit().putBoolean("auto_sync_enabled", enabled).apply()
    }

    fun getDestPath(c: Context): String =
        normalizeRemotePath(prefs(c).getString("dest", "").orEmpty())

    fun setDestPath(c: Context, path: String) {
        prefs(c).edit().putString("dest", normalizeRemotePath(path)).apply()
    }

    fun isSkipExisting(c: Context): Boolean =
        prefs(c).getBoolean("skip", true)

    fun setSkipExisting(c: Context, skip: Boolean) {
        prefs(c).edit().putBoolean("skip", skip).apply()
    }

    /** Tracks "remotePath|size|lastModified" so newly added/updated photos upload immediately without duplicates. */
    fun isFileAlreadySynced(c: Context, fingerprint: String): Boolean {
        val set = prefs(c).getStringSet("synced_fingerprints", emptySet()) ?: emptySet()
        return fingerprint in set
    }

    fun markFilesSynced(c: Context, fingerprints: Collection<String>) {
        if (fingerprints.isEmpty()) return
        val existing = prefs(c).getStringSet("synced_fingerprints", emptySet())?.toMutableSet() ?: mutableSetOf()
        existing.addAll(fingerprints)
        prefs(c).edit().putStringSet("synced_fingerprints", existing).apply()
    }

    /** Resolves user-entered path like "DCIM", "/storage/emulated/0/Pictures", or "Download/Work" to a local File directory. */
    fun resolveSourceDir(raw: String): File {
        val trimmed = raw.trim()
        val extRoot = Environment.getExternalStorageDirectory()
        if (trimmed.isEmpty()) return File(extRoot, "DCIM")
        val direct = File(trimmed)
        if (direct.isAbsolute) return direct
        val cleaned = trimmed.removePrefix("/").removePrefix("Internal storage/").removePrefix("Internal storage")
        return if (cleaned.isEmpty()) extRoot else File(extRoot, cleaned)
    }
}
