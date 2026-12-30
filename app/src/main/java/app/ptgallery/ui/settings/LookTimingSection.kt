package app.ptgallery.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import app.ptgallery.data.settings.LookTiming
import app.ptgallery.data.settings.TimingInput
import app.ptgallery.data.settings.TimingProblem
import app.ptgallery.data.settings.TimingRange

fun timingProblemText(problem: TimingProblem, range: TimingRange): String = when (problem) {
    TimingProblem.EMPTY -> "Enter a number."
    TimingProblem.NOT_A_NUMBER -> "Enter a number, for example 30 or 1.5."
    TimingProblem.TOO_SMALL -> "The shortest time is ${LookTiming.describe(range.minSeconds)}."
    TimingProblem.TOO_LARGE -> "The longest time is ${LookTiming.describe(range.maxSeconds)}."
}

/**
 * One waiting time the user can set: quick choices, or any number in a unit of their choice.
 * Only values inside [range] can be saved. [tag] prefixes the test tags.
 */
@Composable
fun TimingEditor(
    title: String,
    explanation: String,
    range: TimingRange,
    savedSeconds: Long,
    tag: String,
    onApply: (Long) -> Unit,
) {
    val saved = LookTiming.clamp(savedSeconds, range)
    val (initialText, initialUnit) = LookTiming.entryFor(saved, range)
    // Start over whenever the saved value changes, for example after tapping a quick choice.
    var text by rememberSaveable(saved) { mutableStateOf(initialText) }
    var unit by rememberSaveable(saved) { mutableStateOf(initialUnit) }
    val parsed = LookTiming.parse(text, unit, range)
    val problem = (parsed as? TimingInput.Invalid)?.let { timingProblemText(it.problem, range) }
    val seconds = (parsed as? TimingInput.Valid)?.seconds
    val canApply = seconds != null && seconds != saved

    Text(title, style = MaterialTheme.typography.titleSmall)
    Text(
        "Now: every ${LookTiming.describe(saved)}",
        Modifier.testTag("$tag-current").semantics { liveRegion = LiveRegionMode.Polite },
    )
    Text(explanation, style = MaterialTheme.typography.bodySmall)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        range.presets.forEach { preset ->
            FilterChip(
                selected = saved == preset,
                onClick = { onApply(preset) },
                label = { Text(LookTiming.describe(preset)) },
                modifier = Modifier.testTag("$tag-preset-$preset"),
            )
        }
    }
    OutlinedTextField(
        value = text,
        onValueChange = { text = it },
        label = { Text("Your own time (${unit.plural})") },
        singleLine = true,
        isError = problem != null,
        supportingText = problem?.let { { Text(it, Modifier.testTag("$tag-problem")) } },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal, imeAction = ImeAction.Done),
        keyboardActions = KeyboardActions(onDone = { if (canApply) onApply(seconds!!) }),
        modifier = Modifier.fillMaxWidth().testTag("$tag-input").semantics { if (problem != null) error(problem) },
    )
    SingleChoiceSegmentedButtonRow(Modifier.semantics { contentDescription = "Time unit" }) {
        range.units.forEachIndexed { index, option ->
            SegmentedButton(
                selected = unit == option,
                onClick = { unit = option },
                shape = SegmentedButtonDefaults.itemShape(index, range.units.size),
                modifier = Modifier.testTag("$tag-unit-${option.name}"),
            ) { Text(option.plural.replaceFirstChar { it.uppercase() }) }
        }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(onClick = { seconds?.let(onApply) }, enabled = canApply, modifier = Modifier.testTag("$tag-apply")) {
            Text("Apply")
        }
        TextButton(
            onClick = { onApply(range.defaultSeconds) },
            enabled = saved != range.defaultSeconds,
            modifier = Modifier.testTag("$tag-default"),
        ) { Text("Back to ${LookTiming.describe(range.defaultSeconds)}") }
    }
}
