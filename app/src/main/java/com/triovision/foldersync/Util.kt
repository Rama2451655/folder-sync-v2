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
