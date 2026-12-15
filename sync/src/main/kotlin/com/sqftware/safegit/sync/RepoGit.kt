package com.sqftware.safegit.sync

import com.sqftware.safegit.git.Git
import com.sqftware.safegit.git.GitResult

/**
 * Runs git against one [repo], committing as [identity], until [cancellation] stops it.
 *
 * Android kills child processes under memory pressure, so a git that failed must never read as an empty answer: one
 * empty diff or missing HEAD is enough to push a mass deletion. [check] and [probe] throw [GitFailure] instead.
 */
internal class RepoGit(val cli: Git, val repo: Repo, val identity: Identity, val cancellation: Cancellation = Cancellation()) {
    val emptyTree by lazy { check("mktree").stdout.trim() }
    val emptyBlob by lazy { check("hash-object", "-w", "--stdin").stdout.trim() }
    val ignoreCase by lazy { output("config", "--bool", "core.ignorecase") == "true" }

    fun run(vararg args: String, environment: Map<String, String> = emptyMap(), input: String = ""): GitResult = cli.run(
        repo.workTree,
        listOf("--git-dir=${repo.gitDir.path}", "--work-tree=${repo.workTree.path}") + args,
        identity.environment + environment,
        input,
    )

    /** Runs a command that must succeed. */
    fun check(vararg args: String, environment: Map<String, String> = emptyMap(), input: String = ""): GitResult =
        run(*args, environment = environment, input = input).also { if (!it.ok) throw GitFailure(command(args), it) }

    /**
     * Runs a command whose exit code 1 is an answer, "no" or "none", as `diff --quiet`, `rev-parse --verify --quiet`,
     * `merge-base` and `merge-tree` use it.
     */
    fun probe(vararg args: String): GitResult =
        run(*args).also { if (it.exitCode !in 0..NO) throw GitFailure(command(args), it) }

    private fun command(args: Array<out String>) = args.first { !it.startsWith("-") && "=" !in it }

    /** The output of a [probe] that answered yes, or null. */
    fun output(vararg args: String) = probe(*args).takeIf { it.ok }?.stdout?.trim()

    /** The object [name] names, or null when there is none. */
    fun resolve(name: String) = output("rev-parse", "--verify", "--quiet", name)

    /** The branch's commit, or null before its first one. */
    fun head() = resolve("HEAD^{commit}")

    /** The branch HEAD is on, or null when it is on none. */
    fun branch() = output("symbolic-ref", "--quiet", "--short", "HEAD")

    /** The remote-tracking ref [branch] syncs with, from config, which knows it before the branch's first commit. */
    fun upstream(branch: String): String? {
        val remote = output("config", "branch.$branch.remote") ?: return null
        val merge = output("config", "branch.$branch.merge") ?: return null
        return "refs/remotes/$remote/${merge.removePrefix("refs/heads/")}"
    }

    /**
     * Where the local changes start against [upstream], or null when the two share no history: the fork point, which
     * unlike the merge base leaves out commits the remote has since dropped with a force push. [Base.rewound] says the
     * remote did drop some, so even with nothing new to pull, they must leave the local branch rather than be pushed back.
     */
    fun base(upstream: String): Base? {
        val mergeBase = output("merge-base", "HEAD", upstream)
        val forkPoint = output("merge-base", "--fork-point", upstream, "HEAD")
        return (forkPoint ?: mergeBase)?.let { Base(it, rewound = forkPoint != null && forkPoint != mergeBase) }
    }

    /** The same git for another repo, such as a submodule. */
    fun at(repo: Repo) = RepoGit(cli, repo, identity, cancellation)

    /**
     * Merges three trees. Git would guess that a file added to a folder the other side renamed belongs in the renamed
     * one, and ask about a path neither side has; the file stays where it was added instead. Without [renames], a file
     * renamed is one deleted and one added.
     */
    fun mergeTree(sides: Sides, renames: Boolean = true) = MergeTree.parse(
        probe(
            "-c", "merge.directoryRenames=false", "-c", "merge.renames=$renames",
            // Git can exit as if all went well with markers of its own in a file, and says so only in these
            "merge-tree", "--write-tree", "--messages", "-z", "--merge-base=${sides.base}", sides.ours, sides.theirs,
        ),
    )

    /** [tree] with [entries], lines of `update-index -z --index-info`, applied to it. */
    fun editTree(tree: String, entries: String): String {
        val indexFile = repo.gitDir.resolve("safegit-edit.index")
        val index = mapOf("GIT_INDEX_FILE" to indexFile.path)
        try {
            check("read-tree", tree, environment = index)
            check("update-index", "-z", "--index-info", environment = index, input = entries)
            return check("write-tree", environment = index).stdout.trim()
        } finally {
            indexFile.delete()
        }
    }

    /** How many bytes each of [ids] holds. */
    fun sizes(ids: Collection<String>): Map<String, Long> {
        if (ids.isEmpty()) return emptyMap()
        return check("cat-file", "--batch-check=%(objectname) %(objectsize)", input = ids.distinct().joinToString("") { "$it\n" })
            .stdout.lines().filter(String::isNotEmpty).associate { it.substringBefore(' ') to it.substringAfter(' ').toLong() }
    }

    /** The contents of each of [ids], read by one git however many there are, all into memory. */
    fun blobs(ids: Collection<String>): Map<String, ByteArray> {
        if (ids.isEmpty()) return emptyMap()
        val bytes = check("cat-file", "--batch", input = ids.distinct().joinToString("") { "$it\n" }).bytes
        return buildMap {
            var at = 0
            while (at < bytes.size) {
                // "<id> blob <size>", a line feed, the contents and another line feed
                val header = (at until bytes.size).first { bytes[it] == '\n'.code.toByte() }
                val (id, _, size) = bytes.decodeToString(at, header).split(' ')
                val end = header + 1 + size.toInt()
                put(id, bytes.copyOfRange(header + 1, end))
                at = end + 1
            }
        }
    }

    /** Every path that differs from [from] to [to], without guessing renames. */
    fun diff(from: String, to: String): List<Change> =
        // Raw entries are ":<old mode> <new mode> <old blob> <new blob> <status>" then the path
        check("diff-tree", "-r", "-z", "--no-renames", from, to).stdout.paths().chunked(2)
            .map { (entry, path) -> entry.removePrefix(":").split(" ").let { Change(path, it[0], it[1], it[2], it[3]) } }

    fun changes(from: String, to: String) = diff(from, to).fileChanges()

    private companion object {
        const val NO = 1
    }
}

internal class Base(val commit: String, val rewound: Boolean)

/** What a merge combines: the changes from [base] to [ours] and from [base] to [theirs], each a commit or tree. */
internal class Sides(val base: String, val ours: String, val theirs: String)

/** For git that only reads, so commits as nobody. */
internal val NOBODY = Identity("", "")

/** One path's entry on each side of a diff; a side without one has mode [ABSENT]. */
internal class Change(val path: String, val oldMode: String, val newMode: String, val oldBlob: String, val newBlob: String) {
    val old get() = isFile(oldMode)
    val new get() = isFile(newMode)

    // A submodule's files belong to its own repo, so on this side the path holds no file
    private fun isFile(mode: String) = mode != ABSENT && mode != GITLINK

    companion object {
        const val ABSENT = "000000"
        const val GITLINK = "160000"
        const val FILE = "100644"

        /** A plain file's modes, executable or not; neither a symlink nor a submodule. */
        val FILE_MODES = setOf(FILE, "100755")
    }
}

internal fun List<Change>.fileChanges() = FileChanges.of(
    associate {
        it.path to when {
            it.oldMode == Change.ABSENT -> FileChanges.Status.ADDED
            it.newMode == Change.ABSENT -> FileChanges.Status.DELETED
            else -> FileChanges.Status.CHANGED
        }
    },
)

/** A line of `update-index -z --index-info`; mode [Change.ABSENT] removes [path]. */
internal fun indexEntry(mode: String, blob: String, path: String) = "$mode $blob\t$path\u0000"

internal class GitFailure(command: String, result: GitResult) :
    Exception("git $command failed (${result.exitCode}): ${result.stderr.trim()}")

/** Splits git's -z output, which stays unambiguous for any file name, unlike its quoted default. */
internal fun String.paths() = split('\u0000').filter(String::isNotEmpty)
