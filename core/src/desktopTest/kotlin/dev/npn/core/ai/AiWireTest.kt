package dev.npn.core.ai

import dev.npn.core.db.FtsDocumentEntity
import dev.npn.core.db.TempIndexDb
import dev.npn.core.db.documentEntity
import dev.npn.core.util.EpochClock
import dev.npn.core.util.reason
import dev.npn.core.util.runCatchingCancellable
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import kotlin.test.Test

/**
 * What the app sends each provider and what it makes of the answers, over a local endpoint: every
 * request of a chat with a tool loop, an edit suggestion, a page transcription and the model list,
 * the chat's events, the usage recorded, and how each kind of broken stream ends. Compared with
 * `ai-wire/<provider>.json`; `NPN_WIRE_GOLDEN=1` rewrites those files, to review as a change to
 * what a provider is sent.
 */
class AiWireTest {
    @Test
    fun everyProviderIsSpokenToAsRecorded() =
        runTest {
            for (fixture in WireFixture.ALL) {
                val actual = GOLDEN_JSON.encodeToString(JsonElement.serializer(), sorted(exchange(fixture))) + "\n"
                val file = File("src/desktopTest/resources/ai-wire/${fixture.name}.json")
                if (System.getenv("NPN_WIRE_GOLDEN") == "1") {
                    file.parentFile.mkdirs()
                    file.writeText(actual)
                } else {
                    withClue("${file.name} (NPN_WIRE_GOLDEN=1 rewrites it)") { actual shouldBe file.readText() }
                }
            }
        }

    private suspend fun exchange(fixture: WireFixture): JsonObject =
        TempIndexDb("npn-ai-wire").use { temp ->
            ScriptedEndpoint().use { endpoint ->
                endpoint.transport().use { transport ->
                    val scene = Scene(fixture, temp, endpoint) { AiRuntime.build(it, transport) }
                    try {
                        scene.play()
                    } finally {
                        scene.facade.close()
                    }
                }
            }
        }

    /** One provider's run, each step against answers of its own, so a failed one shifts none. */
    private class Scene(
        private val fixture: WireFixture,
        private val temp: TempIndexDb,
        private val endpoint: ScriptedEndpoint,
        private val build: (AiConfig) -> AiRuntime,
    ) {
        private val config =
            AiConfig(
                enabled = true,
                provider = fixture.provider,
                baseUrl = if (fixture.provider.editableBaseUrl) "http://models.test:9" else "",
                apiKey = if (fixture.provider.acceptsApiKey) "sk-test" else "",
                model = fixture.model,
                reasoningAssistant = fixture.reasoningAssistant,
            )
        private val usage = mutableListOf<AiUsageRecord>()
        private var firstTools: JsonElement? = null
        private val ledger =
            object : AiLedger by AiLedger.None {
                override suspend fun record(record: AiUsageRecord) {
                    usage += record
                }
            }
        val facade =
            AiFacadeImpl(
                temp.db,
                temp.deviceDb.keyValueDao(),
                clock = EpochClock { NOW },
                ledger = ledger,
                runtimes = AiRuntimeCache(build),
            ) { config }

        suspend fun play(): JsonObject {
            temp.db.documentDao().upsertAll(listOf(documentEntity(DOC, relPath = "scan.pdf")))
            temp.db.ftsDao().upsertContent(FtsDocumentEntity(docId = DOC, content = "Invoice of Acme"))
            val chat = facade.createChatSession().id
            return buildJsonObject {
                put(
                    "chat",
                    step(fixture.toolTurn, fixture.answerTurn("One invoice.")) { ask(chat, "Which invoices?", it) },
                )
                put("chat, next question", step(fixture.answerTurn("Acme.")) { ask(chat, "From whom?", it) })
                put(
                    "edit",
                    step(fixture.reply("""{"add_tags":["invoice"],"fields":{"title":"Acme invoice"}}""")) {
                        it += facade.suggestEdits(DOC, EDIT).suggestion.toString()
                    },
                )
                put(
                    "page",
                    step(fixture.reply("Invoice\nAcme")) {
                        it += facade.ocrEngine.recognizePng(byteArrayOf(1, 2, 3), "eng", null)
                    },
                )
                put(
                    "models",
                    step(*fixture.models.toTypedArray()) {
                        val runtime = build(config)
                        it += runtime.use { built -> built.listModelIds() }.toString()
                    },
                )
                put("failures", failures())
            }
        }

        private suspend fun failures(): JsonObject =
            buildJsonObject {
                val rest = fixture.answerTurn("The rest.").body
                val streams =
                    mapOf(
                        "error in the stream" to fixture.cutOff + fixture.errorFrame,
                        "malformed frame" to fixture.cutOff + fixture.malformedFrame + rest,
                        "cut off" to fixture.cutOff,
                    ).mapValues { (_, body) -> CannedAnswer(body, fixture.streamType) }
                val refused = CannedAnswer("""{"error":{"message":"Rate limit reached"}}""", status = 429)
                for ((name, answer) in streams + ("refused" to refused)) {
                    val session = facade.createChatSession().id
                    val outcome = step(answer) { ask(session, "Which invoices?", it) }
                    val stored = facade.chatTranscriptFor(session).size
                    put(name, JsonObject(outcome - "requests" + ("stored" to JsonPrimitive(stored))))
                }
            }

        private suspend fun ask(
            session: String,
            question: String,
            out: MutableList<String>,
        ) = facade.ask(session, question).collect { out += it.toString() }

        /** Runs [block] against [answers]: what was asked, what came out of it, and what it cost. */
        private suspend fun step(
            vararg answers: CannedAnswer,
            block: suspend (MutableList<String>) -> Unit,
        ): JsonObject {
            endpoint.requests.clear()
            endpoint.answers.clear()
            endpoint.answers.addAll(answers)
            usage.clear()
            val out = mutableListOf<String>()
            val failure = runCatchingCancellable { block(out) }.exceptionOrNull()
            return buildJsonObject {
                put("requests", JsonArray(endpoint.requests.map(::describe)))
                if (failure != null) {
                    // How much of a failing turn arrives before its failure, and is counted, is a race.
                    put("error", steady(failure.reason()))
                    return@buildJsonObject
                }
                put("outcome", JsonArray(out.map { JsonPrimitive(steady(it)) }))
                put(
                    "usage",
                    buildJsonArray {
                        usage.forEach { used ->
                            val estimate = if (used.estimated) ", estimated" else ""
                            val tokens = "${used.inputTokens} in, ${used.outputTokens} out"
                            add(JsonPrimitive("${used.kind}: $tokens$estimate"))
                        }
                    },
                )
            }
        }

        private fun describe(request: WireRequest): JsonElement =
            buildJsonObject {
                put("request", steady("${request.method} ${request.pathAndQuery}"))
                put("headers", JsonObject(request.headers.mapValues { JsonPrimitive(steady(it.value)) }))
                put("body", steady(withToolsOnce(request.body)))
            }

        /** [body] with the tool list named, not repeated, once the first request has shown it. */
        private fun withToolsOnce(body: JsonElement): JsonElement {
            val tools = (body as? JsonObject)?.get("tools") ?: return body
            val seen = firstTools
            if (seen == null) firstTools = tools
            return if (tools == seen) JsonObject(body + ("tools" to AS_BEFORE)) else body
        }

        /** [element] with its random ids and ports named and its long texts cut to their start. */
        private fun steady(element: JsonElement): JsonElement =
            when (element) {
                is JsonObject -> JsonObject(element.mapValues { steady(it.value) })
                is JsonArray -> JsonArray(element.map(::steady))
                is JsonPrimitive -> if (element.isString) JsonPrimitive(steady(element.content)) else element
            }

        private fun steady(text: String): String {
            val named =
                text
                    .replace(UUID, "<uuid>")
                    .replace(RANDOM_CALL_ID, "<call id>")
                    .replace(LOCAL_PORT, "127.0.0.1:<port>")
            return if (named.length <= MAX_TEXT) named else named.take(MAX_TEXT) + "… (${named.length} chars)"
        }
    }

    private companion object {
        const val DOC = "d0c"
        const val MAX_TEXT = 160
        val AS_BEFORE = JsonPrimitive("as in the first request")

        /** 2026-01-02 in UTC, for the prompts' dates. */
        const val NOW = 1_767_348_000_000L

        val EDIT = AiEditRequest(fields = listOf(AiFieldConfig("title")), tags = true)
        val UUID = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")
        val RANDOM_CALL_ID = Regex("call_[0-9a-f]{32}")
        val LOCAL_PORT = Regex("127\\.0\\.0\\.1:\\d+")

        val GOLDEN_JSON = Json { prettyPrint = true }

        /** Keys in alphabetical order: a client may write an object's fields in any. */
        fun sorted(element: JsonElement): JsonElement =
            when (element) {
                is JsonObject -> JsonObject(element.toSortedMap().mapValues { sorted(it.value) })
                is JsonArray -> JsonArray(element.map(::sorted))
                is JsonPrimitive -> element
            }
    }
}
