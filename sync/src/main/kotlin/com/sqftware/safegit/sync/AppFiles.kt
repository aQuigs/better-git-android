package com.sqftware.safegit.sync

private val JSON = setOf("json", "canvas")

/**
 * Whether the file at [path] is one an app reads rather than the user: hidden, in a hidden folder, or JSON. An app that
 * fails to read its settings may write empty ones over them.
 */
internal fun Repo.isAppFile(path: String): Boolean {
    // With the folder's own path, as a submodule can sit in a hidden folder
    val file = workTree.resolve(path)
    return "/." in file.invariantSeparatorsPath || file.extension.lowercase() in JSON
}
