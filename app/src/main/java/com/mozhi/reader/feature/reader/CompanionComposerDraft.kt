package com.mozhi.reader.feature.reader

/** One immutable session value; old screen callbacks cannot edit the next persona's draft. */
internal data class CompanionComposerDraft(val personaId: Long?, val text: String = "",
    val attachments: List<PendingAttachment> = emptyList()) {
    /** Saving an earlier submission never erases edits made while the files were being copied. */
    fun afterSaved(sent: CompanionComposerDraft): CompanionComposerDraft =
        if (personaId != sent.personaId) this else copy(
            text = if (text == sent.text) "" else text,
            attachments = attachments - sent.attachments.toSet())

    fun edit(owner: Long?, text: String): CompanionComposerDraft =
        if (owner == personaId) copy(text = text) else this

    fun visibleTo(owner: Long?): String = text.takeIf { owner == personaId }.orEmpty()
}
