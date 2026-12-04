package dev.npn.core.fs

import dev.npn.core.ocr.OcrSidecarFiles
import dev.npn.core.ocr.writerKeysOf
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import kotlin.test.Test

class AdaptersTest : TempDirTest("npn-adapters-test") {
    @Test
    fun ocrSidecarRoundtripAndListForHash() =
        runTest {
            val ocr = OcrSidecarFiles(fs)
            val hash = "abc123def456"
            ocr.writeOnce(hash, "devA", "{\"pages\":[\"a\"]}")
            ocr.writeOnce(hash, "devB", "{\"pages\":[\"b\"]}")
            ocr.writeOnce("otherhash", "devA", "{}")

            ocr.read(hash, "devA") shouldBe "{\"pages\":[\"a\"]}"
            ocr.writerKeysOf(hash).shouldContainExactlyInAnyOrder("devA", "devB")
            ocr.writerKeysOf("otherhash").shouldContainExactlyInAnyOrder("devA")

            ocr.list() shouldHaveSize 3
        }
}
