package dev.npn.core.ai

/**
 * How much of a chat conversation is kept, and how much of it one request replays. Measured in
 * characters, not messages: a tool result can run to [LibraryAiTools.TEXT_CHUNK_CHARS] and a
 * question to twenty, so a message count says nothing about what a request costs.
 *
 * A conversation is cut only between turns (a question and everything done to answer it), so a
 * window never opens on a tool result whose call was cut off, which strict endpoints reject. The newest
 * turn is always kept, however long: it is the one being answered.
 */
internal object ChatHistoryWindow {
    /** What a conversation keeps for its transcript and later turns, tool results in full. */
    const val MEMORY_CHARS = 200_000

    /** What one request replays, the turn being answered included. */
    const val REQUEST_CHARS = 32_000

    /**
     * Turns, counting the one being answered, whose tool results a request replays in full. Older
     * results are stubbed: the answers that used them are still there, and the model can call the
     * tool again.
     */
    const val FULL_TOOL_RESULT_TURNS = 2

    /** Below this a tool result is no bigger than its stub, so it is replayed as it is. */
    private const val STUB_MAX_CHARS = 120

    /**
     * What the conversation keeps between turns, applied when it is loaded and when it is stored: the
     * newest turns that fit in [MEMORY_CHARS] with every tool result in full, so a reopened transcript
     * still shows them.
     */
    fun memory(messages: List<AiMessage>): List<AiMessage> =
        window(messages, MEMORY_CHARS, fullToolResultTurns = Int.MAX_VALUE)

    /** What one request sends of the conversation (see [FULL_TOOL_RESULT_TURNS], [REQUEST_CHARS]). */
    fun forRequest(messages: List<AiMessage>): List<AiMessage> = forRequest(messages, turnsForRequest(messages))

    /** How many of the newest turns [forRequest] replays of [messages]. */
    fun turnsForRequest(messages: List<AiMessage>): Int =
        turns(window(messages, REQUEST_CHARS, FULL_TOOL_RESULT_TURNS)).size

    /**
     * The request for the newest [turns] turns of [messages], however long they have grown since
     * [turnsForRequest] counted them.
     *
     * One turn's tool loop keeps the same [turns]. A model whose reasoning comes back signed (Claude's
     * thinking blocks) binds each block to every message before it, and rejects a block replayed after
     * any of those messages changed: so within a turn no earlier turn is dropped or re-stubbed, and the
     * reasoning of earlier turns is not replayed at all, since their tool results were stubbed and the
     * system message replaced after it was written.
     */
    fun forRequest(
        messages: List<AiMessage>,
        turns: Int,
    ): List<AiMessage> {
        val replayed =
            turns(messages).takeLast(turns).asReversed().mapIndexed { age, turn ->
                val stubbed = if (age < FULL_TOOL_RESULT_TURNS) turn else turn.map(::stubToolResults)
                if (age == 0) stubbed else stubbed.mapNotNull(::withoutReasoning)
            }
        return replayed.asReversed().flatten()
    }

    /**
     * The newest turns of [messages], counted from the newest, until the next would take the total
     * past [maxChars]. The tool results of all but the last [fullToolResultTurns]
     * turns are stubbed before they are counted.
     */
    fun window(
        messages: List<AiMessage>,
        maxChars: Int,
        fullToolResultTurns: Int,
    ): List<AiMessage> {
        val kept = ArrayDeque<List<AiMessage>>()
        var chars = 0
        for ((age, turn) in turns(messages).asReversed().withIndex()) {
            val replayed = if (age < fullToolResultTurns) turn else turn.map(::stubToolResults)
            chars += replayed.sumOf { it.chars }
            if (age > 0 && chars > maxChars) break
            kept.addFirst(replayed)
        }
        return kept.flatten()
    }

    /**
     * [messages] split before each question. Whatever precedes the first
     * question is the tail of a turn an older window cut, and is dropped.
     */
    private fun turns(messages: List<AiMessage>): List<List<AiMessage>> {
        val turns = mutableListOf<MutableList<AiMessage>>()
        for (message in messages) {
            if (message is AiMessage.User) turns += mutableListOf(message) else turns.lastOrNull()?.add(message)
        }
        return turns
    }

    /** Same id and tool, so the call it answers still pairs up with it. */
    private fun stubToolResults(message: AiMessage): AiMessage =
        if (message is AiMessage.ToolResult && message.output.length > STUB_MAX_CHARS) {
            message.copy(output = stubFor(message.tool))
        } else {
            message
        }

    /** [message] without its reasoning; null when reasoning was all it held. */
    private fun withoutReasoning(message: AiMessage): AiMessage? {
        if (message !is AiMessage.Assistant) return message
        val parts = message.parts.filterNot { it is AiPart.Reasoning }
        return if (parts.isEmpty()) null else message.copy(parts = parts)
    }

    private fun stubFor(tool: String): String = "[Earlier $tool result omitted. Call $tool again if you need it.]"
}
