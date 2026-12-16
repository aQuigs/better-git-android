package com.sqftware.safegit.sync

import com.sqftware.safegit.git.Git
import com.sqftware.safegit.git.GitResult
import java.io.File
import java.io.IOException

/**
 * A repository whose git dir lives apart from its files, so object and index I/O stays off slow shared storage.
 * Git probes core.ignorecase, core.symlinks and core.filemode in the git dir, so whoever creates one sets them for
 * where [workTree] is.
 */
data class Repo(val gitDir: File, val workTree: File)

data class Identity(val name: String, val email: String) {
    val environment = mapOf(
        "GIT_AUTHOR_NAME" to name,
        "GIT_AUTHOR_EMAIL" to email,
        "GIT_COMMITTER_NAME" to name,
        "GIT_COMMITTER_EMAIL" to email,
    )
}

/** What fetch and push need to reach the remote, read each time since a token can be refreshed between calls. */
fun interface Credentials {
    fun environment(): Map<String, String>

    companion object {
        val NONE = Credentials { emptyMap() }
    }
}

sealed interface SyncResult {
    data object UpToDate : SyncResult

    data class Synced(val pulled: Int, val pushed: Int) : SyncResult

    /**
     * Both sides changed the same lines of [paths]. Each now holds both versions between conflict markers, and the rest
     * of the folder is synced. Nothing is pushed while a marker is left; once none is, the next sync pushes it all.
     */
    data class Conflict(val paths: List<String>) : SyncResult

    /**
     * Both sides changed the same lines of [paths], and the sync was told to leave conflicts for one the user starts:
     * the local changes are committed, and nothing else changed. A sync that marks conflicts puts both versions in each.
     */
    data class ConflictAhead(val paths: List<String>) : SyncResult

    /**
     * Changes that conflict markers cannot show. Nothing changed; the next sync needs a [Keep] for each of [choices].
     * With [lost], they are files the folder lost that the user may not have deleted, against the last commit's.
     */
    data class Choose(val choices: List<Choice>, val lost: Boolean = false) : SyncResult

    data class Failed(val problem: Problem, val detail: String = "") : SyncResult

    /** Stopped by a [Cancellation]. What it did stays, such as committing the local changes, and the next sync goes on from there. */
    data object Cancelled : SyncResult

    /** Whether the folder and the remote now agree, with nothing left for the user. */
    val done: Boolean get() = this == UpToDate || this is Synced
}

/**
 * A path the two sides changed in ways conflict markers cannot show: a binary file, one an app reads, an edit against a
 * delete, a file against a folder, or names that differ only by case. [local] and [remote] are what each side holds
 * there, a file's or folder's object, or null for nothing; a [Keep] answers the choice only while both still hold the
 * same.
 */
data class Choice(val path: String, val local: String?, val remote: String?)

/** Which side's version of a path to keep when the two cannot be combined. */
enum class Keep { LOCAL, REMOTE }

/** What a sync is doing, for a user waiting on it: committing on a large shared folder or a slow network can take a while. */
enum class Step { COMMIT, FETCH, MERGE, UPDATE_FOLDER, PUSH }

enum class Problem {
    NOT_ON_BRANCH,
    NO_UPSTREAM,
    FETCH,
    PUSH,

    /** The remote wants a sign-in: it refused the one sent, or none was sent. Hosts such as GitHub say so of a missing repo too. */
    SIGN_IN,
    REMOTE_KEPT_CHANGING,
    FOLDER_KEPT_CHANGING,

    /** Files in the way of the update that git must not overwrite, e.g. ignored ones; the detail lists them. */
    FOLDER_BLOCKED,

    /** Writing the folder failed, e.g. storage full; it was left as it was, or the next sync finishes the job. */
    FOLDER_WRITE,

    /** The app may not read the folder now. Android then hides other apps' files rather than failing, so no sync may run. */
    FOLDER_ACCESS,

    /** The folder has a git repo of its own that is no safe place to start from; the detail says why. */
    FOLDER_REPO,

    /** The rest synced, but these submodules were left as they were; the detail gives each one's path and reason. */
    SUBMODULE,

    /** The merge broke a rule every merge keeps, so it is a bug of SafeGit's; nothing moved, and the detail lists the files. */
    MERGE,
    GIT,
}

/**
 * [otherwise], or [Problem.SIGN_IN] when the remote refused git for want of a sign-in: with prompts off, git stops at
 * asking for a user name or password only once the server has said it needs one.
 */
internal fun GitResult.remoteProblem(otherwise: Problem) =
    if ("could not read Username" in stderr || "could not read Password" in stderr) Problem.SIGN_IN else otherwise

/**
 * Syncs a repo's current branch with its upstream without ever losing work. Local changes are committed first, then
 * combined with the remote's in one three-way merge that touches neither the folder nor the branch. Only then does the
 * folder move, through [FolderUpdate], which writes only over files git has saved. A conflict either puts both versions
 * of a file in it between markers, as a rebase would, or changes nothing and asks which version to keep. The commits a
 * sync replaces stay reachable as [Backups] for a while.
 *
 * Callers run one sync per repo at a time, and nothing else may run git in its git dir.
 */
class SafeSync(
    private val git: Git,
    private val identity: Identity,
    private val device: String,
    private val now: () -> Long = System::currentTimeMillis,
    private val message: CommitMessage = CommitTemplate.DEFAULT,
) {
    /**
     * Calls [step] as it starts each step, on the thread running the sync. A sync the user did not start, not
     * [attended], leaves conflicts to one they do: a new one ends it as [SyncResult.ConflictAhead] before the folder
     * moves, so markers never appear in a note the user has open, and a held one is never taken as resolved. Once
     * [cancellation] says so, the sync ends [SyncResult.Cancelled]. [transferred] hears what the sync moved, however it
     * ends, just before it returns.
     */
    fun sync(
        repo: Repo,
        credentials: Credentials = Credentials.NONE,
        choices: Map<Choice, Keep> = emptyMap(),
        attended: Boolean = true,
        cancellation: Cancellation = Cancellation(),
        transferred: (Transfer) -> Unit = {},
        step: (Step) -> Unit = {},
    ): SyncResult {
        val tally = Tally()
        val (result, problems) = try {
            cancellation.running { nested(repo, credentials, choices, step, attended, cancellation, fetched = false, tally) }
        } catch (_: InterruptedException) {
            return SyncResult.Cancelled
        } finally {
            transferred(Transfer(tally.pulled, tally.pushed))
        }
        // The user should hear about a submodule left behind even though the rest synced
        return if (problems.isEmpty() || (result != SyncResult.UpToDate && result !is SyncResult.Synced)) result
        else SyncResult.Failed(Problem.SUBMODULE, problems.entries.joinToString("\n") { (path, problem) -> "$path: $problem" })
    }

    /** A sync whose submodules left as they were come back as data, for a parent repo to report. */
    private fun nested(
        repo: Repo,
        credentials: Credentials,
        choices: Map<Choice, Keep>,
        step: (Step) -> Unit,
        attended: Boolean,
        cancellation: Cancellation,
        fetched: Boolean,
        tally: Tally = Tally(),
    ): NestedSync {
        val session = Session(RepoGit(git, repo, identity, cancellation), credentials, choices, step, attended, fetched, tally)
        val result = try {
            session.sync()
        } catch (e: GitFailure) {
            SyncResult.Failed(Problem.GIT, e.message.orEmpty())
        } catch (e: IOException) {
            SyncResult.Failed(Problem.FOLDER_WRITE, e.message.orEmpty())
        }
        return NestedSync(result, session.submodules.problems)
    }

    /** With [fetched], the remote was fetched just before, so the first attempt need not fetch again. */
    private inner class Session(
        private val git: RepoGit,
        private val credentials: Credentials,
        private val choices: Map<Choice, Keep>,
        private val step: (Step) -> Unit,
        private val attended: Boolean,
        private var fetched: Boolean,
        private val tally: Tally,
    ) {
        private val folder = FolderUpdate(git)
        private val markers = Markers(device)
        private val held = HeldConflict(git, markers)
        private val backups = Backups(git)
        private val wipes = Wipes(git)
        private val mergeCheck = MergeCheck(git)
        val submodules = SubmoduleSync(git, credentials, choices, step, now) { repo, choices ->
            nested(repo, credentials, choices, step, attended, git.cancellation, fetched = true)
        }

        fun sync(): SyncResult {
            // Nothing else uses this git dir, so a lock left now is from a sync the system killed
            git.repo.gitDir.walk().onEnter { it.name != "objects" }.filter { it.isFile && it.name.endsWith(".lock") }
                .forEach(File::delete)

            val branch = git.branch() ?: return SyncResult.Failed(Problem.NOT_ON_BRANCH)
            // Read from config rather than for-each-ref, which knows no upstream before the branch's first commit
            val config = git.output("config", "--get-regexp", "^branch\\.")?.lines().orEmpty()
                .associate { it.substringBefore(" ") to it.substringAfter(" ") }
            val remote = config["branch.$branch.remote"] ?: return SyncResult.Failed(Problem.NO_UPSTREAM)
            val merge = config["branch.$branch.merge"] ?: return SyncResult.Failed(Problem.NO_UPSTREAM)
            val upstream = "refs/remotes/$remote/${merge.removePrefix("refs/heads/")}"

            folder.resume()?.let { return SyncResult.Failed(Problem.FOLDER_WRITE, it.detail) }
            held.left(finish = attended)?.let { return SyncResult.Conflict(it) }

            var pulled = 0
            var retry: Problem? = null
            repeat(ATTEMPTS) {
                // A blocked update has just committed what blocked it, and needs no new fetch
                if (retry != Problem.FOLDER_KEPT_CHANGING) {
                    stageLocalChanges()?.let { return it }
                    commitStaged()
                    if (!fetched) {
                        step(Step.FETCH)
                        // Submodules are fetched by SubmoduleSync, which can leave one out of reach without failing this
                        val fetch = git.run("fetch", "--quiet", "--no-recurse-submodules", remote, environment = credentials.environment())
                        if (!fetch.ok) return fetch.failed(Problem.FETCH)
                    }
                    fetched = false
                }

                val head = git.head()
                val upstreamHead = git.resolve("$upstream^{commit}")
                val (ahead, behind) = counts(head, upstreamHead, upstream)
                val base = if (ahead > 0 && upstreamHead != null) base(upstream) else null
                var pushing = ahead

                if (behind > 0 || base?.rewound == true) {
                    step(Step.MERGE)
                    val combined = if (base == null) Combined.Commit(upstreamHead!!) else combine(upstreamHead!!, base.commit)
                    val target = when (combined) {
                        is Combined.Choose -> return SyncResult.Choose(combined.choices)
                        is Combined.Faulty -> return SyncResult.Failed(Problem.MERGE, combined.paths.joinToString("\n"))
                        is Combined.Commit -> combined.commit
                        is Combined.Marked ->
                            if (attended) held.record(combined.tree, upstreamHead, combined.paths)
                            else return SyncResult.ConflictAhead(combined.paths)
                    }
                    if (base != null) {
                        backups.record(head!!, now())
                    }

                    submodules.beforeMove(head, target)?.let { return it }
                    step(Step.UPDATE_FOLDER)
                    when (val moved = folder.move(from = head ?: git.emptyTree, to = target)) {
                        is FolderUpdate.Result.Done -> {
                            tally.pulled = tally.pulled.then(moved.changes)
                            submodules.bringUp(onlyMoved = true)?.let { return it }
                            if (combined is Combined.Marked) return SyncResult.Conflict(combined.paths)
                            pulled += behind
                        }
                        is FolderUpdate.Result.WriteFailed -> return SyncResult.Failed(Problem.FOLDER_WRITE, moved.detail)
                        // Usually a file changed after the commit, e.g. a notes app saved it: commit that too and retry
                        is FolderUpdate.Result.Blocked -> {
                            stageLocalChanges()?.let { return it }
                            if (!commitStaged()) {
                                return SyncResult.Failed(Problem.FOLDER_BLOCKED, moved.paths.joinToString("\n"))
                            }
                            retry = Problem.FOLDER_KEPT_CHANGING
                            return@repeat
                        }
                    }
                    pushing = if (target == upstreamHead) 0 else 1
                }
                if (pushing == 0) {
                    return if (pulled == 0) SyncResult.UpToDate else SyncResult.Synced(pulled, pushed = 0)
                }

                step(Step.PUSH)
                // Read before the push, as git that fails or is cancelled once it has pushed would end the sync wrongly
                val giving = git.changes(upstreamHead ?: git.emptyTree, "HEAD")
                val push = git.run("push", "--porcelain", remote, "HEAD:$merge", environment = credentials.environment())
                if (push.ok) {
                    tally.pushed = giving
                    return SyncResult.Synced(pulled, pushed = pushing)
                }
                if ("[rejected]" !in push.stdout) {
                    return push.failed(Problem.PUSH)
                }
                retry = Problem.REMOTE_KEPT_CHANGING
            }
            return SyncResult.Failed(retry!!)
        }

        /**
         * Brings the submodules up to date and stages everything changed in the folder. Stops with the files that would
         * gain this device's conflict markers: those are never committed, whatever their names now, as the user may
         * have renamed a file before resolving it. Stops too with those that look lost rather than deleted, some of
         * which may have just been [broughtBack].
         */
        private fun stageLocalChanges(broughtBack: Boolean = false): SyncResult? {
            submodules.bringUp()?.let { return it }
            step(Step.COMMIT)
            // A killed sync may have staged what must not stay, such as the files of an ignore list that was lost then
            if (!broughtBack) git.head()?.let(::stage)
            git.check("add", "--all", "--", ".", *submodules.excludes().toTypedArray())
            submodules.stage()
            val candidates = git.check("diff", "--cached", "--name-only", "--no-renames", "-z", "-G", markers.pattern).stdout.paths()
            val marked = candidates.filter { markerCount(":$it") > (if (git.head() == null) 0 else markerCount("HEAD:$it")) }
            return if (marked.isEmpty()) settleLosses(broughtBack) else SyncResult.Conflict(marked)
        }

        /**
         * Asks about the files the folder lost, committing the rest so that no edit waits for the answer unsaved, or
         * brings back those the user wants back.
         */
        private fun settleLosses(broughtBack: Boolean): SyncResult? {
            val head = git.head() ?: return null
            val tree = git.check("write-tree").stdout.trim()
            val lost = losses(head, tree)
            if (!choices.keys.containsAll(lost)) {
                stageWith(lost, head, tree)
                // The next sync compares the folder with this commit, so the question must too, or its answer would not fit
                return SyncResult.Choose(if (commitStaged()) losses(git.head()!!, tree) else lost, lost = true)
            }

            val back = lost.filter { choices[it] == Keep.REMOTE }
            if (back.isEmpty()) return null
            if (broughtBack) return SyncResult.Failed(Problem.FOLDER_KEPT_CHANGING, back.joinToString("\n") { it.path })

            // What is there now, such as a file where a folder was, goes only once saved
            backups.record(git.check("commit-tree", tree, "-p", head, "-m", message("--cached")).stdout.trim(), now())
            return when (val written = folder.write(tree, stageWith(back, head, tree))) {
                is FolderUpdate.Result.Done -> stageLocalChanges(broughtBack = true)
                is FolderUpdate.Result.Blocked -> SyncResult.Failed(Problem.FOLDER_BLOCKED, written.paths.joinToString("\n"))
                is FolderUpdate.Result.WriteFailed -> SyncResult.Failed(Problem.FOLDER_WRITE, written.detail)
            }
        }

        private fun losses(head: String, tree: String) = choices(wipes.of(head, tree), tree, head)

        /**
         * Returns [tree], the folder as it is, with [lost] as [head] has them, and stages that. The folder cannot give the
         * index all of it: only the index knows a file's mode, and that git follows it though it is ignored. With one of
         * git's own files lost, such as .gitignore, the rest was staged wrong too, so nothing of it stays staged.
         */
        private fun stageWith(lost: List<Choice>, head: String, tree: String): String {
            val undone = wipes.undo(head, tree, lost.map { it.path })
            // A file added since to a folder spelled in another case belongs in the one brought back
            val restored = if (git.ignoreCase) Spelling(git, head).of(undone) else undone
            stage(if (lost.any { File(it.path).name.startsWith(".git") }) head else restored)
            return restored
        }

        /** Stages [tree] whatever the folder holds, keeping the cached stats of each file that stays the same. */
        private fun stage(tree: String) = git.check("read-tree", "-i", "-m", tree)

        private fun markerCount(blob: String): Int {
            if (git.resolve(blob) == null) return 0
            return markers.count(git.check("cat-file", "blob", blob).stdout.lineSequence())
        }

        /** Commits what is staged; false when nothing is. */
        private fun commitStaged(): Boolean {
            if (git.probe("diff", "--cached", "--quiet").ok) {
                return false
            }
            git.check("commit", "--quiet", "--no-verify", "-m", message("--cached"))
            return true
        }

        /** The message for a commit of what [diff], arguments to `git diff`, lists. */
        private fun message(vararg diff: String) = message.write(
            CommitFacts(device, now()) {
                git.check("diff", "--name-only", "-z", "-M", *diff).stdout.paths().size
            },
        )

        private fun counts(head: String?, upstreamHead: String?, upstream: String): List<Int> = when {
            head == null -> listOf(0, if (upstreamHead == null) 0 else count(upstream))
            upstreamHead == null -> listOf(count("HEAD"), 0)
            else -> git.check("rev-list", "--left-right", "--count", "HEAD...$upstream").stdout.trim().split("\t").map(String::toInt)
        }

        private fun count(revision: String) = git.check("rev-list", "--count", revision).stdout.trim().toInt()

        private fun base(upstream: String) = git.base(upstream) ?: Base(git.emptyTree, rewound = false)

        /**
         * Builds the commit that puts the local changes since [base] on top of [upstreamHead]. Git can pair the wrong
         * files as renamed and drop one without a word, so a merge that fails its check is made again without [renames].
         * That asks again about the choices answered [before], as the next sync needs those answers to get there.
         */
        private fun combine(upstreamHead: String, base: String, renames: Boolean = true, before: Set<Choice> = emptySet()): Combined {
            val spelling = if (git.ignoreCase) Spelling(git, upstreamHead) else null
            val sides = Sides(spelling?.of(base) ?: base, spelling?.of("HEAD") ?: "HEAD", upstreamHead)

            var merge = git.mergeTree(sides, renames)
            var asked = choices(clashes(merge, sides, spelling), sides.ours, sides.theirs)
            // A choice made against other versions could undo an edit made since, so those are asked again. Keeping one
            // side can raise a choice of its own, such as the other end of a rename, so rounds go on while each is answered
            val answered = mutableMapOf<Choice, Keep>()
            while (asked.isNotEmpty() && asked.all { it in choices } && !answered.keys.containsAll(asked)) {
                asked.associateWithTo(answered) { choices.getValue(it) }
                // Now that both sides hold a kept file, git would merge one renamed onto its name into it
                merge = git.mergeTree(keep(answered, sides), renames = false)
                asked = choices(clashes(merge, sides, spelling), sides.ours, sides.theirs)
            }

            val (marked, whole) = merge.conflicted.partition(::canMark)
            val versions = whole.associateBy { it.choice }
            if (asked.isNotEmpty() || !choices.keys.containsAll(versions.keys)) {
                // Answering a clash merges again without renames, so a renamed file waits: it can be another choice by then
                val steady = versions.keys.filter { asked.isEmpty() || it == choice(it.path, sides) }
                // With those already answered, as the next sync must apply them again to reach these
                return Combined.Choose((before + answered.keys + asked + steady).distinct().sortedBy { it.path })
            }

            val entries = versions.map { (choice, file) ->
                val kept = if (choices.getValue(choice) == Keep.LOCAL) file.ours else file.theirs
                indexEntry(kept.mode, kept.blob, file.path)
            } + marked.map {
                // The mode a side changed, as the merge took it
                indexEntry(if (it.ours.mode == it.base?.mode) it.theirs.mode else it.ours.mode, markedBlob(it), it.path)
            }
            val tree = if (entries.isEmpty()) merge.tree else git.editTree(merge.tree, entries.joinToString(""))

            val answers = answered + versions.keys.associateWith(choices::getValue)
            val faults = mergeCheck.faults(sides, tree, renames, answers, marked.map { it.path }.toSet(), markers.lines)
            if (faults.isNotEmpty()) {
                return if (renames) combine(upstreamHead, base, renames = false, before = answers.keys) else Combined.Faulty(faults)
            }

            if (marked.isNotEmpty()) {
                return Combined.Marked(tree, marked.map { it.path }.sorted())
            }
            // Nothing local is left once the remote already has it all, e.g. after resolving to its version
            if (tree == git.resolve("$upstreamHead^{tree}")) {
                return Combined.Commit(upstreamHead)
            }
            return Combined.Commit(git.check("commit-tree", tree, "-p", upstreamHead, "-m", message(upstreamHead, tree)).stdout.trim())
        }

        private fun canMark(file: MergeTree.Conflicted) = file.text && held.canMark(file.path)

        /** The paths [merge] of [sides] could not settle that are not simply two versions of one file. */
        private fun clashes(merge: MergeTree, sides: Sides, spelling: Spelling?): List<String> {
            // Two files that met on one name, where a rename brought one with the other side's edits merged into it
            val met = merge.conflicted.filter { it.base == null && !canMark(it) && it.choice != choice(it.path, sides) }.map { it.path }
            // Git sees no conflict in names that differ only by case; the remote's own are not the local changes' doing
            val byCase = if (spelling == null) emptyList() else {
                caseClashes(git.check("ls-tree", "-r", "-z", "--name-only", merge.tree).stdout.paths())
                    .filter { group -> group.any { !spelling.has(it) } }
            }
            return merge.clashes + met + byCase.flatten()
        }

        /** A choice for each of [paths] between what the trees [local] and [remote] hold there. */
        private fun choices(paths: List<String>, local: String, remote: String): List<Choice> {
            if (paths.isEmpty()) return emptyList()
            val ours = objects(local)
            val theirs = objects(remote)
            // Git also names the old path of a file renamed on one side, which neither side has any more
            return paths.distinct().sorted().map { Choice(it, ours[it], theirs[it]) }.filter { it.local != null || it.remote != null }
        }

        /** Every file, folder and submodule in [tree], by path: one git, however many are asked about. */
        private fun objects(tree: String) = git.check("ls-tree", "-r", "-t", "-z", tree).stdout.paths()
            .associate { it.substringAfter('\t') to it.substringBefore('\t').split(' ')[2] }

        /** What each of [sides] holds at [path] itself, whatever a merge would make of it. */
        private fun choice(path: String, sides: Sides) =
            Choice(path, git.resolve("${sides.ours}:$path"), git.resolve("${sides.theirs}:$path"))

        /**
         * [sides] with each chosen path, a file or everything in a folder, made the same on both: the kept side's version
         * replaces the other's, so the merge takes it. A path kept deleted goes from the base too, or git could take a
         * file elsewhere for it renamed, which conflicts with the deletion again.
         */
        private fun keep(kept: Map<Choice, Keep>, sides: Sides): Sides {
            val differences = git.diff(sides.ours, sides.theirs)
            fun replacing(tree: String, keep: Keep): String {
                val entries = kept.filterValues { it == keep }.keys
                    .flatMap { choice -> differences.filter { it.path == choice.path || it.path.startsWith("${choice.path}/") } }
                    .map { if (keep == Keep.LOCAL) Triple(it.oldMode, it.oldBlob, it.path) else Triple(it.newMode, it.newBlob, it.path) }
                    // Removals first, so that a file never meets the folder it replaces
                    .sortedBy { (mode) -> mode != Change.ABSENT }
                    .joinToString("") { (mode, blob, path) -> indexEntry(mode, blob, path) }
                return if (entries.isEmpty()) tree else git.editTree(tree, entries)
            }

            val gone = kept.filter { (choice, keep) -> (if (keep == Keep.LOCAL) choice.local else choice.remote) == null }.keys.map { it.path }
            val fromBase = if (gone.isEmpty()) "" else git.check("--literal-pathspecs", "ls-tree", "-r", "-z", sides.base, "--", *gone.toTypedArray())
                .stdout.paths().joinToString("") { indexEntry(Change.ABSENT, it.substringBefore('\t').split(' ')[2], it.substringAfter('\t')) }
            return Sides(
                if (fromBase.isEmpty()) sides.base else git.editTree(sides.base, fromBase),
                replacing(sides.ours, Keep.REMOTE),
                replacing(sides.theirs, Keep.LOCAL),
            )
        }

        /**
         * The file with both versions between markers named for each side. merge-tree has written one already, but
         * names the sides by commit, which says nothing to someone reading the note.
         */
        private fun markedBlob(file: MergeTree.Conflicted): String {
            // The same diff as merge-tree's, so the markers fall where git found the conflict
            val merged = git.run(
                "merge-file", "--diff-algorithm=histogram", "--object-id", "-L", device, "-L", "base", "-L", "remote",
                file.ours.blob, file.base?.blob ?: git.emptyBlob, file.theirs.blob,
            )
            // Exits with the number of conflicts, up to 127
            if (merged.exitCode !in 0..MAX_CONFLICTS) throw GitFailure("merge-file", merged)
            return merged.stdout.trim()
        }
    }

    /** What a sync has moved so far: each attempt's pull adds up, and only the push that took counts. */
    private class Tally {
        var pulled = FileChanges.NONE
        var pushed = FileChanges.NONE
    }

    private sealed interface Combined {
        data class Commit(val commit: String) : Combined

        /** A merge [MergeCheck] found something wrong with at [paths]. */
        data class Faulty(val paths: List<String>) : Combined

        /** A tree whose [paths] hold conflict markers. */
        data class Marked(val tree: String, val paths: List<String>) : Combined

        data class Choose(val choices: List<Choice>) : Combined
    }

    private fun GitResult.failed(problem: Problem) = SyncResult.Failed(remoteProblem(problem), stderr.trim())

    private companion object {
        const val ATTEMPTS = 3
        const val MAX_CONFLICTS = 127
    }
}
