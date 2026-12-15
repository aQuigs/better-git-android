package com.sqftware.safegit.sync

/**
 * Finds what the folder lost since the last commit that the user may not have deleted: a file an app reads, emptied, or
 * [MANY] files or more gone or emptied at once. That is more often an app or the storage failing, and a sync would
 * repeat it on every other device. It is asked about before it is committed, so the last commit still has it all.
 */
internal class Wipes(private val git: RepoGit) {
    /**
     * The paths to ask about before [tree], the folder as it is now, is committed on [head]: files, or a folder that is
     * gone whole. A loss once asked about counts until it is committed or back, however few of its files are left. A
     * file moved is not lost.
     */
    fun of(head: String, tree: String): List<String> {
        val changes = git.diff(head, tree).filter { it.old }
        val gone = changes.filter { !it.new }.map { it.path }
        val (apps, notes) = emptied(changes).partition { git.repo.isAppFile(it) }

        val asked = remembered()
        val unmoved = if (gone.size + notes.size < MANY && asked.isEmpty()) emptySet() else gone.intersect(unpaired(head, tree)) + notes
        val lost = if (unmoved.size < MANY) unmoved.intersect(asked) else unmoved
        remember(lost)
        return apps + topmost(lost, kept = names(head) - lost, now = names(tree))
    }

    /** [tree] with each of [paths] as [head] has it. */
    fun undo(head: String, tree: String, paths: List<String>): String {
        val lost = git.diff(head, tree).filter { change -> change.old && paths.any { change.path == it || change.path.startsWith("$it/") } }
        // Each path goes first, as a file may have taken the place of the folder
        val entries = paths.map { indexEntry(Change.ABSENT, git.emptyBlob, it) } + lost.map { indexEntry(it.oldMode, it.oldBlob, it.path) }
        return git.editTree(tree, entries.joinToString(""))
    }

    private fun remembered(): Set<String> = git.resolve(REF)?.let { git.check("cat-file", "blob", it).stdout.paths().toSet() }.orEmpty()

    private fun remember(lost: Set<String>) {
        if (lost.isEmpty()) {
            if (git.resolve(REF) != null) git.check("update-ref", "-d", REF)
        } else {
            val list = git.check("hash-object", "-w", "--stdin", input = lost.joinToString("") { "$it\u0000" }).stdout.trim()
            git.check("update-ref", REF, list)
        }
    }

    /** Those of [changes] whose file had content and now has none, or only an empty JSON list or object. */
    private fun emptied(changes: List<Change>): List<String> {
        val kept = changes.filter { it.new }
        val small = git.sizes(kept.flatMap { listOf(it.oldBlob, it.newBlob) }).filterValues { it <= MAX_EMPTY }.keys
        val empty = git.blobs(small).filterValues { it.decodeToString().trim() in EMPTY }.keys
        return kept.filter { it.newBlob in empty && it.oldBlob !in empty }.map { it.path }
    }

    /** The files gone from [from] to [to] that git pairs with no new one. */
    private fun unpaired(from: String, to: String) =
        git.check("diff-tree", "-r", "-z", "-M", "--diff-filter=D", "--name-only", from, to).stdout.paths().toSet()

    private fun names(tree: String) = git.check("ls-tree", "-r", "-z", "--name-only", tree).stdout.paths().toSet()

    /**
     * [paths], with the outermost folder in place of those in it wherever it holds none of the files [kept] or there
     * [now], or a file is there in its place.
     */
    private fun topmost(paths: Set<String>, kept: Set<String>, now: Set<String>): List<String> {
        val folders = (kept + now).flatMapTo(mutableSetOf(), ::foldersOf)
        return paths.map { path -> foldersOf(path).firstOrNull { it !in folders || it in now } ?: path }.distinct().sorted()
    }

    private companion object {
        const val REF = "refs/safegit/lost"
        const val MANY = 10
        const val MAX_EMPTY = 16L
        val EMPTY = setOf("", "[]", "{}")
    }
}
