package com.mozhi.reader.feature.reader

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import com.mozhi.reader.R
import com.mozhi.reader.ai.companion.ProactiveAnnotationBatchResult
import com.mozhi.reader.core.database.entity.AnnotationEntity
import com.mozhi.reader.core.database.entity.PersonaEntity
import com.mozhi.reader.core.datastore.AnnotationDisplay
import com.mozhi.reader.core.retrieval.AnnotationVisibility
import com.mozhi.reader.core.retrieval.ReadingScope
import com.mozhi.reader.ui.components.PersonaAvatarImage
import kotlin.math.abs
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
    val target = rememberUpdatedState(
        AnnotationVisibility.firstVisible(
            annotations, result.annotationIds, readingScope, spoilerProtection = true
        )
    )
    val anchorVisible = anchoredAnnotationId == null || (
        target.value?.id == anchoredAnnotationId && StoryDwellGate.noticeAnchorVisible(
            annotations.firstOrNull { it.id == anchoredAnnotationId },
            visibleChapter,
            visibleStart,
            visibleEnd
        )
    )
    val timeout = if (anchoredAnnotationId != null) 8500L else 5000L
    val accessibleTimeout = androidx.compose.ui.platform.LocalAccessibilityManager.current
        ?.calculateRecommendedTimeoutMillis(timeout, containsText = true, containsControls = true) ?: timeout
    LaunchedEffect(result, anchorVisible, anchoredAnnotationId) {
        if (anchorVisible) delay(accessibleTimeout)
        dismiss.value()
    }
    if (!anchorVisible) return

    var dragX by remember(result, anchoredAnnotationId) { mutableFloatStateOf(0f) }
    var dragY by remember(result, anchoredAnnotationId) { mutableFloatStateOf(0f) }
    val density = LocalDensity.current
    val horizontalThreshold = with(density) { 40.dp.toPx() }
    val verticalThreshold = with(density) { 32.dp.toPx() }
    val alpha by animateFloatAsState(
        targetValue = (1f - maxOf(
            abs(dragX) / (horizontalThreshold * 2.2f),
            (-dragY).coerceAtLeast(0f) / (verticalThreshold * 2.2f)
        )).coerceIn(0.35f, 1f),
        label = "noticeAlpha"
    )
    val swipeModifier = Modifier
        .graphicsLayer {
            translationX = dragX
            translationY = dragY
            this.alpha = alpha
        }
        .pointerInput(result, anchoredAnnotationId) {
            detectDragGestures(
                onDragStart = { dragX = 0f; dragY = 0f },
                onDrag = { change, amount ->
                    val nextX = dragX + amount.x
                    val nextY = (dragY + amount.y).coerceAtMost(0f)
                    if (abs(amount.x) > 0f || amount.y < 0f) {
                        dragX = nextX
                        dragY = nextY
                        change.consume()
                    }
                },
                onDragEnd = {
                    if (abs(dragX) >= horizontalThreshold || dragY <= -verticalThreshold) {
                        dismiss.value()
                    } else {
                        dragX = 0f
                        dragY = 0f
                    }
                },
                onDragCancel = { dragX = 0f; dragY = 0f }
            )
        }

    if (anchoredAnnotationId != null) {
        val note = target.value ?: return
        Surface(
            shape = MaterialTheme.shapes.large,
            color = palette.glassStrong,
            contentColor = palette.onBackground,
            border = BorderStroke(1.dp, palette.glassBorder),
            modifier = modifier.widthIn(max = 420.dp).then(swipeModifier)
        ) {
            Row(Modifier.heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                Row(
                    Modifier
                        .weight(1f)
                        .clickable(onClickLabel = stringResource(R.string.reader_note_peek)) {
                            view.value(note)
                            dismiss.value()
                        }
                        .padding(10.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    PersonaAvatarImage(result.personaName, result.avatarPath, Modifier.size(24.dp))
                    Text(
                        note.note.trim(),
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                TextButton(onClick = { dismiss.value() }) {
                    Text(stringResource(R.string.reader_note_close), color = palette.muted)
                }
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
        modifier = modifier.widthIn(max = 440.dp).focusable(false).then(swipeModifier)
    ) {
        Row(
            Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(9.dp)
        ) {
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
internal fun ReaderNotePeek(
    notes: List<AnnotationEntity>,
    personas: List<PersonaEntity>,
    palette: ReaderPalette,
    modifier: Modifier,
    display: AnnotationDisplay,
    explicit: Boolean = false,
    dockedBottom: Boolean = false,
    onDiscuss: () -> Unit,
    onDismiss: () -> Unit
) {
    var mode by remember(display, explicit) { mutableStateOf(if (explicit) AnnotationDisplay.EXPANDED else display) }
    val dismissState = rememberUpdatedState(onDismiss)
    androidx.activity.compose.BackHandler(enabled = explicit, onBack = onDismiss)
    if (notes.isEmpty()) return

    var dragX by remember(notes, dockedBottom) { mutableFloatStateOf(0f) }
    var dragY by remember(notes, dockedBottom) { mutableFloatStateOf(0f) }
    val density = LocalDensity.current
    val horizontalThreshold = with(density) { 48.dp.toPx() }
    val verticalThreshold = with(density) { 36.dp.toPx() }
    val swipeDirection = if (dockedBottom) 1f else -1f

    fun finishVerticalOrReset() {
        if (abs(dragX) >= horizontalThreshold || dragY * swipeDirection >= verticalThreshold) {
            dismissState.value()
        } else {
            dragX = 0f
            dragY = 0f
        }
    }

    val verticalScrollState = rememberScrollState()
    val nestedConnection = remember(dockedBottom, horizontalThreshold, verticalThreshold) {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (dragY != 0f && source == NestedScrollSource.UserInput) {
                    val sameDirection = available.y * swipeDirection > 0f
                    if (!sameDirection) {
                        val next = dragY + available.y
                        dragY = if (next * swipeDirection <= 0f) 0f else next
                        return Offset(0f, available.y)
                    }
                }
                return Offset.Zero
            }

            override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
                if (source == NestedScrollSource.UserInput && available.y * swipeDirection > 0f) {
                    dragY += available.y
                    return Offset(0f, available.y)
                }
                return Offset.Zero
            }

            override suspend fun onPreFling(available: Velocity): Velocity {
                if (dragY != 0f) {
                    val shouldDismiss = dragY * swipeDirection >= verticalThreshold
                    if (shouldDismiss) {
                        dismissState.value()
                    } else {
                        dragY = 0f
                    }
                    return available
                }
                return Velocity.Zero
            }

            override suspend fun onPostFling(consumed: Velocity, available: Velocity): Velocity {
                if (dragY != 0f) finishVerticalOrReset()
                return Velocity.Zero
            }
        }
    }

    val alpha by animateFloatAsState(
        targetValue = (1f - maxOf(
            abs(dragX) / (horizontalThreshold * 2.2f),
            (dragY * swipeDirection).coerceAtLeast(0f) / (verticalThreshold * 2.2f)
        )).coerceIn(0.32f, 1f),
        label = "peekAlpha"
    )
    val cardSwipeModifier = Modifier
        .widthIn(max = 420.dp)
        .graphicsLayer {
            translationX = dragX
            translationY = dragY
            this.alpha = alpha
        }
        .nestedScroll(nestedConnection)
        .pointerInput(notes, dockedBottom) {
            detectHorizontalDragGestures(
                onDragStart = { dragX = 0f },
                onHorizontalDrag = { change, delta ->
                    dragX += delta
                    change.consume()
                },
                onDragEnd = { finishVerticalOrReset() },
                onDragCancel = { dragX = 0f }
            )
        }

    val dragHandle: @Composable () -> Unit = {
        Box(
            Modifier
                .fillMaxWidth()
                .pointerInput(notes, dockedBottom) {
                    detectDragGestures(
                        onDrag = { change, amount ->
                            dragX += amount.x
                            val nextY = dragY + amount.y
                            dragY = if (nextY * swipeDirection > 0f) nextY else 0f
                            change.consume()
                        },
                        onDragEnd = { finishVerticalOrReset() },
                        onDragCancel = { dragX = 0f; dragY = 0f }
                    )
                }
                .padding(vertical = 8.dp),
            contentAlignment = Alignment.Center
        ) {
            Box(
                Modifier
                    .width(34.dp)
                    .height(3.dp)
                    .background(palette.muted.copy(alpha = 0.42f), RoundedCornerShape(50))
            )
        }
    }

    val smart = mode == AnnotationDisplay.SMART
    val firstNote = notes.first().note
    val truncate = smart && (firstNote.length > 90 || firstNote.count { it == '\n' } >= 3)
    val needsExpand = smart && (notes.size > 1 || truncate)
    Surface(
        modifier = modifier.then(cardSwipeModifier),
        color = palette.glassStrong,
        contentColor = palette.onBackground,
        border = BorderStroke(1.dp, palette.glassBorder),
        shape = MaterialTheme.shapes.large
    ) {
        Column(
            Modifier
                .heightIn(max = (androidx.compose.ui.platform.LocalConfiguration.current.screenHeightDp * 0.34f).dp)
                .padding(horizontal = 14.dp)
        ) {
            if (dockedBottom) dragHandle()
            Column(
                Modifier
                    .weight(1f, fill = false)
                    .verticalScroll(verticalScrollState)
                    .padding(top = if (dockedBottom) 0.dp else 10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                val displayed = if (smart) notes.take(1) else notes
                displayed.forEach { note ->
                    personas.firstOrNull { it.id == note.personaId }?.let { persona ->
                        Text(persona.name, style = MaterialTheme.typography.labelMedium, color = palette.accent)
                    }
                    Text(
                        note.note,
                        style = MaterialTheme.typography.bodyMedium,
                        maxLines = if (truncate) 3 else Int.MAX_VALUE,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                TextButton(onClick = onDismiss) {
                    Text(stringResource(R.string.reader_note_close), color = palette.muted)
                }
                if (needsExpand) TextButton(onClick = { mode = AnnotationDisplay.EXPANDED }) {
                    Text(stringResource(R.string.annotation_upgrade_expand), color = palette.accent)
                } else TextButton(onClick = onDiscuss) {
                    Text(stringResource(R.string.reader_note_discuss), color = palette.accent)
                }
            }
            if (!dockedBottom) dragHandle()
        }
    }
}
