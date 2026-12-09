package com.yomidroid.intake

/**
 * Pure (Android-free) pieces of the text-intake path, so they can be unit-tested on the JVM.
 *
 * Other apps hand Yomidroid a line of Japanese through one of three intents:
 *  - [ACTION_ANALYZE] (`com.yomidroid.action.ANALYZE`): EXTRA_TEXT + optional [EXTRA_SOURCE] / [EXTRA_SPEAKER].
 *    This is what Hookerino sends, either as an activity start (MainActivity) or as a broadcast
 *    to [IntakeReceiver] (which updates a visible analyzer in place, see there).
 *  - `android.intent.action.SEND` (text/plain, EXTRA_TEXT): the share sheet.
 *  - `android.intent.action.PROCESS_TEXT` (EXTRA_PROCESS_TEXT): the text-selection menu.
 */
object TextIntake {
    const val ACTION_ANALYZE = "com.yomidroid.action.ANALYZE"
    const val EXTRA_SOURCE = "com.yomidroid.extra.SOURCE"
    const val EXTRA_SPEAKER = "com.yomidroid.extra.SPEAKER"
    /** Sending package, self-reported (broadcasts don't tell the receiver who sent them). */
    const val EXTRA_SENDER_PACKAGE = "com.yomidroid.extra.SENDER_PACKAGE"
    /** Broadcast only: display to bring the analyzer up on when Yomidroid isn't visible. */
    const val EXTRA_DISPLAY_ID = "com.yomidroid.extra.DISPLAY_ID"

    const val VIA_ANALYZE = "analyze"
    const val VIA_SEND = "send"
    const val VIA_PROCESS_TEXT = "process_text"

    /** Hard cap so a stray share of a whole document can't flood the analyzer. */
    const val MAX_TEXT_LENGTH = 2000

    /** Identical text from the same source within this window is treated as a resend, not a new log row. */
    const val DUPLICATE_WINDOW_MS = 5_000L

    private val ACTION_TO_VIA = mapOf(
        ACTION_ANALYZE to VIA_ANALYZE,
        "android.intent.action.SEND" to VIA_SEND,
        "android.intent.action.PROCESS_TEXT" to VIA_PROCESS_TEXT,
    )

    fun viaForAction(action: String?): String? = action?.let { ACTION_TO_VIA[it] }

    /** Trim, normalise line endings, collapse runs of blank lines, cap length. Null if nothing is left. */
    fun normalizeText(raw: CharSequence?): String? {
        if (raw == null) return null
        val lines = raw.toString()
            .replace("\r\n", "\n").replace('\r', '\n')
            .split('\n')
            .map { it.trim { c -> c.isWhitespace() || c == '　' } }
        val out = StringBuilder()
        var blankRun = 0
        for (line in lines) {
            if (line.isEmpty()) { blankRun++; continue }
            if (out.isNotEmpty()) out.append(if (blankRun > 0) "\n\n" else "\n")
            out.append(line)
            blankRun = 0
        }
        val s = out.toString()
        if (s.isEmpty()) return null
        return if (s.length > MAX_TEXT_LENGTH) s.substring(0, MAX_TEXT_LENGTH) else s
    }

    /** Trimmed single-line label, null if blank. */
    fun normalizeLabel(raw: CharSequence?, maxLen: Int = 120): String? {
        val s = raw?.toString()?.replace('\n', ' ')?.trim() ?: return null
        if (s.isEmpty()) return null
        return if (s.length > maxLen) s.substring(0, maxLen) else s
    }

    /**
     * Build an [IncomingText] from the raw values pulled out of an Intent.
     * Returns null for unknown actions or empty text.
     */
    fun parse(
        action: String?,
        text: CharSequence?,
        source: CharSequence? = null,
        speaker: CharSequence? = null,
        sourcePackage: String? = null,
    ): IncomingText? {
        val via = viaForAction(action) ?: return null
        val body = normalizeText(text) ?: return null
        return IncomingText(
            text = body,
            source = normalizeLabel(source),
            speaker = normalizeLabel(speaker),
            sourcePackage = normalizeLabel(sourcePackage),
            via = via,
        )
    }

    /** Whether [incoming] should get a new log row, given the most recent row (text, source, timestamp). */
    fun shouldRecord(
        incoming: IncomingText,
        lastText: String?,
        lastSource: String?,
        lastTimestamp: Long,
        now: Long,
    ): Boolean {
        if (lastText == null) return true
        if (lastText != incoming.text || lastSource != incoming.source) return true
        return now - lastTimestamp > DUPLICATE_WINDOW_MS
    }
}

data class IncomingText(
    val text: String,
    val source: String? = null,
    val speaker: String? = null,
    val sourcePackage: String? = null,
    val via: String? = null,
)
