package com.sqftware.safegit.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.sqftware.safegit.R
import com.sqftware.safegit.repos.AutoSync
import com.sqftware.safegit.repos.SavedRepo
import com.sqftware.safegit.sync.Choice
import com.sqftware.safegit.sync.ChoicePreview
import com.sqftware.safegit.sync.CommitFacts
import com.sqftware.safegit.sync.CommitTemplate
import com.sqftware.safegit.sync.Keep
import com.sqftware.safegit.sync.FileChanges
import com.sqftware.safegit.sync.Problem
import com.sqftware.safegit.sync.Step
import com.sqftware.safegit.sync.SyncResult
import com.sqftware.safegit.work.AllRun
import com.sqftware.safegit.work.SyncState
import kotlinx.coroutines.withContext

/**
 * A connected repo as the list shows it; [canSignIn] when a new sign-in could help its remote, and none is under way.
 * [pending] is what its next sync would push, when known.
 */
data class RepoRow(val repo: SavedRepo, val state: SyncState?, val canSignIn: Boolean = false, val pending: FileChanges? = null)

/**
 * The connected repos, under [header], such as the account syncs run as; [onSignIn] replaces a sign-in a remote refused.
 * With more than one, they can all be synced at once; [all] is the last such sync. [preview] reads what each side of a
 * choice holds, off the main thread, or null when it cannot. [onResolve] opens a file a conflict marked. The card of
 * the repo [selected] stands out, for a screen of its open beside the list.
 */
@Composable
fun ReposScreen(
    rows: List<RepoRow>,
    onSync: (SavedRepo, Map<Choice, Keep>) -> Unit,
    onAdd: () -> Unit,
    onCancel: (SavedRepo) -> Unit = {},
    onSignIn: () -> Unit = {},
    onAuto: (SavedRepo, AutoSync) -> Unit = { _, _ -> },
    onMessage: (SavedRepo, String) -> Unit = { _, _ -> },
    device: String = "",
    onHistory: (SavedRepo) -> Unit = {},
    onFiles: (SavedRepo) -> Unit = {},
    onAbout: () -> Unit = {},
    all: AllRun? = null,
    onSyncAll: () -> Unit = {},
    onCancelAll: () -> Unit = {},
    onCloseAll: () -> Unit = {},
    preview: (SavedRepo, Choice) -> ChoicePreview? = { _, _ -> null },
    onResolve: (SavedRepo, String) -> Unit = { _, _ -> },
    selected: String? = null,
    header: @Composable () -> Unit = {},
) {
    Scaffold(
        floatingActionButton = { ExtendedFloatingActionButton(onClick = onAdd) { Text(stringResource(R.string.repos_add)) } },
    ) { padding ->
        LazyColumn(Modifier.fillMaxSize().padding(padding), contentPadding = PaddingValues(16.dp)) {
            item { header() }
            if (rows.size > 1) item { SyncAllCard(rows, all, onSyncAll, onCancelAll, onCloseAll) }
            if (rows.isEmpty()) {
                item { Text(stringResource(R.string.repos_empty), Modifier.padding(8.dp), style = MaterialTheme.typography.bodyLarge) }
            }
            items(rows, key = { it.repo.id }) { row ->
                RepoCard(
                    row,
                    onSync = { choices -> onSync(row.repo, choices) },
                    onCancel = { onCancel(row.repo) },
                    onSignIn,
                    onAuto = { onAuto(row.repo, it) },
                    onMessage = { onMessage(row.repo, it) },
                    device,
                    preview = { preview(row.repo, it) },
                    onHistory = { onHistory(row.repo) },
                    onFiles = { onFiles(row.repo) },
                    onResolve = { onResolve(row.repo, it) },
                    selected = row.repo.id == selected,
                )
            }
            item { TextButton(onClick = onAbout) { Text(stringResource(R.string.about_open)) } }
        }
    }
}

@Composable
private fun RepoCard(
    row: RepoRow,
    onSync: (Map<Choice, Keep>) -> Unit,
    onCancel: () -> Unit,
    onSignIn: () -> Unit,
    onAuto: (AutoSync) -> Unit,
    onMessage: (String) -> Unit,
    device: String,
    preview: (Choice) -> ChoicePreview?,
    onHistory: () -> Unit,
    onFiles: () -> Unit,
    onResolve: (String) -> Unit,
    selected: Boolean,
) {
    Card(
        Modifier.fillMaxWidth().padding(bottom = 12.dp).semantics { if (selected) this.selected = true },
        border = if (selected) BorderStroke(2.dp, MaterialTheme.colorScheme.primary) else null,
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row {
                Box(Modifier.weight(1f)) { RepoTitle(row.repo) }
                RepoMenu(row.repo.message, onMessage, device, onHistory, onFiles)
            }
            // Here rather than with the choices, so picks made outlast a sync that runs meanwhile, such as an automatic one
            val kept = remember(row.repo.id) { mutableStateMapOf<Choice, Keep>() }

            when (val state = row.state) {
                null -> Text(stringResource(R.string.state_never))
                SyncState.Waiting, is SyncState.Running -> {
                    Text(stringResource(if (state is SyncState.Running) runningText(state) else R.string.state_waiting))
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
                is SyncState.Finished -> Outcome(state.result, kept, onSync, row.canSignIn, onSignIn, preview, onResolve)
            }
            row.pending?.let { PendingFiles(it) }

            // A choice syncs with its own button
            val choosing = (row.state as? SyncState.Finished)?.result is SyncResult.Choose
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                val running = row.state as? SyncState.Running
                if (running != null) {
                    OutlinedButton(onClick = onCancel, enabled = !running.cancelling) { Text(stringResource(R.string.cancel)) }
                } else if (!choosing) {
                    Button(onClick = { onSync(emptyMap()) }, enabled = row.state != SyncState.Waiting) { Text(stringResource(R.string.sync)) }
                }
                AutoSyncPicker(row.repo.auto, onAuto)
            }
        }
    }
}

/** The repo's name with its branch as a tag, over its URL. */
@Composable
private fun RepoTitle(repo: SavedRepo) {
    Column {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(repo.name, style = MaterialTheme.typography.titleMedium)
            if (repo.branch.isNotEmpty()) {
                val description = stringResource(R.string.repo_branch, repo.branch)
                Surface(Modifier.semantics { contentDescription = description }, MaterialTheme.shapes.small, MaterialTheme.colorScheme.secondaryContainer) {
                    Text(repo.branch, Modifier.padding(horizontal = 6.dp, vertical = 2.dp), style = MaterialTheme.typography.labelMedium)
                }
            }
        }
        Text(repo.url, style = MaterialTheme.typography.bodySmall)
    }
}

/** A count of the files the next sync would push, which opens into the files themselves. */
@Composable
private fun PendingFiles(pending: FileChanges) {
    if (pending.isEmpty()) {
        Text(stringResource(R.string.pending_none), style = MaterialTheme.typography.bodyMedium)
        return
    }

    var open by rememberSaveable { mutableStateOf(false) }
    Text(
        stringResource(R.string.pending_count, fileCounts(pending)) + if (open) " ▴" else " ▾",
        Modifier.clickable { open = !open },
        color = MaterialTheme.colorScheme.primary,
        style = MaterialTheme.typography.bodyMedium,
    )
    if (open) FileList(pending)
}

private const val EXAMPLE_FILES = 3

/** Up to this many choices, picking each is no more work than picking for all. */
private const val FEW_CHOICES = 2

/** Beyond this many, the rest are only counted and picked for all at once. */
private const val MAX_CHOICES = 50

/**
 * What the repo offers beyond syncing, kept off the card: its history, its files' versions, and its seldom changed
 * settings, for now its commit message template, edited with an example of what it writes on [device].
 */
@Composable
private fun RepoMenu(message: String, onMessage: (String) -> Unit, device: String, onHistory: () -> Unit, onFiles: () -> Unit) {
    var open by remember { mutableStateOf(false) }
    var draft by rememberSaveable { mutableStateOf<String?>(null) }
    Box {
        IconButton(onClick = { open = true }) {
            Icon(painterResource(R.drawable.ic_more_vert), contentDescription = stringResource(R.string.repo_menu))
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            DropdownMenuItem(
                text = { Text(stringResource(R.string.history_open)) },
                onClick = {
                    open = false
                    onHistory()
                },
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.files_title)) },
                onClick = {
                    open = false
                    onFiles()
                },
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.commit_message)) },
                onClick = {
                    open = false
                    draft = message
                },
            )
        }
    }

    val editing = draft ?: return
    AlertDialog(
        onDismissRequest = { draft = null },
        title = { Text(stringResource(R.string.commit_message)) },
        text = {
            OutlinedTextField(
                editing,
                onValueChange = { draft = it },
                Modifier.fillMaxWidth(),
                label = { Text(stringResource(R.string.commit_message_label)) },
                singleLine = true,
                supportingText = {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        val example = CommitTemplate(editing).write(CommitFacts(device, System.currentTimeMillis()) { EXAMPLE_FILES })
                        Text(stringResource(R.string.commit_message_example, example))
                        Text(stringResource(R.string.commit_message_help))
                    }
                },
            )
        },
        confirmButton = {
            TextButton(onClick = {
                draft = null
                val saved = editing.trim().ifEmpty { CommitTemplate.DEFAULT_TEMPLATE }
                if (saved != message) onMessage(saved)
            }) { Text(stringResource(R.string.save)) }
        },
        dismissButton = { TextButton(onClick = { draft = null }) { Text(stringResource(R.string.cancel)) } },
    )
}

@Composable
private fun AutoSyncPicker(auto: AutoSync, onPick: (AutoSync) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        TextButton(onClick = { open = true }) { Text(stringResource(R.string.auto_sync, stringResource(autoText(auto)))) }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            for (option in AutoSync.entries) {
                DropdownMenuItem(
                    text = { Text(stringResource(autoText(option))) },
                    onClick = {
                        open = false
                        if (option != auto) onPick(option)
                    },
                )
            }
        }
    }
}

private fun autoText(auto: AutoSync) = when (auto) {
    AutoSync.OFF -> R.string.auto_off
    AutoSync.EVERY_15_MINUTES -> R.string.auto_15_minutes
    AutoSync.HOURLY -> R.string.auto_hourly
    AutoSync.EVERY_6_HOURS -> R.string.auto_6_hours
    AutoSync.DAILY -> R.string.auto_daily
    AutoSync.WEEKLY -> R.string.auto_weekly
}

@Composable
private fun Outcome(
    result: SyncResult,
    kept: MutableMap<Choice, Keep>,
    onSync: (Map<Choice, Keep>) -> Unit,
    canSignIn: Boolean,
    onSignIn: () -> Unit,
    preview: (Choice) -> ChoicePreview?,
    onResolve: (String) -> Unit,
) {
    when (result) {
        SyncResult.UpToDate -> Text(stringResource(R.string.state_up_to_date))
        is SyncResult.Synced -> Text(stringResource(R.string.state_synced))
        is SyncResult.Conflict -> Paths(stringResource(R.string.state_conflict), result.paths) { path ->
            TextButton(onClick = { onResolve(path) }) { Text(stringResource(R.string.resolve_open)) }
        }
        is SyncResult.ConflictAhead -> Paths(stringResource(R.string.state_conflict_ahead), result.paths)
        is SyncResult.Choose -> Choices(result.choices, result.lost, kept, onSync, preview)
        is SyncResult.Failed -> {
            Failure(result.problem, result.detail)
            if (result.problem == Problem.SIGN_IN && canSignIn) OutlinedButton(onClick = onSignIn) { Text(stringResource(R.string.sign_in_again)) }
        }
        SyncResult.Cancelled -> Text(stringResource(R.string.state_cancelled))
    }
}

@Composable
private fun Paths(explanation: String, paths: List<String>, action: @Composable (String) -> Unit = {}) {
    Text(explanation)
    PathList(paths, action = action)
}

/**
 * Asks for a [Keep] for each choice, showing what each side holds, and syncs with them once every one has one. For files
 * [lost], that is whether to bring each back.
 */
@Composable
private fun Choices(
    choices: List<Choice>,
    lost: Boolean,
    kept: MutableMap<Choice, Keep>,
    onSync: (Map<Choice, Keep>) -> Unit,
    preview: (Choice) -> ChoicePreview?,
) {
    Text(stringResource(if (lost) R.string.state_lost else R.string.state_choose))
    if (choices.size > FEW_CHOICES) {
        Text(stringResource(R.string.choice_all), style = MaterialTheme.typography.titleSmall)
        KeepChips(Keep.entries.singleOrNull { keep -> choices.all { kept[it] == keep } }, lost) { keep -> kept += choices.associateWith { keep } }
    }
    for (choice in choices.take(MAX_CHOICES)) {
        // Keyed, so another choice's preview never shows over this one's chips while this one's loads
        key(choice) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(choice.path, fontFamily = FontFamily.Monospace)
                val shown by produceState<ChoicePreview?>(null) { value = withContext(previewing) { preview(choice) } }
                val loaded = shown
                when {
                    loaded == null -> if (!lost) Text(sides(choice), style = MaterialTheme.typography.bodySmall)
                    lost -> ChoicePreviewView(loaded, stringResource(R.string.lost_now), stringResource(R.string.lost_before))
                    else -> ChoicePreviewView(loaded)
                }
                KeepChips(kept[choice], lost) { kept[choice] = it }
            }
        }
    }
    val more = choices.size - MAX_CHOICES
    if (more > 0) Text(pluralStringResource(R.plurals.pending_more, more, more), style = MaterialTheme.typography.bodySmall)
    // Picks for choices an earlier sync asked are left out, as each counts only against what it was made for
    Button(onClick = { onSync(kept.filterKeys { it in choices }) }, enabled = choices.all { it in kept }) { Text(stringResource(R.string.sync_with_choices)) }
}

@Composable
private fun KeepChips(kept: Keep?, lost: Boolean, onPick: (Keep) -> Unit) {
    val local = stringResource(if (lost) R.string.lost_leave else R.string.keep_local)
    val remote = stringResource(if (lost) R.string.lost_bring_back else R.string.keep_remote)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        FilterChip(kept == Keep.LOCAL, onClick = { onPick(Keep.LOCAL) }, label = { Text(local) })
        FilterChip(kept == Keep.REMOTE, onClick = { onPick(Keep.REMOTE) }, label = { Text(remote) })
    }
}

@Composable
private fun sides(choice: Choice) = when {
    choice.local != null && choice.remote != null -> stringResource(R.string.choice_both)
    else -> stringResource(R.string.choice_sides, side(choice.local), side(choice.remote))
}

@Composable
private fun side(objectId: String?) = stringResource(if (objectId == null) R.string.side_none else R.string.side_file)

private fun runningText(state: SyncState.Running) = if (state.cancelling) R.string.state_cancelling else when (state.step) {
    null -> R.string.state_running
    Step.COMMIT -> R.string.step_commit
    Step.FETCH -> R.string.step_fetch
    Step.MERGE -> R.string.step_merge
    Step.UPDATE_FOLDER -> R.string.step_update_folder
    Step.PUSH -> R.string.step_push
}
