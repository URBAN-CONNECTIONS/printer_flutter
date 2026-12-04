package com.urbanconnections.printer_flutter

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The download, acknowledge and cleanup order of a `dramBatch` job, over a fake printer link. */
class DramBatchFlowTest {
  private lateinit var watchdog: ScheduledExecutorService
  private val transport = FakeTransport()
  private lateinit var connection: PrinterConnection
  private val files = DramFiles(randomId = { 0xABCD })
  private val page = ByteArray(40) { 'x'.code.toByte() }

  @BeforeTest
  fun setUp() {
    watchdog = Executors.newSingleThreadScheduledExecutor()
    connection = PrinterConnection(transport, watchdog, pollIntervalMs = 5)
    connection.open(1_000)
  }

  @AfterTest
  fun tearDown() {
    watchdog.shutdownNow()
  }

  private fun flow(ackTimeoutMs: Long = 1_000) = DramBatchFlow(
    files = files,
    sender = PrintSender(
      sendText = { connection.write(it.toByteArray(), 1_000) },
      sendBlock = { connection.writeBlock(it, 1_000) },
      checkCancelled = { connection.checkCancelled() },
    ),
    acknowledge = { connection.acknowledgeDownload(it, ackTimeoutMs) },
    kill = { connection.killDownload(it, 1_000) },
  )

  /** The commands that reached the printer, one per line, with the page bytes shown as `<n bytes>`. */
  private fun commands(): List<String> =
    String(transport.written.toByteArray(), Charsets.US_ASCII)
      .replace(Regex("(DOWNLOAD \"[^\"]+\",\\d+,)x+"), "$1<bytes>")
      .split("\r\n")
      .filter { it.isNotEmpty() }

  @Test
  fun everyFileHasTheNameOfTheJobAndNoFlashPrefix() {
    val flow = flow()

    val names = (0 until 3).map { flow.download(it, page) }

    assertEquals(listOf("JABCD_0.PCX", "JABCD_1.PCX", "JABCD_2.PCX"), names)
    commands().filter { it.startsWith("DOWNLOAD") }.forEach {
      assertFalse(it.contains("F,"), it)
    }
  }

  @Test
  fun eachDownloadIsAcknowledgedBeforeTheNextPageIsSent() {
    val flow = flow()

    flow.download(0, page)
    flow.download(1, page)

    assertEquals(
      listOf(
        "DOWNLOAD \"JABCD_0.PCX\",40,<bytes>",
        "OUT \"JABCD_0\"",
        "DOWNLOAD \"JABCD_1.PCX\",40,<bytes>",
        "OUT \"JABCD_1\"",
      ),
      commands(),
    )
  }

  @Test
  fun aDownloadThatIsNotAcknowledgedFailsWithTimeoutAndClosesTheConnection() {
    transport.acknowledge = false
    val flow = flow(ackTimeoutMs = 60)

    val error = assertFailsWith<PrinterException> { flow.download(0, page) }

    assertEquals(PrinterErrorCode.TIMEOUT, error.code)
    assertTrue(transport.closed)
    assertEquals(listOf("JABCD_0.PCX"), files.pending())
  }

  @Test
  fun discardDeletesTheDownloadedFilesWhileTheConnectionTakesWrites() {
    val flow = flow()
    flow.download(0, page)
    flow.download(1, page)

    flow.discard()

    assertEquals(listOf("KILL \"JABCD_0.PCX\"", "KILL \"JABCD_1.PCX\""), commands().filter { it.startsWith("KILL") })
    assertTrue(files.pending().isEmpty())
  }

  @Test
  fun aCancelBetweenPagesSendsNoLaterPageAndKeepsTheFilesPendingWhenTheKillCannotBeWritten() {
    val flow = flow()
    flow.download(0, page)
    connection.cancel()

    assertFailsWith<PrinterException> { flow.download(1, page) }
    flow.discard()

    assertEquals(2, commands().size, "only the first download and its acknowledgment were sent")
    // The page that was refused is listed too: a KILL for a file the printer never got is harmless.
    assertEquals(listOf("JABCD_0.PCX", "JABCD_1.PCX"), files.pending())
  }

  @Test
  fun aFailureBeforeTheFirstPageLeavesNothingToDelete() {
    val flow = flow()

    flow.discard()

    assertTrue(commands().isEmpty())
    assertTrue(files.pending().isEmpty())
  }

  private class FakeTransport : PrinterTransport {
    @Volatile var closed = false

    /** When false the printer never answers `OUT`. */
    @Volatile var acknowledge = true
    val written = ByteArrayOutputStream()
    private val incoming = ConcurrentLinkedQueue<Byte>()
    private val outPattern = Regex("OUT \"([^\"]+)\"\r\n$")

    override fun connect() {}

    override val input: InputStream = object : InputStream() {
      override fun available(): Int {
        if (closed) throw IOException("socket closed")
        return incoming.size
      }

      override fun read(): Int = incoming.poll()?.toInt()?.and(0xFF) ?: -1
    }

    override val output: OutputStream = object : OutputStream() {
      override fun write(b: Int) {
        if (closed) throw IOException("socket closed")
        written.write(b)
        if (acknowledge && b == '\n'.code) {
          val tail = String(written.toByteArray(), Charsets.US_ASCII).takeLast(80)
          outPattern.find(tail)?.let { match -> match.groupValues[1].toByteArray().forEach { incoming.add(it) } }
        }
      }
    }

    override fun close() {
      closed = true
    }
  }
}
