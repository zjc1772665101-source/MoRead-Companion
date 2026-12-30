package com.mozhi.reader.ai.companion

import com.mozhi.reader.core.datastore.todayCap

import com.mozhi.reader.ai.persona.PersonaRepository
import com.mozhi.reader.core.database.MoReadDatabase
import com.mozhi.reader.core.database.entity.ProactiveAnnotationJobEntity
import com.mozhi.reader.core.datastore.CompanionAutonomySettings
import com.mozhi.reader.core.datastore.ProactiveAnnotationLimits
import com.mozhi.reader.core.datastore.ProactiveAnnotationQuota
import com.mozhi.reader.core.datastore.ProactiveAnnotationTiming
import com.mozhi.reader.core.datastore.ReaderSettingsRepository
import com.mozhi.reader.core.di.ApplicationScope
import com.mozhi.reader.core.library.LibraryRepository
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json

/** No annotation text/quote/chapter title is included in completion events. */
data class ProactiveAnnotationBatchResult(
    val bookId: Long,
    val chapterIndex: Int,
    val personaName: String,
    val avatarPath: String?,
    val createdCount: Int,
    val annotationIds: List<Long>,
    val personaId: Long? = null,
    val personaPersonality: String = "",
    val personaSpeakingStyle: String = "",
    /**
     * 今日额度已用完，这一章不会再生成。没有这条，用户只能看到「连着好几章都不段评」，
     * 而预生成（提前 N 章）会把额度提前花在还没读到的章节上，更难自己想明白。
     */
    val dailyBudgetExhausted: Boolean = false
)

internal fun annotationChapterRange(chapterIndex: Int, ahead: Int, lastIndex: Int): IntRange =
    chapterIndex.coerceAtLeast(0)..minOf(chapterIndex + ahead.coerceIn(0, 5), lastIndex)

// The sole worker cannot race another attempt. A PENDING row is an interrupted process's
// checkpoint, so waiting ten minutes only leaves a freshly reopened chapter without notes.
internal fun ProactiveAnnotationJobEntity.canAttempt(hasRemainingCandidates: Boolean = false): Boolean =
    attempts < 2 && (status != "DONE" || hasRemainingCandidates)

internal const val PROACTIVE_ANNOTATION_RETRY_DELAY_MS = 2_000L

/**
 * 开了预生成时，正在读的这一章每轮先写几格再让给后面的章节。一格一让的话，提前两章就只剩
 * 三分之一的速度留给眼前这章，读者翻得比生成快，后半章常常一条都等不到。
 */
internal const val PROACTIVE_VISIBLE_CHAPTER_SLOTS_PER_PASS = 3

internal fun annotationBudgetShare(remaining: Int, personas: Int): Int =
    if (remaining == Int.MAX_VALUE) Int.MAX_VALUE
    else ((remaining.coerceAtLeast(0).toLong() + personas.coerceAtLeast(1) - 1) / personas.coerceAtLeast(1)).toInt()

/** Only policy that changes generation for this book belongs in the cancellation identity. */
internal data class ProactiveBookPolicy(
    val enabled: Boolean,
    val personaIds: List<Long>,
    val limits: ProactiveAnnotationLimits,
    val voice: Boolean,
    val images: Boolean,
    val prompts: List<com.mozhi.reader.core.datastore.GlobalPromptPreset>,
    val interplay: Boolean,
    val live: Boolean = false,
    val cadence: com.mozhi.reader.core.datastore.LiveCadence = com.mozhi.reader.core.datastore.LiveCadence.BALANCED,
    val decisionCap: Int = cadence.maxDecisions,
    val decisionPause: Long = cadence.pauseMs,
    val priorChapterLimit: Int? = null,
    val generationMode: com.mozhi.reader.core.datastore.AnnotationGenerationMode =
        com.mozhi.reader.core.datastore.AnnotationGenerationMode.CHAPTER_BATCH
)

internal fun CompanionAutonomySettings.policyFor(bookId: Long, personaId: Long?) = ProactiveBookPolicy(
    annotationEnabledFor(bookId), annotationPersonasFor(personaId), annotationLimitsFor(bookId).copy(dailyMax = todayCap(bookId, false)).normalized(),
    annotationVoiceFor(bookId), annotationImageFor(bookId), annotationPrompts.filter { it.enabled },
    annotationInterplay && annotationPersonasFor(personaId).size > 1,
    annotationLiveDecision, liveCadence, todayCap(bookId, true), decisionPause, annotationContextBoundaries[bookId],
    generationMode = annotationGenerationMode
)

/** One worker for the entire process. Queue is bounded to six chapters of the visible book. */
@Singleton
class ProactiveAnnotationScheduler @Inject constructor(
    private val database: MoReadDatabase,
    private val library: LibraryRepository,
    private val personas: PersonaRepository,
    private val settings: ReaderSettingsRepository,
    private val quota: ProactiveAnnotationQuota,
    private val service: ProactiveAnnotationService,
    @ApplicationScope private val applicationScope: CoroutineScope
) {
    // The chat UI already chooses the first card for fresh installs. "Follow current companion"
    // must mean the same thing for comments, even if a previously active persona was deleted.
    private suspend fun firstReaderPersona(): Long? = personas.getPersonas().firstOrNull()?.id
    private suspend fun resolveReadingPersona(stored: Long?): Long? {
        if (stored != null && personas.getPersona(stored) != null) return stored
        val fallback = firstReaderPersona()
        if (stored != null) runCatching { settings.setActivePersonaId(fallback) }
        return fallback
    }
    internal suspend fun currentReadingPersona(): Long? = resolveReadingPersona(settings.activePersonaId.first())
    private suspend fun resolveEffectivePolicy(
        autonomy: CompanionAutonomySettings,
        bookId: Long,
        fallbackPersonaId: Long?
    ): ProactiveBookPolicy {
        val raw = autonomy.policyFor(bookId, fallbackPersonaId)
        val validIds = raw.personaIds.filter { personas.getPersona(it) != null }
        val effectiveIds = validIds.ifEmpty { listOfNotNull(fallbackPersonaId) }
        return if (effectiveIds == raw.personaIds) raw else raw.copy(personaIds = effectiveIds)
    }

    private data class Window(val chapter: Int, val start: Int, val end: Int)
    private data class Trigger(
        val bookId: Long,
        val chapterIndex: Int,
        val timing: ProactiveAnnotationTiming,
        val window: Window? = null,
        val live: Boolean = false,
        val manual: ManualChapter? = null
    )
    private class ManualChapter(val offset: Int, val limit: Int, val revision: String) {
        var created = 0
        var failed = false
        var approvedDay: Long? = null
    }
    private class ManualWork(val bookId: Long, val request: ManualAnnotationRequest, val approval: ManualAnnotationApproval?) {
        val result = CompletableDeferred<ManualAnnotationResult>()
        var running = false
    }
    private var viewport: Window? = null
    private var deferredChapter: Int? = null
    private val pendingContextLimits = mutableMapOf<Long, Int>()
    private var manualWork: ManualWork? = null
    fun noteViewport(bookId: Long, chapter: Int, start: Int, end: Int) = synchronized(lock) {
        if (readerBook != bookId) return@synchronized
        viewport = if (chapter >= 0 && end > start && start >= 0) Window(chapter,start,end) else null
        pending.removeAll { it.window != null && it.window != viewport }
    }

    /** Share the regular single writer/ledger, never enqueue a charge merely on a page flip. */
    fun requestLiveDecision(bookId: Long, chapter: Int, start: Int, end: Int) =
        requestViewportGeneration(bookId, Window(chapter, start, end), live = true)

    internal fun requestFollowReading(bookId: Long, chapter: Int, start: Int, end: Int) =
        requestViewportGeneration(bookId, Window(chapter, start, end), live = false)

    private fun requestViewportGeneration(bookId: Long, view: Window, live: Boolean) {
        applicationScope.launch {
            val a = settings.companionAutonomySettings.first()
            val p = currentReadingPersona()
            val policy = resolveEffectivePolicy(a, bookId, p)
            applyPolicy(bookId, policy).forEach(::enqueue)
            synchronized(lock) {
                val trigger = Trigger(bookId, view.chapter, policy.limits.timing, view, live = live)
                if (!policy.enabled || !wanted(trigger) || observedPolicy != policy || trigger == active || trigger in pending) return@synchronized
                val following = pending.toList()
                pending.clear(); pending.add(trigger); pending.addAll(following)
            }
            wake.trySend(Unit)
        }
    }

    internal suspend fun generateManually(bookId: Long, request: ManualAnnotationRequest, approval: ManualAnnotationApproval?): ManualAnnotationResult {
        val work = synchronized(lock) {
            if (readerBook != bookId || manualWork != null) return ManualAnnotationResult.Unavailable(
                if (readerBook != bookId) ManualAnnotationUnavailableReason.CHAPTER_UNAVAILABLE
                else ManualAnnotationUnavailableReason.BUSY
            )
            ManualWork(bookId, request, approval).also { manualWork = it }
        }
        wake.trySend(Unit)
        return work.result.await()
    }
    private val lock = Any()
    private val pending = linkedSetOf<Trigger>()
    private val retries = mutableMapOf<Trigger, Job>()
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private var readerBook: Long? = null
    private var active: Trigger? = null
    private var activeVersion: Pair<Long, Long>? = null
    private var policyVersion = 0L
    private var readerVersion = 0L
    private var noticeVersion = 0L
    private var observedPolicy: ProactiveBookPolicy? = null
    private var lastEntered: Trigger? = null
    private var priorityEntry: Trigger? = null
    private var lastCompleted: Trigger? = null
    private class GenerationRound(val trigger: Trigger, val personaId: Long, val startAt: Int) {
        val visitedParagraphEnds = mutableSetOf<Int>()
        val annotationIds = mutableListOf<Long>()
        var failed = false
    }
    // Only unfinished rounds in the current reader window; committed successes remain in Room.
    private val rounds = mutableMapOf<Long, GenerationRound>()
    private var exhaustedNoticeDay = Long.MIN_VALUE
    private val exhaustedNoticeBooks = mutableSetOf<Long>()
    private val commits = ProactiveAnnotationCommitStore(database)
    private val mutableResults = MutableSharedFlow<ProactiveAnnotationBatchResult>(extraBufferCapacity = 8)
    val results = mutableResults.asSharedFlow()

    init {
        applicationScope.launch {
            combine(settings.companionAutonomySettings, settings.activePersonaId) { autonomy, persona ->
                autonomy to resolveReadingPersona(persona)
            }.collect { (autonomy, persona) ->
                val activeBook = synchronized(lock) { readerBook } ?: return@collect
                val resolved = resolveEffectivePolicy(autonomy, activeBook, persona)
                applyPolicy(activeBook, resolved).forEach(::enqueue)
            }
        }
        applicationScope.launch {
            for (ignored in wake) {
                while (true) {
                    val manual = synchronized(lock) { manualWork?.takeUnless { it.running }?.also { it.running = true } }
                    if (manual != null) {
                        val result = try { runManual(manual) }
                        catch (_: CancellationException) {
                            currentCoroutineContext().ensureActive()
                            ManualAnnotationResult.Completed(0, failed = true)
                        }
                        catch (_: Exception) { ManualAnnotationResult.Completed(0, failed = true) }
                        synchronized(lock) { if (manualWork === manual) manualWork = null }
                        manual.result.complete(result)
                        continue
                    }
                    val trigger = synchronized(lock) {
                        pending.firstOrNull()?.also {
                            pending.remove(it)
                            retries.remove(it)?.cancel()
                            active = it
                            activeVersion = policyVersion to readerVersion
                            if (priorityEntry == it) priorityEntry = null
                        }
                    } ?: break
                    try { run(trigger) }
                    catch (_: CancellationException) {
                        // Only our own scope dying may stop the worker; a job-local cancellation
                        // (request timeout, cancelled child) must not silence annotations for the
                        // rest of the process.
                        currentCoroutineContext().ensureActive()
                    }
                    catch (_: Exception) { /* Worker survives repository errors; interrupted jobs are resumable. */ }
                    finally { synchronized(lock) { active = null; activeVersion = null } }
                }
            }
        }
    }

    /** Also called by enqueue: a late collector cannot invalidate a just-enqueued new policy. */
    private fun applyPolicy(targetBookId: Long, resolved: ProactiveBookPolicy): List<Trigger> = synchronized(lock) {
        if (readerBook != targetBookId) return@synchronized emptyList()
        if (observedPolicy == resolved) return@synchronized emptyList()
        if (observedPolicy?.enabled != resolved.enabled || observedPolicy?.personaIds != resolved.personaIds) noticeVersion++
        observedPolicy = resolved
        policyVersion++
        pending.clear()
        rounds.clear()
        priorityEntry = lastEntered
        retries.values.forEach { it.cancel() }; retries.clear()
        if (resolved.enabled && deferredChapter == null) listOfNotNull(lastEntered, lastCompleted).filter { it.timing == resolved.limits.timing }
        else emptyList()
    }

    fun setReaderBook(bookId: Long?) {
        synchronized(lock) {
            if (readerBook != bookId) {
                pending.clear(); readerVersion++
                retries.values.forEach { it.cancel() }; retries.clear()
                lastEntered = null; lastCompleted = null; observedPolicy = null; viewport = null
                priorityEntry = null; rounds.clear()
                deferredChapter = null
                manualWork?.result?.complete(ManualAnnotationResult.Unavailable(ManualAnnotationUnavailableReason.CHAPTER_UNAVAILABLE))
                manualWork = null
            }
            readerBook = bookId
        }
    }

    internal fun deferAutomatic(bookId: Long, chapter: Int, lastFullyRead: Int? = null) = synchronized(lock) {
        if (readerBook != bookId) return@synchronized
        if (lastFullyRead != null) {
            val boundary = minOf(lastFullyRead, pendingContextLimits[bookId] ?: lastFullyRead)
            pendingContextLimits[bookId] = boundary
            applicationScope.launch {
                try {
                    settings.restrictAnnotationContext(bookId, boundary)
                    synchronized(lock) { if (pendingContextLimits[bookId] == boundary) pendingContextLimits.remove(bookId) }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // Keep the narrower, in-process boundary while preferences are unavailable.
                }
            }
        }
        readerVersion++
        deferredChapter = chapter
        pending.clear()
        rounds.clear()
        retries.values.forEach { it.cancel() }
        retries.clear()
        lastEntered = null
        lastCompleted = null
        priorityEntry = null
        viewport = null
    }

    fun clearReaderBook(bookId: Long) {
        synchronized(lock) {
            if (readerBook == bookId) setReaderBook(null)
        }
    }

    fun onChapterEntered(bookId: Long, chapterIndex: Int) {
        val trigger = Trigger(bookId, chapterIndex, ProactiveAnnotationTiming.ON_CHAPTER_ENTRY)
        val completedWhileDeferred = synchronized(lock) {
            if (readerBook != bookId) return
            if (deferredChapter != null && deferredChapter != chapterIndex) return
            val completed = lastCompleted?.takeIf { it.chapterIndex == deferredChapter }
            deferredChapter = null
            if (viewport?.chapter != chapterIndex) viewport = null
            lastEntered = trigger // Remember even with master off or AFTER timing.
            priorityEntry = trigger
            if (observedPolicy?.limits?.timing == trigger.timing) {
                pending.removeAll { !wanted(it) }
                retries.keys.filter { !wanted(it) }.forEach { retries.remove(it)?.cancel() }
                rounds.entries.removeAll { !wanted(it.value.trigger) }
            }
            completed
        }
        enqueue(trigger)
        completedWhileDeferred?.let(::enqueue)
    }

    fun onChapterCompleted(bookId: Long, chapterIndex: Int) {
        val trigger = Trigger(bookId, chapterIndex, ProactiveAnnotationTiming.AFTER_CHAPTER_COMPLETE)
        synchronized(lock) {
            if (readerBook != bookId || deferredChapter?.let { it != chapterIndex } == true) return
            lastCompleted = trigger
            if (observedPolicy?.priorChapterLimit?.let { chapterIndex == it + 1 } == true) {
                applicationScope.launch {
                    try { settings.extendAnnotationContext(bookId, chapterIndex) }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { /* Stored boundary remains conservative. */ }
                }
            }
            if (deferredChapter != null) return
        }
        enqueue(trigger)
    }

    /** Re-enqueue active triggers for [bookId] after explicit retry; committed ledgers are preserved. */
    fun resumeBook(bookId: Long) {
        val triggers = synchronized(lock) {
            if (readerBook != bookId) return
            listOfNotNull(lastEntered, lastCompleted)
        }
        triggers.forEach(::enqueue)
    }

    private fun enqueue(trigger: Trigger) {
        val readerEpoch = synchronized(lock) { readerVersion }
        applicationScope.launch {
            val autonomy = settings.companionAutonomySettings.first()
            val personaId = currentReadingPersona()
            val policy = resolveEffectivePolicy(autonomy, trigger.bookId, personaId)
            applyPolicy(trigger.bookId, policy).filter { it != trigger }.forEach(::enqueue)
            if (!policy.enabled || policy.limits.timing != trigger.timing) return@launch
            val version = synchronized(lock) { policyVersion to readerVersion }
            val reportedLast = (library.getBook(trigger.bookId)?.totalChapters ?: return@launch) - 1
            val last = maxOf(reportedLast, trigger.chapterIndex)
            val ahead = if (trigger.timing == ProactiveAnnotationTiming.ON_CHAPTER_ENTRY) policy.limits.aheadChapters else 0
            synchronized(lock) {
                if (readerBook != trigger.bookId || deferredChapter != null || readerEpoch != readerVersion ||
                    version != (policyVersion to readerVersion) || observedPolicy != policy) return@synchronized
                if (trigger.timing == ProactiveAnnotationTiming.ON_CHAPTER_ENTRY) {
                    // Async repository reads may finish out of order. Only the latest entry owns
                    // the window; replace old lookahead instead of dropping the new chapter.
                    if (lastEntered != trigger) return@synchronized
                    pending.clear()
                }
                for (index in annotationChapterRange(trigger.chapterIndex, ahead, last)) {
                    val next = trigger.copy(chapterIndex = index)
                    if (next == active && activeVersion == version && priorityEntry == next) priorityEntry = null
                    if ((next != active || activeVersion != version) && pending.size < 6) pending.add(next)
                }
            }
            wake.trySend(Unit)
        }
    }

    /** Called under lock. Entry-mode work follows the current chapter and its lookahead. */
    private fun wanted(trigger: Trigger): Boolean {
        if (readerBook != trigger.bookId) return false
        if (trigger.manual != null) return manualWork?.bookId == trigger.bookId
        if (deferredChapter != null) return false
        if (trigger.window != null) return viewport == trigger.window && (if (trigger.live) observedPolicy?.live == true
            else observedPolicy?.limits?.timing == ProactiveAnnotationTiming.FOLLOW_READING)
        if (trigger.timing != ProactiveAnnotationTiming.ON_CHAPTER_ENTRY) return true
        val entered = lastEntered ?: return false
        val ahead = observedPolicy?.limits?.aheadChapters ?: 0
        return trigger.chapterIndex in annotationChapterRange(entered.chapterIndex, ahead, Int.MAX_VALUE)
    }

    private fun retry(trigger: Trigger, version: Pair<Long, Long>) {
        synchronized(lock) {
            if (version != (policyVersion to readerVersion) || !wanted(trigger) || trigger in retries) return
            retries[trigger] = applicationScope.launch {
                delay(PROACTIVE_ANNOTATION_RETRY_DELAY_MS)
                synchronized(lock) {
                    if (version != (policyVersion to readerVersion) || !wanted(trigger)) return@launch
                    retries.remove(trigger)
                    if (pending.size < 6) addPending(trigger)
                }
                wake.trySend(Unit)
            }
        }
    }

    /** Called under lock; retries and resumed lookahead never jump ahead of the visible chapter. */
    private fun addPending(trigger: Trigger) {
        pending.add(trigger)
        if (trigger.timing == ProactiveAnnotationTiming.ON_CHAPTER_ENTRY) {
            val ordered = pending.sortedBy { it.chapterIndex }
            pending.clear()
            pending.addAll(ordered)
        }
    }

    private fun shouldYield(trigger: Trigger): Boolean = synchronized(lock) {
        trigger.manual == null && trigger.window == null && (manualWork?.running == false ||
            trigger.timing == ProactiveAnnotationTiming.ON_CHAPTER_ENTRY &&
                priorityEntry?.let { it != trigger && it in pending } == true)
    }

    /**
     * 每本书每天最多提示一次；提示本身不读正文、不调模型，也不会因为额度用完而反复打扰。
     */
    private suspend fun announceDailyBudgetExhausted(
        trigger: Trigger,
        personaId: Long,
        noticeEpoch: Long,
        version: Pair<Long, Long>
    ) {
        val today = java.time.LocalDate.now().toEpochDay()
        val autonomy = settings.companionAutonomySettings.first()
        if (!autonomy.noticeActiveFor(trigger.bookId)) return
        if (personaId !in autonomy.annotationPersonasFor(currentReadingPersona())) return
        val persona = personas.getPersona(personaId) ?: return
        synchronized(lock) {
            if (version.second != readerVersion || noticeEpoch != noticeVersion || readerBook != trigger.bookId) return
            // Lookahead may spend the budget while the current chapter still has notes.
            // Keep the once-a-day notice for the chapter the reader actually enters.
            if (trigger.timing == ProactiveAnnotationTiming.ON_CHAPTER_ENTRY && trigger != lastEntered) return
            if (exhaustedNoticeDay != today) {
                exhaustedNoticeDay = today
                exhaustedNoticeBooks.clear()
            }
            if (!exhaustedNoticeBooks.add(trigger.bookId)) return
            mutableResults.tryEmit(
                ProactiveAnnotationBatchResult(
                    bookId = trigger.bookId, chapterIndex = trigger.chapterIndex,
                    personaName = persona.name, avatarPath = persona.avatarPath,
                    createdCount = 0, annotationIds = emptyList(), personaId = personaId,
                    personaPersonality = persona.personality, personaSpeakingStyle = persona.speakingStyle,
                    dailyBudgetExhausted = true
                )
            )
        }
    }

    private suspend fun run(trigger: Trigger) {
        val policy = resolveEffectivePolicy(settings.companionAutonomySettings.first(), trigger.bookId, currentReadingPersona())
        val companions = annotationPersonaOrder(policy.personaIds, trigger.chapterIndex, policy.interplay)
            .mapNotNull { personas.getPersona(it) }.let { if (trigger.window != null) it.take(1) else it }
        for ((index, persona) in companions.withIndex()) {
            if (synchronized(lock) { observedPolicy != policy || !wanted(trigger) }) break
            runForPersona(trigger, persona, companions.size - index)
        }
    }

    private suspend fun runManual(work: ManualWork): ManualAnnotationResult {
        val request = work.request
        val book = library.getBook(work.bookId) ?: return ManualAnnotationResult.Unavailable(ManualAnnotationUnavailableReason.CHAPTER_UNAVAILABLE)
        if (request.chapterIndex < 0 || library.getChapter(work.bookId, request.chapterIndex) == null) {
            return ManualAnnotationResult.Unavailable(ManualAnnotationUnavailableReason.CHAPTER_UNAVAILABLE)
        }
        val autonomy = settings.companionAutonomySettings.first()
        val personaId = currentReadingPersona()
        val policy = resolveEffectivePolicy(autonomy, work.bookId, personaId)
        applyPolicy(work.bookId, policy).forEach(::enqueue)
        if (policy.personaIds.none { personas.getPersona(it) != null }) {
            return ManualAnnotationResult.Unavailable(ManualAnnotationUnavailableReason.NO_PERSONA)
        }
        if (!service.isModelConfigured()) {
            return ManualAnnotationResult.Unavailable(ManualAnnotationUnavailableReason.NO_MODEL)
        }
        val plans = buildList {
            val last = if (request.appendCount == null && request.includeNext) maxOf(request.chapterIndex, minOf(request.chapterIndex + 1, book.totalChapters - 1))
                else request.chapterIndex
            for (index in request.chapterIndex..last) {
                val chapter = library.getChapter(work.bookId, index) ?: continue
                val body = library.readChapterText(work.bookId, chapter)
                val notes = database.annotationDao().getForChapter(work.bookId, index).filter { it.isGroundedCompanionNote(body) }
                val target = policy.limits.chapterTargets(body.length).second
                val requested = request.appendCount ?: (target - notes.size).coerceAtLeast(0)
                val offset = if (index == request.chapterIndex) request.sourceOffset else 0
                val positions = notes.map { it.startCharOffset until it.endCharOffset }
                val limit = minOf(requested, nearbyAnnotationCandidates(body, offset, positions).size)
                if (limit > 0) add(index to ManualChapter(offset, limit, ProactiveAnnotationParagraphs.revision(body)))
            }
        }
        val total = plans.sumOf { it.second.limit }
        if (total == 0) return ManualAnnotationResult.Completed(0, failed = false)
        val day = java.time.LocalDate.now()
        val since = day.atStartOfDay(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
        val limits = policy.limits
        val budget = quota.reserve(limits.copy(maxPerChapter = ProactiveAnnotationLimits.UNLIMITED), false, false)
        val remaining = if (limits.dailyUnlimited) Int.MAX_VALUE else minOf(budget.maxAnnotations,
            (limits.dailyMax - database.proactiveAnnotationJobDao().createdSince(since)).coerceAtLeast(0))
        val revisions = plans.associate { (index, plan) -> index to plan.revision }
        val confirmed = work.approval?.let { approval ->
            approval.day == day.toEpochDay() && total <= approval.maxNewNotes && revisions.all { (index, revision) ->
                approval.revisions[index] == revision
            }
        } == true
        if (total > remaining && !confirmed) {
            return ManualAnnotationResult.ConfirmOverage(remaining, ManualAnnotationApproval(day.toEpochDay(), total, revisions))
        }
        for ((index, plan) in plans) {
            if (synchronized(lock) { manualWork !== work }) break
            plan.approvedDay = day.toEpochDay().takeIf { confirmed }
            try {
                run(Trigger(work.bookId, index, limits.timing, manual = plan))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                plan.failed = true
            }
        }
        return ManualAnnotationResult.Completed(plans.sumOf { it.second.created }, plans.any { it.second.failed })
    }

    private suspend fun runForPersona(trigger: Trigger, persona: com.mozhi.reader.core.database.entity.PersonaEntity, remainingPersonas: Int) {
        val personaId = persona.id
        val manual = trigger.manual
        val currentManual = synchronized(lock) { manualWork }
        val version = synchronized(lock) {
            if (!wanted(trigger)) return
            policyVersion to readerVersion
        }
        val noticeEpoch = synchronized(lock) { noticeVersion }
        fun readerContextValid(): Boolean = synchronized(lock) {
            wanted(trigger) && (if (manual == null) version == (policyVersion to readerVersion) else manualWork === currentManual)
        }
        val initial = resolveEffectivePolicy(settings.companionAutonomySettings.first(), trigger.bookId, currentReadingPersona())
        val pendingContextLimit = synchronized(lock) { pendingContextLimits[trigger.bookId] }
        val priorChapterLimit = listOfNotNull(initial.priorChapterLimit, pendingContextLimit).minOrNull()
        if (manual == null && (!initial.enabled || initial.limits.timing != trigger.timing)) return
        val dao = database.proactiveAnnotationJobDao()
        fun startOfDay(): Long = java.time.LocalDate.now().atStartOfDay(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
        val approved = manual?.approvedDay == java.time.LocalDate.now().toEpochDay()
        val limitsForQuota = if (approved) initial.limits.copy(dailyMax = ProactiveAnnotationLimits.UNLIMITED) else initial.limits
        // Exhausted global budgets must not repeatedly load/hash a chapter or touch its PAUSED ledger.
        val budget = quota.reserve(limitsForQuota.copy(maxPerChapter = ProactiveAnnotationLimits.UNLIMITED), requestVoice = false, requestImages = false)
        if (!budget.accepted || budget.maxAnnotations <= 0) {
            if (manual == null && !trigger.live) announceDailyBudgetExhausted(trigger, personaId, noticeEpoch, version)
            return
        }
        val dailyRemaining = if (limitsForQuota.dailyUnlimited) Int.MAX_VALUE else (limitsForQuota.dailyMax - dao.createdSince(startOfDay())).coerceAtLeast(0)
        if (dailyRemaining <= 0) {
            if (manual == null && !trigger.live) announceDailyBudgetExhausted(trigger, personaId, noticeEpoch, version)
            return
        }
        if (!readerContextValid()) return
        if (personaId !in initial.personaIds) return
        val chapter = library.getChapter(trigger.bookId, trigger.chapterIndex) ?: return
        val body = library.readChapterText(trigger.bookId, chapter)
        val book = library.getBook(trigger.bookId)
        if (body.isBlank() || book == null) return
        // 进入章节时生成，模型要几秒到几十秒；读者此刻所在页之前的段落等写好时早已翻过，
        // 段评只会亮在回不去的上一页。从当前页起挑段落，同样的条数落在读者还没读到的地方。
        val window = trigger.window
        if (window != null && (window.end > body.length || window.start !in 0 until window.end)) return
        val modelBody = window?.let { body.substring(0, it.end) } ?: body
        val startAt = manual?.offset ?: window?.start ?: if (trigger.timing == ProactiveAnnotationTiming.ON_CHAPTER_ENTRY &&
            book.lastReadChapterIndex == trigger.chapterIndex) book.lastReadCharOffset.coerceIn(0, body.length) else 0
        val revision = ProactiveAnnotationParagraphs.revision(body)
        if (manual != null && revision != manual.revision) {
            manual.failed = true
            return
        }
        if (!readerContextValid()) return
        val now = System.currentTimeMillis()
        val old = dao.find(trigger.bookId, trigger.chapterIndex, personaId, revision)
        if (manual == null && old != null && old.status != "DONE" && !old.canAttempt()) return
        val done = runCatching {
            Json.decodeFromString<List<Int>>(old?.doneParagraphEnds ?: "[]").toMutableSet()
                .also { ends -> require(ends.all { it >= 0 }) }
        }.getOrElse {
            old?.let { dao.update(it.copy(status = "FAILED", attempts = 2, failureReason = "invalid_paragraph_ledger")) }
            if (manual != null) manual.failed = true
            return
        }
        val (densityMinimum, chapterTarget) = initial.limits.chapterTargets(body.length)
        val candidateLimit = if (manual == null) chapterTarget else manual.limit
        val annotationDao = database.annotationDao()
        val existing = annotationDao.getForChapter(trigger.bookId, trigger.chapterIndex).filter { it.isGroundedCompanionNote(body) }
        val knownSpans = existing.map { it.startCharOffset until it.endCharOffset }
        val replyCounts = if (manual == null) initial.personaIds.associateWith {
            annotationDao.countPersonaRepliesForChapter(trigger.bookId, trigger.chapterIndex, it)
        } else emptyMap()
        val left = if (manual == null) (chapterTarget - existing.size - replyCounts.values.sum()).coerceAtLeast(0)
            else manual.limit - manual.created
        val share = annotationBudgetShare(minOf(left, dailyRemaining, budget.maxAnnotations), remainingPersonas)
        if (share <= 0) return
        val ordered = manual?.let { nearbyAnnotationCandidates(body, it.offset, knownSpans) }
        val recent = window?.let { recentAnnotationDensity(existing, it.start, it.end) } ?: 0
        val target = if (window != null) {
            val scope = com.mozhi.reader.core.retrieval.ReadingScope.upto(trigger.chapterIndex, window.end)
            if (existing.any { it.startCharOffset >= window.start && it.endCharOffset <= window.end &&
                    com.mozhi.reader.core.retrieval.AnnotationVisibility.isVisible(it, scope) }) return
            if (!trigger.live && recent >= (densityMinimum * 1500L / body.length.coerceAtLeast(1)).coerceIn(1, 4)) return
            ProactiveAnnotationParagraphs.liveTarget(modelBody, window.start, done, knownSpans) ?: return
        } else null
        val identity = target?.let { "$revision:${trigger.chapterIndex}:${it.start}:${it.end}" }
        if (trigger.live && !liveDecisionFitsDensity(recent, checkNotNull(identity))) return
        val repliesSoFar = replyCounts[personaId] ?: 0
        // DONE 只说明旧一轮结束；旧上限或当时跳过的位置不能永久挡住后来新增的候选。
        // 用已落库的段落账本核对当前范围，补缺时仍跳过全部已有段评，且不重置失败预算。
        if (manual == null && old?.status == "DONE") {
            val remaining = target != null ||
                ProactiveAnnotationParagraphs.generationBuckets(body, candidateLimit, startAt)
                    .any { bucket -> bucket.none { it.end in done } }
            if (!old.canAttempt(remaining)) return
        }
        // attempts counts completed FAILED generation rounds, not lifecycle/policy/quota interruptions.
        var job = (old ?: ProactiveAnnotationJobEntity(
            bookId = trigger.bookId, chapterIndex = trigger.chapterIndex, personaId = personaId,
            sourceRevision = revision, createdAt = now, updatedAt = now
        )).copy(status = "PENDING", updatedAt = now, failureReason = null)
        if (old == null) {
            val id = dao.insert(job)
            if (id == -1L) return
            job = job.copy(id = id)
        } else dao.update(job)
        val round = if (window != null || manual != null) GenerationRound(trigger,personaId,startAt) else synchronized(lock) {
            if (!readerContextValid()) return
            rounds.entries.removeAll { it.key != job.id && it.value.trigger == trigger && it.value.personaId == personaId }
            rounds.getOrPut(job.id) { GenerationRound(trigger, personaId, startAt) }
        }
        val ids = mutableListOf<Long>()
        suspend fun valid(): Boolean {
            if (!readerContextValid()) return false
            if (synchronized(lock) { pendingContextLimits[trigger.bookId] }?.let { priorChapterLimit == null || it < priorChapterLimit } == true) return false
            val currentPolicy = resolveEffectivePolicy(settings.companionAutonomySettings.first(), trigger.bookId, currentReadingPersona())
            if (currentPolicy != initial) return false
            if (library.getBook(trigger.bookId) == null || personas.getPersona(personaId) == null) return false
            val current = library.getChapter(trigger.bookId, trigger.chapterIndex) ?: return false
            return ProactiveAnnotationParagraphs.revision(library.readChapterText(trigger.bookId, current)) == revision && readerContextValid()
        }
        var yielded = false
        suspend fun allowance(preferCurrent: Boolean = true): com.mozhi.reader.core.datastore.ProactiveAnnotationAllowance? {
            if (!valid()) return null
            if (preferCurrent && shouldYield(trigger)) {
                yielded = true
                return null
            }
            if (ids.size >= share) return null
            if (approved && manual.approvedDay != java.time.LocalDate.now().toEpochDay()) return null
            if (!limitsForQuota.dailyUnlimited && dao.createdSince(startOfDay()) >= limitsForQuota.dailyMax) return null
            val allowMedia = window == null && manual == null
            return quota.reserve(limitsForQuota, allowMedia && initial.voice && persona.voiceId.isNotBlank(), allowMedia && initial.images)
                .takeIf { it.accepted && it.maxAnnotations > 0 && readerContextValid() }
                ?.copy(minAnnotations = densityMinimum)
        }
        var outcome = ProactiveAnnotationGenerationResult(failed = false, stopped = true)
        try {
            val limits = initial.limits
            val entryMode = trigger.timing == ProactiveAnnotationTiming.ON_CHAPTER_ENTRY
            val visible = synchronized(lock) { lastEntered == trigger }
            val peers = if (window == null && manual == null && initial.interplay) loadProactivePeerNotes(
                annotationDao, personas, trigger.bookId, trigger.chapterIndex, personaId
            ) else emptyList()
            outcome = service.generateForChapter(
                request = ProactiveAnnotationRequest(trigger.bookId, trigger.chapterIndex, modelBody, persona,
                    candidateLimit, done.toSet(), initial.prompts,
                    contextBudgetChars = limits.context.budgetChars, startAt = round.startAt,
                    maxSlotsPerPass = when {
                        window != null -> 1
                        manual != null -> minOf(ordered.orEmpty().size, maxOf(share * 3L, 3L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
                        !entryMode || limits.aheadChapters <= 0 -> Int.MAX_VALUE
                        visible -> PROACTIVE_VISIBLE_CHAPTER_SLOTS_PER_PASS
                        else -> 1
                    },
                    visitedParagraphEnds = round.visitedParagraphEnds.toSet(),
                    readerOffset = if (entryMode && window == null && manual == null) suspend {
                        val book = try { library.getBook(trigger.bookId) }
                            catch (cancelled: CancellationException) { throw cancelled }
                            catch (_: Exception) { null }
                        book?.takeIf { it.lastReadChapterIndex == trigger.chapterIndex }?.lastReadCharOffset
                    } else null,
                    imagesPerChapter = if (initial.images && window == null && manual == null) limits.maxImagesPerChapter else 0,
                    chapterImageCount = {
                        // 所有角色合计：两个角色轮流写同一章，也只占一份每章配图上限。
                        database.annotationDao().getForChapter(trigger.bookId, trigger.chapterIndex).count {
                            com.mozhi.reader.core.library.AnnotationMedia.decode(it.mediaJson).illustrationId != null
                        }
                    },
                    peers = peers, repliesSoFar = repliesSoFar, interplay = window == null && manual == null && initial.interplay,
                    liveTarget = target, knownSpans = knownSpans,
                    followReading = window != null && !trigger.live, orderedCandidates = ordered,
                    priorChapterLimit = priorChapterLimit,
                    rankByInterest = initial.personaIds.size > 1,
                    claimLive = identity?.takeIf { trigger.live }?.let { candidateIdentity -> suspend {
                        valid() && settings.claimLiveDecision(trigger.bookId,
                            candidateIdentity,
                            initial.decisionCap,
                            System.currentTimeMillis(), initial.decisionPause) && readerContextValid()
                    } },
                    generationMode = initial.generationMode,
                    maxNewAnnotations = share),
                allowance = { allowance() },
                recordMedia = { voices, images ->
                    check(valid()) { "generation_context_changed_before_media_charge" }
                    quota.recordCreated(0, voices, images)
                },
                imageFailed = { runCatching { quota.recordImageFailure() } },
                commit = { row, end, illustration ->
                    // Finish a paid paragraph before yielding to a newly entered chapter.
                    if ((manual == null && end in done) || allowance(preferCurrent = false) == null) false
                    else {
                        // Source validation, SHA, DataStore and JSON encoding are outside SQLite's write lock.
                        val updated = job.copy(doneParagraphEnds = Json.encodeToString((done + end).sorted()), updatedAt = System.currentTimeMillis())
                        val committed = commits.commit(row, body, updated, illustration,
                            if (limitsForQuota.dailyUnlimited) Int.MAX_VALUE else limitsForQuota.dailyMax, startOfDay(), ::readerContextValid)
                        if (committed == null) false else {
                            ids += committed.annotationId
                            round.annotationIds += committed.annotationId
                            job = committed.job
                            done += end
                            if (manual != null) manual.created++
                            // DB origin counts cover failed DataStore bookkeeping; never undo committed successes.
                            runCatching { quota.recordCreated(1, 0, 0) }
                            true
                        }
                    }
                },
                commitReply = { peer, text, end ->
                    if (end in done || allowance(preferCurrent = false) == null) false
                    else {
                        val updated = job.copy(doneParagraphEnds = Json.encodeToString((done + end).sorted()), updatedAt = System.currentTimeMillis())
                        val committed = commits.commitReply(peer, text, updated, System.currentTimeMillis(), end, ::readerContextValid)
                        if (committed == null) false else {
                            if (committed.annotationId !in ids) ids += committed.annotationId
                            if (committed.annotationId !in round.annotationIds) round.annotationIds += committed.annotationId
                            job = committed.job
                            done += end
                            runCatching { quota.recordCreated(1, 0, 0) }
                            true
                        }
                    }
                },
                skip = { ends ->
                    check(valid()) { "generation_context_changed_before_skip" }
                    val updated = job.copy(doneParagraphEnds = Json.encodeToString((done + ends).sorted()), updatedAt = System.currentTimeMillis())
                    val saved = commits.skip(updated, ::readerContextValid)
                    checkNotNull(saved) { "generation_context_changed_during_skip" }
                    job = saved
                    done += ends
                }
            )
        } catch (cancelled: CancellationException) {
            // Scope shutdown still propagates. A request-local timeout must finish the ledger
            // and schedule its bounded retry without requiring another chapter-entry event.
            currentCoroutineContext().ensureActive()
            outcome = ProactiveAnnotationGenerationResult(failed = true, stopped = false)
        } catch (_: Exception) {
            outcome = ProactiveAnnotationGenerationResult(failed = true, stopped = false)
        }
        if (window != null || manual != null) {
            // A one-sentence decision is not a completed or failed entire-chapter prefetch.
            if (manual != null) manual.failed = manual.failed || outcome.failed
            dao.update(job.copy(status = old?.status ?: "PAUSED", failureReason = old?.failureReason,
                updatedAt = System.currentTimeMillis()))
            return
        }
        round.visitedParagraphEnds += outcome.visitedParagraphEnds
        round.failed = round.failed || outcome.failed
        val interrupted = outcome.stopped || !valid()
        val continuing = outcome.hasMore && !interrupted
        val completed = !round.failed && !interrupted && !continuing
        job = when {
            completed -> job.copy(status = "DONE", failureReason = null)
            continuing -> job.copy(status = "PAUSED", failureReason = "sharing_lookahead_worker")
            interrupted -> job.copy(status = "PAUSED", failureReason = "policy_lifecycle_or_quota")
            else -> job.copy(status = "FAILED", attempts = job.attempts + 1, failureReason = "generation_failed")
        }
        dao.update(job.copy(updatedAt = System.currentTimeMillis()))
        if (continuing) {
            synchronized(lock) {
                // Append behind other chapters; an unlimited current chapter cannot starve lookahead.
                if (readerContextValid() && pending.size < 6) pending.add(trigger)
            }
            wake.trySend(Unit)
        } else if (!yielded) synchronized(lock) { rounds.remove(job.id) }
        if (job.status == "FAILED" && job.canAttempt() && readerContextValid()) retry(trigger, version)
        if (job.status == "PAUSED" && yielded && readerContextValid()) {
            synchronized(lock) { if (readerContextValid() && pending.size < 6) addPending(trigger) }
            wake.trySend(Unit)
        }
        // Quota/timing/media/notice-copy edits don't invalidate a count notice for already committed rows.
        // Disabled master, persona change or any reader lifecycle transition still suppress publication.
        // Keep one batch notice across slices; FAST_MODEL must not become a paid call per paragraph.
        val noticeIds = if (continuing) emptyList() else round.annotationIds.toList().also { round.annotationIds.clear() }
        val autonomy = settings.companionAutonomySettings.first()
        if (noticeIds.isNotEmpty() && autonomy.noticeActiveFor(trigger.bookId) && personaId in autonomy.annotationPersonasFor(currentReadingPersona())) {
            synchronized(lock) {
                if (version.second == readerVersion && noticeEpoch == noticeVersion && readerBook == trigger.bookId) {
                    mutableResults.tryEmit(ProactiveAnnotationBatchResult(trigger.bookId, trigger.chapterIndex,
                        persona.name, persona.avatarPath, noticeIds.size, noticeIds, personaId,
                        persona.personality, persona.speakingStyle))
                }
            }
        }
    }
}
