package app.ptgallery.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import app.ptgallery.common.backup.BackupSizeLimit
import app.ptgallery.common.backup.SizeLimitInput
import app.ptgallery.common.backup.SizeLimitProblem
import app.ptgallery.common.backup.SizeUnit
import app.ptgallery.ui.common.SectionTitle
import app.ptgallery.ui.common.SwitchRow

private const val DEFAULT_ENTRY = "100"

fun sizeLimitProblemText(problem: SizeLimitProblem): String = when (problem) {
    SizeLimitProblem.EMPTY -> "Enter a size."
    SizeLimitProblem.NOT_A_NUMBER -> "Enter a number, for example 250 or 1.5."
    SizeLimitProblem.NOT_POSITIVE -> "The limit must be more than zero."
    SizeLimitProblem.TOO_LARGE ->
        "The largest limit is ${BackupSizeLimit.describe(BackupSizeLimit.MAX_BYTES)}. Turn the limit off to back up any size."
}

fun sizeLimitSummary(limitBytes: Long): String = if (limitBytes == BackupSizeLimit.NO_LIMIT) {
    "Current limit: none. Files of any size are backed up."
} else {
    "Current limit: ${BackupSizeLimit.describe(limitBytes)}. Larger photos and videos are skipped."
}

/** The largest file that may be backed up. Only valid values can be saved. */
@Composable
fun SizeLimitSection(
    limitBytes: Long,
    skippedCount: Int,
    onApply: (Long) -> Unit,
    onReevaluate: () -> Unit,
    fitsAgainCount: Int = 0,
) {
    val saved = if (limitBytes == BackupSizeLimit.NO_LIMIT) null else BackupSizeLimit.editableValue(limitBytes)
    // Reset whenever the saved limit changes, for example after choosing a preset.
    var enabled by rememberSaveable(limitBytes) { mutableStateOf(saved != null) }
    var text by rememberSaveable(limitBytes) { mutableStateOf(saved?.first ?: DEFAULT_ENTRY) }
    var unit by rememberSaveable(limitBytes) { mutableStateOf(saved?.second ?: SizeUnit.MB) }

    SectionTitle("Backup file-size limit")
    SwitchRow(
        "Limit the size of backed-up files", enabled,
        { on ->
            enabled = on
            if (!on && limitBytes != BackupSizeLimit.NO_LIMIT) onApply(BackupSizeLimit.NO_LIMIT)
        },
        Modifier.testTag("size-limit-switch"),
        description = "Only files equal to or smaller than this limit will be backed up.",
    )
    Text(
        sizeLimitSummary(limitBytes),
        Modifier.testTag("size-limit-current").semantics { liveRegion = LiveRegionMode.Polite },
    )
    if (enabled) {
        val parsed = BackupSizeLimit.parse(text, unit)
        val problem = (parsed as? SizeLimitInput.Invalid)?.let { sizeLimitProblemText(it.problem) }
        val bytes = (parsed as? SizeLimitInput.Valid)?.bytes
        val canApply = bytes != null && bytes != limitBytes
        OutlinedTextField(
            value = text,
            onValueChange = { text = it },
            label = { Text("Maximum file size (${unit.name})") },
            singleLine = true,
            isError = problem != null,
            supportingText = problem?.let { { Text(it, Modifier.testTag("size-limit-problem")) } },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { if (canApply) onApply(bytes!!) }),
            modifier = Modifier.fillMaxWidth().testTag("size-limit-input")
                .semantics { if (problem != null) error(problem) },
        )
        SingleChoiceSegmentedButtonRow(Modifier.semantics { contentDescription = "Size unit" }) {
            SizeUnit.entries.forEachIndexed { index, option ->
                SegmentedButton(
                    selected = unit == option,
                    onClick = { unit = option },
                    shape = SegmentedButtonDefaults.itemShape(index, SizeUnit.entries.size),
                    modifier = Modifier.testTag("size-unit-${option.name}"),
                ) { Text(option.name) }
            }
        }
        Button(
            onClick = { bytes?.let(onApply) },
            enabled = canApply,
            modifier = Modifier.testTag("size-limit-apply"),
        ) { Text("Apply limit") }
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        BackupSizeLimit.PRESETS.forEach { preset ->
            FilterChip(
                selected = limitBytes == preset,
                onClick = { onApply(preset) },
                label = { Text(BackupSizeLimit.describe(preset)) },
                modifier = Modifier.testTag("size-preset-$preset"),
            )
        }
        FilterChip(
            selected = limitBytes == BackupSizeLimit.NO_LIMIT,
            onClick = {
                enabled = false
                if (limitBytes != BackupSizeLimit.NO_LIMIT) onApply(BackupSizeLimit.NO_LIMIT)
            },
            label = { Text("No limit") },
            modifier = Modifier.testTag("size-preset-none"),
        )
    }
    if (skippedCount > 0) {
        Text(
            if (skippedCount == 1) "1 file is skipped. See the backup queue." else "$skippedCount files are skipped. See the backup queue.",
            style = MaterialTheme.typography.bodySmall,
        )
    }
    if (fitsAgainCount > 0) {
        Text(
            if (fitsAgainCount == 1) {
                "1 skipped file now fits the limit. Re-evaluate to queue it."
            } else {
                "$fitsAgainCount skipped files now fit the limit. Re-evaluate to queue them."
            },
            style = MaterialTheme.typography.bodySmall,
        )
    }
    OutlinedButton(onClick = onReevaluate, modifier = Modifier.fillMaxWidth().testTag("size-reevaluate")) {
        Text("Re-evaluate skipped files")
    }
}
