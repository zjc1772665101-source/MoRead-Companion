package com.mozhi.reader.feature.reader

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.mozhi.reader.R
import com.mozhi.reader.core.datastore.ReaderAnnotationBudget
import com.mozhi.reader.ui.components.MoReadNumberRow
import kotlinx.coroutines.delay

@Composable
internal fun ReaderAnnotationBudgetHint(budget: ReaderAnnotationBudget, palette: ReaderPalette,
    modifier: Modifier, onRaise: (ReaderAnnotationBudget, Int) -> Unit, onDismiss: () -> Unit) {
    var open by rememberSaveable(budget.key) { mutableStateOf(false) }
    val latestDismiss by rememberUpdatedState(onDismiss)
    val label = stringResource(if (budget.decisions) R.string.budget_decisions else R.string.budget_notes)
    val title = stringResource(R.string.budget_counts, label, budget.used, budget.cap)
    val manager = androidx.compose.ui.platform.LocalAccessibilityManager.current
    val timeout = manager?.calculateRecommendedTimeoutMillis(10_000L, containsText = true, containsControls = true) ?: 10_000L
    LaunchedEffect(open, budget.key) {
        if (!open) { delay(timeout); latestDismiss() }
    }
    Surface(modifier.widthIn(max = 400.dp), color = palette.glassStrong, contentColor = palette.onBackground,
        shape = MaterialTheme.shapes.large) {
        Row(Modifier.padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(title, style = MaterialTheme.typography.labelMedium, modifier = Modifier.weight(1f))
            TextButton(onClick = { open = true }) { Text(stringResource(R.string.budget_raise), color = palette.accent) }
        }
    }
    if (open) {
        val max = budget.maximum - maxOf(budget.cap, budget.used)
        var extra by rememberSaveable(budget.key) { mutableIntStateOf(budget.suggested) }
        AlertDialog(onDismissRequest = onDismiss, title = { Text(title) }, text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                MoReadNumberRow(stringResource(R.string.budget_extra), extra, 1..max, { it?.let { n -> extra = n } })
                Text(stringResource(R.string.budget_scope, maxOf(budget.cap, budget.used) + extra))
            }
        }, confirmButton = {
            TextButton(enabled = extra in 1..max, onClick = { onRaise(budget, extra); onDismiss() }) {
                Text(stringResource(R.string.budget_confirm, extra))
            }
        }, dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(android.R.string.cancel)) } })
    }
}
