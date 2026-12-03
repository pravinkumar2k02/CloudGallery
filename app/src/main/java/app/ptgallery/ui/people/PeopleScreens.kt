package app.ptgallery.ui.people

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items as listItems
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Face
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PersonAdd
import androidx.compose.material.icons.filled.PersonRemove
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.ptgallery.common.model.MediaKind
import app.ptgallery.data.db.LocalMediaEntity
import app.ptgallery.faces.FaceView
import app.ptgallery.faces.PersonSummary
import app.ptgallery.ui.common.ConfirmDialog
import app.ptgallery.ui.common.EmptyState
import app.ptgallery.ui.common.ErrorText
import app.ptgallery.ui.common.FormColumn
import app.ptgallery.ui.common.Formats
import app.ptgallery.ui.common.MessageEffect
import app.ptgallery.ui.common.ScreenScaffold
import app.ptgallery.ui.common.SectionTitle
import app.ptgallery.ui.common.SkeletonGrid
import app.ptgallery.ui.common.SwitchRow
import app.ptgallery.ui.common.rememberBatteryAccess
import coil.compose.AsyncImage
import coil.request.ImageRequest
import coil.size.Size
import coil.transform.Transformation

/** Crops a face out of the original at display time; no face image is ever stored. */
class FaceCropTransformation(
    private val left: Float,
    private val top: Float,
    private val right: Float,
    private val bottom: Float,
) : Transformation {
    override val cacheKey: String = "face:$left:$top:$right:$bottom"

    override suspend fun transform(input: android.graphics.Bitmap, size: Size): android.graphics.Bitmap {
        val width = (right - left) * input.width
        val height = (bottom - top) * input.height
        val side = (maxOf(width, height) * MARGIN).toInt().coerceIn(1, minOf(input.width, input.height))
        val x = ((left + right) / 2 * input.width - side / 2).toInt().coerceIn(0, input.width - side)
        val y = ((top + bottom) / 2 * input.height - side / 2).toInt().coerceIn(0, input.height - side)
        return android.graphics.Bitmap.createBitmap(input, x, y, side, side)
    }

    private companion object {
        const val MARGIN = 1.35f
    }
}

@Composable
fun FaceImage(face: FaceView, media: LocalMediaEntity?, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    Box(modifier.background(MaterialTheme.colorScheme.surfaceVariant), contentAlignment = Alignment.Center) {
        // Faces only come from still photos; anything else is never shown here.
        if (media == null || media.kind != MediaKind.PHOTO) {
            Icon(Icons.Default.Face, contentDescription = null)
        } else {
            val request = remember(media.uri, face.face.faceId) {
                val box = face.face
                ImageRequest.Builder(context)
                    .data(media.uri)
                    .size(CROP_SOURCE_PX)
                    .allowHardware(false)
                    .transformations(FaceCropTransformation(box.left, box.top, box.right, box.bottom))
                    .build()
            }
            AsyncImage(request, contentDescription = null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        }
    }
}

private const val CROP_SOURCE_PX = 900

private val LongSetSaver = listSaver<Set<Long>, Long>(save = { it.toList() }, restore = { it.toSet() })

@Composable
fun FaceDisclosureDialog(onAccept: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Before you turn on face grouping") },
        text = {
            // Scrolls, so the whole disclosure can be read on short screens before accepting.
            Text(
                "• Faces are found and compared only on this device. Face images and face data are never sent to " +
                    "Telegram or any online service in readable form.\n\n" +
                    "• It makes mistakes: it can group different people together or miss someone.\n\n" +
                    "• Face data is sensitive. If other people are in your photos, consider whether grouping them is " +
                    "appropriate and lawful where you live.\n\n" +
                    "• You control names and corrections, and can delete all face data or rebuild it at any time.",
                Modifier.verticalScroll(rememberScrollState()),
            )
        },
        confirmButton = { TextButton(onClick = onAccept) { Text("Turn on") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Not now") } },
    )
}

/** Says why analysis is or isn't moving, and lets the user start it. */
@Composable
private fun AnalysisNote(state: PeopleUiState, onAnalyseNow: () -> Unit) {
    val analysis = state.analysis
    val paused = analysis.pausedBy
    val text = when {
        analysis.running -> "Analysing now\u2026"
        analysis.engineFailed -> "Face analysis couldn't run just now. Tap Analyse now to try again."
        paused != null -> ErrorText.waiting(paused) + "."
        state.chargingOnly -> "Starts by itself while the phone is charging."
        state.idleOnly && state.whileClosed -> "Starts by itself while the phone is idle."
        !state.whileClosed -> "Runs only while the app is open."
        else -> null
    }
    if (text != null) {
        Text(
            text, style = MaterialTheme.typography.bodySmall,
            color = if (analysis.engineFailed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
        )
    }
    if (!analysis.running) TextButton(onClick = onAnalyseNow) { Text("Analyse now") }
}

@Composable
fun PeopleScreen(
    viewModel: PeopleViewModel,
    state: PeopleUiState,
    onOpenPerson: (Long) -> Unit,
    onFaceOptions: () -> Unit,
) {
    val snackbar = remember { SnackbarHostState() }
    MessageEffect(state.message, snackbar, viewModel::messageShown)
    var disclosure by rememberSaveable { mutableStateOf(false) }
    var showHidden by rememberSaveable { mutableStateOf(false) }
    var selection by rememberSaveable(stateSaver = LongSetSaver) { mutableStateOf(emptySet<Long>()) }
    var merging by rememberSaveable { mutableStateOf(false) }
    var deleting by rememberSaveable { mutableStateOf(false) }
    val visible = state.people.filter { showHidden || !it.hidden }
    val chosen = state.people.filter { it.personId in selection }

    ScreenScaffold(
        if (selection.isEmpty()) "People" else "${selection.size} selected",
        onBack = if (selection.isEmpty()) null else ({ selection = emptySet() }),
        snackbar = snackbar,
        actions = {
            if (selection.isEmpty()) {
                IconButton(onClick = onFaceOptions, Modifier.testTag("face-options")) {
                    Icon(Icons.Default.Tune, "Face grouping options")
                }
            } else {
                TextButton(
                    onClick = {
                        if (chosen.size == 1) {
                            merging = true
                        } else {
                            // The largest named group is kept as the merge target.
                            val target = chosen.sortedWith(
                                compareByDescending<PersonSummary> { !it.name.isNullOrBlank() }.thenByDescending { it.faces.size },
                            ).first()
                            viewModel.merge(target.personId, chosen.map { it.personId } - target.personId)
                            selection = emptySet()
                        }
                    },
                    Modifier.testTag("merge-selected"),
                    enabled = chosen.size > 1 || state.people.size > 1,
                ) { Text(if (chosen.size == 1) "Merge into\u2026" else "Merge") }
                IconButton(onClick = { deleting = true }, Modifier.testTag("delete-selected")) {
                    Icon(Icons.Default.Delete, "Delete selected groups")
                }
            }
        },
        showSettings = selection.isEmpty(),
    ) { padding ->
        when {
            state.loading -> SkeletonGrid(Modifier.padding(padding))
            !state.enabled && state.people.isEmpty() -> Box(Modifier.padding(padding)) {
                EmptyState(
                    Icons.Default.Face, "Group photos by face",
                    "Optional, and processed entirely on this device.",
                    actionLabel = "Turn on face grouping",
                    onAction = { if (state.disclosureAccepted) viewModel.setEnabled(true) else disclosure = true },
                )
            }

            else -> LazyVerticalGrid(
                GridCells.Adaptive(112.dp), Modifier.fillMaxSize().padding(padding),
                contentPadding = PaddingValues(12.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                item(span = { GridItemSpan(maxLineSpan) }) {
                    Column {
                        if (state.enabled && state.indexed < state.total) {
                            Text("Analysed ${state.indexed} of ${state.total} photos on this device.")
                            LinearProgressIndicator(
                                progress = { if (state.total == 0) 0f else state.indexed / state.total.toFloat() },
                                modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                            )
                            AnalysisNote(state, viewModel::analyseNow)
                        }
                        Text(
                            "Matching isn't perfectly accurate. Open a group to correct it; long-press groups to " +
                                "merge or delete them.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (state.people.any { it.hidden }) {
                            FilterChip(showHidden, { showHidden = !showHidden }, { Text("Show hidden") })
                        }
                    }
                }
                if (visible.isEmpty()) {
                    item(span = { GridItemSpan(maxLineSpan) }) {
                        Text(
                            "No groups yet. A group appears once the same face is found at least twice.",
                            Modifier.padding(24.dp), textAlign = TextAlign.Center,
                        )
                    }
                }
                items(visible, key = { it.personId }) { person ->
                    PersonTile(
                        person, state.media[person.cover.face.mediaKey], person.personId in selection,
                        onClick = {
                            if (selection.isEmpty()) {
                                onOpenPerson(person.personId)
                            } else {
                                selection = if (person.personId in selection) selection - person.personId else selection + person.personId
                            }
                        },
                        onLongClick = { selection = selection + person.personId },
                    )
                }
            }
        }
    }
    if (disclosure) {
        FaceDisclosureDialog(
            onAccept = { disclosure = false; viewModel.acceptDisclosureAndEnable() },
            onDismiss = { disclosure = false },
        )
    }
    val only = chosen.singleOrNull()
    if (merging && only != null) {
        MergeFlow(
            only, state.people.filter { it.personId != only.personId }, state.media,
            onMerge = { target ->
                merging = false
                viewModel.merge(target, listOf(only.personId))
                selection = emptySet()
            },
            onDismiss = { merging = false },
        )
    }
    if (deleting && chosen.isNotEmpty()) {
        DeleteGroupsDialog(
            chosen.size,
            onConfirm = {
                deleting = false
                viewModel.delete(chosen.map { it.personId })
                selection = emptySet()
            },
            onDismiss = { deleting = false },
        )
    }
}

@Composable
private fun PersonTile(
    person: PersonSummary,
    media: LocalMediaEntity?,
    isSelected: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
) {
    val name = person.name ?: "Unnamed"
    Column(
        Modifier.combinedClickable(onClick = onClick, onLongClick = onLongClick, onLongClickLabel = "Select to merge or delete")
            .semantics(mergeDescendants = true) {
                contentDescription = "$name, ${Formats.counted(person.mediaKeys.size, "photo")}" +
                    if (person.hidden) ", hidden" else ""
                selected = isSelected
            },
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box {
            FaceImage(
                person.cover, media,
                Modifier.size(104.dp).clip(CircleShape)
                    .border(if (isSelected) 4.dp else 0.dp, if (isSelected) MaterialTheme.colorScheme.primary else Color.Transparent, CircleShape),
            )
            if (isSelected) {
                Icon(Icons.Default.CheckCircle, null, Modifier.align(Alignment.BottomEnd), tint = MaterialTheme.colorScheme.primary)
            }
        }
        Text(name, Modifier.padding(top = 6.dp), maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(Formats.counted(person.mediaKeys.size, "photo"), style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
fun PersonScreen(
    viewModel: PeopleViewModel,
    state: PeopleUiState,
    personId: Long,
    onOpenMedia: (String) -> Unit,
    onBack: () -> Unit,
) {
    val snackbar = remember { SnackbarHostState() }
    MessageEffect(state.message, snackbar, viewModel::messageShown)
    val person = state.people.firstOrNull { it.personId == personId }
    var selection by rememberSaveable(stateSaver = LongSetSaver) { mutableStateOf(emptySet<Long>()) }
    var menu by remember { mutableStateOf(false) }
    var renaming by rememberSaveable { mutableStateOf(false) }
    var deleting by rememberSaveable { mutableStateOf(false) }
    var reassigning by rememberSaveable { mutableStateOf(false) }
    var merging by rememberSaveable { mutableStateOf(false) }
    // Set once the group is being merged, deleted or emptied, which leaves nothing to show here.
    var emptied by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(emptied, person == null) { if (emptied && person == null && !state.loading) onBack() }

    ScreenScaffold(
        if (selection.isEmpty()) person?.name ?: "Unnamed person" else "${Formats.counted(selection.size, "face")} selected",
        onBack = if (selection.isEmpty()) onBack else ({ selection = emptySet() }),
        snackbar = snackbar,
        actions = {
            IconButton(onClick = { menu = true }) { Icon(Icons.Default.MoreVert, "Group actions") }
            DropdownMenu(menu, onDismissRequest = { menu = false }) {
                DropdownMenuItem(text = { Text("Rename") }, onClick = { menu = false; renaming = true })
                DropdownMenuItem(
                    text = { Text(if (person?.hidden == true) "Show group" else "Hide group") },
                    onClick = { menu = false; person?.let { viewModel.setHidden(it.personId, !it.hidden) } },
                )
            }
        },
        showSettings = selection.isEmpty(),
    ) { padding ->
        if (person == null) {
            Box(Modifier.padding(padding)) {
                if (state.loading) {
                    SkeletonGrid()
                } else {
                    EmptyState(Icons.Default.Face, "Group not found", "It may have been merged or deleted.", actionLabel = "Back", onAction = onBack)
                }
            }
            return@ScreenScaffold
        }
        Column(Modifier.fillMaxSize().padding(padding)) {
            if (selection.isNotEmpty()) {
                FlowRow(Modifier.fillMaxWidth().padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = { viewModel.split(personId, selection); selection = emptySet() },
                        enabled = selection.size < person.faces.size,
                    ) { Text("Move to new person") }
                    OutlinedButton(onClick = { reassigning = true }, Modifier.testTag("not-this-person")) {
                        Text("Not this person")
                    }
                }
            } else {
                // For the whole group, so that its faces needn't be selected one by one.
                FlowRow(Modifier.fillMaxWidth().padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = { merging = true },
                        Modifier.testTag("merge-group"),
                        enabled = state.people.size > 1,
                    ) { Text("Merge into\u2026") }
                    OutlinedButton(onClick = { deleting = true }, Modifier.testTag("delete-group")) { Text("Delete group") }
                }
                Text(
                    "Long-press faces that don't belong, then say who they are.",
                    Modifier.padding(horizontal = 12.dp),
                )
            }
            LazyVerticalGrid(
                GridCells.Adaptive(104.dp), Modifier.fillMaxSize(), contentPadding = PaddingValues(8.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                items(person.faces, key = { it.face.faceId }) { face ->
                    val id = face.face.faceId
                    val chosen = id in selection
                    Box(
                        Modifier.aspectRatio(1f).clip(RoundedCornerShape(12.dp))
                            .combinedClickable(
                                onClick = {
                                    if (selection.isEmpty()) onOpenMedia(face.face.mediaKey)
                                    else selection = if (chosen) selection - id else selection + id
                                },
                                onLongClick = { selection = selection + id },
                                onLongClickLabel = "Select face",
                            )
                            .semantics { contentDescription = "Face in an item"; selected = chosen },
                    ) {
                        FaceImage(face, state.media[face.face.mediaKey], Modifier.fillMaxSize())
                        if (chosen) {
                            Icon(
                                Icons.Default.CheckCircle, null, Modifier.align(Alignment.TopStart).padding(4.dp),
                                tint = MaterialTheme.colorScheme.primary,
                            )
                        }
                    }
                }
            }
        }
    }
    if (reassigning && person != null && selection.isNotEmpty()) {
        val all = selection.size >= person.faces.size
        fun done() {
            reassigning = false
            emptied = all
            selection = emptySet()
        }
        ReassignDialog(
            count = selection.size,
            others = state.people.filter { it.personId != personId },
            media = state.media,
            canStartNew = !all,
            onPerson = { target -> viewModel.move(personId, target, selection); done() },
            onNewPerson = { viewModel.split(personId, selection); done() },
            onRemove = { viewModel.removeFaces(personId, selection); done() },
            onDismiss = { reassigning = false },
        )
    }
    if (renaming) {
        var name by rememberSaveable { mutableStateOf(person?.name.orEmpty()) }
        AlertDialog(
            onDismissRequest = { renaming = false },
            title = { Text("Name this person") },
            text = { OutlinedTextField(name, { name = it.take(80) }, label = { Text("Name") }, singleLine = true) },
            confirmButton = { TextButton(onClick = { viewModel.rename(personId, name); renaming = false }) { Text("Save") } },
            dismissButton = { TextButton(onClick = { renaming = false }) { Text("Cancel") } },
        )
    }
    if (merging && person != null) {
        MergeFlow(
            person, state.people.filter { it.personId != personId }, state.media,
            onMerge = { target ->
                merging = false
                // Leaving waits until the change is made; going at once could cut it short.
                emptied = true
                viewModel.merge(target, listOf(personId))
            },
            onDismiss = { merging = false },
        )
    }
    if (deleting) {
        DeleteGroupsDialog(
            1,
            onConfirm = { deleting = false; emptied = true; viewModel.delete(personId) },
            onDismiss = { deleting = false },
        )
    }
}

@Composable
private fun DeleteGroupsDialog(count: Int, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    ConfirmDialog(
        if (count == 1) "Delete this group?" else "Delete $count groups?",
        (if (count == 1) "The name and face data for this group are" else "The names and face data for these groups are") +
            " deleted. Your photos and videos are not. These faces won't be grouped again unless you rebuild the " +
            "face index.",
        if (count == 1) "Delete" else "Delete groups",
        onConfirm = onConfirm,
        onDismiss = onDismiss,
    )
}

/** Chooses the group that [source] becomes part of, and asks once more, as it can't be undone in one step. */
@Composable
private fun MergeFlow(
    source: PersonSummary,
    others: List<PersonSummary>,
    media: Map<String, LocalMediaEntity>,
    onMerge: (Long) -> Unit,
    onDismiss: () -> Unit,
) {
    var targetId by rememberSaveable { mutableStateOf<Long?>(null) }
    val target = others.firstOrNull { it.personId == targetId }
    if (target == null) {
        AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text("Merge into which person?") },
            text = {
                LazyColumn(Modifier.fillMaxWidth()) {
                    listItems(others, key = { it.personId }) { other ->
                        PersonRow(other, media, "merge-into-${other.personId}") { targetId = other.personId }
                    }
                }
            },
            confirmButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
        )
    } else {
        AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text("Merge with ${target.name ?: "this person"}?") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        FaceImage(source.cover, media[source.cover.face.mediaKey], Modifier.size(64.dp).clip(CircleShape))
                        Icon(Icons.AutoMirrored.Filled.ArrowForward, "into")
                        FaceImage(target.cover, media[target.cover.face.mediaKey], Modifier.size(64.dp).clip(CircleShape))
                    }
                    val kept = target.name ?: source.name
                    Text(
                        "Every face in ${source.name ?: "this group"} moves to ${target.name ?: "the chosen group"}, " +
                            "and only one group remains" + if (kept != null) ", named $kept." else ".",
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { onMerge(target.personId) }, Modifier.testTag("confirm-merge")) { Text("Merge") }
            },
            dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
        )
    }
}

/** A group to choose in a dialog: its face, name and size. */
@Composable
private fun PersonRow(person: PersonSummary, media: Map<String, LocalMediaEntity>, tag: String, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 6.dp).testTag(tag),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        FaceImage(person.cover, media[person.cover.face.mediaKey], Modifier.size(52.dp).clip(CircleShape))
        Column {
            Text(person.name ?: "Unnamed", maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                Formats.counted(person.mediaKeys.size, "photo") + if (person.hidden) ", hidden" else "",
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

/** Asks who the selected faces really are, once the user has said who they aren't. */
@Composable
fun ReassignDialog(
    count: Int,
    others: List<PersonSummary>,
    media: Map<String, LocalMediaEntity>,
    canStartNew: Boolean,
    onPerson: (Long) -> Unit,
    onNewPerson: () -> Unit,
    onRemove: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (count == 1) "Who is this?" else "Who are these $count faces?") },
        text = {
            // One scrolling list, so every choice can be reached on a short screen.
            LazyColumn(Modifier.fillMaxWidth().testTag("reassign-list")) {
                if (canStartNew) {
                    item { ChoiceRow("Someone new", "Starts a new group", Icons.Default.PersonAdd, onNewPerson) }
                }
                item {
                    ChoiceRow(
                        "Not sure", "Only removes ${if (count == 1) "it" else "them"} from this group",
                        Icons.Default.PersonRemove, onRemove,
                    )
                }
                if (others.isNotEmpty()) item { SectionTitle("Or choose the person") }
                listItems(others, key = { it.personId }) { other ->
                    PersonRow(other, media, "reassign-to-${other.personId}") { onPerson(other.personId) }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun ChoiceRow(title: String, note: String, icon: ImageVector, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(Modifier.size(52.dp), contentAlignment = Alignment.Center) { Icon(icon, contentDescription = null) }
        Column {
            Text(title)
            Text(note, style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
fun FaceSettingsScreen(viewModel: PeopleViewModel, state: PeopleUiState, onBack: () -> Unit) {
    val snackbar = remember { SnackbarHostState() }
    MessageEffect(state.message, snackbar, viewModel::messageShown)
    var disclosure by rememberSaveable { mutableStateOf(false) }
    var confirmRebuild by rememberSaveable { mutableStateOf(false) }
    var confirmDelete by rememberSaveable { mutableStateOf(false) }
    ScreenScaffold("Face grouping", onBack, snackbar) { padding ->
        FormColumn(padding) {
            SwitchRow(
                "Group by face", state.enabled,
                { on -> if (on && !state.disclosureAccepted) disclosure = true else viewModel.setEnabled(on) },
                description = "Photos only, processed on this device. Videos are never analysed.",
            )
            val background = rememberBatteryAccess()
            SwitchRow(
                "Group faces while the app is closed", state.whileClosed,
                { on ->
                    viewModel.setWhileClosed(on)
                    if (on && state.enabled && !background.allowed) background.request()
                },
                Modifier.testTag("faces-while-closed"),
                description = if (state.whileClosed) {
                    "New photos are grouped with the app closed or the screen off, and again after the phone " +
                        "restarts. A long run shows a notification. Nothing can run while the phone is switched off"
                } else {
                    "Faces are grouped only while the app is open"
                },
            )
            if (state.enabled && state.whileClosed) {
                if (!background.allowed) {
                    Text(
                        "Android may delay or stop this to save battery.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error,
                    )
                    OutlinedButton(onClick = background.request, Modifier.testTag("faces-allow-background")) {
                        Text("Allow background activity")
                    }
                }
                Text(
                    "Some phones also stop apps you swipe away. If grouping still waits for you to open the app, " +
                        "turn on Autostart or unrestricted battery use in its settings.",
                    style = MaterialTheme.typography.bodySmall,
                )
                TextButton(onClick = background.openAppSettings) { Text("Open app settings") }
            }
            SwitchRow(
                "Analyse only while charging", state.chargingOnly,
                { viewModel.setConstraints(it, state.idleOnly) },
            )
            SwitchRow(
                "Analyse only when the device is idle", state.idleOnly,
                { viewModel.setConstraints(state.chargingOnly, it) },
                enabled = state.whileClosed,
            )
            SwitchRow(
                "Include people names in the encrypted backup index", state.includeInCatalog,
                viewModel::setIncludeInCatalog,
                description = "Lets you browse by person after restoring. Face images and measurements are never uploaded.",
            )
            SectionTitle("Face data")
            Text("${state.faceCount} faces in ${state.people.size} groups are stored in the encrypted database.")
            OutlinedButton(onClick = viewModel::regroup, Modifier.fillMaxWidth(), enabled = state.faceCount > 0) {
                Text("Regroup (keep names and corrections)")
            }
            OutlinedButton(onClick = { confirmRebuild = true }, Modifier.fillMaxWidth(), enabled = state.enabled) {
                Text("Rebuild face index from scratch…")
            }
            OutlinedButton(onClick = { confirmDelete = true }, Modifier.fillMaxWidth()) { Text("Delete all face data…") }
            Text(
                "Grouping uses ML Kit to locate faces and a bundled MobileFaceNet model to compare them. It can " +
                    "produce false matches and miss matches.",
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
    if (disclosure) {
        FaceDisclosureDialog(
            onAccept = { disclosure = false; viewModel.acceptDisclosureAndEnable() },
            onDismiss = { disclosure = false },
        )
    }
    if (confirmRebuild) {
        ConfirmDialog(
            "Rebuild from scratch?",
            "All names, merges, splits and removals are erased, then every photo is analysed again.",
            "Rebuild",
            onConfirm = { confirmRebuild = false; viewModel.rebuildIndex() },
            onDismiss = { confirmRebuild = false },
        )
    }
    if (confirmDelete) {
        ConfirmDialog(
            "Delete all face data?",
            "Face grouping is turned off and all face data, names and corrections are deleted from this device. " +
                "Photos and videos are not affected.",
            "Delete face data",
            onConfirm = { confirmDelete = false; viewModel.deleteAllFaceData() },
            onDismiss = { confirmDelete = false },
        )
    }
}
