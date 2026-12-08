package com.triovision.foldersync

/** Replace characters OneDrive does not allow in file/folder names. */
fun sanitizeName(name: String): String {
    val s = name.replace(Regex("[\"*:<>?/\\\\|]"), "_").trim().trimEnd('.')
    return if (s.isEmpty()) "_" else s
}

/** "Documents\Projects//Site1/" -> "Documents/Projects/Site1" ("" = OneDrive root). */
fun normalizeRemotePath(raw: String): String =
    raw.trim()
        .replace('\\', '/')
        .split('/')
        .map { it.trim() }
        .filter { it.isNotEmpty() && it != "." }
        .joinToString("/") { sanitizeName(it) }

/** Join two remote path parts ("" + "a" -> "a", "a" + "b" -> "a/b"). */
fun joinPath(a: String, b: String): String = if (a.isEmpty()) b else "$a/$b"

/** 75.0 -> "1:15", 3700.0 -> "1:01:40". */
fun formatTime(seconds: Double): String {
    val s = seconds.toLong().coerceAtLeast(0)
    return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, (s % 3600) / 60, s % 60)
    else "%d:%02d".format(s / 60, s % 60)
}
