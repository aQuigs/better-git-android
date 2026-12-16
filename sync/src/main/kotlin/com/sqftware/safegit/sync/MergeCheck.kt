package com.sqftware.safegit.sync

/**
 * A second opinion on a finished merge, so that a bug in making one, git's own included, is caught before the folder
 * moves or anything is pushed. It knows nothing of how the merge was made, only what every merge keeps to:
 *  - a file the user chose a side of is that side's, and so is one only one side changed;
 *  - a line stays unless a side took it out;
 *  - no line comes that neither side wrote, such as a marker.
 *
 * Where a file may have been renamed, which puts one side's lines under another name, a line counts as kept or known if
 * any such file has it. A file of more than [MAX_READ] bytes is not read, and taken as sound.
 */
internal class MergeCheck(private val git: RepoGit) {
    /**
     * The paths where [tree], made from [sides] as the user's [answers] say, breaks those rules. The files at [marked]
     * hold the lines in [markers] too. With [renames], the merge may have taken files for renamed.
     */
    fun faults(
        sides: Sides,
        tree: String,
        renames: Boolean,
        answers: Map<Choice, Keep>,
        marked: Set<String>,
        markers: Set<String>,
    ): List<String> {
        val files = files(sides, tree)
        val dropped = answers.map { (choice, keep) -> if (keep == Keep.LOCAL) choice.remote else choice.local }.toSet()
        val verdicts = files.mapValues { (path, file) -> follows(answers, path, files) ?: isWhole(file, dropped) }
        val wrong = verdicts.filterValues { it == false }.keys

        val unsure = files.filterKeys { verdicts[it] == null }
        if (unsure.isEmpty()) return wrong.sorted()
        val mayBeRenamed = if (!renames) emptyList() else {
            files.filter { (path, file) -> file.mayBeRenamed && (path in unsure || answers.keys.any { it.covers(path) }) }.values
        }
        val reader = Reader(unsure.values + mayBeRenamed)
        // Too much to read leaves a rename in doubt, which a merge without renames settles
        val renamed = if (reader.fits(mayBeRenamed)) Lines(mayBeRenamed, reader) else null

        return (wrong + unsure.filter { (path, file) ->
            val own = Lines(listOf(file), reader)
            val elsewhere = renamed.takeIf { renames && file.mayBeRenamed }
            val lost = own.lost.filter { elsewhere == null || it in elsewhere.lost }
            val invented = own.invented.filter { elsewhere == null || it in elsewhere.invented } - (if (path in marked) markers else emptySet())
            lost.isNotEmpty() || invented.isNotEmpty()
        }.keys).sorted()
    }

    /** Whether the file at [path] is as the user's answer about it says, or null when there was no question about it. */
    private fun follows(answers: Map<Choice, Keep>, path: String, files: Map<String, Versions>): Boolean? {
        val about = answers.filterKeys { it.covers(path) }
        if (about.isEmpty()) return null
        val file = files.getValue(path)
        return about.any { (choice, keep) ->
            val (side, chosen) = if (keep == Keep.LOCAL) file.ours to choice.local else file.theirs to choice.remote
            when {
                file.merged == side -> true
                // A side that renamed the file has the chosen version under another name
                path == choice.path -> file.merged == chosen
                // And a file kept at the path itself leaves nothing in it
                else -> file.merged == null && chosen != null && files[choice.path]?.merged == chosen
            }
        }
    }

    /** Whether the merge rightly took one side's [file] whole, or null when only its lines can tell. */
    private fun isWhole(file: Versions, dropped: Set<String?>): Boolean? = with(file) {
        when {
            ours == theirs -> merged == ours
            base != null && ours == base -> merged == theirs
            base != null && theirs == base -> merged == ours
            merged == null && (base == null || !mayBeRenamed) -> false
            // The user chose the other version of the file it was renamed to
            merged == null && (ours ?: theirs) in dropped -> true
            (ours == null || theirs == null) && merged == (ours ?: theirs) -> true
            else -> null
        }
    }

    private fun Choice.covers(path: String) = path == this.path || path.startsWith("${this.path}/")

    /** A path's blob in each tree, or null where it holds no file. */
    private class Versions(val base: String?, val ours: String?, val theirs: String?, val merged: String?) {
        /** Git takes a file for renamed only from a name a side no longer has to one the base did not. */
        val mayBeRenamed get() = base == null || ours == null || theirs == null

        val blobs get() = listOfNotNull(base, ours, theirs, merged)
    }

    /** Every path that is not the same in all four trees. */
    private fun files(sides: Sides, tree: String): Map<String, Versions> {
        val ours = git.diff(sides.base, sides.ours).associateBy { it.path }
        val theirs = git.diff(sides.base, sides.theirs).associateBy { it.path }
        val merged = git.diff(sides.base, tree).associateBy { it.path }
        return (ours.keys + theirs.keys + merged.keys).associateWith { path ->
            val changes = listOf(ours[path], theirs[path], merged[path])
            val base = changes.firstNotNullOf { it }.let { change -> change.oldBlob.takeIf { change.old } }
            val (local, remote, result) = changes.map { change -> if (change == null) base else change.newBlob.takeIf { change.new } }
            Versions(base, local, remote, result)
        }
    }

    /** The lines of [files] taken together; none if there is too much to read. */
    private class Lines(files: Collection<Versions>, reader: Reader) {
        private val read = if (reader.fits(files)) files else emptyList()
        private val base by lazy { reader.lines(read.mapNotNull { it.base }) }
        private val ours by lazy { reader.lines(read.mapNotNull { it.ours }) }
        private val theirs by lazy { reader.lines(read.mapNotNull { it.theirs }) }
        private val merged by lazy { reader.lines(read.mapNotNull { it.merged }) }

        /** Those gone though a side added them or both still have them. */
        val lost by lazy {
            // Counted, as where each side took out another copy of a line, both still have one and the merge rightly none
            (ours.keys + theirs.keys).filterTo(mutableSetOf()) { line ->
                line !in merged && (ours[line] ?: 0) + (theirs[line] ?: 0) > (base[line] ?: 0)
            }
        }
        val invented by lazy { merged.keys - ours.keys - theirs.keys }
    }

    /** Reads the lines of [files], all at once if they fit, since each git started takes its time. */
    private inner class Reader(files: Collection<Versions>) {
        private val sizes = git.sizes(files.flatMap { it.blobs })
        private val contents = if (fits(files)) git.blobs(sizes.keys) else emptyMap()

        fun fits(files: Collection<Versions>) = files.sumOf { file -> file.blobs.sumOf(sizes::getValue) } <= MAX_READ

        /** How often each line is in [blobs], without line endings, as a merge may give a line that of those around it. */
        fun lines(blobs: Collection<String>): Map<String, Int> {
            val contents = contents.takeIf { it.keys.containsAll(blobs) } ?: git.blobs(blobs)
            return blobs.flatMap { contents.getValue(it).decodeToString().split('\n') }
                .map { it.removeSuffix("\r") }.filter(String::isNotEmpty).groupingBy { it }.eachCount()
        }
    }

    private companion object {
        const val MAX_READ = 8L * 1024 * 1024
    }
}
