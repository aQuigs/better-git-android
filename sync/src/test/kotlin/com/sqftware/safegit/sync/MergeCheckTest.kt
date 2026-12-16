package com.sqftware.safegit.sync

import com.sqftware.safegit.git.CliGit
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Merges no git would make, as a bug in applying the user's answers could. [SafeSyncContract] has the other rules. */
class MergeCheckTest {
    @get:Rule
    val temp = TemporaryFolder()

    private lateinit var git: RepoGit
    private lateinit var check: MergeCheck

    @Before
    fun setUp() {
        git = RepoGit(CliGit("git"), Repo(temp.root.resolve("repo.git"), temp.newFolder("work")), NOBODY)
        git.check("init", "-q")
        check = MergeCheck(git)
    }

    private val base = mapOf("photo.png" to "old", "drafts/a.md" to "a", "drafts-old.md" to "b")
    private val ours = mapOf("photo.png" to "phone", "drafts-old.md" to "b edited")
    private val theirs = mapOf("photo.png" to "remote", "drafts/a.md" to "a edited", "drafts-old.md" to "b")

    @Test
    fun passesAMergeThatFollowsTheAnswers() {
        assertEquals(emptyList<String>(), faults(Keep.LOCAL, mapOf("photo.png" to "phone", "drafts-old.md" to "b edited")))
        assertEquals(
            emptyList<String>(),
            faults(Keep.REMOTE, mapOf("photo.png" to "remote", "drafts/a.md" to "a edited", "drafts-old.md" to "b edited")),
        )
    }

    @Test
    fun faultsAnAnswerTakenTheWrongWay() {
        assertEquals(listOf("drafts/a.md", "photo.png"), faults(Keep.REMOTE, mapOf("photo.png" to "phone", "drafts-old.md" to "b edited")))
    }

    @Test
    fun faultsAnAnswerAppliedToAnotherFile() {
        assertEquals(listOf("drafts-old.md"), faults(Keep.LOCAL, mapOf("photo.png" to "phone", "drafts-old.md" to "b")))
    }

    @Test
    fun faultsOneSidesFileTakenWhereBothAddedOne() {
        val sides = Sides(git.emptyTree, tree(mapOf("n.md" to "phone")), tree(mapOf("n.md" to "remote")))

        assertEquals(listOf("n.md"), faults(sides, mapOf("n.md" to "phone")))
        assertEquals(listOf("n.md"), faults(sides, mapOf("n.md" to "remote")))
        assertEquals(emptyList<String>(), faults(sides, mapOf("n.md" to "phone\nremote")))
    }

    @Test
    fun doubtsARenameBesideTooMuchToRead() {
        val note = "one\ntwo\nthree"
        for ((photo, faults) in listOf("small" to emptyList(), "x".repeat(5_000_000) to listOf("a.md", "b.md"))) {
            val sides = Sides(
                tree(mapOf("a.md" to note)),
                tree(mapOf("b.md" to note, "photo.png" to "$photo phone")),
                tree(mapOf("a.md" to "$note\nremote", "photo.png" to "$photo remote")),
            )
            val answer = Choice("photo.png", git.resolve("${sides.ours}:photo.png"), git.resolve("${sides.theirs}:photo.png")) to Keep.LOCAL

            assertEquals(faults, faults(sides, mapOf("b.md" to "$note\nremote", "photo.png" to "$photo phone"), mapOf(answer)))
        }
    }

    /** The faults of [merged] when the user kept the [keep] side of both the photo and the drafts. */
    private fun faults(keep: Keep, merged: Map<String, String>): List<String> {
        val sides = Sides(tree(base), tree(ours), tree(theirs))
        val answers = listOf("photo.png", "drafts").associate { Choice(it, git.resolve("${sides.ours}:$it"), git.resolve("${sides.theirs}:$it")) to keep }
        return faults(sides, merged, answers)
    }

    private fun faults(sides: Sides, merged: Map<String, String>, answers: Map<Choice, Keep> = emptyMap(), renames: Boolean = true) =
        check.faults(sides, tree(merged), renames, answers, marked = emptySet(), markers = emptySet())

    private fun tree(files: Map<String, String>) = git.editTree(
        git.emptyTree,
        files.entries.joinToString("") { (path, text) -> indexEntry(Change.FILE, git.check("hash-object", "-w", "--stdin", input = text).stdout.trim(), path) },
    )
}
