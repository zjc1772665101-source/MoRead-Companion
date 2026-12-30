package com.mozhi.reader.feature.reader

import androidx.compose.ui.geometry.Offset
import com.mozhi.reader.core.datastore.AnnotationOpenTrigger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 分发正文划线与段间夹批的点击手势：
 * - 未命中批注的区域 0ms 立即回落到翻页/菜单/链接/查词，不增加任何延迟。
 * - [AnnotationOpenTrigger.SINGLE_TAP] 命中即打开批注。
 * - [AnnotationOpenTrigger.DOUBLE_TAP] 命中批注时开一个短双击窗口；窗口内再点同一批注即打开，
 *   超时未双击则自动回落执行该位置原本的翻页或菜单动作。
 */
internal class AnnotationTapDispatcher(
    private val scope: CoroutineScope,
    private val doubleTapTimeoutMs: Long = DEFAULT_DOUBLE_TAP_TIMEOUT_MS,
    private val doubleTapSlopPx: Float
) {
    private data class Pending(
        val ids: List<Long>,
        val position: Offset,
        var job: Job?
    )

    private var pending: Pending? = null

    fun onPointerDown(position: Offset) {
        val active = pending ?: return
        active.job?.cancel()
        active.job = null
        if ((position - active.position).getDistance() > doubleTapSlopPx) {
            pending = null
        }
    }

    fun cancel() {
        pending?.job?.cancel()
        pending = null
    }

    fun dispatch(
        trigger: AnnotationOpenTrigger,
        position: Offset,
        annotationIds: List<Long>,
        bypassDoubleTap: Boolean = false,
        onOpenAnnotation: (List<Long>) -> Unit,
        onFallback: () -> Unit
    ) {
        if (annotationIds.isEmpty()) {
            cancel()
            onFallback()
            return
        }
        if (trigger == AnnotationOpenTrigger.SINGLE_TAP) {
            cancel()
            onOpenAnnotation(annotationIds)
            return
        }
        if (bypassDoubleTap) {
            cancel()
            onFallback()
            return
        }
        val active = pending
        if (
            active != null &&
            active.ids.any { it in annotationIds } &&
            (position - active.position).getDistance() <= doubleTapSlopPx
        ) {
            cancel()
            onOpenAnnotation(annotationIds)
            return
        }
        cancel()
        val job = scope.launch {
            delay(doubleTapTimeoutMs)
            pending = null
            onFallback()
        }
        pending = Pending(annotationIds, position, job)
    }

    companion object {
        const val DEFAULT_DOUBLE_TAP_TIMEOUT_MS = 220L
        const val DEFAULT_DOUBLE_TAP_SLOP_DP = 48f
    }
}
