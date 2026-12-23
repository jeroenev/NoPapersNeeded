package dev.npn.core.ai

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf

/**
 * Answers each streamed call with the next of [turns] and keeps what it was asked. Turns are given
 * as flows so one can throw mid-stream rather than only replay a finished answer; [answering] makes
 * them from whole answers.
 */
internal class ScriptedClient(
    private val turns: List<Flow<AiStreamEvent>>,
) : AiClient {
    val requests = mutableListOf<AiRequest>()

    override fun stream(request: AiRequest): Flow<AiStreamEvent> {
        requests += request
        return turns[requests.lastIndex]
    }

    override suspend fun reply(request: AiRequest): AiReply = error("not used")

    override suspend fun models(): List<String> = error("not used")

    override fun close() = Unit

    companion object {
        fun answering(vararg answers: AiMessage.Assistant): ScriptedClient = ScriptedClient(answers.map(::streamed))

        /** [answer] as a client streams it: its text, a sign of life for its calls, then the whole of it. */
        private fun streamed(answer: AiMessage.Assistant): Flow<AiStreamEvent> =
            flowOf(
                AiStreamEvent.of(answer.text),
                AiStreamEvent.Working,
                AiStreamEvent.Completed(AiReply(answer, AiTokenUsage())),
            )
    }
}
