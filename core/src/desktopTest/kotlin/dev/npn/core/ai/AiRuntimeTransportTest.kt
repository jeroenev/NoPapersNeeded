package dev.npn.core.ai

import ai.koog.prompt.dsl.prompt
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.ktor.client.HttpClient
import io.ktor.client.request.HttpRequestPipeline
import io.ktor.http.Url
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.test.runTest
import kotlin.test.Test

/**
 * A host that hands [AiRuntime.build] its own transport sees every call the runtime makes — that
 * is the seam a metering or logging wrapper hangs on — and keeps ownership of that client.
 */
class AiRuntimeTransportTest {
    private fun config(
        provider: AiProvider,
        baseUrl: String = "",
    ) = AiConfig(enabled = true, provider = provider, baseUrl = baseUrl, apiKey = "unused", model = "kimi-k2.6")

    /**
     * One streamed turn. The canned stream suits only some providers' decoders, so how it ends does
     * not matter here; what the transport saw does.
     */
    private suspend fun AiRuntime.sendOneTurn() {
        try {
            executor.executeStreaming(prompt("p") { user("hi") }, model, emptyList()).collect()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        }
    }

    /** A base client whose only plugin records the path of every request it carries. */
    private fun recordingTransport(seen: MutableList<String>): HttpClient =
        HttpClient {
            install("record-paths") {
                requestPipeline.intercept(HttpRequestPipeline.Before) {
                    seen += Url(context.url.buildString()).encodedPath
                }
            }
        }

    @Test
    fun pluginsOnTheSuppliedTransportObserveTheRuntimesCalls() =
        runTest {
            FakeSseGateway.serving { gateway ->
                val seen = mutableListOf<String>()
                recordingTransport(seen).use { transport ->
                    val runtime = AiRuntime.build(config(AiProvider.CUSTOM, gateway.baseUrl), transport)
                    runtime.sendOneTurn()
                    runtime.close()
                    seen shouldContainExactly listOf("/v1/chat/completions")
                    gateway.requestedPaths shouldContainExactly listOf("/v1/chat/completions")
                }
            }
        }

    @Test
    fun providerDecorationLayersOnTopOfTheSuppliedTransport() =
        runTest {
            // OpenCode Go needs its session header; that must not displace what the host installed.
            FakeSseGateway.serving { gateway ->
                val hosts = mutableListOf<String>()
                gateway.redirectingTransport(hosts).use { transport ->
                    val runtime = AiRuntime.build(config(AiProvider.OPENCODE_GO), transport)
                    runtime.sendOneTurn()
                    runtime.close()
                    hosts shouldContainExactly listOf("opencode.ai")
                    gateway.requestedPaths shouldContainExactly listOf("/zen/go/v1/chat/completions")
                }
            }
        }

    @Test
    fun closingTheRuntimeLeavesASuppliedTransportUsable() =
        runTest {
            FakeSseGateway.serving { gateway ->
                val seen = mutableListOf<String>()
                recordingTransport(seen).use { transport ->
                    AiRuntime.build(config(AiProvider.CUSTOM, gateway.baseUrl), transport).close()
                    // The facade rebuilds runtimes on a config change; the host's client must survive that.
                    val second = AiRuntime.build(config(AiProvider.CUSTOM, gateway.baseUrl), transport)
                    second.sendOneTurn()
                    second.close()
                    seen.size shouldBe 1
                }
            }
        }

    @Test
    fun aFixedUrlProviderNeverSendsToALeftoverBaseUrl() =
        runTest {
            // A LAN address typed for Ollama stays in settings, hidden, once a fixed-URL provider is
            // picked. The key entered next must still go to that provider's own host.
            FakeSseGateway.serving { gateway ->
                for (provider in AiProvider.entries.filterNot { it.editableBaseUrl }) {
                    val hosts = mutableListOf<String>()
                    gateway.redirectingTransport(hosts).use { transport ->
                        val runtime = AiRuntime.build(config(provider, "http://192.168.1.20:11434"), transport)
                        runtime.sendOneTurn()
                        runtime.close()
                        hosts.distinct() shouldContainExactly listOf(Url(checkNotNull(provider.defaultBaseUrl)).host)
                    }
                }
            }
        }
}
