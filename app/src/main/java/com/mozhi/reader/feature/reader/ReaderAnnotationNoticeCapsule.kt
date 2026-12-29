package com.mozhi.reader.feature.reader

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.res.stringResource
import com.mozhi.reader.R
import com.mozhi.reader.core.database.entity.PersonaEntity
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import com.mozhi.reader.ai.companion.ProactiveAnnotationBatchResult
import com.mozhi.reader.core.database.entity.AnnotationEntity
import com.mozhi.reader.core.retrieval.AnnotationVisibility
import com.mozhi.reader.core.retrieval.ReadingScope
import com.mozhi.reader.ui.components.PersonaAvatarImage
import kotlinx.coroutines.delay

/** Place in the reader's top-center Box; caller gates foreground lifecycle + noticeActive. */
@Composable
fun ReaderAnnotationNoticeCapsule(
    result: ProactiveAnnotationBatchResult,
    message: String,
    annotations: List<AnnotationEntity>,
    readingScope: ReadingScope,
    palette: ReaderPalette,
    onView: (AnnotationEntity) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    anchoredAnnotationId: Long? = null,
    visibleChapter: Int = -1,
    visibleStart: Int = 0,
    visibleEnd: Int = 0
) {
    val dismiss = rememberUpdatedState(onDismiss)
    val view = rememberUpdatedState(onView)
    val target = rememberUpdatedState(AnnotationVisibility.firstVisible(annotations, result.annotationIds, readingScope,
        spoilerProtection = true))
    val anchorVisible = anchoredAnnotationId == null || (target.value?.id == anchoredAnnotationId && StoryDwellGate.noticeAnchorVisible(
        annotations.firstOrNull { it.id == anchoredAnnotationId }, visibleChapter, visibleStart, visibleEnd
    ))
    val timeout = if (anchoredAnnotationId != null) 8500L else 5000L
    val accessibleTimeout = androidx.compose.ui.platform.LocalAccessibilityManager.current
        ?.calculateRecommendedTimeoutMillis(timeout, containsText = true, containsControls = true) ?: timeout
    LaunchedEffect(result, anchorVisible, anchoredAnnotationId) {
        if (anchorVisible) delay(accessibleTimeout)
        dismiss.value()
    }
    if (!anchorVisible) return
    if (anchoredAnnotationId != null) {
        val note = target.value ?: return
        Surface(shape = MaterialTheme.shapes.large, color = palette.glassStrong, contentColor = palette.onBackground,
            border = BorderStroke(1.dp, palette.glassBorder), modifier = modifier.widthIn(max = 420.dp)) {
            Row(Modifier.heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                Row(Modifier.weight(1f).clickable(onClickLabel = stringResource(R.string.reader_note_peek)) {
                    view.value(note); dismiss.value()
                }.padding(10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    PersonaAvatarImage(result.personaName, result.avatarPath, Modifier.size(24.dp))
                    Text(note.note.trim(), style = MaterialTheme.typography.bodySmall, maxLines = 2,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                }
                TextButton(onClick = { dismiss.value() }) { Text(stringResource(R.string.reader_note_close), color = palette.muted) }
            }
        }
        return
    }
    Surface(
        shape = RoundedCornerShape(50),
        color = palette.glassStrong,
        contentColor = palette.onBackground,
        border = BorderStroke(1.dp, palette.glassBorder),
        shadowElevation = 0.dp,
        modifier = modifier.widthIn(max = 440.dp).focusable(false).pointerInput(result) {
            var distance = 0f
            detectHorizontalDragGestures(
                onDragStart = { distance = 0f },
                onHorizontalDrag = { change, delta -> distance += delta; change.consume() },
                onDragEnd = { if (kotlin.math.abs(distance) >= 40.dp.toPx()) dismiss.value() }
            )
        }
    ) {
        Row(Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
            PersonaAvatarImage(result.personaName, result.avatarPath, Modifier.size(32.dp))
            Text(message, style = MaterialTheme.typography.labelMedium, modifier = Modifier.weight(1f, fill = false))
            if (target.value != null) {
                TextButton(onClick = { target.value?.let { view.value(it) }; dismiss.value() }) {
                    Text("查看", color = palette.accent)
                }
            }
        }
    }
}

@Composable
internal fun ReaderNotePeek(notes: List<AnnotationEntity>, personas: List<PersonaEntity>, palette: ReaderPalette,
    modifier: Modifier, onDiscuss: () -> Unit, onDismiss: () -> Unit) {
    androidx.activity.compose.BackHandler(onBack = onDismiss)
    Surface(modifier.widthIn(max = 420.dp), color = palette.glassStrong, contentColor = palette.onBackground,
        border = BorderStroke(1.dp, palette.glassBorder), shape = MaterialTheme.shapes.large) {
        Column(Modifier.heightIn(max = (androidx.compose.ui.platform.LocalConfiguration.current.screenHeightDp * .38f).dp)
            .padding(horizontal = 14.dp)) {
            Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(top = 12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)) {
                notes.forEach { note ->
                    personas.firstOrNull { it.id == note.personaId }?.let { persona ->
                        Text(persona.name, style = MaterialTheme.typography.labelMedium, color = palette.accent)
                    }
                    Text(note.note, style = MaterialTheme.typography.bodyMedium)
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                TextButton(onClick = onDismiss) { Text(stringResource(R.string.reader_note_close), color = palette.muted) }
                TextButton(onClick = onDiscuss) { Text(stringResource(R.string.reader_note_discuss), color = palette.accent) }
            }
        }
    }
}
