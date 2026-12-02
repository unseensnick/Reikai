package reikai.presentation.reader.web

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class NovelDocumentGateTest {

    private val gate = NovelDocumentGate()

    @Test
    fun `a report from the new document waits for its ready`() {
        val token = gate.open()

        gate.admitsReport(token) shouldBe false
    }

    @Test
    fun `a report from the new document is heard once it reports ready`() {
        val token = gate.open()
        val _ = gate.markReady(token)

        gate.admitsReport(token) shouldBe true
    }

    @Test
    fun `a reader call from the new document is heard before it reports ready`() {
        val token = gate.open()

        gate.admitsReaderCall(token) shouldBe true
    }

    @Test
    fun `the replaced document is not heard after the next load begins`() {
        val old = gate.open()
        val _ = gate.markReady(old)
        val _ = gate.open()

        gate.admitsReport(old) shouldBe false
    }

    @Test
    fun `the replaced document's ready does not open the gate for the new one`() {
        val old = gate.open()
        val new = gate.open()
        val _ = gate.markReady(old)

        gate.admitsReport(new) shouldBe false
    }

    /** Once the new page is ready only its token opens the gate, so an old report is not heard on its back. */
    @Test
    fun `the replaced document is not heard once the new one is ready`() {
        val old = gate.open()
        val _ = gate.markReady(gate.open())

        gate.admitsReport(old) shouldBe false
    }

    @Test
    fun `a reader call from the replaced document is not heard`() {
        val old = gate.open()
        val _ = gate.open()

        gate.admitsReaderCall(old) shouldBe false
    }

    @Test
    fun `a closed gate hears no report from the document it had`() {
        val t = gate.open()
        val _ = gate.markReady(t)
        gate.close()

        gate.admitsReport(t) shouldBe false
    }

    @Test
    fun `a closed gate hears no reader call from the document it had`() {
        val t = gate.open()
        val _ = gate.markReady(t)
        gate.close()

        gate.admitsReaderCall(t) shouldBe false
    }

    @Test
    fun `a ready after close does not reopen it`() {
        val t = gate.open()
        gate.close()

        gate.markReady(t) shouldBe false
    }

    @Test
    fun `a closed gate is not ready`() {
        val t = gate.open()
        val _ = gate.markReady(t)
        gate.close()

        gate.isReady shouldBe false
    }
}
