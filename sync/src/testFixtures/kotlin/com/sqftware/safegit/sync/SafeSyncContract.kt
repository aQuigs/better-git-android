package com.sqftware.safegit.sync

import com.sqftware.safegit.git.Git
import com.sqftware.safegit.git.GitResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.time.ZoneOffset
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import kotlin.time.Duration.Companion.days

/**
 * The rules SafeSync must keep, run against a real git: desktop git on the JVM, and the bundled git on the phone, so a
 * change in a newer git cannot slip past. A laptop clone plays the other device.
 *
 * [tempParent] is where temporary repos go, since Android has no writable default temp dir, and [workTreeParent] where
 * the phone's folder goes, so it can sit on shared storage like a real one.
 */
abstract class SafeSyncContract(tempParent: File? = null, workTreeParent: File? = tempParent) {
    protected abstract val git: Git

    @get:Rule
    val temp = TemporaryFolder(tempParent)

    @get:Rule
    val workTrees = TemporaryFolder(workTreeParent)

    private lateinit var remote: File
    private lateinit var laptop: File
    private lateinit var phone: Repo
    private val files get() = phone.workTree

    @Before
    fun setUp() {
        remote = temp.newFolder("remote.git")
        git.ok(remote, "init", "-q", "--bare", "-b", "main")
        laptop = clone("laptop")
        laptop.write("notes.md", "one\ntwo\nthree\n")
        laptop.commitAndPush("first notes")
        phone = splitClone("phone")
    }

    @Test
    fun upToDateDoesNothing() {
        val head = phoneGit("rev-parse", "HEAD")

        assertEquals(SyncResult.UpToDate, sync())

        assertEquals(head, phoneGit("rev-parse", "HEAD"))
    }

    @Test
    fun pushesEveryKindOfLocalChange() {
        files.write("notes.md", "one\ntwo\nthree\nfour\n")
        files.write("new.md", "untracked until now")
        files.write("folder/deep.md", "nested")

        assertEquals(SyncResult.Synced(pulled = 0, pushed = 1), sync())

        laptopPull()
        assertEquals("one\ntwo\nthree\nfour\n", laptop.read("notes.md"))
        assertEquals("untracked until now", laptop.read("new.md"))
        assertEquals("nested", laptop.read("folder/deep.md"))
        assertEquals("Changes from Pixel", git.ok(laptop, "log", "-1", "--format=%s"))
        assertEquals("Phone <phone@example.com>", git.ok(laptop, "log", "-1", "--format=%an <%ae>"))
    }

    @Test
    fun pushesDeletions() {
        files.resolve("notes.md").delete()

        sync()

        laptopPull()
        assertFalse(laptop.resolve("notes.md").exists())
    }

    @Test
    fun pullsRemoteChanges() {
        laptop.write("laptop.md", "from the laptop")
        laptop.commitAndPush("laptop work")

        assertEquals(SyncResult.Synced(pulled = 1, pushed = 0), sync())

        assertEquals("from the laptop", files.read("laptop.md"))
    }

    @Test
    fun pullsIntoAnEmptyClone() {
        val emptyRemote = temp.newFolder("empty.git")
        git.ok(emptyRemote, "init", "-q", "--bare", "-b", "main")
        val emptyPhone = splitClone("empty-phone", emptyRemote)
        val firstLaptop = clone("first-laptop", emptyRemote)
        firstLaptop.write("hello.md", "hello")
        firstLaptop.commitAndPush("hello")

        assertEquals(SyncResult.Synced(pulled = 1, pushed = 0), sync(repo = emptyPhone))

        assertEquals("hello", emptyPhone.workTree.read("hello.md"))
    }

    @Test
    fun rebasesLocalWorkOntoRemoteWork() {
        laptop.write("notes.md", "one\ntwo\nthree\nlaptop line\n")
        laptop.commitAndPush("laptop work")
        files.write("notes.md", "phone line\none\ntwo\nthree\n")
        files.write("phone.md", "from the phone")

        assertEquals(SyncResult.Synced(pulled = 1, pushed = 1), sync())

        assertEquals("phone line\none\ntwo\nthree\nlaptop line\n", files.read("notes.md"))
        laptopPull()
        assertEquals("phone line\none\ntwo\nthree\nlaptop line\n", laptop.read("notes.md"))
        assertEquals("from the phone", laptop.read("phone.md"))
        assertEquals(listOf("Changes from Pixel", "laptop work", "first notes"), git.ok(laptop, "log", "--format=%s").lines())
    }

    @Test
    fun writesEachCommitMessageFromTheTemplate() {
        val template = CommitTemplate("{device} on {date}: {files} files", ZoneOffset.UTC)
        files.resolve("notes.md").renameTo(files.resolve("renamed.md"))
        files.write("new.md", "new")

        sync(message = template, now = DAY)

        laptopPull()
        assertEquals("Pixel on 1970-01-02: 2 files", git.ok(laptop, "log", "-1", "--format=%B"))

        laptop.write("laptop.md", "laptop work")
        laptop.commitAndPush("laptop work")
        files.write("new.md", "newer")
        files.write("other.md", "other")
        files.write("third.md", "third")

        sync(message = template, now = 3 * DAY)

        laptopPull()
        assertEquals("Pixel on 1970-01-04: 3 files", git.ok(laptop, "log", "-1", "--format=%B"))
    }

    @Test
    fun saysEachStepItTakes() {
        val steps = mutableListOf<Step>()
        sync(step = steps::add)
        assertEquals(listOf(Step.COMMIT, Step.FETCH), steps)

        steps.clear()
        laptop.write("laptop.md", "x")
        laptop.commitAndPush("laptop work")
        files.write("phone.md", "y")
        sync(step = steps::add)
        assertEquals(listOf(Step.COMMIT, Step.FETCH, Step.MERGE, Step.UPDATE_FOLDER, Step.PUSH), steps)
    }

    @Test
    fun keepsTheOriginalCommitsUnderABackupRef() {
        laptop.write("laptop.md", "x")
        laptop.commitAndPush("laptop work")
        files.write("phone.md", "y")

        sync()

        val backups = phoneGit("for-each-ref", "--format=%(refname)", "refs/safegit/backup/").lines()
        assertEquals(listOf("refs/safegit/backup/1000"), backups)
        assertEquals("y", phoneGit("show", "refs/safegit/backup/1000:phone.md"))
    }

    @Test
    fun aNewBackupPrunesOldOnesButKeepsTheNewestTen() {
        val old = (1L..12L).map { it.toString() }
        addBackups(old + "by-hand")

        syncReplacingLocalCommits(now = 100 * DAY)

        assertEquals(old.drop(3).toSet() + "${100 * DAY}" + "by-hand", backups())
    }

    @Test
    fun keepsEveryBackupMadeWithinThirtyDaysOfTheNewest() {
        val now = 100 * DAY
        val recent = (1L..12L).map { "${now - it * DAY}" }
        addBackups(recent + "${now - 31 * DAY}")

        syncReplacingLocalCommits(now)

        assertEquals(recent.toSet() + "$now", backups())
    }

    @Test
    fun namesEachBackupLaterThanTheLastWhateverTheClock() {
        addBackups(listOf("5000"))

        syncReplacingLocalCommits(now = 1000)

        assertEquals(setOf("5000", "5001"), backups())
    }

    @Test
    fun aConflictPutsBothVersionsInTheFileAndSyncsTheRest() {
        laptop.write("laptop.md", "from the laptop\n")
        val remoteHead = conflictInNotes()

        assertEquals(SyncResult.Conflict(listOf("notes.md")), sync())

        assertEquals("one\n<<<<<<< Pixel\nPHONE\n=======\nLAPTOP\n>>>>>>> remote\nthree\n", files.read("notes.md"))
        assertEquals("from the laptop\n", files.read("laptop.md"))
        assertEquals(remoteHead, git.ok(remote, "rev-parse", "main"))
    }

    @Test
    fun anUnattendedSyncLeavesAConflictToOneTheUserStarts() {
        laptop.write("laptop.md", "from the laptop\n")
        val remoteHead = conflictInNotes()
        files.write("phone.md", "from the phone\n")
        val head = phoneGit("rev-parse", "HEAD")

        assertEquals(SyncResult.ConflictAhead(listOf("notes.md")), sync(attended = false))

        assertEquals("one\nPHONE\nthree\n", files.read("notes.md"))
        assertFalse(files.resolve("laptop.md").exists())
        assertEquals(remoteHead, git.ok(remote, "rev-parse", "main"))
        assertEquals(head, phoneGit("rev-parse", "HEAD^"))
        assertEquals("", phoneGit("status", "--porcelain"))
        assertEquals(SyncResult.ConflictAhead(listOf("notes.md")), sync(attended = false))

        assertEquals(SyncResult.Conflict(listOf("notes.md")), sync())
        assertEquals("one\n<<<<<<< Pixel\nPHONE\n=======\nLAPTOP\n>>>>>>> remote\nthree\n", files.read("notes.md"))
        assertEquals("from the laptop\n", files.read("laptop.md"))
    }

    @Test
    fun onlyASyncTheUserStartsTakesAnEditAsTheResolution() {
        val remoteHead = conflictInNotes()
        sync()
        // Halfway: the marker lines gone, both versions still there
        files.write("notes.md", "one\nPHONE\n=======\nLAPTOP\nthree\n")

        assertEquals(SyncResult.Conflict(listOf("notes.md")), sync(attended = false))
        assertEquals(remoteHead, git.ok(remote, "rev-parse", "main"))

        files.write("notes.md", "one\nPHONE and LAPTOP\nthree\n")
        assertEquals(SyncResult.Synced(pulled = 0, pushed = 1), sync())
    }

    @Test
    fun anUnattendedSyncStillPullsWhatMergesCleanly() {
        laptop.write("laptop.md", "from the laptop\n")
        laptop.commitAndPush("laptop work")
        files.write("phone.md", "from the phone\n")

        assertEquals(SyncResult.Synced(pulled = 1, pushed = 1), sync(attended = false))

        assertEquals("from the laptop\n", files.read("laptop.md"))
    }

    @Test
    fun pushesNothingWhileMarkersAreLeft() {
        val remoteHead = conflictInNotes()
        files.write("ideas.md", "merges cleanly\n")
        sync()
        files.write("other.md", "an edit while the conflict is open\n")

        assertEquals(SyncResult.Conflict(listOf("notes.md")), sync())

        assertEquals(remoteHead, git.ok(remote, "rev-parse", "main"))
    }

    @Test
    fun pushesTheResolutionWithEverythingElseOnceTheMarkersAreGone() {
        conflictInNotes()
        files.write("ideas.md", "merges cleanly\n")
        sync()

        files.write("notes.md", "one\nPHONE and LAPTOP\nthree\n")
        files.write("other.md", "an edit while the conflict was open\n")

        assertEquals(SyncResult.Synced(pulled = 0, pushed = 1), sync())
        laptopPull()
        assertEquals("one\nPHONE and LAPTOP\nthree\n", laptop.read("notes.md"))
        assertEquals("merges cleanly\n", laptop.read("ideas.md"))
        assertEquals("an edit while the conflict was open\n", laptop.read("other.md"))
        assertEquals(SyncResult.UpToDate, sync())
        assertEquals("", phoneGit("status", "--porcelain"))
    }

    @Test
    fun aResolutionMergesWithWhatTheRemoteGotMeanwhile() {
        conflictInNotes()
        sync()
        laptop.write("later.md", "pushed while the phone resolved\n")
        laptop.commitAndPush("later")

        files.write("notes.md", "one\nresolved\nthree\n")

        assertEquals(SyncResult.Synced(pulled = 1, pushed = 1), sync())
        assertEquals("pushed while the phone resolved\n", files.read("later.md"))
        laptopPull()
        assertEquals("one\nresolved\nthree\n", laptop.read("notes.md"))
    }

    @Test
    fun deletingAConflictedFileResolvesItAsDeleted() {
        conflictInNotes()
        sync()

        files.resolve("notes.md").delete()

        assertEquals(SyncResult.Synced(pulled = 0, pushed = 1), sync())
        laptopPull()
        assertFalse(laptop.resolve("notes.md").exists())
    }

    @Test
    fun aConflictSurvivesTheAppKilledAtTheLastStep() = aConflictSurvives(git.dyingAtTheLastStep())

    @Test
    fun aConflictSurvivesTheAppKilledBeforeTheBranchMoves() = aConflictSurvives(git.dyingBeforeTheBranchMoves())

    @Test
    fun aConflictSurvivesTheAppKilledAfterTheBranchMoved() = aConflictSurvives(git.dyingAfterTheBranchMoved())

    private fun aConflictSurvives(dying: Git) {
        val remoteHead = conflictInNotes()

        assertThrows(Killed::class.java) { sync(dying) }

        assertEquals(SyncResult.Conflict(listOf("notes.md")), sync())
        assertEquals(remoteHead, git.ok(remote, "rev-parse", "main"))
        assertTrue(files.read("notes.md"), "<<<<<<< Pixel" in files.read("notes.md"))
    }

    @Test
    fun aFileMadeWhereAKilledUpdatesFolderWasStays() {
        laptop.write("plan/week.md", "week\n")
        laptop.commitAndPush("plan")
        sync()
        laptop.resolve("plan").deleteRecursively()
        laptop.write("list.md", "laptop list\n")
        laptop.commitAndPush("list instead of the plan")
        assertThrows(Killed::class.java) { sync(git.dyingAtTheLastStep()) }
        files.write("plan", "phone plan\n")
        // A file the update cannot finish over, so it is put back
        files.write("list.md", "phone list\n")

        assertEquals(SyncResult.Conflict(listOf("list.md")), sync())

        assertEquals("phone plan\n", files.read("plan"))
        assertEquals("<<<<<<< Pixel\nphone list\n=======\nlaptop list\n>>>>>>> remote\n", files.read("list.md"))
    }

    @Test
    fun aFileBothSidesAddedHoldsBothVersions() {
        laptop.write("to do café.md", "laptop list\n")
        laptop.commitAndPush("laptop todo")
        files.write("to do café.md", "phone list\n")

        assertEquals(SyncResult.Conflict(listOf("to do café.md")), sync())

        assertEquals("<<<<<<< Pixel\nphone list\n=======\nlaptop list\n>>>>>>> remote\n", files.read("to do café.md"))
    }

    @Test
    fun neverPutsMarkersInAFileAnAppReads() {
        val paths = listOf(".notes/plugins.json", ".notes/themes/dark.css", ".linterrc", "board.canvas", "data.JSON")
        for (path in paths) laptop.write(path, "[\n  1\n]")
        laptop.commitAndPush("app files")
        sync()
        for (path in paths) laptop.write(path, "[\n  2\n]")
        laptop.commitAndPush("laptop's app files")
        val remoteHead = git.ok(remote, "rev-parse", "main")
        for (path in paths) files.write(path, "[\n  3\n]")

        val asked = asked(sync())
        assertEquals(paths.sorted(), asked.map { it.path })
        for (path in paths) assertEquals("[\n  3\n]", files.read(path))
        assertEquals(remoteHead, git.ok(remote, "rev-parse", "main"))

        val (keptHere, keptThere) = paths.partition { it.startsWith(".") }
        val choices = asked.associateWith { if (it.path in keptHere) Keep.LOCAL else Keep.REMOTE }
        assertEquals(SyncResult.Synced(pulled = 1, pushed = 1), sync(choices = choices))
        laptopPull()
        for (repo in listOf(files, laptop)) {
            for (path in keptHere) assertEquals("[\n  3\n]", repo.read(path))
            for (path in keptThere) assertEquals("[\n  2\n]", repo.read(path))
        }
    }

    @Test
    fun keepsEitherSidesVersionOfAFileOneSideRenamed() {
        // Each file is named for who renamed it and which side is kept
        val names = listOf("board.canvas", "photo.png").flatMap { file ->
            listOf("phone", "laptop").flatMap { by -> Keep.entries.map { "$by-$it-$file" } }
        }
        fun text(name: String, by: String) =
            (if (name.endsWith(".png")) "\u0000" else "") + (1..30).joinToString("") { "$name $it\n" } + "edited by $by\n"
        fun edit(folder: File, by: String) {
            for (name in names) {
                val old = folder.resolve("old-$name")
                if (name.startsWith(by)) old.delete().also { folder.write(name, text(name, by)) } else old.writeText(text(name, by))
            }
        }
        for (name in names) laptop.write("old-$name", text(name, "nobody"))
        laptop.commitAndPush("files")
        sync()
        edit(laptop, "laptop")
        laptop.commitAndPush("laptop edits")
        edit(files, "phone")

        val asked = asked(sync())
        assertEquals(names.sorted(), asked.map { it.path })
        assertTrue(asked.toString(), asked.all { it.local != null && it.remote != null })

        val result = sync(choices = asked.associateWith { if ("-LOCAL-" in it.path) Keep.LOCAL else Keep.REMOTE })
        assertEquals(SyncResult.Synced(pulled = 1, pushed = 1), result)
        laptopPull()
        for (folder in listOf(files, laptop)) {
            for (name in names) {
                assertEquals(text(name, if ("-LOCAL-" in name) "phone" else "laptop"), folder.read(name))
                assertFalse(name, folder.resolve("old-$name").exists())
            }
        }
    }

    @Test
    fun asksBeforePushingSettingsAnAppEmptied() {
        val settings = "[\n  \"one\",\n  \"two\"\n]"
        laptop.write(".app/plugins.json", settings)
        laptop.commitAndPush("settings")
        sync()
        val remoteHead = git.ok(remote, "rev-parse", "main")
        files.write(".app/plugins.json", "[]")

        val asked = asked(sync(attended = false))
        assertEquals(listOf(".app/plugins.json"), asked.map { it.path })
        assertEquals(asked, asked(sync()))
        assertEquals(remoteHead, git.ok(remote, "rev-parse", "main"))
        assertEquals("[]", files.read(".app/plugins.json"))

        assertEquals(SyncResult.UpToDate, sync(choices = asked.associateWith { Keep.REMOTE }))
        assertEquals(settings, files.read(".app/plugins.json"))
        assertEquals(remoteHead, git.ok(remote, "rev-parse", "main"))
        assertEquals(SyncResult.UpToDate, sync())
    }

    @Test
    fun pushesSettingsAnAppEmptiedOnceTheUserKeepsThem() {
        laptop.write(".app/plugins.json", "[\n  \"one\"\n]")
        laptop.commitAndPush("settings")
        sync()
        files.write(".app/plugins.json", "{}\n")
        laptop.write("later.md", "pushed meanwhile\n")
        laptop.commitAndPush("later")

        assertEquals(SyncResult.Synced(pulled = 1, pushed = 1), sync(choices = asked(sync()).associateWith { Keep.LOCAL }))

        laptopPull()
        assertEquals("{}\n", laptop.read(".app/plugins.json"))
        assertEquals(SyncResult.UpToDate, sync())
    }

    @Test
    fun asksBeforeEmptyingSettingsTheRemoteMoved() {
        val settings = "[\n  \"one\",\n  \"two\",\n  \"three\"\n]\n"
        laptop.write(".app/plugins.json", settings)
        laptop.commitAndPush("settings")
        sync()
        files.write(".app/plugins.json", "[]")
        laptop.resolve(".app").renameTo(laptop.resolve(".apps"))
        laptop.commitAndPush("move")

        assertTrue(answering(Keep.REMOTE).isNotEmpty())
        laptopPull()
        for (folder in listOf(files, laptop)) assertEquals(settings, folder.read(".apps/plugins.json"))
    }

    @Test
    fun asksBeforeDeletingMuchOfTheRepo() {
        val daily = (1..12).map { "daily/week/$it.md" }
        laptopAddsNotes(daily + (1..12).map { "other/$it.md" })
        files.resolve("daily").deleteRecursively()
        files.write("new.md", "still syncs\n")
        val remoteHead = git.ok(remote, "rev-parse", "main")

        val asked = asked(sync())
        assertEquals(listOf("daily"), asked.map { it.path })
        assertEquals(remoteHead, git.ok(remote, "rev-parse", "main"))

        assertEquals(SyncResult.Synced(pulled = 0, pushed = 1), sync(choices = asked.associateWith { Keep.REMOTE }))
        laptopPull()
        for (folder in listOf(files, laptop)) {
            for (path in daily) assertEquals("$path\n", folder.read(path))
            assertEquals("still syncs\n", folder.read("new.md"))
        }
    }

    @Test
    fun deletesMuchOfTheRepoOnceTheUserKeepsThat() {
        laptopAddsNotes((1..12).map { "daily/$it.md" })
        files.resolve("daily").deleteRecursively()

        assertEquals(SyncResult.Synced(pulled = 0, pushed = 1), sync(choices = asked(sync()).associateWith { Keep.LOCAL }))

        laptopPull()
        assertFalse(laptop.resolve("daily").exists())
        assertEquals(SyncResult.UpToDate, sync())
    }

    @Test
    fun restoringALostFolderKeepsWhatWasAddedToIt() {
        val daily = (1..12).map { "daily/$it.md" }
        laptopAddsNotes(daily)
        files.resolve("daily").deleteRecursively()
        files.write("daily/new.md", "written since\n")

        val asked = asked(sync())
        assertEquals(daily.sorted(), asked.map { it.path })

        assertEquals(SyncResult.Synced(pulled = 0, pushed = 1), sync(choices = asked.associateWith { Keep.REMOTE }))
        assertEquals("written since\n", files.read("daily/new.md"))
        for (path in daily) assertEquals("$path\n", files.read(path))
    }

    @Test
    fun keepsAskingAboutALossUntilItIsSettled() {
        laptopAddsNotes((1..12).map { "daily/$it.md" })
        files.resolve("daily").deleteRecursively()
        asked(sync(attended = false))

        // Some come back on their own, or a restore was killed part way
        for (n in 1..5) files.write("daily/$n.md", "daily/$n.md\n")
        assertEquals((6..12).map { "daily/$it.md" }.sorted(), asked(sync()).map { it.path })

        answering(Keep.LOCAL)
        files.resolve("daily/1.md").delete()
        assertEquals(SyncResult.Synced(pulled = 0, pushed = 1), sync())
    }

    @Test
    fun bringingAFolderBackSavesTheFileInItsPlace() {
        laptopAddsNotes((1..12).map { "plan/$it.md" })
        files.resolve("plan").deleteRecursively()
        files.write("plan", "written since\n")

        assertEquals(listOf("plan"), answering(Keep.REMOTE).map { it.path })

        for (n in 1..12) assertEquals("plan/$n.md\n", files.read("plan/$n.md"))
        val backup = phoneGit("for-each-ref", "--format=%(refname)", "refs/safegit/backup/").lines().last()
        assertEquals("written since", phoneGit("show", "$backup:plan"))
    }

    @Test
    fun bringingBackAnIgnoreListKeepsItsFilesPrivate() {
        laptop.write(".gitignore", "private/\n")
        laptop.commitAndPush("ignore")
        sync()
        files.write("private/secret.md", "secret\n")

        files.write(".gitignore", "")
        assertEquals(listOf(".gitignore"), answering(Keep.REMOTE).map { it.path })
        assertEquals(".gitignore\nnotes.md", git.ok(remote, "ls-tree", "-r", "--name-only", "main"))

        // Or the user puts it back themselves after an automatic sync asked
        files.write(".gitignore", "")
        asked(sync(attended = false))
        files.write(".gitignore", "private/\n")
        assertEquals(SyncResult.UpToDate, sync())
        assertEquals("secret\n", files.read("private/secret.md"))
    }

    @Test
    fun forgetsWhatAKilledSyncStagedWithoutItsIgnoreList() {
        laptop.write(".gitignore", "private/\n")
        laptop.commitAndPush("ignore")
        sync()
        files.write("private/secret.md", "secret\n")
        files.write(".gitignore", "")
        sync(git.onFirst({ "write-tree" in it.args }) { GitResult(137, "", "Killed") })

        files.write(".gitignore", "private/\n")

        assertEquals(SyncResult.UpToDate, sync())
        assertEquals(".gitignore\nnotes.md", git.ok(remote, "ls-tree", "-r", "--name-only", "main"))
    }

    @Test
    fun asksAboutSettingsAnAppKeepsWriting() {
        val settings = "[\n  \"one\"\n]\n"
        laptop.write(".app/plugins.json", settings)
        laptop.commitAndPush("settings")
        sync()
        files.write(".app/plugins.json", "[]")
        fun rewriting() = git.onFirst({ "write-tree" in it.args }) { null.also { files.write(".app/plugins.json", "[]") } }

        val asked = asked(sync(rewriting()))

        assertEquals(SyncResult.UpToDate, sync(rewriting(), choices = asked.associateWith { Keep.REMOTE }))
        assertEquals(settings, files.read(".app/plugins.json"))
    }

    @Test
    fun bringsLostFilesBackAsTheyWere() {
        val scripts = (1..12).map { "bin/$it.sh" }
        for (path in scripts) laptop.write(path, "one\r\ntwo\r\n")
        laptop.write(".app/workspace.json", "{ \"open\": 1 }\n")
        laptop.commitAndPush("files")
        // Rules that came after the files: git still follows the ignored one, and leaves the line endings be
        laptop.write(".gitignore", "workspace.json\n")
        laptop.write(".gitattributes", "* text=auto\n")
        git.ok(laptop, "add", ".gitignore", ".gitattributes")
        git.ok(laptop, "update-index", "--chmod=+x", *scripts.toTypedArray())
        git.ok(laptop, "commit", "-qm", "rules")
        git.ok(laptop, "push", "-q")
        sync()
        val remoteHead = git.ok(remote, "rev-parse", "main")
        for (folder in listOf("bin", ".app")) files.resolve(folder).deleteRecursively()

        assertEquals(listOf(".app", "bin"), answering(Keep.REMOTE).map { it.path }.sorted())

        assertEquals(remoteHead, git.ok(remote, "rev-parse", "main"))
        assertEquals("one\r\ntwo\r\n", files.read("bin/1.sh"))
        assertEquals("{ \"open\": 1 }\n", files.read(".app/workspace.json"))
        assertEquals(SyncResult.UpToDate, sync())
    }

    @Test
    fun savesOtherEditsWhileALossWaitsForTheUser() {
        laptop.write(".app/plugins.json", "[\n  \"one\"\n]\n")
        laptop.commitAndPush("settings")
        sync()
        val remoteHead = git.ok(remote, "rev-parse", "main")
        files.write(".app/plugins.json", "[]")
        files.write("diary.md", "monday\n")

        val asked = asked(sync(attended = false))
        files.write("diary.md", "monday\ntuesday\n")

        assertEquals(asked, asked(sync(attended = false)))
        assertEquals("monday\ntuesday", phoneGit("show", "HEAD:diary.md"))
        assertEquals("[\n  \"one\"\n]", phoneGit("show", "HEAD:.app/plugins.json"))
        assertEquals("[]", files.read(".app/plugins.json"))
        assertEquals(remoteHead, git.ok(remote, "rev-parse", "main"))
    }

    @Test
    fun asksAboutTheFileInALostFoldersPlace() {
        laptopAddsNotes((1..12).map { "log/$it.md" })
        files.resolve("log/1.md").renameTo(files.resolve("moved.md"))
        files.resolve("log").deleteRecursively()
        files.write("log", "written since\n")

        val asked = asked(sync())

        assertEquals(listOf("log"), asked.map { it.path })
        assertEquals("written since", phoneGit("cat-file", "blob", asked.single().local!!))
    }

    @Test
    fun asksOnceAboutALostFolderANoteWasMovedOutOf() {
        laptopAddsNotes((1..12).map { "log/$it.md" })
        files.resolve("log/1.md").renameTo(files.resolve("moved.md"))
        files.resolve("log").deleteRecursively()

        val asked = asked(sync())
        val result = sync(choices = asked.associateWith { Keep.REMOTE })

        assertTrue("$result", result.done)
        assertEquals((2..12).map { "$it.md" }.sorted(), files.resolve("log").list()!!.sorted())
        assertEquals("log/1.md\n", files.read("moved.md"))
    }

    @Test
    fun aLostFolderFoundUnderAnotherNameIsMoved() {
        laptopAddsNotes((1..12).map { "daily/$it.md" })
        files.resolve("daily").deleteRecursively()
        asked(sync(attended = false))

        for (n in 1..12) files.write("journal/$n.md", "daily/$n.md\n")

        assertEquals(SyncResult.Synced(pulled = 0, pushed = 1), sync())
    }

    @Test
    fun bringsALostFolderBackIntoOneSpelledInAnotherCase() {
        if (!caseInsensitive) return
        laptopAddsNotes((1..12).map { "daily/$it.md" })
        files.resolve("daily").deleteRecursively()
        files.write("Daily/new.md", "written since\n")

        answering(Keep.REMOTE)

        val names = git.ok(remote, "ls-tree", "-r", "--name-only", "main").lines().toSet()
        assertEquals((1..12).map { "daily/$it.md" }.toSet() + "daily/new.md" + "notes.md", names)
        assertEquals("daily/1.md\n", files.read("daily/1.md"))
        assertEquals("written since\n", files.read("daily/new.md"))
        assertEquals(SyncResult.UpToDate, sync())
    }

    @Test
    fun stopsWhenAFolderBroughtBackIsLostAgain() {
        laptopAddsNotes((1..12).map { "daily/$it.md" })
        val losing = object : Git {
            override fun run(dir: File, args: List<String>, environment: Map<String, String>, input: String): GitResult {
                if ("add" in args) files.resolve("daily").deleteRecursively()
                return git.run(dir, args, environment, input)
            }
        }

        val asked = asked(sync(losing))

        assertEquals(Problem.FOLDER_KEPT_CHANGING, (sync(losing, choices = asked.associateWith { Keep.REMOTE }) as SyncResult.Failed).problem)
        assertEquals("daily/1.md", phoneGit("show", "HEAD:daily/1.md"))
    }

    @Test
    fun asksAgainAboutWhatAMergeWithoutRenamesNeeds() {
        laptop.write("inbox.md", "monday\none\ntwo\n")
        laptop.write(".app/a.json", "[\n  \"one\",\n  \"two\",\n  \"three\"\n]\n")
        laptop.commitAndPush("monday")
        sync()
        for (folder in listOf(files, laptop)) folder.resolve("inbox.md").renameTo(folder.resolve("archive/monday.md").apply { parentFile.mkdirs() })
        files.write("inbox.md", "tuesday\n")
        files.resolve(".app/a.json").delete()
        files.write(".app/b.json", "[\n  \"one\",\n  \"two\",\n  \"phone\"\n]\n")
        laptop.write(".app/a.json", "[\n  \"one\",\n  \"two\",\n  \"laptop\"\n]\n")
        laptop.commitAndPush("move")

        answering(Keep.LOCAL)

        laptopPull()
        for (folder in listOf(files, laptop)) {
            assertEquals("tuesday\n", folder.read("inbox.md"))
            assertEquals("monday\none\ntwo\n", folder.read("archive/monday.md"))
            assertTrue("phone" in folder.read(".app/b.json"))
        }
    }

    @Test
    fun takingALossBackKeepsWorkNeverPushed() {
        laptopAddsNotes((1..12).map { "daily/$it.md" })
        files.write("daily/1.md", "edited offline\n")
        files.write("daily/new.md", "written offline\n")
        val offline = git.onFirst({ "fetch" in it.args }) { GitResult(128, "", "Could not resolve host") }
        assertEquals(Problem.FETCH, (sync(offline) as SyncResult.Failed).problem)
        files.resolve("daily").deleteRecursively()
        laptop.write("daily/2.md", "edited on the laptop\n")
        laptop.commitAndPush("edit")

        answering(Keep.REMOTE)

        laptopPull()
        for (folder in listOf(files, laptop)) {
            assertEquals("edited offline\n", folder.read("daily/1.md"))
            assertEquals("written offline\n", folder.read("daily/new.md"))
            assertEquals("edited on the laptop\n", folder.read("daily/2.md"))
            assertEquals("daily/3.md\n", folder.read("daily/3.md"))
        }
        assertEquals(SyncResult.UpToDate, sync())
    }

    @Test
    fun takingBackEmptiedSettingsKeepsAnEditNeverPushed() {
        laptop.write(".app/settings.json", "{ \"theme\": \"light\" }\n")
        laptop.commitAndPush("settings")
        sync()
        files.write(".app/settings.json", "{ \"theme\": \"dark\" }\n")
        sync(git.onFirst({ "fetch" in it.args }) { GitResult(128, "", "Could not resolve host") })
        files.write(".app/settings.json", "{}")

        assertEquals(1, answering(Keep.REMOTE).size)

        laptopPull()
        for (folder in listOf(files, laptop)) assertEquals("{ \"theme\": \"dark\" }\n", folder.read(".app/settings.json"))
    }

    @Test
    fun aNoteBothMovedIsNotLostToANewOneUnderItsOldName() {
        for ((starter, photos) in listOf("laptop" to 0, "phone" to 0, "laptop" to 3, "phone" to 3)) {
            val name = "$starter$photos"
            laptop.write("$name.md", "monday\none\ntwo\n")
            laptop.commitAndPush("monday")
            sync()
            for (folder in listOf(files, laptop)) folder.resolve("$name.md").renameTo(folder.resolve("archive/$name.md").apply { parentFile.mkdirs() })
            (if (starter == "phone") files else laptop).write("$name.md", "tuesday\n")
            // Enough to not be read, though none of it is lines
            for (n in 1..photos) laptop.resolve("$name$n.png").writeBytes(ByteArray(3_000_000) { (it * n % 251).toByte() })
            laptop.commitAndPush("move")

            answering(if (starter == "phone") Keep.LOCAL else Keep.REMOTE)

            laptopPull()
            for (folder in listOf(files, laptop)) {
                assertEquals(name, "tuesday\n", folder.read("$name.md"))
                assertEquals(name, "monday\none\ntwo\n", folder.read("archive/$name.md"))
            }
        }
    }

    @Test
    fun startsFromAFullFolderWithoutAGitForEachFile() {
        val notes = (1..300).map { "daily/$it.md" }
        for (path in notes) laptop.write(path, "$path\n")
        laptop.commitAndPush("notes")
        val repo = (RepoSetup(git, PHONE).connect(remote.path, temp.root.resolve("full.git"), workTrees.newFolder("full")) as RepoSetup.Result.Connected).repo
        for (path in notes) repo.workTree.write(path, "$path\n")
        var calls = 0
        val counting = object : Git {
            override fun run(dir: File, args: List<String>, environment: Map<String, String>, input: String) =
                git.run(dir, args, environment, input).also { calls++ }
        }

        assertTrue(sync(counting, repo).done)

        assertTrue("$calls", calls < 100)
    }

    @Test
    fun marksAConflictWhateverTheDeviceIsCalled() {
        files.write("notes.md", "phone\ntwo\nthree\n")
        laptop.write("notes.md", "laptop\ntwo\nthree\n")
        laptop.commitAndPush("edit")

        assertEquals(SyncResult.Conflict(listOf("notes.md")), sync(device = "红米 K70é"))

        assertTrue(files.read("notes.md").startsWith("<<<<<<< 红米 K70é\nphone\n"))
    }

    @Test
    fun asksBeforeEmptyingMuchOfTheRepo() {
        val notes = (1..12).map { "daily/$it.md" }
        laptopAddsNotes(notes)
        for (path in notes) files.write(path, "")

        assertEquals(notes.sorted(), asked(sync()).map { it.path })
    }

    @Test
    fun asksNothingAboutAFewFilesDeletedOrEmptiedNorAMovedFolder() {
        laptopAddsNotes((1..12).map { "daily/$it.md" } + (1..12).map { "other/$it.md" })
        for (n in 1..5) files.resolve("other/$n.md").delete()
        files.write("other/6.md", "")
        files.resolve("daily").renameTo(files.resolve("journal"))

        assertEquals(SyncResult.Synced(pulled = 0, pushed = 1), sync())

        laptopPull()
        assertFalse(laptop.resolve("daily").exists())
        assertEquals("", laptop.read("other/6.md"))
    }

    @Test
    fun stopsAtAMergeThatWentWrong() {
        laptop.write("plan.md", "untouched\n")
        laptop.commitAndPush("plan")
        sync()
        files.write("notes.md", "ONE\ntwo\nthree\n")
        laptop.write("notes.md", "one\ntwo\nTHREE\n")
        laptop.commitAndPush("laptop's edit")
        val remoteHead = git.ok(remote, "rev-parse", "main")

        // The right merge is "ONE two THREE", and leaves plan.md alone
        val wrong = listOf(
            "notes.md" to "<<<<<<<< ours\nONE\ntwo\nTHREE\n>>>>>>>> theirs\n",
            "notes.md" to "one\ntwo\nTHREE\n",
            "notes.md" to "ONE\ntwo\nthree\n",
            "notes.md" to "ONE\nTHREE\n",
            "notes.md" to null,
            "plan.md" to "",
            "plan.md" to null,
        )
        for ((path, text) in wrong) {
            // Twice, as a merge that fails the check is made once more without renames
            val merged = { GitResult(0, "${mergedWith(path, text)}\u0000\u0000", "") }
            val merging = git.onFirst({ "merge.renames=true" in it.args }, merged).onFirst({ "merge.renames=false" in it.args }, merged)

            assertEquals("$path as $text", SyncResult.Failed(Problem.MERGE, if (path == "plan.md") "notes.md\nplan.md" else path), sync(merging))
            assertEquals("ONE\ntwo\nthree\n", files.read("notes.md"))
            assertEquals("untouched\n", files.read("plan.md"))
            assertEquals(remoteHead, git.ok(remote, "rev-parse", "main"))
        }

        assertEquals(SyncResult.Synced(pulled = 1, pushed = 1), sync())
        assertEquals("ONE\ntwo\nTHREE\n", files.read("notes.md"))
    }

    /** The remote's tree with [text] at [path], or nothing there. */
    private fun mergedWith(path: String, text: String?): String {
        val phoneGit = RepoGit(git, phone, PHONE)
        val entry = if (text == null) {
            indexEntry(Change.ABSENT, phoneGit.emptyBlob, path)
        } else {
            indexEntry(Change.FILE, phoneGit.check("hash-object", "-w", "--stdin", input = text).stdout.trim(), path)
        }
        return phoneGit.editTree("@{upstream}", entry)
    }

    @Test
    fun asksWhichVersionOfABinaryFileToKeep() {
        binaryConflict()

        val asked = asked(sync())
        assertEquals(listOf("photo.png"), asked.map { it.path })
        assertEquals(listOf<Byte>(0, 1, 4), files.resolve("photo.png").readBytes().toList())

        assertEquals(SyncResult.Synced(pulled = 1, pushed = 1), sync(choices = asked.associateWith { Keep.LOCAL }))
        laptopPull()
        assertEquals(listOf<Byte>(0, 1, 4), laptop.resolve("photo.png").readBytes().toList())
    }

    @Test
    fun keepsTheRemotesVersionWhenChosen() {
        binaryConflict()
        files.write("ideas.md", "kept too\n")

        assertEquals(SyncResult.Synced(pulled = 1, pushed = 1), sync(choices = asked(sync()).associateWith { Keep.REMOTE }))

        assertEquals(listOf<Byte>(0, 1, 3), files.resolve("photo.png").readBytes().toList())
        assertEquals("kept too\n", files.read("ideas.md"))
        assertEquals(listOf<Byte>(0, 1, 4), phoneGit("cat-file", "-p", "refs/safegit/backup/1000:photo.png").toByteArray().toList())
    }

    @Test
    fun asksWhetherToKeepAFileTheOtherSideDeleted() {
        git.ok(laptop, "rm", "-q", "notes.md")
        laptop.commitAndPush("delete notes")
        files.write("notes.md", "one\nedited\nthree\n")

        val choice = asked(sync()).single()
        assertEquals("notes.md", choice.path)
        assertTrue(choice.local != null && choice.remote == null)
        assertEquals("one\nedited\nthree\n", files.read("notes.md"))

        assertEquals(SyncResult.Synced(pulled = 1, pushed = 1), sync(choices = mapOf(choice to Keep.LOCAL)))
        laptopPull()
        assertEquals("one\nedited\nthree\n", laptop.read("notes.md"))
    }

    @Test
    fun keepingTheRemotesDeletionLeavesACopyOfTheFileAlone() {
        git.ok(laptop, "rm", "-q", "notes.md")
        laptop.commitAndPush("delete notes")
        files.write("notes.md", "one\nedited\nthree\n")
        files.write("copy.md", "one\nedited\nthree\n")

        val choice = asked(sync()).single()

        // Without notes.md, git could take copy.md for notes.md renamed, which conflicts with its deletion again
        assertEquals(SyncResult.Synced(pulled = 1, pushed = 1), sync(choices = mapOf(choice to Keep.REMOTE)))
        assertFalse(files.resolve("notes.md").exists())
        laptopPull()
        assertEquals("one\nedited\nthree\n", laptop.read("copy.md"))
    }

    @Test
    fun takesTheRemotesChangeToAFileRenamedOnlyByCase() {
        // Git with core.ignorecase never records such a rename, so HEAD keeps notes.md
        files.resolve("notes.md").renameTo(files.resolve("NOTES.md"))
        laptop.write("notes.md", "one, edited on the laptop\ntwo\nthree\n")
        laptop.commitAndPush("laptop edit")

        val result = sync()

        if (caseInsensitive) {
            assertEquals(SyncResult.Synced(pulled = 1, pushed = 0), result)
            assertTrue("notes.md" in files.list().orEmpty())
            assertEquals("one, edited on the laptop\ntwo\nthree\n", files.read("notes.md"))
            assertEquals("", phoneGit("status", "--porcelain"))
        }
    }

    @Test
    fun takesTheRemotesRenameByCaseOfAFileRenamedOnlyByCaseHere() {
        files.resolve("notes.md").renameTo(files.resolve("NOTES.md"))
        git.ok(laptop, "mv", "notes.md", "Notes.md")
        laptop.write("Notes.md", "one, edited on the laptop\ntwo\nthree\n")
        laptop.commitAndPush("laptop rename by case and edit")

        val result = sync()

        if (caseInsensitive) {
            assertEquals(SyncResult.Synced(pulled = 1, pushed = 0), result)
            assertTrue("Notes.md" in files.list().orEmpty())
            assertEquals("one, edited on the laptop\ntwo\nthree\n", files.read("Notes.md"))
        }
    }

    @Test
    fun asksAboutEveryFileAtOnce() {
        binaryConflict()
        laptop.write("notes.md", "one\nLAPTOP\nthree\n")
        laptop.commitAndPush("laptop edit")
        files.resolve("notes.md").delete()

        val asked = asked(sync())

        assertEquals(listOf("notes.md", "photo.png"), asked.map { it.path })
        assertEquals(SyncResult.Synced(pulled = 2, pushed = 1), sync(choices = asked.associateWith { Keep.LOCAL }))
    }

    @Test
    fun answersAChoiceThatKeepingAnotherRaises() {
        val draft = (1..30).joinToString("") { "line $it\n" }
        laptop.write("draft.md", draft)
        laptop.commitAndPush("draft")
        sync()
        laptop.write("draft.md", draft + "LAPTOP\n")
        laptop.write("plan/week.md", "this week\n")
        laptop.commitAndPush("laptop plans")
        files.resolve("draft.md").renameTo(files.resolve("plan"))

        val first = asked(sync())
        assertEquals(listOf("plan"), first.map { it.path })
        // Without its new name, the phone's rename only deletes the draft, which the laptop edited
        val both = asked(sync(choices = first.associateWith { Keep.REMOTE }))
        assertEquals(listOf("draft.md", "plan"), both.map { it.path })

        assertEquals(SyncResult.Synced(pulled = 1, pushed = 0), sync(choices = both.associateWith { Keep.REMOTE }))
        assertEquals(draft + "LAPTOP\n", files.read("draft.md"))
        assertEquals("this week\n", files.read("plan/week.md"))
    }

    @Test
    fun aFileRenamedToANameTheOtherSideAddedLosesNeither() {
        val settings = (1..30).joinToString("") { "line $it\n" }
        laptop.write("old.json", settings)
        laptop.commitAndPush("settings")
        sync()
        laptop.resolve("old.json").delete()
        laptop.write("new.json", settings + "LAPTOP\n")
        laptop.commitAndPush("laptop renames")
        files.write("old.json", "PHONE\n$settings")
        files.write("new.json", "the phone's own\n")

        val first = asked(sync())
        assertEquals(listOf("new.json"), first.map { it.path })
        val both = asked(sync(choices = first.associateWith { Keep.LOCAL }))
        assertEquals(listOf("new.json", "old.json"), both.map { it.path })

        assertEquals(SyncResult.Synced(pulled = 1, pushed = 1), sync(choices = both.associateWith { Keep.LOCAL }))
        laptopPull()
        for (folder in listOf(files, laptop)) {
            assertEquals("PHONE\n$settings", folder.read("old.json"))
            assertEquals("the phone's own\n", folder.read("new.json"))
        }
    }

    @Test
    fun aRenamedFileKeptOverAFolderNeverGetsMarkers() {
        val draft = (1..30).joinToString("") { "line $it\n" }
        laptop.write("draft.md", draft + "end\n")
        laptop.commitAndPush("draft")
        sync()
        laptop.write("draft.md", draft + "LAPTOP\n")
        laptop.write("plan/week.md", "this week\n")
        laptop.commitAndPush("laptop plans")
        files.resolve("draft.md").delete()
        files.write("plan", draft + "PHONE\n")

        val first = asked(sync())
        assertEquals(listOf("plan"), first.map { it.path })
        val both = asked(sync(choices = first.associateWith { Keep.LOCAL }))
        assertEquals(listOf("draft.md", "plan"), both.map { it.path })

        val choices = both.associateWith { if (it.path == "plan") Keep.LOCAL else Keep.REMOTE }
        assertEquals(SyncResult.Synced(pulled = 1, pushed = 1), sync(choices = choices))
        laptopPull()
        for (folder in listOf(files, laptop)) {
            assertEquals(draft + "PHONE\n", folder.read("plan"))
            assertEquals(draft + "LAPTOP\n", folder.read("draft.md"))
        }
    }

    @Test
    fun aChoiceCountsOnlyForAConflictThereIsNow() {
        laptop.write("laptop.md", "the remote moved on\n")
        laptop.commitAndPush("laptop file")
        files.write("notes.md", "one\nedited\nthree\n")

        assertEquals(SyncResult.Synced(pulled = 1, pushed = 1), sync(choices = mapOf(Choice("notes.md", null, null) to Keep.REMOTE)))

        laptopPull()
        assertEquals("one\nedited\nthree\n", laptop.read("notes.md"))
    }

    @Test
    fun aChoiceMadeBeforeAnotherEditIsAskedAgain() {
        binaryConflict()
        val asked = asked(sync())
        files.resolve("photo.png").writeBytes(byteArrayOf(0, 1, 5))

        val result = sync(choices = asked.associateWith { Keep.REMOTE })

        assertEquals(listOf("photo.png"), asked(result).map { it.path })
        assertEquals(listOf<Byte>(0, 1, 5), files.resolve("photo.png").readBytes().toList())
    }

    @Test
    fun renamingAMarkedFileNeverPushesItsMarkers() {
        val remoteHead = conflictInNotes()
        sync()
        files.resolve("notes.md").renameTo(files.resolve("renamed.md"))

        assertEquals(SyncResult.Conflict(listOf("renamed.md")), sync())
        assertEquals(remoteHead, git.ok(remote, "rev-parse", "main"))

        files.write("renamed.md", "one\nresolved\nthree\n")
        assertEquals(SyncResult.Synced(pulled = 0, pushed = 1), sync())
        laptopPull()
        assertEquals("one\nresolved\nthree\n", laptop.read("renamed.md"))
    }

    @Test
    fun marksEveryConflictGitFinds() {
        // Found by fuzzing: a merge only the histogram diff, which merge-tree uses, sees as a conflict
        laptop.write("notes.md", "\nx\nx\nb\nb\nb\n\n")
        laptop.commitAndPush("base")
        sync()
        laptop.write("notes.md", "\nx\nx\nb\nb\n}\nx\n\n")
        laptop.commitAndPush("laptop edit")
        files.write("notes.md", "\nx\nx\nx\nb\nb\n\n")

        assertEquals(SyncResult.Conflict(listOf("notes.md")), sync())

        assertTrue(files.read("notes.md"), "<<<<<<< Pixel" in files.read("notes.md"))
    }

    @Test
    fun aNoteQuotingConflictMarkersSyncs() {
        files.write("git.md", "A conflict looks like:\n<<<<<<< HEAD\nmine\n=======\ntheirs\n>>>>>>> main\n")

        assertEquals(SyncResult.Synced(pulled = 0, pushed = 1), sync())
    }

    @Test
    fun aNoteAddedToAFolderTheRemoteRenamedStaysWhereItWasAdded() {
        laptop.write("log/today.md", "today\n")
        laptop.commitAndPush("log")
        sync()
        git.ok(laptop, "mv", "log", "journal")
        laptop.commitAndPush("rename the folder")
        files.write("log/new.md", "a new note\n")

        assertEquals(SyncResult.Synced(pulled = 1, pushed = 1), sync())

        assertEquals("a new note\n", files.read("log/new.md"))
        assertEquals("today\n", files.read("journal/today.md"))
    }

    @Test
    fun neverOverwritesAnIgnoredFileThatTheRemoteAdds() {
        phone.gitDir.resolve("info/exclude").apply { parentFile.mkdirs() }.writeText("cache.json\n")
        files.write("cache.json", "phone cache")
        laptop.write("cache.json", "laptop cache")
        laptop.commitAndPush("track the cache")

        assertEquals(Problem.FOLDER_BLOCKED, (sync() as SyncResult.Failed).problem)

        assertEquals("phone cache", files.read("cache.json"))
    }

    @Test
    fun keepsAnEditMadeWhileSyncing() {
        laptop.write("notes.md", "one\ntwo\nthree\nlaptop line\n")
        laptop.commitAndPush("laptop work")
        val editsDuringUpdate = git.beforeFirst({ "diff-tree" in it }) { files.write("notes.md", "edited mid-sync\n") }

        val steps = mutableListOf<Step>()
        val result = sync(editsDuringUpdate, step = steps::add)

        assertTrue(result.toString(), result is SyncResult.Conflict)
        assertEquals(listOf(Step.COMMIT, Step.FETCH, Step.MERGE, Step.UPDATE_FOLDER, Step.COMMIT, Step.MERGE, Step.UPDATE_FOLDER), steps)
        assertTrue(files.read("notes.md"), "edited mid-sync\n" in files.read("notes.md"))
    }

    @Test
    fun retriesWhenTheRemoteMovesBeforeThePush() {
        files.write("phone.md", "from the phone")
        val laptopPushesFirst = git.beforeFirst({ "push" in it }) {
            laptop.write("laptop.md", "from the laptop")
            laptop.commitAndPush("laptop work")
        }

        assertEquals(SyncResult.Synced(pulled = 1, pushed = 1), sync(laptopPushesFirst))

        laptopPull()
        assertEquals("from the phone", laptop.read("phone.md"))
        assertEquals("from the laptop", files.read("laptop.md"))
    }

    @Test
    fun saysWhichFilesItPulledAndPushed() {
        laptop.write("laptop.md", "from the laptop")
        laptop.write("notes.md", "one\ntwo\nthree\nlaptop line\n")
        laptop.commitAndPush("laptop work")
        files.write("phone.md", "from the phone")
        files.write("folder/deep.md", "nested")

        val transfer = transferOf { sync(transferred = it) }

        assertEquals(FileChanges(changed = listOf("notes.md"), added = listOf("laptop.md"), deleted = emptyList()), transfer.pulled)
        assertEquals(FileChanges(changed = emptyList(), added = listOf("folder/deep.md", "phone.md"), deleted = emptyList()), transfer.pushed)

        files.resolve("phone.md").delete()
        assertEquals(Transfer(pushed = FileChanges(emptyList(), emptyList(), deleted = listOf("phone.md"))), transferOf { sync(transferred = it) })
        assertEquals(Transfer(), transferOf { sync(transferred = it) })
    }

    @Test
    fun addsUpWhatEachAttemptPulled() {
        laptop.write("laptop.md", "from the laptop")
        laptop.commitAndPush("laptop work")
        files.write("phone.md", "from the phone")
        val laptopTakesItBackFirst = git.beforeFirst({ "push" in it }) {
            git.ok(laptop, "rm", "-q", "laptop.md")
            laptop.write("other.md", "after all")
            laptop.commitAndPush("laptop changes its mind")
        }

        val transfer = transferOf { sync(laptopTakesItBackFirst, transferred = it) }

        assertEquals(FileChanges(emptyList(), added = listOf("other.md"), deleted = emptyList()), transfer.pulled)
        assertEquals(FileChanges(emptyList(), added = listOf("phone.md"), deleted = emptyList()), transfer.pushed)
    }

    @Test
    fun aConflictPullsTheMarkedFileAndPushesNothing() {
        conflictInNotes()
        laptop.write("laptop.md", "from the laptop")
        laptop.commitAndPush("more laptop work")

        val transfer = transferOf { sync(transferred = it) }

        assertEquals(Transfer(pulled = FileChanges(changed = listOf("notes.md"), added = listOf("laptop.md"), deleted = emptyList())), transfer)
    }

    @Test
    fun aCancelStopsAFetchThatHangsAndTheNextSyncPushesTheWork() {
        files.write("phone.md", "from the phone")
        val cancellation = Cancellation()
        // A remote that takes the connection and never answers, as a dead network can
        val hanging = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val connections = CopyOnWriteArrayList<Socket>()
        thread {
            while (true) {
                connections += try { hanging.accept() } catch (_: IOException) { break }
                cancellation.cancel()
            }
        }
        val url = phoneGit("remote", "get-url", "origin")
        phoneGit("remote", "set-url", "origin", "http://127.0.0.1:${hanging.localPort}/remote.git")

        try {
            assertEquals(SyncResult.Cancelled, sync(cancellation = cancellation))
        } finally {
            hanging.close()
            connections.forEach(Socket::close)
        }

        assertEquals("Changes from Pixel", phoneGit("log", "-1", "--format=%s"))
        phoneGit("remote", "set-url", "origin", url)
        assertEquals(SyncResult.Synced(pulled = 0, pushed = 1), sync())
        laptopPull()
        assertEquals("from the phone", laptop.read("phone.md"))
    }

    @Test
    fun aCancelWhileTheFolderMovesLetsTheMoveFinish() {
        laptop.write("laptop.md", "from the laptop")
        laptop.commitAndPush("laptop work")
        files.write("phone.md", "from the phone")
        val cancellation = Cancellation()
        val cancelsMidMove = git.beforeFirst({ "checkout-index" in it }, cancellation::cancel)

        assertEquals(SyncResult.Cancelled, sync(cancelsMidMove, cancellation = cancellation))

        assertEquals("from the laptop", files.read("laptop.md"))
        assertEquals("", phoneGit("status", "--porcelain"))
        assertEquals("", phoneGit("for-each-ref", "refs/safegit/move-from", "refs/safegit/move-to"))
        assertEquals(SyncResult.Synced(pulled = 0, pushed = 1), sync())
        laptopPull()
        assertEquals("from the phone", laptop.read("phone.md"))
    }

    @Test
    fun aSyncCancelledBeforeItStartsDoesNothing() {
        files.write("phone.md", "from the phone")
        val head = phoneGit("rev-parse", "HEAD")
        val cancellation = Cancellation().apply { cancel() }

        assertEquals(SyncResult.Cancelled, sync(cancellation = cancellation))

        assertEquals(head, phoneGit("rev-parse", "HEAD"))
        assertEquals("?? phone.md", phoneGit("status", "--porcelain"))
    }

    @Test
    fun leavesOutCommitsTheRemoteDropped() {
        laptop.write("secret.env", "oops")
        laptop.commitAndPush("add secret")
        sync()
        git.ok(laptop, "reset", "-q", "--hard", "HEAD~1")
        laptop.write("laptop.md", "rewritten history")
        laptop.commitAndPush("laptop work", force = true)

        assertEquals(SyncResult.Synced(pulled = 1, pushed = 0), sync())

        assertFalse(files.resolve("secret.env").exists())
        assertEquals(git.ok(remote, "rev-parse", "main"), phoneGit("rev-parse", "HEAD"))
    }

    @Test
    fun neverMergesPathsThatDifferOnlyInCase() {
        // Built in the index, since the laptop's own folder may be case-insensitive too
        val blob = git.ok(laptop, "hash-object", "-w", "--stdin")
        git.ok(laptop, "update-index", "--add", "--cacheinfo", "100644,$blob,NOTES.md")
        git.ok(laptop, "commit", "-q", "-m", "same name, other case")
        git.ok(laptop, "push", "-q", "origin", "HEAD:main")

        val result = sync()

        assertEquals("one\ntwo\nthree\n", files.read("notes.md"))
        if (caseInsensitive) {
            assertEquals(SyncResult.Failed(Problem.FOLDER_BLOCKED, "NOTES.md"), result)
        } else {
            assertEquals(SyncResult.Synced(pulled = 1, pushed = 0), result)
        }
    }

    @Test
    fun undoesAnUpdateItCannotFinish() {
        laptop.write("about.md", "about")
        laptop.write("dir/a.md", "a")
        laptop.commitAndPush("add dir")
        sync()
        laptop.write("about.md", "about, edited on the laptop")
        laptop.write("dir/a.md", "a, edited on the laptop")
        laptop.write("dir/new café.md", "new on the laptop")
        laptop.commitAndPush("laptop work")
        val head = phoneGit("rev-parse", "HEAD")
        val dir = files.resolve("dir")
        dir.setWritable(false)

        assertEquals(Problem.FOLDER_WRITE, (sync() as SyncResult.Failed).problem)

        assertEquals("about", files.read("about.md"))
        assertEquals(head, phoneGit("rev-parse", "HEAD"))
        assertEquals("", phoneGit("status", "--porcelain"))

        dir.setWritable(true)
        files.write("phone.md", "written after the failure")
        assertEquals(SyncResult.Synced(pulled = 1, pushed = 1), sync())
        laptopPull()
        assertEquals("a, edited on the laptop", laptop.read("dir/a.md"))
        assertEquals("new on the laptop", laptop.read("dir/new café.md"))
        assertEquals("written after the failure", laptop.read("phone.md"))
        assertEquals("about, edited on the laptop", files.read("about.md"))
    }

    @Test
    fun finishesAnUpdateThatWasCutShort() {
        laptop.write("notes.md", "ONE\ntwo\nthree\n")
        laptop.write("laptop.md", "from the laptop")
        laptop.commitAndPush("laptop work")

        assertThrows(Killed::class.java) { sync(git.dyingAtTheLastStep()) }

        assertEquals(SyncResult.UpToDate, sync())
        assertEquals("ONE\ntwo\nthree\n", files.read("notes.md"))
        assertEquals("from the laptop", files.read("laptop.md"))
        assertEquals(git.ok(remote, "rev-parse", "main"), phoneGit("rev-parse", "HEAD"))
        assertEquals("", phoneGit("status", "--porcelain"))
    }

    @Test
    fun anUpdateCutShortNeverOverwritesALaterEdit() {
        laptop.write("notes.md", "ONE\ntwo\nthree\n")
        laptop.commitAndPush("laptop work")
        assertThrows(Killed::class.java) { sync(git.dyingAtTheLastStep()) }
        files.write("notes.md", "ONE\ntwo\nTHREE\n")

        assertEquals(SyncResult.Synced(pulled = 1, pushed = 1), sync())

        assertEquals("ONE\ntwo\nTHREE\n", files.read("notes.md"))
        laptopPull()
        assertEquals("ONE\ntwo\nTHREE\n", laptop.read("notes.md"))
    }

    @Test
    fun anUpdateCutShortAfterTheBranchMovedStaysDone() {
        laptop.write("notes.md", "ONE\ntwo\nthree\n")
        laptop.write("laptop.md", "from the laptop")
        laptop.commitAndPush("laptop work")
        assertThrows(Killed::class.java) { sync(git.dyingAfterTheBranchMoved()) }
        files.write("notes.md", "ONE\ntwo\nTHREE\n")

        assertEquals(SyncResult.Synced(pulled = 0, pushed = 1), sync())

        laptopPull()
        assertEquals("ONE\ntwo\nTHREE\n", laptop.read("notes.md"))
        assertEquals("from the laptop", laptop.read("laptop.md"))
    }

    @Test
    fun undoesAResumedUpdateItCannotFinish() {
        laptop.write("a.md", "a")
        laptop.write("z/z.md", "z")
        laptop.commitAndPush("add files")
        sync()
        laptop.write("a.md", "a, edited on the laptop")
        laptop.write("z/z.md", "z, edited on the laptop")
        laptop.commitAndPush("laptop work")
        val head = phoneGit("rev-parse", "HEAD")
        assertThrows(Killed::class.java) { sync(git.dyingAtTheLastStep()) }
        // As if the killed sync had moved only a.md
        files.write("z/z.md", "z")
        val z = files.resolve("z")
        z.setWritable(false)

        assertEquals(Problem.FOLDER_WRITE, (sync() as SyncResult.Failed).problem)

        assertEquals("a", files.read("a.md"))
        assertEquals(head, phoneGit("rev-parse", "HEAD"))
        assertEquals("", phoneGit("status", "--porcelain"))
        z.setWritable(true)
        assertEquals(SyncResult.Synced(pulled = 1, pushed = 0), sync())
        assertEquals("z, edited on the laptop", files.read("z/z.md"))
    }

    @Test
    fun neverTakesAFailedGitForAnAnswer() {
        val steps = mapOf<String, (List<String>) -> Boolean>(
            "head" to { "HEAD^{commit}" in it },
            "fork point" to { "--fork-point" in it },
            "add" to { "add" in it },
            "staged" to { "diff" in it },
            "changes" to { "diff-tree" in it },
            "index" to { "update-index" in it },
        )
        for ((step, command) in steps) {
            laptop.write("laptop.md", "laptop, $step")
            laptop.write("laptop $step.md", "kept")
            laptop.commitAndPush(step)
            files.write("phone.md", "phone, $step")
            val remoteHead = git.ok(remote, "rev-parse", "main")

            assertEquals(step, Problem.GIT, (sync(git.killing(command)) as? SyncResult.Failed)?.problem)
            assertEquals(step, remoteHead, git.ok(remote, "rev-parse", "main"))

            assertTrue(step, sync() is SyncResult.Synced)
            laptopPull()
            assertEquals(step, "phone, $step", laptop.read("phone.md"))
            assertEquals(step, "laptop, $step", files.read("laptop.md"))
            for (kept in steps.keys.takeWhile { it != step } + step) {
                assertEquals(step, "kept", files.read("laptop $kept.md"))
            }
        }
    }

    @Test
    fun followsARenameThatOnlyChangesCase() {
        git.ok(laptop, "mv", "notes.md", "Notes.md")
        laptop.commitAndPush("rename")

        assertEquals(SyncResult.Synced(pulled = 1, pushed = 0), sync())

        assertEquals(listOf("Notes.md"), files.list()!!.toList())
        assertEquals("one\ntwo\nthree\n", files.read("Notes.md"))
        assertEquals("", phoneGit("status", "--porcelain"))
    }

    @Test
    fun mergesAnEditIntoAFileTheRemoteRenamedByCase() {
        git.ok(laptop, "mv", "notes.md", "NOTES.md")
        laptop.commitAndPush("rename")
        files.write("notes.md", "rewritten\non the phone\n")

        assertEquals(SyncResult.Synced(pulled = 1, pushed = 1), sync())

        assertEquals(listOf("NOTES.md"), files.list()!!.toList())
        assertEquals("rewritten\non the phone\n", laptop.also { laptopPull() }.read("NOTES.md"))
    }

    @Test
    fun takesARenameByCaseWithAnEditWhenThePhoneChangedOtherFiles() {
        git.ok(laptop, "mv", "notes.md", "NOTES.md")
        laptop.write("NOTES.md", "rewritten\non the laptop\n")
        laptop.commitAndPush("rename and rewrite")
        files.write("ideas.md", "an idea\n")

        assertEquals(SyncResult.Synced(pulled = 1, pushed = 1), sync())

        assertEquals(listOf("NOTES.md", "ideas.md"), files.list()!!.sorted())
        assertEquals("rewritten\non the laptop\n", files.read("NOTES.md"))
    }

    @Test
    fun mergesAnEditIntoAFolderTheRemoteRenamedByCase() {
        laptop.write("plan/week.md", "monday\n")
        laptop.commitAndPush("plan")
        assertEquals(SyncResult.Synced(pulled = 1, pushed = 0), sync())
        // A case-insensitive disk cannot rename a folder by case in one step
        git.ok(laptop, "mv", "plan", "plan-renaming")
        git.ok(laptop, "mv", "plan-renaming", "Plan")
        laptop.commitAndPush("rename the folder")
        files.write("plan/week.md", "rewritten\non the phone\n")

        assertEquals(SyncResult.Synced(pulled = 1, pushed = 1), sync())

        assertEquals("rewritten\non the phone\n", laptop.also { laptopPull() }.read("Plan/week.md"))
        assertEquals("", phoneGit("status", "--porcelain"))
    }

    @Test
    fun aRenameCutShortNeverLosesTheFile() {
        laptop.write("other.md", "a\nb\nc\n")
        laptop.commitAndPush("add other.md")
        sync()
        git.ok(laptop, "mv", "notes.md", "Notes.md")
        laptop.write("other.md", "A\nb\nc\n")
        laptop.commitAndPush("rename, edit other.md")
        assertThrows(Killed::class.java) { sync(git.dyingAtTheLastStep()) }
        // An edit on top of the pulled version, which blocks finishing the update, so it goes back first
        files.write("other.md", "A\nb\nC\n")

        assertEquals(SyncResult.Synced(pulled = 1, pushed = 1), sync())

        assertEquals(listOf("Notes.md", "other.md"), files.list()!!.sorted())
        assertEquals("one\ntwo\nthree\n", files.read("Notes.md"))
        laptopPull()
        assertEquals("A\nb\nC\n", laptop.read("other.md"))
    }

    @Test
    fun aBlockedRenameKeepsTheFile() {
        laptop.write(".gitignore", "local.txt\n")
        laptop.commitAndPush("ignore local.txt")
        sync()
        files.write("local.txt", "phone only")
        git.ok(laptop, "mv", "notes.md", "Notes.md")
        laptop.write("local.txt", "from the laptop")
        git.ok(laptop, "add", "--force", "local.txt")
        laptop.commitAndPush("rename, add local.txt")

        assertEquals(SyncResult.Failed(Problem.FOLDER_BLOCKED, "local.txt"), sync())

        assertEquals(listOf(".gitignore", "local.txt", "notes.md"), files.list()!!.sorted())
        assertEquals("one\ntwo\nthree\n", files.read("notes.md"))
        assertEquals("phone only", files.read("local.txt"))
    }

    @Test
    fun replacesAFileWithAFolderAndBack() {
        laptop.write("plan", "a file")
        laptop.commitAndPush("plan as a file")
        sync()
        git.ok(laptop, "rm", "-q", "plan")
        laptop.write("plan/week.md", "now a folder")
        laptop.commitAndPush("plan as a folder")

        assertEquals(SyncResult.Synced(pulled = 1, pushed = 0), sync())
        assertEquals("now a folder", files.read("plan/week.md"))

        git.ok(laptop, "rm", "-q", "-r", "plan")
        laptop.write("plan", "a file again")
        laptop.commitAndPush("plan as a file again")

        assertEquals(SyncResult.Synced(pulled = 1, pushed = 0), sync())
        assertEquals("a file again", files.read("plan"))
        assertEquals("", phoneGit("status", "--porcelain"))
    }

    @Test
    fun setsUpASubmoduleAtTheCommitTheBranchRecords() {
        val library = addLibrary()
        library.write("lib.md", "library, newer than the branch records\n")
        library.commitAndPush("newer library")

        assertEquals(SyncResult.Synced(pulled = 1, pushed = 0), sync())

        assertEquals("library\n", files.read("lib/lib.md"))
        assertEquals("", phoneGit("status", "--porcelain"))
    }

    @Test
    fun followsTheSubmoduleWhereverTheBranchMovesIt() {
        val library = addLibrary()
        val first = git.ok(library, "rev-parse", "HEAD")
        sync()
        library.write("lib.md", "library, edited on the laptop\n")
        library.commitAndPush("laptop library work")
        laptopRecords(git.ok(library, "rev-parse", "HEAD"))

        sync()
        assertEquals("library, edited on the laptop\n", files.read("lib/lib.md"))

        laptopRecords(first)
        sync()
        assertEquals("library\n", files.read("lib/lib.md"))
        assertEquals("", phoneGit("status", "--porcelain"))
    }

    @Test
    fun pushesAnEditMadeInASubmodule() {
        val library = addLibrary()
        sync()
        files.write("lib/lib.md", "library, edited on the phone\n")

        assertEquals(SyncResult.Synced(pulled = 0, pushed = 1), sync())

        git.ok(library, "pull", "-q")
        assertEquals("library, edited on the phone\n", library.read("lib.md"))
        laptopPull()
        assertEquals(git.ok(library, "rev-parse", "HEAD"), git.ok(laptop, "rev-parse", "HEAD:lib"))
        assertEquals("", phoneGit("status", "--porcelain"))
    }

    @Test
    fun combinesSubmoduleWorkFromBothSides() {
        val library = addLibrary()
        sync()
        library.write("laptop.md", "from the laptop\n")
        library.commitAndPush("laptop library work")
        laptopRecords(git.ok(library, "rev-parse", "HEAD"))
        files.write("lib/phone.md", "from the phone\n")

        sync()

        assertEquals("from the laptop\n", files.read("lib/laptop.md"))
        git.ok(library, "pull", "-q")
        assertEquals("from the phone\n", library.read("phone.md"))
        laptopPull()
        assertEquals(git.ok(library, "rev-parse", "HEAD"), git.ok(laptop, "rev-parse", "HEAD:lib"))
    }

    @Test
    fun aConflictInASubmoduleStopsBeforeTheBranchRecordsIt() {
        val library = addLibrary()
        sync()
        library.write("lib.md", "LAPTOP\n")
        library.commitAndPush("laptop library edit")
        files.write("lib/lib.md", "PHONE\n")
        val remoteHead = git.ok(remote, "rev-parse", "main")
        val libraryHead = git.ok(library, "rev-parse", "HEAD")

        assertEquals(SyncResult.Conflict(listOf("lib/lib.md")), sync())

        assertTrue(files.read("lib/lib.md"), "PHONE" in files.read("lib/lib.md") && "LAPTOP" in files.read("lib/lib.md"))
        assertEquals(remoteHead, git.ok(remote, "rev-parse", "main"))
        assertEquals(libraryHead, git.ok(library.resolve("../lib.git"), "rev-parse", "main"))
    }

    @Test
    fun neverPutsMarkersInASubmoduleInAHiddenFolder() {
        val library = libraryRepo()
        recordSubmodule(laptop, ".app/theme", "../lib.git", git.ok(library, "rev-parse", "HEAD"))
        sync()
        library.write("lib.md", "LAPTOP\n")
        library.commitAndPush("laptop library edit")
        files.write(".app/theme/lib.md", "PHONE\n")

        val asked = asked(sync())
        assertEquals(listOf(".app/theme/lib.md"), asked.map { it.path })
        assertEquals("PHONE\n", files.read(".app/theme/lib.md"))

        val result = sync(choices = asked.associateWith { Keep.LOCAL })
        assertTrue(result.toString(), result is SyncResult.Synced)
        assertEquals("PHONE", git.ok(library.resolve("../lib.git"), "show", "main:lib.md"))
    }

    @Test
    fun aSubmoduleLeavesAConflictWhenItsParentsSyncIsUnattended() {
        val library = addLibrary()
        sync()
        library.write("lib.md", "LAPTOP\n")
        library.commitAndPush("laptop library edit")
        files.write("lib/lib.md", "PHONE\n")

        assertEquals(SyncResult.ConflictAhead(listOf("lib/lib.md")), sync(attended = false))

        assertEquals("PHONE\n", files.read("lib/lib.md"))
    }

    @Test
    fun setsUpNestedSubmodules() {
        val deep = libraryRepo("deep")
        val library = libraryRepo()
        recordSubmodule(library, "deep", "../deep.git", git.ok(deep, "rev-parse", "HEAD"))
        recordSubmodule(laptop, "lib", "../lib.git", git.ok(library, "rev-parse", "HEAD"))

        sync()

        assertEquals("library\n", files.read("lib/deep/lib.md"))
        assertEquals("", phoneGit("status", "--porcelain"))
    }

    @Test
    fun takesOutASubmoduleTheBranchRemoves() {
        addLibrary()
        sync()
        laptopDropsLibrary()
        laptop.commitAndPush("remove the library")

        sync()

        assertFalse(files.resolve("lib").exists())
        assertEquals("", phoneGit("status", "--porcelain"))
    }

    @Test
    fun asksWhichCommitToKeepWhenTheSidesRecordDifferentSubmoduleHistories() {
        val library = addLibrary()
        sync()
        git.ok(library, "checkout", "-q", "-b", "side")
        library.write("side.md", "on a side branch\n")
        library.commitAndPush("side work", branch = "side")
        laptopRecords(git.ok(library, "rev-parse", "HEAD"))
        files.write("lib/phone.md", "from the phone\n")

        val choice = asked(sync()).single()
        assertEquals("lib", choice.path)

        sync(choices = mapOf(choice to Keep.REMOTE))
        assertEquals("on a side branch\n", files.read("lib/side.md"))
        assertEquals(git.ok(library, "rev-parse", "HEAD"), git.ok(remote, "rev-parse", "main:lib"))
    }

    @Test
    fun replacesASubmodulePointerToARepoThatIsGone() {
        addLibrary()
        // As an earlier install of the app, whose private storage is gone, leaves it
        files.write("lib/.git", "gitdir: /gone/modules/lib\n")

        assertEquals(SyncResult.Synced(pulled = 1, pushed = 0), sync())
        assertEquals("library\n", files.read("lib/lib.md"))
        assertEquals("", phoneGit("status", "--porcelain"))
    }

    @Test
    fun leavesASubmoduleFolderThatHasARepoOfItsOwnAndSyncsTheRest() {
        addLibrary()
        sync()
        // Its pointer replaced by a repo of its own, as an older git leaves a submodule
        files.resolve("lib/.git").delete()
        git.ok(files.resolve("lib"), "init", "-q")
        files.write("notes.md", "one\ntwo\nthree, edited on the phone\n")

        val result = sync() as SyncResult.Failed

        assertEquals(Problem.SUBMODULE, result.problem)
        assertTrue(result.detail, result.detail.startsWith("lib: "))
        assertTrue(files.resolve("lib/.git").isDirectory)
        laptopPull()
        assertEquals("one\ntwo\nthree, edited on the phone\n", laptop.read("notes.md"))
    }

    @Test
    fun syncsTheRestWhenASubmoduleIsOutOfReach() {
        val library = libraryRepo()
        recordSubmodule(laptop, "lib", temp.root.resolve("nowhere.git").path, git.ok(library, "rev-parse", "HEAD"))
        sync()
        files.write("notes.md", "one\ntwo\nthree, edited on the phone\n")

        assertEquals(Problem.SUBMODULE, (sync() as SyncResult.Failed).problem)

        laptopPull()
        assertEquals("one\ntwo\nthree, edited on the phone\n", laptop.read("notes.md"))
        assertEquals(git.ok(library, "rev-parse", "HEAD"), git.ok(laptop, "rev-parse", "HEAD:lib"))
    }

    @Test
    fun keepsAPushedSubmoduleEditWhileAnotherSubmoduleHasAConflict() {
        val library = addLibrary()
        val other = libraryRepo("other")
        recordSubmodule(laptop, "other", "../other.git", git.ok(other, "rev-parse", "HEAD"))
        sync()
        files.write("lib/lib.md", "library, edited on the phone\n")
        other.write("lib.md", "LAPTOP\n")
        other.commitAndPush("laptop edit")
        files.write("other/lib.md", "PHONE\n")

        assertEquals(SyncResult.Conflict(listOf("other/lib.md")), sync())
        assertEquals(SyncResult.Conflict(listOf("other/lib.md")), sync())

        assertEquals("library, edited on the phone\n", files.read("lib/lib.md"))
        git.ok(library, "pull", "-q")
        assertEquals("library, edited on the phone\n", library.read("lib.md"))
    }

    @Test
    fun recordsAPushedSubmoduleCommitAfterAKill() {
        val library = addLibrary()
        sync()
        files.write("lib/lib.md", "library, edited on the phone\n")
        val parentAdd = git.onFirst({ call -> "add" in call.args && !call.inSubmodule }) { throw Killed() }

        assertThrows(Killed::class.java) { sync(parentAdd) }
        sync()

        assertEquals("library, edited on the phone\n", files.read("lib/lib.md"))
        laptopPull()
        git.ok(library, "pull", "-q")
        assertEquals(git.ok(library, "rev-parse", "HEAD"), git.ok(laptop, "rev-parse", "HEAD:lib"))
    }

    @Test
    fun followsTheSubmoduleAfterAKillInsteadOfRecordingItBack() {
        val library = addLibrary()
        sync()
        library.write("lib.md", "library, edited on the laptop\n")
        library.commitAndPush("laptop library work")
        laptopRecords(git.ok(library, "rev-parse", "HEAD"))
        val submoduleFetch = git.onFirst({ call -> "fetch" in call.args && call.inSubmodule }) { throw Killed() }

        assertThrows(Killed::class.java) { sync(submoduleFetch) }
        files.write("notes.md", "one\ntwo\nthree, edited on the phone\n")
        sync()

        assertEquals("library, edited on the laptop\n", files.read("lib/lib.md"))
        assertEquals(git.ok(library, "rev-parse", "HEAD"), git.ok(remote, "rev-parse", "main:lib"))
    }

    @Test
    fun syncsNoSubmoduleWorkOntoABranchItsCommitIsNotOn() {
        val library = addLibrary()
        sync()
        git.ok(library, "checkout", "-q", "-b", "side")
        library.write("side.md", "on a side branch\n")
        library.commitAndPush("side work", branch = "side")
        laptopRecords(git.ok(library, "rev-parse", "HEAD"))
        sync()
        files.write("lib/phone.md", "from the phone\n")
        val libraryMain = git.ok(library, "rev-parse", "origin/main")
        // A pull too, so the report must outlast the pass after the folder moves
        laptop.write("todo.md", "from the laptop\n")
        laptop.commitAndPush("laptop todo")

        val result = sync() as SyncResult.Failed

        assertEquals(Problem.SUBMODULE, result.problem)
        assertEquals("from the laptop\n", files.read("todo.md"))
        git.ok(library, "fetch", "-q")
        assertEquals(libraryMain, git.ok(library, "rev-parse", "origin/main"))
        assertEquals("from the phone\n", files.read("lib/phone.md"))
    }

    @Test
    fun keepsTheFilesOfASubmoduleTurnedIntoAFolder() {
        val library = addLibrary()
        sync()
        laptopDropsLibrary()
        laptop.write("lib/lib.md", "library\n")
        laptop.write("lib/added.md", "added with the folder\n")
        laptop.commitAndPush("turn the library into a folder")
        val libraryHead = git.ok(library, "rev-parse", "HEAD")

        sync()
        sync()

        assertEquals("library\n", files.read("lib/lib.md"))
        assertEquals("added with the folder\n", files.read("lib/added.md"))
        assertFalse(files.resolve("lib/.git").exists())
        assertEquals("", phoneGit("status", "--porcelain"))
        assertEquals(git.ok(laptop, "rev-parse", "HEAD"), git.ok(remote, "rev-parse", "main"))
        assertEquals(libraryHead, git.ok(library.resolve("../lib.git"), "rev-parse", "main"))
    }

    @Test
    fun takesTheFolderOfASubmoduleTurnedIntoOneWithOtherFiles() {
        addLibrary()
        sync()
        laptopDropsLibrary()
        laptop.write("lib/lib.md", "library, changed as it became a folder\n")
        laptop.commitAndPush("turn the library into a folder")

        sync()

        assertEquals("library, changed as it became a folder\n", files.read("lib/lib.md"))
        assertFalse(files.resolve("lib/.git").exists())
        assertEquals("", phoneGit("status", "--porcelain"))
    }

    @Test
    fun neverPushesTheTakingOutOfASubmoduleKilledHalfway() {
        val library = addLibrary()
        sync()
        laptopDropsLibrary()
        laptop.commitAndPush("remove the library")
        val libraryHead = git.ok(library, "rev-parse", "HEAD")
        val takingOut = git.onFirst({ call -> call.updatesIndex && call.inSubmodule }) { throw Killed() }

        assertThrows(Killed::class.java) { sync(takingOut) }
        sync()
        sync()

        assertFalse(files.resolve("lib").exists())
        assertEquals(libraryHead, git.ok(library.resolve("../lib.git"), "rev-parse", "main"))
    }

    @Test
    fun keepsTheSubmoduleOnlyFilesOfOneTakenOut() {
        val library = addLibrary()
        library.write(".gitignore", "secret.txt\n")
        library.commitAndPush("ignore secrets")
        laptopRecords(git.ok(library, "rev-parse", "HEAD"))
        sync()
        files.write("lib/secret.txt", "secret\n")
        laptopDropsLibrary()
        laptop.commitAndPush("remove the library")

        assertEquals(Problem.SUBMODULE, (sync() as SyncResult.Failed).problem)

        assertEquals("secret\n", files.read("lib/secret.txt"))
        laptopPull()
        assertFalse(laptop.resolve("lib/secret.txt").exists())
    }

    @Test
    fun finishesSettingUpASubmoduleAfterAKill() {
        addLibrary()
        val firstFetch = git.onFirst({ call -> "fetch" in call.args && call.inSubmodule }) { throw Killed() }

        assertThrows(Killed::class.java) { sync(firstFetch) }
        sync()

        assertEquals("library\n", files.read("lib/lib.md"))
        assertEquals("", phoneGit("status", "--porcelain"))
    }

    @Test
    fun startsASubmoduleRenamedInPlaceAfresh() {
        val library = addLibrary()
        sync()
        files.write("lib/lib.md", "library, edited on the phone\n")
        renameLibrary(name = "library", path = "lib")

        sync()

        assertEquals("library, edited on the phone\n", files.read("lib/lib.md"))
        git.ok(library, "pull", "-q")
        assertEquals("library, edited on the phone\n", library.read("lib.md"))
        assertEquals(git.ok(library, "rev-parse", "HEAD"), git.ok(remote, "rev-parse", "main:lib"))
    }

    @Test
    fun neverPushesTheTakingOutOfASubmoduleRenamedInPlace() {
        val library = addLibrary()
        library.write(".gitignore", "secret.txt\n")
        library.commitAndPush("ignore secrets")
        laptopRecords(git.ok(library, "rev-parse", "HEAD"))
        sync()
        files.write("lib/secret.txt", "secret\n")
        val libraryHead = git.ok(library, "rev-parse", "HEAD")
        renameLibrary(name = "library", path = "lib")
        laptop.write("todo.md", "from the laptop\n")
        laptop.commitAndPush("laptop todo")

        repeat(2) { assertEquals(Problem.SUBMODULE, (sync() as SyncResult.Failed).problem) }

        assertEquals(libraryHead, git.ok(library.resolve("../lib.git"), "rev-parse", "main"))
        assertEquals("secret\n", files.read("lib/secret.txt"))
        assertEquals("from the laptop\n", files.read("todo.md"))
    }

    @Test
    fun neverPushesARecordedCommitThatOnlyATagHolds() {
        val library = libraryRepo()
        git.ok(library, "checkout", "-q", "--detach")
        library.write("lib.md", "release\n")
        git.ok(library, "commit", "-qam", "release")
        git.ok(library, "tag", "v1")
        git.ok(library, "push", "-q", "origin", "v1")
        recordSubmodule(laptop, "lib", "../lib.git", git.ok(library, "rev-parse", "v1"))
        val libraryMain = git.ok(library.resolve("../lib.git"), "rev-parse", "main")
        sync()
        assertEquals("release\n", files.read("lib/lib.md"))
        laptopDropsLibrary()
        laptop.commitAndPush("remove the library")

        sync()

        assertFalse(files.resolve("lib").exists())
        assertEquals(libraryMain, git.ok(library.resolve("../lib.git"), "rev-parse", "main"))
    }

    @Test
    fun followsASubmoduleWhoseNameEndsInOld() {
        val library = libraryRepo()
        recordSubmodule(laptop, "lib", "../lib.git", git.ok(library, "rev-parse", "HEAD"), name = "lib.old")
        sync()
        library.write("lib.md", "library, edited on the laptop\n")
        library.commitAndPush("laptop library work")
        laptopRecords(git.ok(library, "rev-parse", "HEAD"))

        sync()

        assertEquals("library, edited on the laptop\n", files.read("lib/lib.md"))
    }

    @Test
    fun movesASubmoduleTheLaptopMoved() {
        addLibrary()
        sync()
        renameLibrary(name = "lib", path = "vendor/lib")

        sync()
        sync()

        assertEquals("library\n", files.read("vendor/lib/lib.md"))
        assertFalse(files.resolve("lib").exists())
        assertEquals(listOf(".gitmodules", "notes.md", "vendor/lib"), git.ok(remote, "ls-tree", "-r", "--name-only", "main").lines())
    }

    @Test
    fun asksWhichCommitToKeepWhenThePhoneAndTheRemoteMovedASubmoduleApart() {
        val library = addLibrary()
        sync()
        library.write("lib.md", "library, edited on the laptop\n")
        git.ok(library, "commit", "-qam", "laptop library work, not pushed yet")
        val laptops = git.ok(library, "rev-parse", "HEAD")
        laptopRecords(laptops)
        // The phone cannot follow yet, and its user edits the submodule meanwhile
        assertEquals(Problem.SUBMODULE, (sync() as SyncResult.Failed).problem)
        files.write("lib/phone.md", "from the phone\n")
        assertEquals(Problem.SUBMODULE, (sync() as SyncResult.Failed).problem)
        assertEquals(laptops, git.ok(remote, "rev-parse", "main:lib"))
        git.ok(library, "push", "-q", "origin", "HEAD:side")
        val choice = asked(sync()).single()

        assertEquals(Choice("lib", local = choice.local, remote = laptops), choice)
        sync(choices = mapOf(choice to Keep.LOCAL))
        assertEquals(choice.local, git.ok(remote, "rev-parse", "main:lib"))
        assertEquals("from the phone\n", files.read("lib/phone.md"))
    }

    @Test
    fun syncsASubmoduleWhoseNameHasASpace() {
        val library = libraryRepo()
        recordSubmodule(laptop, "My Library", "../lib.git", git.ok(library, "rev-parse", "HEAD"))

        sync()
        files.write("My Library/lib.md", "library, edited on the phone\n")

        assertEquals(SyncResult.Synced(pulled = 0, pushed = 1), sync())
        assertEquals(SyncResult.UpToDate, sync())
    }

    @Test
    fun leavesSubmoduleFoldersToTheirRepos() {
        val commit = git.ok(laptop, "rev-parse", "HEAD")
        git.ok(laptop, "update-index", "--add", "--cacheinfo", "160000,$commit,library")
        git.ok(laptop, "commit", "-q", "-m", "add a submodule")
        git.ok(laptop, "push", "-q", "origin", "HEAD:main")

        assertEquals(SyncResult.Synced(pulled = 1, pushed = 0), sync())

        assertEquals(git.ok(remote, "rev-parse", "main"), phoneGit("rev-parse", "HEAD"))
        assertEquals("", phoneGit("status", "--porcelain"))
    }

    @Test
    fun neverWritesOverACaseTwin() {
        files.write("notes.md", "one\ntwo\nthree, edited on the phone\n")
        laptop.write("notes.md", "one, edited on the laptop\ntwo\nthree\n")
        git.ok(laptop, "add", "notes.md")
        git.ok(laptop, "update-index", "--add", "--cacheinfo", "100644,${blob("other case")},NOTES.md")
        git.ok(laptop, "commit", "-q", "-m", "edit notes.md, add NOTES.md")
        git.ok(laptop, "push", "-q", "origin", "HEAD:main")

        val result = sync()

        if (caseInsensitive) {
            assertEquals(SyncResult.Failed(Problem.FOLDER_BLOCKED, "NOTES.md"), result)
            assertEquals("one\ntwo\nthree, edited on the phone\n", files.read("notes.md"))
        } else {
            assertEquals(SyncResult.Synced(pulled = 1, pushed = 1), result)
            assertEquals("one, edited on the laptop\ntwo\nthree, edited on the phone\n", files.read("notes.md"))
        }
    }

    @Test
    fun aNameTheRemoteSpellsInAnotherCaseIsOneFile() {
        files.write("todo.md", "from the phone\n")
        git.ok(laptop, "update-index", "--add", "--cacheinfo", "100644,${blob("from the laptop\n")},TODO.md")
        git.ok(laptop, "commit", "-q", "-m", "add TODO.md")
        git.ok(laptop, "push", "-q", "origin", "HEAD:main")

        val result = sync()

        if (caseInsensitive) {
            assertEquals(SyncResult.Conflict(listOf("TODO.md")), result)
            assertEquals(listOf("TODO.md", "notes.md"), files.list()!!.sorted())
            files.write("todo.md", "from the laptop\n")
            assertEquals(SyncResult.UpToDate, sync())
        } else {
            assertEquals(SyncResult.Synced(pulled = 1, pushed = 1), result)
            assertEquals("from the phone\n", files.read("todo.md"))
        }
    }

    @Test
    fun aFileAndAFolderNamedInAnotherCaseConflict() {
        files.write("plan/week.md", "a folder on the phone")
        git.ok(laptop, "update-index", "--add", "--cacheinfo", "100644,${blob("a file on the laptop")},PLAN")
        git.ok(laptop, "commit", "-q", "-m", "add PLAN")
        git.ok(laptop, "push", "-q", "origin", "HEAD:main")

        val result = sync()

        if (caseInsensitive) {
            val asked = asked(result)
            assertEquals(listOf("PLAN", "plan"), asked.map { it.path })
            assertEquals("a folder on the phone", files.read("plan/week.md"))
            assertEquals(SyncResult.Synced(pulled = 1, pushed = 1), sync(choices = asked.associateWith { Keep.LOCAL }))
            assertEquals(listOf("notes.md", "plan"), files.list()!!.sorted())
        } else {
            assertEquals(SyncResult.Synced(pulled = 1, pushed = 1), result)
        }
    }

    @Test
    fun aRenameCutShortKeepsALaterEdit() {
        git.ok(laptop, "mv", "notes.md", "Notes.md")
        laptop.write("Notes.md", "one\ntwo\nthree\nfour\n")
        laptop.commitAndPush("rename and edit")
        assertThrows(Killed::class.java) { sync(git.dyingAtTheLastStep()) }
        files.write("Notes.md", "edited on the phone\n")

        sync()

        // Case-sensitive storage sees the phone's file and the remote's rename as added twice, so both are in it
        assertTrue(files.read("Notes.md"), "edited on the phone\n" in files.read("Notes.md"))
        assertTrue(phoneGit("log", "--all", "--format=%H", "-S", "edited on the phone").isNotEmpty())
    }

    @Test
    fun followsFoldersWhoseNamesDifferOnlyInCase() {
        laptop.write("Dir/a.md", "a")
        git.ok(laptop, "add", "Dir/a.md")
        git.ok(laptop, "update-index", "--add", "--cacheinfo", "100644,${blob("b")},dir/b.md")
        git.ok(laptop, "commit", "-q", "-m", "two spellings of one folder")
        git.ok(laptop, "push", "-q", "origin", "HEAD:main")
        assertEquals(SyncResult.Synced(pulled = 1, pushed = 0), sync())

        git.ok(laptop, "update-index", "--cacheinfo", "100644,${blob("b, edited")},dir/b.md")
        git.ok(laptop, "commit", "-q", "-m", "edit dir/b.md")
        git.ok(laptop, "push", "-q", "origin", "HEAD:main")

        assertEquals(SyncResult.Synced(pulled = 1, pushed = 0), sync())
        assertEquals("b, edited", files.read("dir/b.md"))
    }

    @Test
    fun clearsEmptyFoldersInTheWay() {
        laptop.write("plan/week.md", "a folder")
        laptop.commitAndPush("plan as a folder")
        sync()
        files.resolve("plan/empty/emptier").mkdirs()
        files.resolve("idea").mkdirs()
        git.ok(laptop, "rm", "-q", "-r", "plan")
        laptop.write("plan", "now a file")
        laptop.write("idea", "a file where the phone has an empty folder")
        laptop.commitAndPush("files where folders were")

        assertEquals(SyncResult.Synced(pulled = 1, pushed = 0), sync())

        assertEquals("now a file", files.read("plan"))
        assertEquals("a file where the phone has an empty folder", files.read("idea"))
    }

    @Test
    fun replacesAFolderWithAFileNamedInAnotherCase() {
        laptop.write("plan/week.md", "a folder")
        laptop.commitAndPush("plan as a folder")
        sync()
        git.ok(laptop, "rm", "-q", "-r", "plan")
        git.ok(laptop, "update-index", "--add", "--cacheinfo", "100644,${blob("now a file")},PLAN")
        git.ok(laptop, "commit", "-q", "-m", "PLAN as a file")
        git.ok(laptop, "push", "-q", "origin", "HEAD:main")

        assertEquals(SyncResult.Synced(pulled = 1, pushed = 0), sync())

        assertEquals("now a file", files.read("PLAN"))
        assertEquals("", phoneGit("status", "--porcelain"))
    }

    @Test
    fun neverClearsAFolderWithFilesInIt() {
        laptop.write("plan/week.md", "a folder")
        laptop.commitAndPush("plan as a folder")
        sync()
        files.write("plan/mine.md", "only on the phone")
        git.ok(laptop, "rm", "-q", "-r", "plan")
        laptop.write("plan", "now a file")
        laptop.commitAndPush("plan as a file")

        assertEquals(listOf("plan"), asked(sync()).map { it.path })

        assertEquals("only on the phone", files.read("plan/mine.md"))
    }

    @Test
    fun replacesAFileWithASubmoduleAndBack() {
        git.ok(laptop, "rm", "-q", "notes.md")
        git.ok(laptop, "update-index", "--add", "--cacheinfo", "160000,${git.ok(laptop, "rev-parse", "HEAD")},notes.md")
        git.ok(laptop, "commit", "-q", "-m", "notes.md becomes a submodule")
        git.ok(laptop, "push", "-q", "origin", "HEAD:main")

        assertEquals(SyncResult.Synced(pulled = 1, pushed = 0), sync())
        assertTrue(files.resolve("notes.md").isDirectory)
        assertEquals("", phoneGit("status", "--porcelain"))

        git.ok(laptop, "rm", "-q", "--cached", "notes.md")
        laptop.write("notes.md", "a file again")
        laptop.commitAndPush("notes.md becomes a file again")

        assertEquals(SyncResult.Synced(pulled = 1, pushed = 0), sync())
        assertEquals("a file again", files.read("notes.md"))
        assertEquals("", phoneGit("status", "--porcelain"))
    }

    @Test
    fun failsWhenThePushIsRefused() {
        remote.resolve("hooks/pre-receive").apply {
            parentFile.mkdirs()
            writeText("#!/bin/sh\necho no pushes today >&2\nexit 1\n")
            setExecutable(true)
        }
        files.write("phone.md", "from the phone")

        val result = sync()

        assertEquals(Problem.PUSH, (result as SyncResult.Failed).problem)
    }

    @Test
    fun failsWithoutAnUpstream() {
        phoneGit("switch", "-q", "-c", "local-only")

        assertEquals(SyncResult.Failed(Problem.NO_UPSTREAM), sync())
    }

    private fun asked(result: SyncResult) = (result as? SyncResult.Choose)?.choices ?: throw AssertionError("Not a choice: $result")

    private fun sync(
        git: Git = this.git,
        repo: Repo = phone,
        device: String = "Pixel",
        choices: Map<Choice, Keep> = emptyMap(),
        attended: Boolean = true,
        step: (Step) -> Unit = {},
        now: Long = 1000,
        cancellation: Cancellation = Cancellation(),
        message: CommitMessage = CommitTemplate.DEFAULT,
        transferred: (Transfer) -> Unit = {},
    ) = SafeSync(git, PHONE, device, now = { now }, message)
        .sync(repo, choices = choices, attended = attended, cancellation = cancellation, transferred = transferred, step = step)

    private fun transferOf(sync: ((Transfer) -> Unit) -> SyncResult): Transfer {
        val heard = mutableListOf<Transfer>()
        sync(heard::add)
        return heard.single()
    }

    /** Syncs local work onto new remote work, so the sync replaces the local commit and backs it up. */
    private fun syncReplacingLocalCommits(now: Long) {
        laptop.write("laptop.md", "laptop work")
        laptop.commitAndPush("laptop work")
        files.write("phone.md", "phone work")
        assertEquals(SyncResult.Synced(pulled = 1, pushed = 1), sync(now = now))
    }

    private fun addBackups(names: List<String>) = names.forEach { phoneGit("update-ref", "refs/safegit/backup/$it", "HEAD") }

    private fun backups() = phoneGit("for-each-ref", "--format=%(refname:lstrip=3)", "refs/safegit/backup/").lines().toSet()

    /** Both sides change the second line of notes.md; returns the remote's commit, which has the laptop's change. */
    private fun conflictInNotes(): String {
        laptop.write("notes.md", "one\nLAPTOP\nthree\n")
        laptop.commitAndPush("laptop edit")
        files.write("notes.md", "one\nPHONE\nthree\n")
        return git.ok(remote, "rev-parse", "main")
    }

    /** Both sides change photo.png, synced before: to 0 1 3 on the laptop, 0 1 4 on the phone. */
    private fun binaryConflict() {
        laptop.resolve("photo.png").writeBytes(byteArrayOf(0, 1, 2))
        laptop.commitAndPush("photo")
        sync()
        laptop.resolve("photo.png").writeBytes(byteArrayOf(0, 1, 3))
        laptop.commitAndPush("laptop photo")
        files.resolve("photo.png").writeBytes(byteArrayOf(0, 1, 4))
    }

    /** Syncs until done, answering what each sync asks, and only that, with [keep], as the app does. Gives the questions. */
    private fun answering(keep: Keep): Set<Choice> {
        val asked = mutableSetOf<Choice>()
        var result = sync()
        while (result is SyncResult.Choose) {
            assertTrue("asked again: $result", asked.addAll(result.choices))
            result = sync(choices = result.choices.associateWith { keep })
        }
        assertTrue("$result", result.done)
        return asked
    }

    /** The laptop adds a note at each of [paths], holding its own path, and the phone pulls them. */
    private fun laptopAddsNotes(paths: List<String>) {
        for (path in paths) laptop.write(path, "$path\n")
        laptop.commitAndPush("notes")
        sync()
    }

    private fun clone(name: String, from: File = remote) = temp.root.resolve(name).also {
        git.ok(temp.root, "clone", "-q", from.path, it.path)
    }

    private fun splitClone(name: String, from: File = remote) =
        git.splitClone(from, gitDir = temp.root.resolve("$name.git"), workTree = workTrees.root.resolve(name))

    private fun phoneGit(vararg args: String) = phoneGit(phone, *args)

    private fun phoneGit(repo: Repo, vararg args: String) = RepoGit(git, repo, LAPTOP).check(*args).stdout.trim()

    private fun laptopPull() = git.ok(laptop, "pull", "-q", "--rebase")

    /** A library repo with one file, cloned on the laptop. */
    private fun libraryRepo(name: String = "lib"): File {
        val bare = temp.newFolder("$name.git")
        git.ok(bare, "init", "-q", "--bare", "-b", "main")
        return clone("$name-laptop", bare).apply {
            write("lib.md", "library\n")
            commitAndPush("first library")
        }
    }

    /** The laptop adds the library at lib, and returns its clone of the library. */
    private fun addLibrary(): File {
        val library = libraryRepo()
        recordSubmodule(laptop, "lib", "../lib.git", git.ok(library, "rev-parse", "HEAD"))
        return library
    }

    /**
     * Commits and pushes [commit] as a submodule at [path] of [repo], by hand: `git submodule` needs a shell the device
     * lacks.
     */
    private fun recordSubmodule(repo: File, path: String, url: String, commit: String, name: String = path) {
        repo.resolve(".gitmodules").appendText("[submodule \"$name\"]\n\tpath = $path\n\turl = $url\n")
        // An empty folder where the submodule sits, so that git reads it as not checked out rather than deleted
        repo.resolve(path).mkdirs()
        git.ok(repo, "add", ".gitmodules")
        git.ok(repo, "update-index", "--add", "--cacheinfo", "160000,$commit,$path")
        git.ok(repo, "commit", "-q", "-m", "add $path")
        git.ok(repo, "push", "-q", "origin", "HEAD:main")
    }

    /** The laptop declares the library under [name] at [path], recording the same commit. */
    private fun renameLibrary(name: String, path: String) {
        val commit = git.ok(laptop, "rev-parse", "HEAD:lib")
        laptopDropsLibrary()
        recordSubmodule(laptop, path, "../lib.git", commit, name)
    }

    /** The laptop stages taking the library out, leaving its commit to the caller. */
    private fun laptopDropsLibrary() {
        git.ok(laptop, "rm", "-q", "--cached", "lib")
        git.ok(laptop, "rm", "-q", ".gitmodules")
    }

    private fun laptopRecords(libraryCommit: String) {
        git.ok(laptop, "update-index", "--cacheinfo", "160000,$libraryCommit,lib")
        git.ok(laptop, "commit", "-q", "-m", "move the library")
        git.ok(laptop, "push", "-q", "origin", "HEAD:main")
    }

    private fun File.commitAndPush(message: String, force: Boolean = false, branch: String = "main") {
        git.ok(this, "add", "--all")
        git.ok(this, "commit", "-q", "-m", message)
        git.ok(this, "push", "-q", *(if (force) arrayOf("--force") else emptyArray()), "origin", "HEAD:$branch")
    }

    private fun File.write(path: String, text: String) = resolve(path).apply { parentFile.mkdirs() }.writeText(text)

    private fun File.read(path: String) = resolve(path).readText()

    private val caseInsensitive get() = files.resolve("NOTES.MD").exists()

    /** Stores [text] as a blob on the laptop, for commits its own case-insensitive folder could not hold. */
    private fun blob(text: String): String {
        val file = temp.root.resolve("blob").apply { writeText(text) }
        return git.ok(laptop, "hash-object", "-w", file.path).also { file.delete() }
    }
}

private val DAY = 1.days.inWholeMilliseconds
