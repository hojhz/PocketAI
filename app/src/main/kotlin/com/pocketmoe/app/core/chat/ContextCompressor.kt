package com.pocketmoe.app.core.chat

import com.pocketmoe.app.core.data.ChatMessage

/**
 * Result of deterministic, extractive context compression.
 *
 * @property history messages that should be sent to the prompt builder: the retained tail of
 *   the original history, optionally preceded by one synthetic [ChatMessage.USER] summary message.
 * @property droppedMessages number of original messages removed from the front of the history,
 *   regardless of whether a summary was produced.
 * @property compressedMessages number of removed messages whose excerpt is actually present in
 *   the summary. It is 0 when no summary was used and may be smaller than [droppedMessages]
 *   when earlier lines had to be omitted to fit the character/token budget.
 * @property summaryChars length of the synthetic summary message text, including
 *   [ContextCompressor.SUMMARY_PREFIX]. It is 0 when no summary was used.
 * @property usedSummary whether the synthetic summary message is the first entry of [history].
 */
data class ContextCompressionResult(
    val history: List<ChatMessage>,
    val droppedMessages: Int,
    val compressedMessages: Int,
    val summaryChars: Int,
    val usedSummary: Boolean,
)

/**
 * Pure Kotlin context compressor for chat prompts.
 *
 * When [ChatBudget.trimHistory] would discard older turns, those turns are turned into a
 * deterministic extractive summary (no model call, no persistence side effects) placed before
 * the retained messages. Nothing is written back to the conversation store and the input list is
 * never mutated.
 */
object ContextCompressor {
    const val SUMMARY_PREFIX = "【较早对话摘要（系统自动压缩）】\n"

    private const val EXCERPT_LIMIT = 160
    private const val MAX_NAME_CHARS = 24
    private const val EMPTY_CONTENT = "（无正文）"
    private val PREFIX_LENGTH = SUMMARY_PREFIX.length

    /**
     * Compresses [history] for a prompt with the given token [budget].
     *
     * 1. Empty histories or histories already within budget are returned unchanged.
     * 2. Over-budget histories drop oldest turns exactly like [ChatBudget.trimHistory]
     *    (two messages when the head is USER followed by ASSISTANT, otherwise one; the last USER
     *    message is never dropped).
     * 3. Dropped messages become a single synthetic USER summary message made of
     *    [SUMMARY_PREFIX] plus chronological role-labelled excerpts. Newer dropped messages are
     *    preferred; older ones may be omitted with a note stating how many were skipped.
     * 4. Candidate summary lengths are tried from longest to shortest and the first one for which
     *    `tokenCount(listOf(summary) + remaining) <= budget` wins. If none fits, the plain trimmed
     *    history is returned (never worse than [ChatBudget.trimHistory]).
     * 5. The summary message gets the timestamp of the newest dropped message, so identical
     *    input always produces an identical result.
     *
     * @param budget token budget for the final prompt history.
     * @param tokenCount token estimator applied to candidate final histories.
     * @param maxSummaryChars hard cap on the summary message text length, including
     *   [SUMMARY_PREFIX]. Values too small to hold the prefix plus at least one point fall back
     *   to no summary.
     */
    fun compress(
        history: List<ChatMessage>,
        budget: Int,
        tokenCount: (List<ChatMessage>) -> Int,
        maxSummaryChars: Int = 1200,
    ): ContextCompressionResult {
        if (history.isEmpty()) return withoutSummary(history, 0)

        val trimmed = ChatBudget.trimHistory(history, budget, tokenCount)
        val droppedCount = trimmed.dropped
        val remaining = trimmed.history
        if (droppedCount <= 0) return withoutSummary(remaining, 0)

        val dropped = history.subList(0, droppedCount)
        for (cap in summaryCaps(maxSummaryChars)) {
            val candidate = buildSummary(dropped, cap) ?: continue
            val summary = ChatMessage(
                role = ChatMessage.USER,
                text = candidate.text,
                timestamp = dropped.last().timestamp,
            )
            val withSummary = listOf(summary) + remaining
            if (tokenCount(withSummary) <= budget) {
                return ContextCompressionResult(
                    history = withSummary,
                    droppedMessages = droppedCount,
                    compressedMessages = candidate.covered,
                    summaryChars = candidate.text.length,
                    usedSummary = true,
                )
            }
        }
        return withoutSummary(remaining, droppedCount)
    }

    private fun withoutSummary(history: List<ChatMessage>, dropped: Int): ContextCompressionResult =
        ContextCompressionResult(
            history = history,
            droppedMessages = dropped,
            compressedMessages = 0,
            summaryChars = 0,
            usedSummary = false,
        )

    /**
     * Candidate total lengths of the summary message (prefix included), longest first.
     * The named tiers (max, 2/3, 1/2, 1/3, 1/6, 80) are all included; a few intermediate and
     * fixed tiers let the compressor keep more information when the token budget is tight.
     */
    private fun summaryCaps(maxSummaryChars: Int): List<Int> {
        if (maxSummaryChars <= PREFIX_LENGTH) return emptyList()
        val max = maxSummaryChars.toLong()
        val caps = LinkedHashSet<Int>()
        fun add(value: Long) {
            if (value > PREFIX_LENGTH && value <= max) caps.add(value.toInt())
        }
        add(max)
        add(max * 5 / 6)
        add(max * 3 / 4)
        add(max * 2 / 3)
        add(max / 2)
        add(max / 3)
        add(max / 4)
        add(max / 6)
        add(max / 8)
        add(320L)
        add(240L)
        add(160L)
        add(120L)
        add(80L)
        return caps.sortedDescending()
    }

    private data class Candidate(val text: String, val covered: Int)

    private data class Entry(val label: String, val content: String)

    /**
     * Builds the summary text for a total character [cap] (prefix included), or returns null
     * when not even the prefix plus one meaningful point can fit.
     */
    private fun buildSummary(dropped: List<ChatMessage>, cap: Int): Candidate? {
        val bodyBudget = cap - PREFIX_LENGTH
        if (bodyBudget <= 0 || dropped.isEmpty()) return null

        val entries = dropped.map { entryFor(it) }
        val count = entries.size
        val fullLines = entries.map { it.label + excerpt(it.content, EXCERPT_LIMIT) }

        // Prefer the largest suffix of dropped messages whose full excerpts (plus an omission
        // note, if any) fit. This keeps the newest points and never truncates per-line excerpts
        // that already fit.
        for (included in count downTo 1) {
            val omitted = count - included
            val body = fullLines.subList(count - included, count).joinToString("\n") +
                omissionSuffix(omitted)
            if (body.length <= bodyBudget) return Candidate(SUMMARY_PREFIX + body, included)
        }

        // Even one full line is too wide for this cap: truncate the newest message so at least
        // its leading point fits, keeping the omission note when earlier messages were skipped.
        val omitted = count - 1
        val suffix = omissionSuffix(omitted)
        val newest = entries.last()
        val availableForLine = bodyBudget - suffix.length
        val contentBudget = availableForLine - newest.label.length
        if (contentBudget < 2) return null
        val body = newest.label + excerpt(newest.content, contentBudget) + suffix
        if (body.length > bodyBudget) return null
        return Candidate(SUMMARY_PREFIX + body, 1)
    }

    private fun omissionSuffix(omitted: Int): String =
        if (omitted > 0) "\n（已省略更早的 $omitted 条消息）" else ""

    private fun entryFor(message: ChatMessage): Entry {
        val label = when (message.role) {
            ChatMessage.USER -> "用户："
            ChatMessage.ASSISTANT -> "助手："
            ChatMessage.TOOL -> {
                val rawName = message.toolName?.let { collapseWhitespace(it) }.orEmpty()
                val name = when {
                    rawName.isEmpty() -> "未知"
                    rawName.length <= MAX_NAME_CHARS -> rawName
                    else -> rawName.take(MAX_NAME_CHARS - 1) + "…"
                }
                "工具[$name]："
            }
            else -> {
                val role = collapseWhitespace(message.role).ifEmpty { "未知" }
                val capped = if (role.length <= MAX_NAME_CHARS) role else role.take(MAX_NAME_CHARS - 1) + "…"
                if (capped == "system") "系统：" else "$capped："
            }
        }
        // Tool messages only contribute a bounded excerpt: never expand the full toolResult.
        val rawContent = if (message.role == ChatMessage.TOOL && message.text.isBlank()) {
            message.toolResult.orEmpty()
        } else {
            message.text
        }
        val normalized = collapseWhitespace(rawContent)
        return Entry(label, normalized.ifEmpty { EMPTY_CONTENT })
    }

    /** Collapses every run of whitespace (tabs, newlines, NBSP, ideographic space) to one space. */
    private fun collapseWhitespace(raw: String): String {
        val builder = StringBuilder(raw.length)
        var pendingSpace = false
        for (ch in raw) {
            if (ch.isWhitespace() || ch == '\u00A0') {
                if (builder.isNotEmpty()) pendingSpace = true
            } else {
                if (pendingSpace) {
                    builder.append(' ')
                    pendingSpace = false
                }
                builder.append(ch)
            }
        }
        return builder.toString()
    }

    /** Leading excerpt of an already whitespace-normalized text, capped at [limit] characters. */
    private fun excerpt(normalized: String, limit: Int): String {
        if (limit <= 0) return ""
        if (normalized.length <= limit) return normalized
        if (limit == 1) return "…"
        return normalized.take(limit - 1).trimEnd() + "…"
    }
}
