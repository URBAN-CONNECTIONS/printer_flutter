package com.urbanconnections.printer_flutter

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.Collections
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The order of open, jobs, close, cancel and reset, on fake transports. */
class PrinterSessionTest {
  private lateinit var watchdog: ScheduledExecutorService
  private val transports = mutableListOf<FakeTransport>()
  private val limits = JobLimits(writeTimeoutMs = 2_000, completionTimeoutMs = 300)

  @BeforeTest
  fun setUp() {
    watchdog = Executors.newSingleThreadScheduledExecutor()
  }

  @AfterTest
  fun tearDown() {
    watchdog.shutdownNow()
  }

  private fun session(
    sleeper: (Long) -> Unit = {},
    closeGraceMs: Long = 0,
    onCancelWindow: () -> Unit = {},
    beforeCancel: () -> Unit = {},
    clock: () -> Long = { 0L },
    probeTimeoutMs: Long = PrinterSession.PROBE_TIMEOUT_MS,
    configure: (FakeTransport) -> Unit = {},
  ) = PrinterSession(
    newConnection = {
      val transport = FakeTransport()
      configure(transport)
      transports.add(transport)
      PrinterConnection(transport, watchdog, pollIntervalMs = 5)
    },
    sleeper = sleeper,
    resetSettleMs = 300,
    closeGraceMs = closeGraceMs,
    onCancelWindow = onCancelWindow,
    beforeCancel = beforeCancel,
    clock = clock,
    probeTimeoutMs = probeTimeoutMs,
  )

  private fun PrinterSession.atomicJob(
    phases: PhaseTimer = PhaseTimer(),
    send: (PrinterConnection) -> Unit = { it.write("JOB".toByteArray(), 1_000) },
  ) = runAtomic("AA:BB", 1_000, confirmCompletion = true, limits = limits, phases = phases, send = send)

  /** Runs an atomic call that is cancelled while it sends; [beforeItEnds] runs after the cancel. */
  private fun PrinterSession.cancelledAtomicJob(beforeItEnds: () -> Unit = {}) {
    val error = assertFailsWith<PrinterException> {
      atomicJob {
        cancel()
        beforeItEnds()
        it.write("CUT".toByteArray(), 1_000)
      }
    }
    assertEquals(PrinterErrorCode.CANCELLED, error.code)
  }

  @Test
  fun runJob_withoutAnOpenConnectionFailsWithNotConnected() {
    val session = session()

    val error = assertFailsWith<PrinterException> {
      session.runJob(closePort = false, limits = limits) { it.write("x".toByteArray(), 1_000) }
    }

    assertEquals(PrinterErrorCode.NOT_CONNECTED, error.code)
  }

  @Test
  fun runJob_withClosePortSendsTheRequestWaitsForTheMarkerAndCloses() {
    val session = session { it.autoReply = true }
    session.open("AA:BB", 1_000, resetAfterFailure = false)

    val result = session.runJob(closePort = true, limits = limits) { it.write("JOB".toByteArray(), 1_000) }

    assertEquals("Success", result)
    val transport = transports.single()
    assertContentEquals(
      "JOB".toByteArray() + PrinterSession.COMPLETION_REQUEST,
      transport.written.toByteArray(),
    )
    assertTrue(transport.closed)
  }

  @Test
  fun runJob_cancelledAfterTheLastCheckIsNotReportedAsSuccess() {
    val session = session { it.autoReply = true }
    session.open("AA:BB", 1_000, resetAfterFailure = false)

    val error = assertFailsWith<PrinterException> {
      session.runJob(closePort = false, limits = limits) { session.cancel() }
    }

    assertEquals(PrinterErrorCode.CANCELLED, error.code)
    assertTrue(transports.single().closed)
    // The dead connection is dropped, so the next job says so instead of failing on a closed socket.
    val next = assertFailsWith<PrinterException> {
      session.runJob(closePort = false, limits = limits) { it.write("x".toByteArray(), 1_000) }
    }
    assertEquals(PrinterErrorCode.NOT_CONNECTED, next.code)
  }

  @Test
  fun closePort_cancelledDuringTheGraceWaitEndsWithCancelledAndCloses() {
    lateinit var session: PrinterSession
    session = session(sleeper = { session.cancel() }, closeGraceMs = PrinterSession.CLOSE_GRACE_MS)
    session.open("AA:BB", 1_000, resetAfterFailure = false)

    val error = assertFailsWith<PrinterException> { session.closePort() }

    assertEquals(PrinterErrorCode.CANCELLED, error.code)
    assertTrue(transports.single().closed)
  }

  @Test
  fun shutdown_stopsCallsThatHaveNotStarted() {
    val session = session()

    session.shutdown()

    val error = assertFailsWith<PrinterException> { session.open("AA:BB", 1_000, resetAfterFailure = false) }
    assertEquals(PrinterErrorCode.CANCELLED, error.code)
    assertTrue(transports.isEmpty())
  }

  @Test
  fun runJob_withClosePortAndNoConfirmationWaitsTheGraceTimeThenCloses() {
    val slept = mutableListOf<Long>()
    val session = session(sleeper = { slept.add(it) }, closeGraceMs = PrinterSession.CLOSE_GRACE_MS)
    session.open("AA:BB", 1_000, resetAfterFailure = false)

    val result = session.runJob(closePort = true, limits = limits, confirmCompletion = false) {
      it.write("JOB".toByteArray(), 1_000)
    }

    assertEquals("Success", result)
    assertEquals(PrinterSession.CLOSE_GRACE_MS, slept.sum())
    val transport = transports.single()
    assertContentEquals("JOB".toByteArray(), transport.written.toByteArray()) // no completion request
    assertTrue(transport.closed)
  }

  @Test
  fun runJob_withClosePortByDefaultConfirmsAndDoesNotSleep() {
    val slept = mutableListOf<Long>()
    val session = session(sleeper = { slept.add(it) }, closeGraceMs = PrinterSession.CLOSE_GRACE_MS) {
      it.autoReply = true
    }
    session.open("AA:BB", 1_000, resetAfterFailure = false)

    session.runJob(closePort = true, limits = limits) { it.write("JOB".toByteArray(), 1_000) }

    assertTrue(slept.isEmpty())
    assertContentEquals(
      "JOB".toByteArray() + PrinterSession.COMPLETION_REQUEST,
      transports.single().written.toByteArray(),
    )
    assertTrue(transports.single().closed)
  }

  @Test
  fun runJob_withoutClosePortIgnoresConfirmCompletion() {
    val slept = mutableListOf<Long>()
    val session = session(sleeper = { slept.add(it) })
    session.open("AA:BB", 1_000, resetAfterFailure = false)

    session.runJob(closePort = false, limits = limits, confirmCompletion = false) {
      it.write("JOB".toByteArray(), 1_000)
    }

    assertTrue(slept.isEmpty())
    assertFalse(transports.single().closed)
  }

  @Test
  fun runJob_withoutClosePortKeepsTheConnectionOpen() {
    val session = session()
    session.open("AA:BB", 1_000, resetAfterFailure = false)

    session.runJob(closePort = false, limits = limits) { it.write("JOB".toByteArray(), 1_000) }

    val transport = transports.single()
    assertContentEquals("JOB".toByteArray(), transport.written.toByteArray())
    assertFalse(transport.closed)
  }

  @Test
  fun runJob_whenThePrinterDoesNotAnswerTimesOutAndTheNextJobRunsOnANewConnection() {
    val session = session()
    session.open("AA:BB", 1_000, resetAfterFailure = false)

    val error = assertFailsWith<PrinterException> {
      session.runJob(closePort = true, limits = limits) { it.write("JOB".toByteArray(), 1_000) }
    }
    assertEquals(PrinterErrorCode.TIMEOUT, error.code)
    assertTrue(transports[0].closed)

    // The failed job left no connection behind: a print fails fast, a new open works.
    val notConnected = assertFailsWith<PrinterException> {
      session.runJob(closePort = false, limits = limits) { it.write("x".toByteArray(), 1_000) }
    }
    assertEquals(PrinterErrorCode.NOT_CONNECTED, notConnected.code)
    session.open("AA:BB", 1_000, resetAfterFailure = false)
    session.runJob(closePort = false, limits = limits) { it.write("NEXT".toByteArray(), 1_000) }
    assertEquals(2, transports.size)
    assertContentEquals("NEXT".toByteArray(), transports[1].written.toByteArray())
  }

  @Test
  fun open_afterAFailedJobResetsThePrinterBeforeConnectingWhenAsked() {
    val session = session()
    session.open("AA:BB", 1_000, resetAfterFailure = false)
    assertFailsWith<PrinterException> {
      session.runJob(closePort = true, limits = limits) { it.write("JOB".toByteArray(), 1_000) }
    }

    session.open("AA:BB", 1_000, resetAfterFailure = true)

    // transports: the failed job, the reset link, the new connection.
    assertEquals(3, transports.size)
    assertContentEquals(PrinterSession.RESET_COMMAND, transports[1].written.toByteArray())
    assertTrue(transports[1].closed)
    assertTrue(transports[2].written.size() == 0)
    assertFalse(transports[2].closed)
  }

  @Test
  fun open_doesNotResetAfterASuccessfulJob() {
    val session = session { it.autoReply = true }
    session.open("AA:BB", 1_000, resetAfterFailure = false)
    session.runJob(closePort = true, limits = limits) { it.write("JOB".toByteArray(), 1_000) }

    session.open("AA:BB", 1_000, resetAfterFailure = true)

    assertEquals(2, transports.size)
    assertTrue(transports.none { it.written.toByteArray().contentEquals(PrinterSession.RESET_COMMAND) })
  }

  @Test
  fun open_doesNotResetWhenNotAskedEvenAfterAFailure() {
    val session = session()
    session.open("AA:BB", 1_000, resetAfterFailure = false)
    assertFailsWith<PrinterException> {
      session.runJob(closePort = true, limits = limits) { it.write("JOB".toByteArray(), 1_000) }
    }

    session.open("AA:BB", 1_000, resetAfterFailure = false)

    assertEquals(2, transports.size)
  }

  @Test
  fun open_resetsOnlyOnceAfterAFailure() {
    val session = session()
    session.open("AA:BB", 1_000, resetAfterFailure = false)
    assertFailsWith<PrinterException> {
      session.runJob(closePort = true, limits = limits) { it.write("JOB".toByteArray(), 1_000) }
    }
    session.open("AA:BB", 1_000, resetAfterFailure = true)
    assertEquals(3, transports.size)

    session.open("AA:BB", 1_000, resetAfterFailure = true)

    assertEquals(4, transports.size) // only the new connection, no second reset
  }

  @Test
  fun open_whenTheConnectionFailsThrowsNotConnected() {
    val session = session { it.failConnect = true }

    val error = assertFailsWith<PrinterException> {
      session.open("AA:BB", 1_000, resetAfterFailure = false)
    }

    assertEquals(PrinterErrorCode.NOT_CONNECTED, error.code)
    assertTrue(transports.single().closed)
  }

  @Test
  fun cancel_whenNothingIsRunningDoesNotCloseTheIdleConnection() {
    val session = session()
    session.open("AA:BB", 1_000, resetAfterFailure = false)

    session.cancel()

    session.runJob(closePort = false, limits = limits) { it.write("JOB".toByteArray(), 1_000) }
    assertFalse(transports.single().closed)
    assertContentEquals("JOB".toByteArray(), transports.single().written.toByteArray())
  }

  @Test
  fun cancel_duringAJobEndsItWithCancelledAndTheNextJobRuns() {
    val session = session { it.blockWrites = true }
    session.open("AA:BB", 1_000, resetAfterFailure = false)
    val started = CountDownLatch(1)
    val failure = AtomicReference<Throwable?>()
    val worker = thread {
      try {
        session.runJob(closePort = false, limits = limits) {
          started.countDown()
          it.write("JOB".toByteArray(), 5_000)
        }
      } catch (e: Throwable) {
        failure.set(e)
      }
    }
    assertTrue(started.await(2, TimeUnit.SECONDS))

    session.cancel()
    worker.join(3_000)

    assertEquals(PrinterErrorCode.CANCELLED, (failure.get() as PrinterException).code)
    assertTrue(transports[0].closed)
    session.open("AA:BB", 1_000, resetAfterFailure = false)
    assertEquals(2, transports.size)
  }

  @Test
  fun cancel_whileThePrinterSettlesAfterAResetEndsOpenWithCancelled() {
    lateinit var session: PrinterSession
    var sleeps = 0
    session = session(sleeper = {
      sleeps++
      if (sleeps == 1) session.cancel()
    })
    session.open("AA:BB", 1_000, resetAfterFailure = false)
    assertFailsWith<PrinterException> {
      session.runJob(closePort = true, limits = limits) { it.write("JOB".toByteArray(), 1_000) }
    }
    val before = transports.size

    val error = assertFailsWith<PrinterException> {
      session.open("AA:BB", 1_000, resetAfterFailure = true)
    }

    assertEquals(PrinterErrorCode.CANCELLED, error.code)
    assertEquals(1, sleeps) // the wait ended at once
    assertEquals(before + 1, transports.size) // the reset link only, no new connection
  }

  @Test
  fun cancel_whileTheConnectIsBlockedEndsOpenWithCancelledAndClosesTheLink() {
    val session = session { it.blockConnect = true }
    val failure = AtomicReference<Throwable?>()
    val worker = thread {
      try {
        session.open("AA:BB", 5_000, resetAfterFailure = false)
      } catch (e: Throwable) {
        failure.set(e)
      }
    }
    Thread.sleep(100)

    session.cancel()
    worker.join(3_000)

    assertFalse(worker.isAlive, "open did not end after the cancel")
    assertEquals(PrinterErrorCode.CANCELLED, (failure.get() as PrinterException).code)
    transports.single().awaitClosed()
  }

  @Test
  fun runAtomic_confirmingWritesTheJobAndTheRequestWaitsForTheMarkerAndCloses() {
    val session = session { it.autoReply = true }

    val result = session.runAtomic("AA:BB", 1_000, confirmCompletion = true, limits = limits, phases = PhaseTimer()) {
      it.write("JOB".toByteArray(), 1_000)
    }

    assertEquals("Success", result)
    val transport = transports.single()
    assertContentEquals(
      "JOB".toByteArray() + PrinterSession.COMPLETION_REQUEST,
      transport.written.toByteArray(),
    )
    assertTrue(transport.closed)
  }

  @Test
  fun runAtomic_withoutConfirmationSkipsTheMarkerWaitsTheGraceTimeAndCloses() {
    val slept = mutableListOf<Long>()
    val session = session(sleeper = { slept.add(it) }, closeGraceMs = PrinterSession.CLOSE_GRACE_MS)

    val result = session.runAtomic("AA:BB", 1_000, confirmCompletion = false, limits = limits, phases = PhaseTimer()) {
      it.write("JOB".toByteArray(), 1_000)
    }

    assertEquals("Success", result)
    assertEquals(PrinterSession.CLOSE_GRACE_MS, slept.sum())
    val transport = transports.single()
    assertContentEquals("JOB".toByteArray(), transport.written.toByteArray()) // no completion request
    assertTrue(transport.closed)
  }

  @Test
  fun runAtomic_whenTheConnectionCannotBeOpenedFailsWithNotConnectedAndLeavesNothingOpen() {
    var sent = false
    val session = session { it.failConnect = true }

    val error = assertFailsWith<PrinterException> {
      session.runAtomic("AA:BB", 1_000, confirmCompletion = true, limits = limits, phases = PhaseTimer()) { sent = true }
    }

    assertEquals(PrinterErrorCode.NOT_CONNECTED, error.code)
    assertFalse(sent)
    assertTrue(transports.single().closed)
    // Nothing is left open: a job on the manual connection fails fast.
    val notConnected = assertFailsWith<PrinterException> {
      session.runJob(closePort = false, limits = limits) { it.write("x".toByteArray(), 1_000) }
    }
    assertEquals(PrinterErrorCode.NOT_CONNECTED, notConnected.code)
  }

  @Test
  fun runAtomic_whenTheMarkerNeverArrivesFailsWithTimeoutAfterSendingEverythingAndCloses() {
    val session = session()

    val error = assertFailsWith<PrinterException> {
      session.runAtomic("AA:BB", 1_000, confirmCompletion = true, limits = limits, phases = PhaseTimer()) {
        it.write("JOB".toByteArray(), 1_000)
      }
    }

    assertEquals(PrinterErrorCode.TIMEOUT, error.code)
    val transport = transports.single()
    assertContentEquals(
      "JOB".toByteArray() + PrinterSession.COMPLETION_REQUEST,
      transport.written.toByteArray(),
    )
    assertTrue(transport.closed)
  }

  @Test
  fun runAtomic_cancelDuringTheJobEndsItWithCancelledAndClosesTheConnection() {
    val session = session { it.blockWrites = true }
    val started = CountDownLatch(1)
    val failure = AtomicReference<Throwable?>()
    val worker = thread {
      try {
        session.runAtomic("AA:BB", 1_000, confirmCompletion = true, limits = limits, phases = PhaseTimer()) {
          started.countDown()
          it.write("JOB".toByteArray(), 5_000)
        }
      } catch (e: Throwable) {
        failure.set(e)
      }
    }
    assertTrue(started.await(2, TimeUnit.SECONDS))

    session.cancel()
    worker.join(3_000)

    assertEquals(PrinterErrorCode.CANCELLED, (failure.get() as PrinterException).code)
    assertTrue(transports.single().closed)
  }

  @Test
  fun runAtomic_cancelWhileABlockIsSentFinishesTheBlockSendsNothingAfterAndClosesTheConnection() {
    val session = session()
    val block = ByteArray(PrinterConnection.WRITE_CHUNK_SIZE * 2) { 9 }

    val error = assertFailsWith<PrinterException> {
      session.atomicJob {
        transports.single().onBlockWrite = { session.cancel() }
        it.writeBlock(block, 1_000)
        it.write("PRINT".toByteArray(), 1_000)
      }
    }

    assertEquals(PrinterErrorCode.CANCELLED, error.code)
    val transport = transports.single()
    assertEquals(block.size, transport.written.size()) // the block was not cut, and nothing followed
    transport.awaitClosed()
  }

  @Test
  fun cancel_returnsBeforeASlowCloseEndsAndTheConnectionClosesOnceItDoes() {
    val releaseClose = CountDownLatch(1)
    val session = session {
      it.blockWrites = true
      it.onClose = { releaseClose.await(10, TimeUnit.SECONDS) }
    }
    val started = CountDownLatch(1)
    val failure = AtomicReference<Throwable?>()
    val worker = thread {
      try {
        session.atomicJob { connection ->
          started.countDown()
          connection.write("JOB".toByteArray(), 5_000)
        }
      } catch (e: Throwable) {
        failure.set(e)
      }
    }
    assertTrue(started.await(2, TimeUnit.SECONDS))

    val start = System.nanoTime()
    session.cancel()
    val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)

    assertTrue(elapsedMs < 1_000, "cancel took $elapsedMs ms")
    assertTrue(!transports.single().closed) // the close is still running on the watchdog thread
    releaseClose.countDown()
    worker.join(3_000)
    assertEquals(PrinterErrorCode.CANCELLED, (failure.get() as PrinterException).code)
    transports.single().awaitClosed()
  }

  @Test
  fun runAtomic_whenTheJobFailsClosesTheConnectionAndKeepsTheError() {
    val session = session()

    val error = assertFailsWith<PrinterException> {
      session.runAtomic("AA:BB", 1_000, confirmCompletion = true, limits = limits, phases = PhaseTimer()) {
        throw PrinterException(PrinterErrorCode.CONNECTION_LOST, "lost")
      }
    }

    assertEquals(PrinterErrorCode.CONNECTION_LOST, error.code)
    assertTrue(transports.single().closed)
  }

  @Test
  fun runAtomic_whenTheJobThrowsAnythingElseClosesTheConnection() {
    val session = session()

    assertFailsWith<IllegalStateException> {
      session.runAtomic("AA:BB", 1_000, confirmCompletion = false, limits = limits, phases = PhaseTimer()) {
        throw IllegalStateException("render failed")
      }
    }

    assertTrue(transports.single().closed)
  }

  @Test
  fun runAtomic_takesOverAConnectionLeftOpenByHand() {
    val session = session { it.autoReply = true }
    session.open("AA:BB", 1_000, resetAfterFailure = false)
    assertFalse(transports[0].closed)

    val result = session.runAtomic("AA:BB", 1_000, confirmCompletion = true, limits = limits, phases = PhaseTimer()) {
      it.write("JOB".toByteArray(), 1_000)
    }

    assertEquals("Success", result)
    assertEquals(2, transports.size)
    assertTrue(transports[0].closed)
    assertEquals(0, transports[0].written.size()) // the manual connection carried nothing
    assertContentEquals(
      "JOB".toByteArray() + PrinterSession.COMPLETION_REQUEST,
      transports[1].written.toByteArray(),
    )
    assertTrue(transports[1].closed)
  }

  @Test
  fun runAtomic_recordsEachPhaseAndTakesTheRenderOutOfTheSendTime() {
    var now = 0L
    val phases = PhaseTimer { now }
    val session = session(sleeper = { now += it }, closeGraceMs = 50) { now += 5 } // connect takes 5 ms

    session.runAtomic("AA:BB", 1_000, confirmCompletion = false, limits = limits, phases = phases) {
      now += 20
      phases.add(PrintPhase.RENDER, 20)
      now += 10
      it.write("JOB".toByteArray(), 1_000)
    }

    assertEquals(
      "Atomic print phases: connect=5ms render=20ms send=10ms confirm=50ms",
      phases.formatLine(),
    )
  }

  @Test
  fun runAtomic_aPdfStyleJobShowsTheRenderOfEveryPageAndWritesOnlyCountAsSend() {
    var now = 0L
    val phases = PhaseTimer { now }
    val session = session(sleeper = { now += it }, closeGraceMs = 0) { now += 4 }

    // Like printPdf: render a page, write it, render the next one, write it.
    session.runAtomic("AA:BB", 1_000, confirmCompletion = false, limits = limits, phases = phases) { conn ->
      repeat(2) {
        val page = phases.measureRender {
          now += 30
          "PAGE".toByteArray()
        }
        now += 6
        conn.write(page, 1_000)
      }
    }

    assertEquals(60, phases.millis(PrintPhase.RENDER))
    assertEquals(12, phases.millis(PrintPhase.SEND))
    assertEquals(
      "Atomic print phases: connect=4ms render=60ms send=12ms confirm=0ms",
      phases.formatLine(),
    )
  }

  @Test
  fun runAtomic_aTsplOrRawJobShowsZeroRender() {
    var now = 0L
    val phases = PhaseTimer { now }
    val session = session(sleeper = { now += it }, closeGraceMs = 0)

    // Like sendTspl and sendRawBytes: only a write, nothing is rendered.
    session.runAtomic("AA:BB", 1_000, confirmCompletion = false, limits = limits, phases = phases) {
      now += 9
      it.write("SIZE 72 mm, 40 mm".toByteArray(), 1_000)
    }

    assertEquals(0, phases.millis(PrintPhase.RENDER))
    assertEquals(9, phases.millis(PrintPhase.SEND))
  }

  @Test
  fun measureRender_withoutATimerOnlyRunsTheBlock() {
    val timer: PhaseTimer? = null

    val value = timer.measureRender { 42 }

    assertEquals(42, value)
  }

  @Test
  fun runAtomic_recordsThePhasesReachedWhenItFails() {
    var now = 0L
    val phases = PhaseTimer { now }
    val session = session { now += 7 }

    assertFailsWith<PrinterException> {
      session.runAtomic("AA:BB", 1_000, confirmCompletion = true, limits = limits, phases = phases) {
        now += 3
        throw PrinterException(PrinterErrorCode.CONNECTION_LOST, "lost")
      }
    }

    assertEquals(
      "Atomic print phases: connect=7ms render=0ms send=3ms confirm=0ms",
      phases.formatLine(),
    )
  }

  @Test
  fun runAtomic_aCancelWhileNothingRunsDoesNotAffectTheNextCall() {
    val session = session { it.autoReply = true }

    session.cancel()
    val result = session.runAtomic("AA:BB", 1_000, confirmCompletion = true, limits = limits, phases = PhaseTimer()) {
      it.write("JOB".toByteArray(), 1_000)
    }

    assertEquals("Success", result)
  }

  @Test
  fun runAtomic_inAFifoQueueRunsInOrderAndACancelEndsOnlyTheRunningCall() {
    val session = session { if (transports.isEmpty()) it.blockWrites = true else it.autoReply = true }
    val executor = Executors.newSingleThreadExecutor()
    try {
      val started = CountDownLatch(1)
      val order = Collections.synchronizedList(mutableListOf<String>())

      fun atomic(name: String, onStart: () -> Unit = {}) = executor.submit<String> {
        session.runAtomic("AA:BB", 1_000, confirmCompletion = true, limits = limits, phases = PhaseTimer()) {
          onStart()
          order.add(name)
          it.write(name.toByteArray(), 5_000)
        }
      }

      val first = atomic("A") { started.countDown() }
      assertTrue(started.await(2, TimeUnit.SECONDS))
      val second = atomic("B")
      val third = atomic("C")

      session.cancel()

      val cancelled = assertFailsWith<ExecutionException> { first.get(3, TimeUnit.SECONDS) }
      assertEquals(PrinterErrorCode.CANCELLED, (cancelled.cause as PrinterException).code)
      assertEquals("Success", second.get(3, TimeUnit.SECONDS))
      assertEquals("Success", third.get(3, TimeUnit.SECONDS))

      assertEquals(listOf("A", "B", "C"), order.toList())
      assertEquals(3, transports.size) // each call on its own connection
      assertTrue(transports.all { it.closed })
      assertContentEquals("B".toByteArray() + PrinterSession.COMPLETION_REQUEST, transports[1].written.toByteArray())
      assertContentEquals("C".toByteArray() + PrinterSession.COMPLETION_REQUEST, transports[2].written.toByteArray())
    } finally {
      executor.shutdownNow()
    }
  }

  @Test
  fun runAtomic_aCancelStoppedAtTheBoundaryNeverCancelsTheNextQueuedCall() {
    // The cancel thread is held after it saw call A running and before it flags it. Meanwhile A is
    // released, so the boundary between A and B is crossed while the cancel is still undecided.
    val reachedWindow = CountDownLatch(1)
    val releaseCancel = CountDownLatch(1)
    val firstCancel = AtomicBoolean(true)
    val session = session(
      onCancelWindow = {
        if (firstCancel.compareAndSet(true, false)) {
          reachedWindow.countDown()
          releaseCancel.await(5, TimeUnit.SECONDS)
        }
      },
    ) { it.autoReply = true }
    val executor = Executors.newSingleThreadExecutor()
    try {
      val aStarted = CountDownLatch(1)
      val finishA = CountDownLatch(1)
      val bStarted = CountDownLatch(1)
      val finishB = CountDownLatch(1)
      val executorThread = AtomicReference<Thread>()

      val a = executor.submit<String> {
        session.runAtomic("AA:BB", 1_000, confirmCompletion = true, limits = limits, phases = PhaseTimer()) {
          executorThread.set(Thread.currentThread())
          aStarted.countDown()
          finishA.await(5, TimeUnit.SECONDS)
          it.write("A".toByteArray(), 5_000)
        }
      }
      assertTrue(aStarted.await(2, TimeUnit.SECONDS))
      val b = executor.submit<String> {
        session.runAtomic("AA:BB", 1_000, confirmCompletion = true, limits = limits, phases = PhaseTimer()) {
          bStarted.countDown()
          finishB.await(5, TimeUnit.SECONDS)
          it.write("B".toByteArray(), 5_000)
        }
      }
      val canceller = thread { session.cancel() }
      assertTrue(reachedWindow.await(2, TimeUnit.SECONDS))

      // Let A end. Without the lock B starts now; with it, the end of A waits for the cancel.
      finishA.countDown()
      val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
      while (bStarted.count > 0 && executorThread.get().state != Thread.State.BLOCKED) {
        assertTrue(System.nanoTime() < deadline, "neither B started nor A waited for the cancel")
        Thread.sleep(1)
      }
      releaseCancel.countDown()
      canceller.join(3_000)
      finishB.countDown()

      assertEquals("Success", a.get(3, TimeUnit.SECONDS))
      assertEquals("Success", b.get(3, TimeUnit.SECONDS))
      assertEquals(2, transports.size)
      assertContentEquals("B".toByteArray() + PrinterSession.COMPLETION_REQUEST, transports[1].written.toByteArray())
    } finally {
      releaseCancel.countDown()
      executor.shutdownNow()
    }
  }

  @Test
  fun cancel_heldAfterTheLockNeverClosesTheConnectionOfTheNextCall() {
    // Call A leaves the connection open and ends; call B reuses it. The cancel that saw A running is
    // held after it released the lock, so B starts before the cancel acts on the connection.
    val reachedCancel = CountDownLatch(1)
    val releaseCancel = CountDownLatch(1)
    val session = session(
      beforeCancel = {
        reachedCancel.countDown()
        releaseCancel.await(5, TimeUnit.SECONDS)
      },
    ) { it.autoReply = true }
    session.open("AA:BB", 1_000, resetAfterFailure = false)
    val executor = Executors.newSingleThreadExecutor()
    try {
      val aStarted = CountDownLatch(1)
      val finishA = CountDownLatch(1)
      val bStarted = CountDownLatch(1)
      val finishB = CountDownLatch(1)

      val a = executor.submit<String> {
        session.runJob(closePort = false, limits = limits) {
          aStarted.countDown()
          finishA.await(5, TimeUnit.SECONDS)
        }
      }
      assertTrue(aStarted.await(2, TimeUnit.SECONDS))
      val canceller = thread { session.cancel() }
      assertTrue(reachedCancel.await(2, TimeUnit.SECONDS))
      finishA.countDown()
      assertEquals("Success", a.get(3, TimeUnit.SECONDS))

      val b = executor.submit<String> {
        session.runJob(closePort = false, limits = limits) {
          bStarted.countDown()
          finishB.await(5, TimeUnit.SECONDS)
          it.write("B".toByteArray(), 5_000)
        }
      }
      assertTrue(bStarted.await(2, TimeUnit.SECONDS))
      releaseCancel.countDown()
      canceller.join(3_000)
      assertFalse(canceller.isAlive)
      finishB.countDown()

      assertEquals("Success", b.get(3, TimeUnit.SECONDS))
      assertFalse(transports.single().closed)
      assertContentEquals("B".toByteArray(), transports.single().written.toByteArray())
    } finally {
      releaseCancel.countDown()
      executor.shutdownNow()
    }
  }

  @Test
  fun cancel_stillClosesTheConnectionOfTheCallItSawRunning() {
    val reachedCancel = CountDownLatch(1)
    val releaseCancel = CountDownLatch(1)
    val session = session(
      beforeCancel = {
        reachedCancel.countDown()
        releaseCancel.await(5, TimeUnit.SECONDS)
      },
    ) { it.blockWrites = true }
    val executor = Executors.newSingleThreadExecutor()
    try {
      val started = CountDownLatch(1)
      val call = executor.submit<String> {
        session.runAtomic("AA:BB", 1_000, confirmCompletion = true, limits = limits, phases = PhaseTimer()) {
          started.countDown()
          it.write("A".toByteArray(), 5_000)
        }
      }
      assertTrue(started.await(2, TimeUnit.SECONDS))
      val canceller = thread { session.cancel() }
      assertTrue(reachedCancel.await(2, TimeUnit.SECONDS))
      releaseCancel.countDown()
      canceller.join(3_000)

      val failure = assertFailsWith<ExecutionException> { call.get(3, TimeUnit.SECONDS) }
      assertEquals(PrinterErrorCode.CANCELLED, (failure.cause as PrinterException).code)
    } finally {
      releaseCancel.countDown()
      executor.shutdownNow()
    }
  }

  @Test
  fun runAtomic_aQueuedCallRetriesWhileThePrinterRefusesRightAfterACancelAndSucceeds() {
    // Like the RT-320 PB: for a moment after the cancelled link is closed it refuses connections.
    val now = AtomicLong(0)
    val slept = Collections.synchronizedList(mutableListOf<Long>())
    val session = session(
      sleeper = {
        slept.add(it)
        now.addAndGet(it)
      },
      clock = { now.get() },
    ) {
      if (transports.isEmpty()) {
        it.blockWrites = true
      } else {
        it.failConnect = now.get() < 1_200
        it.autoReply = true
      }
    }
    val executor = Executors.newSingleThreadExecutor()
    try {
      val started = CountDownLatch(1)
      val first = executor.submit<String> {
        session.atomicJob {
          started.countDown()
          it.write("A".toByteArray(), 5_000)
        }
      }
      assertTrue(started.await(2, TimeUnit.SECONDS))
      val phases = PhaseTimer { now.get() }
      val second = executor.submit<String> { session.atomicJob(phases) }

      session.cancel()

      val cancelled = assertFailsWith<ExecutionException> { first.get(3, TimeUnit.SECONDS) }
      assertEquals(PrinterErrorCode.CANCELLED, (cancelled.cause as PrinterException).code)
      assertEquals("Success", second.get(3, TimeUnit.SECONDS))

      // The cancelled call, three refused attempts (0, 500, 1000 ms) and the one that connects.
      assertEquals(5, transports.size)
      assertTrue(transports.all { it.closed })
      assertTrue(transports.subList(1, 4).all { it.written.size() == 0 })
      assertContentEquals(
        "JOB".toByteArray() + PrinterSession.COMPLETION_REQUEST,
        transports.last().written.toByteArray(),
      )
      assertEquals(1_500, slept.sum())
      assertTrue(slept.all { it <= 100 }) // in slices, so a cancel ends the wait
      assertEquals(1_500, phases.millis(PrintPhase.CONNECT)) // the retries are part of connect
    } finally {
      executor.shutdownNow()
    }
  }

  @Test
  fun runAtomic_afterACancelAnUnreachablePrinterIsRetriedUntilTheWindowEndsThenFailsNotConnected() {
    var now = 0L
    var refuse = false
    val session = session(sleeper = { now += it }, clock = { now }) { it.failConnect = refuse }
    session.cancelledAtomicJob()
    refuse = true

    val error = assertFailsWith<PrinterException> { session.atomicJob() }

    assertEquals(PrinterErrorCode.NOT_CONNECTED, error.code)
    assertEquals(5_000, now)
    assertEquals(1 + 11, transports.size) // one attempt every 500 ms from 0 to 5000 ms
    assertTrue(transports.all { it.closed })
  }

  @Test
  fun runAtomic_theRetryWindowStartsWhenTheCancelledCallEnds() {
    var now = 0L
    var refuse = false
    val session = session(sleeper = { now += it }, clock = { now }) {
      it.failConnect = refuse && now < 10_500
      it.autoReply = true
    }
    // The call takes 10 s to end after the cancel; the window counts from its end.
    session.cancelledAtomicJob { now += 10_000 }
    refuse = true

    assertEquals("Success", session.atomicJob())
    assertEquals(3, transports.size)
  }

  @Test
  fun runAtomic_aFailureAfterTheRetryWindowIsAttemptedOnce() {
    var now = 0L
    var refuse = false
    var attemptTakesMs = 0L
    val slept = mutableListOf<Long>()
    val session = session(sleeper = { slept.add(it) }, clock = { now }) {
      now += attemptTakesMs
      it.failConnect = refuse
    }
    session.cancelledAtomicJob()
    refuse = true
    // The call starts inside the window, but its connect fails after it.
    attemptTakesMs = 5_000

    val error = assertFailsWith<PrinterException> { session.atomicJob() }

    assertEquals(PrinterErrorCode.NOT_CONNECTED, error.code)
    assertEquals(2, transports.size)
    assertTrue(transports.all { it.closed })
    assertTrue(slept.isEmpty())
  }

  @Test
  fun runAtomic_withoutACancelledCallAFailedConnectionIsAttemptedOnce() {
    var refuse = false
    val slept = mutableListOf<Long>()
    val session = session(sleeper = { slept.add(it) }) { it.failConnect = refuse }
    session.cancel() // nothing runs: no call was cancelled
    // A call that fails for another reason (no confirmation) opens no retry window.
    val timeout = assertFailsWith<PrinterException> { session.atomicJob() }
    assertEquals(PrinterErrorCode.TIMEOUT, timeout.code)
    refuse = true

    val error = assertFailsWith<PrinterException> { session.atomicJob() }

    assertEquals(PrinterErrorCode.NOT_CONNECTED, error.code)
    assertEquals(2, transports.size)
    assertTrue(slept.isEmpty())
  }

  @Test
  fun runAtomic_aCancelDuringTheRetryWaitEndsItWithCancelled() {
    lateinit var session: PrinterSession
    var refuse = false
    var sleeps = 0
    var sent = false
    session = session(sleeper = {
      sleeps++
      session.cancel()
    }) { it.failConnect = refuse }
    session.cancelledAtomicJob()
    refuse = true

    val error = assertFailsWith<PrinterException> { session.atomicJob { sent = true } }

    assertEquals(PrinterErrorCode.CANCELLED, error.code)
    assertEquals(1, sleeps) // the wait ended at once
    assertEquals(2, transports.size) // no new connection after the cancel
    assertTrue(transports.all { it.closed })
    assertFalse(sent)
  }

  @Test
  fun open_rightAfterACancelledCallIsStillAttemptedOnce() {
    var refuse = false
    val slept = mutableListOf<Long>()
    val session = session(sleeper = { slept.add(it) }) { it.failConnect = refuse }
    session.cancelledAtomicJob()
    refuse = true

    val error = assertFailsWith<PrinterException> {
      session.open("AA:BB", 1_000, resetAfterFailure = false)
    }

    assertEquals(PrinterErrorCode.NOT_CONNECTED, error.code)
    assertEquals(2, transports.size)
    assertTrue(slept.isEmpty())
  }

  /**
   * Runs [call], which must wait the close grace time, and cancels it inside the sleep that brings
   * the time waited to [cancelAtMs]. Checks it ends cancelled with the connection closed, and
   * returns the sleeps it made.
   */
  private fun cancelledInTheGraceWait(cancelAtMs: Long, call: PrinterSession.() -> Unit): List<Long> {
    lateinit var session: PrinterSession
    val slept = mutableListOf<Long>()
    var cancelSent = false
    session = session(
      sleeper = {
        slept.add(it)
        if (!cancelSent && slept.sum() >= cancelAtMs) {
          cancelSent = true
          session.cancel()
        }
      },
      closeGraceMs = PrinterSession.CLOSE_GRACE_MS,
    )

    val error = assertFailsWith<PrinterException> { session.call() }

    assertEquals(PrinterErrorCode.CANCELLED, error.code)
    assertTrue(cancelSent)
    assertTrue(transports.single().closed)
    return slept
  }

  private fun PrinterSession.unconfirmedAtomicJob() {
    runAtomic("AA:BB", 1_000, confirmCompletion = false, limits = limits, phases = PhaseTimer()) {
      it.write("JOB".toByteArray(), 1_000)
    }
  }

  private fun PrinterSession.unconfirmedClosingJob() {
    open("AA:BB", 1_000, resetAfterFailure = false)
    runJob(closePort = true, limits = limits, confirmCompletion = false) {
      it.write("JOB".toByteArray(), 1_000)
    }
  }

  @Test
  fun runAtomic_aCancelDuringTheCloseGraceWaitEndsItWithCancelledAndCutsTheWait() {
    val slept = cancelledInTheGraceWait(cancelAtMs = 1) { unconfirmedAtomicJob() }

    assertEquals(1, slept.size) // the wait ended at once
    assertTrue(slept.sum() < PrinterSession.CLOSE_GRACE_MS)
  }

  @Test
  fun runAtomic_aCancelInTheLastSliceOfTheCloseGraceWaitEndsItWithCancelled() {
    val slept = cancelledInTheGraceWait(cancelAtMs = PrinterSession.CLOSE_GRACE_MS) { unconfirmedAtomicJob() }

    assertEquals(PrinterSession.CLOSE_GRACE_MS, slept.sum())
    assertTrue(slept.size > 1)
  }

  @Test
  fun runJob_aCancelDuringTheCloseGraceWaitEndsItWithCancelledAndCutsTheWait() {
    val slept = cancelledInTheGraceWait(cancelAtMs = 1) { unconfirmedClosingJob() }

    assertEquals(1, slept.size) // the wait ended at once
    assertTrue(slept.sum() < PrinterSession.CLOSE_GRACE_MS)
  }

  @Test
  fun runJob_aCancelInTheLastSliceOfTheCloseGraceWaitEndsItWithCancelled() {
    val slept = cancelledInTheGraceWait(cancelAtMs = PrinterSession.CLOSE_GRACE_MS) { unconfirmedClosingJob() }

    assertEquals(PrinterSession.CLOSE_GRACE_MS, slept.sum())
    assertTrue(slept.size > 1)
  }

  /** A session whose printers answer a probe after [PROBE_ANSWER_MS], later than the short limit. */
  private fun slowPrinterSession(sleeper: (Long) -> Unit = {}, closeGraceMs: Long = 0) =
    session(sleeper = sleeper, closeGraceMs = closeGraceMs, probeTimeoutMs = SHORT_PROBE_MS) {
      it.probeAnswerDelayMs = PROBE_ANSWER_MS
      it.autoReply = true
    }

  private val longLimits = JobLimits(writeTimeoutMs = 2_000, completionTimeoutMs = 5_000)

  private fun PrinterSession.probedAtomicJob(
    mac: String = "AA:BB",
    jobLimits: JobLimits = longLimits,
    send: (PrinterConnection) -> Unit = { it.write("JOB".toByteArray(), 1_000) },
  ) = runAtomic(mac, 1_000, confirmCompletion = true, limits = jobLimits, phases = PhaseTimer(), probe = true, send = send)

  private fun PrinterSession.unprobedAtomicJob(mac: String = "AA:BB", confirmCompletion: Boolean) =
    runAtomic(mac, 1_000, confirmCompletion, longLimits, PhaseTimer(), probe = false) {
      it.write("JOB".toByteArray(), 1_000)
    }

  private fun assertNotReady(call: () -> Unit) {
    val error = assertFailsWith<PrinterException> { call() }
    assertEquals(PrinterErrorCode.PRINTER_NOT_READY, error.code)
  }

  @Test
  fun runAtomic_withTheProbeAsksFirstAndSendsTheJobAfterTheAnswer() {
    val session = session {
      it.probeAnswerDelayMs = 50
      it.autoReply = true
    }
    var answeredBeforeTheJob = false

    val result = session.probedAtomicJob {
      answeredBeforeTheJob = transports.single().probeAnswered
      it.write("JOB".toByteArray(), 1_000)
    }

    assertEquals("Success", result)
    assertTrue(answeredBeforeTheJob)
    assertContentEquals(
      PrinterConnection.PROBE_REQUEST + "JOB".toByteArray() + PrinterSession.COMPLETION_REQUEST,
      transports.single().written.toByteArray(),
    )
    assertTrue(transports.single().closed)
  }

  @Test
  fun runAtomic_withoutAnAnswerToTheProbeSendsNoByteOfTheJobAndCloses() {
    val session = session(probeTimeoutMs = SHORT_PROBE_MS)
    var sent = false

    assertNotReady { session.probedAtomicJob { sent = true } }

    assertFalse(sent)
    assertContentEquals(PrinterConnection.PROBE_REQUEST, transports.single().written.toByteArray())
    assertTrue(transports.single().closed)
  }

  @Test
  fun runAtomic_theProbeWaitsTwoSecondsByDefault() {
    val scheduledLimitsMs = mutableListOf<Long>()
    val recordingWatchdog = object : ScheduledThreadPoolExecutor(1) {
      override fun schedule(command: Runnable, delay: Long, unit: TimeUnit): ScheduledFuture<*> {
        scheduledLimitsMs.add(unit.toMillis(delay))
        return super.schedule(command, delay, unit)
      }
    }
    // Not built with session(), which always passes probeTimeoutMs: this one keeps the default.
    val session = PrinterSession(
      newConnection = { PrinterConnection(FakeTransport(), recordingWatchdog, pollIntervalMs = 5) },
    )

    try {
      assertNotReady { session.probedAtomicJob(jobLimits = JobLimits(2_000, completionTimeoutMs = 20_000)) }
    } finally {
      recordingWatchdog.shutdownNow()
    }

    // The limit to connect, set by the call, and then the limit of the probe.
    assertEquals(listOf(1_000L, 2_000L), scheduledLimitsMs)
  }

  @Test
  fun runAtomic_withTheProbeOffSendsTheJobRightAfterConnecting() {
    val session = session { it.autoReply = true }

    session.unprobedAtomicJob(confirmCompletion = true)

    assertContentEquals(
      "JOB".toByteArray() + PrinterSession.COMPLETION_REQUEST,
      transports.single().written.toByteArray(),
    )
  }

  @Test
  fun runAtomic_theProbeTimeCountsInTheConnectPhase() {
    var now = 0L
    val phases = PhaseTimer { now }
    val session = session {
      it.probeAnswerDelayMs = 0
      it.onProbe = { now += 30 }
    }

    session.runAtomic("AA:BB", 1_000, confirmCompletion = false, limits = limits, phases = phases, probe = true) {
      now += 9
    }

    assertEquals("Atomic print phases: connect=30ms render=0ms send=9ms confirm=0ms", phases.formatLine())
  }

  @Test
  fun runAtomic_aCancelDuringTheProbeEndsItWithCancelledAndSendsNoByteOfTheJob() {
    val asked = CountDownLatch(1)
    val session = session { it.onProbe = { asked.countDown() } }
    val executor = Executors.newSingleThreadExecutor()
    try {
      val call = executor.submit<String> { session.probedAtomicJob() }
      assertTrue(asked.await(2, TimeUnit.SECONDS))

      session.cancel()

      val failure = assertFailsWith<ExecutionException> { call.get(3, TimeUnit.SECONDS) }
      assertEquals(PrinterErrorCode.CANCELLED, (failure.cause as PrinterException).code)
      assertContentEquals(PrinterConnection.PROBE_REQUEST, transports.single().written.toByteArray())
      assertTrue(transports.single().closed)
    } finally {
      executor.shutdownNow()
    }
  }

  @Test
  fun runJob_withoutTheProbeOptionSendsOnlyTheJob() {
    val session = session()
    session.open("AA:BB", 1_000, resetAfterFailure = false)

    session.runJob(closePort = false, limits = limits) { it.write("JOB".toByteArray(), 1_000) }

    assertContentEquals("JOB".toByteArray(), transports.single().written.toByteArray())
  }

  @Test
  fun runJob_withTheProbeAsksBeforeEveryJobOnTheOpenConnection() {
    val session = session { it.probeAnswerDelayMs = 0 }
    session.open("AA:BB", 1_000, resetAfterFailure = false)
    assertEquals(0, transports.single().written.size()) // open does not probe

    repeat(2) {
      session.runJob(closePort = false, limits = limits, probe = true) { it.write("JOB".toByteArray(), 1_000) }
    }

    val one = PrinterConnection.PROBE_REQUEST + "JOB".toByteArray()
    assertContentEquals(one + one, transports.single().written.toByteArray())
    assertFalse(transports.single().closed)
  }

  @Test
  fun runJob_withoutAnAnswerToTheProbeSendsNoByteOfTheJobAndCloses() {
    val session = session(probeTimeoutMs = SHORT_PROBE_MS)
    session.open("AA:BB", 1_000, resetAfterFailure = false)
    var sent = false

    assertNotReady { session.runJob(closePort = false, limits = limits, probe = true) { sent = true } }

    assertFalse(sent)
    assertContentEquals(PrinterConnection.PROBE_REQUEST, transports.single().written.toByteArray())
    assertTrue(transports.single().closed)
    val notConnected = assertFailsWith<PrinterException> {
      session.runJob(closePort = false, limits = limits) { sent = true }
    }
    assertEquals(PrinterErrorCode.NOT_CONNECTED, notConnected.code)
  }

  @Test
  fun probe_afterAnUnconfirmedAtomicJobWaitsUpToTheCompletionLimit() {
    val session = slowPrinterSession()
    session.unprobedAtomicJob(confirmCompletion = false)

    assertEquals("Success", session.probedAtomicJob())
  }

  @Test
  fun probe_afterAConfirmedJobAnUnconfirmedJobOnAnotherPrinterKeepsTheShortLimit() {
    val session = slowPrinterSession()
    session.unprobedAtomicJob(mac = "AA:BB", confirmCompletion = true)
    session.unprobedAtomicJob(mac = "CC:DD", confirmCompletion = false)

    assertNotReady { session.probedAtomicJob(mac = "AA:BB") }
  }

  @Test
  fun probe_findsThePrinterWhateverTheCaseOfItsAddress() {
    val session = slowPrinterSession()
    session.unprobedAtomicJob(mac = "aa:bb", confirmCompletion = false)

    assertEquals("Success", session.probedAtomicJob(mac = "AA:BB"))
  }

  @Test
  fun probe_aConfirmedJobClearsTheMark() {
    val session = slowPrinterSession()
    session.unprobedAtomicJob(confirmCompletion = false)
    session.unprobedAtomicJob(confirmCompletion = true)

    assertNotReady { session.probedAtomicJob() }
  }

  @Test
  fun probe_anAnswerClearsTheMarkEvenWhenTheJobThenFails() {
    val session = slowPrinterSession()
    session.unprobedAtomicJob(confirmCompletion = false)
    assertFailsWith<IllegalStateException> {
      session.probedAtomicJob { throw IllegalStateException("render failed") }
    }

    assertNotReady { session.probedAtomicJob() }
  }

  @Test
  fun probe_aCallThatFailsAtTheProbeKeepsTheMark() {
    val session = slowPrinterSession()
    session.unprobedAtomicJob(confirmCompletion = false)
    assertNotReady { session.probedAtomicJob(jobLimits = JobLimits(2_000, completionTimeoutMs = SHORT_PROBE_MS)) }

    assertEquals("Success", session.probedAtomicJob())
  }

  @Test
  fun probe_aJobThatWasNotFullySentLeavesNoMark() {
    val session = slowPrinterSession()
    assertFailsWith<IllegalStateException> {
      session.runAtomic("AA:BB", 1_000, confirmCompletion = false, limits = longLimits, phases = PhaseTimer()) {
        throw IllegalStateException("render failed")
      }
    }

    assertNotReady { session.probedAtomicJob() }
  }

  @Test
  fun probe_aCancelInTheCloseGraceWaitStillLeavesTheMark() {
    lateinit var session: PrinterSession
    var cancelSent = false
    session = slowPrinterSession(
      sleeper = {
        if (!cancelSent) {
          cancelSent = true
          session.cancel()
        }
      },
      closeGraceMs = 100,
    )
    val cancelled = assertFailsWith<PrinterException> { session.unprobedAtomicJob(confirmCompletion = false) }
    assertEquals(PrinterErrorCode.CANCELLED, cancelled.code)

    assertEquals("Success", session.probedAtomicJob())
  }

  @Test
  fun probe_afterAnUnconfirmedThreeStepJobWaitsUpToTheCompletionLimit() {
    for (closePort in listOf(true, false)) {
      val session = slowPrinterSession()
      session.open("aa:bb", 1_000, resetAfterFailure = false)
      session.runJob(closePort = closePort, limits = longLimits, confirmCompletion = false) {
        it.write("JOB".toByteArray(), 1_000)
      }

      assertEquals("Success", session.probedAtomicJob(), "closePort=$closePort")
    }
  }

  @Test
  fun probe_inTheThreeStepApiUsesAndClearsTheMarkOfTheOpenPrinter() {
    val session = slowPrinterSession()
    session.unprobedAtomicJob(confirmCompletion = false)
    session.open("aa:bb", 1_000, resetAfterFailure = false)

    val result = session.runJob(closePort = true, limits = longLimits, probe = true) {
      it.write("JOB".toByteArray(), 1_000)
    }

    assertEquals("Success", result)
    assertNotReady { session.probedAtomicJob() }
  }

  @Test
  fun closePort_closesTheConnection() {
    val session = session()
    session.open("AA:BB", 1_000, resetAfterFailure = false)

    assertEquals("Success", session.closePort())

    assertTrue(transports.single().closed)
  }

  @Test
  fun open_deletesTheFilesAFailedJobLeftAndForgetsThem() {
    val session = session()
    session.dramFiles.add("JAAAA_0.PCX")
    session.dramFiles.add("JAAAA_1.PCX")

    session.open("AA:BB", 1_000, resetAfterFailure = false)

    assertEquals(
      "KILL \"JAAAA_0.PCX\"\r\nKILL \"JAAAA_1.PCX\"\r\n",
      String(transports.single().written.toByteArray(), Charsets.US_ASCII),
    )
    assertTrue(session.dramFiles.pending().isEmpty())
  }

  @Test
  fun open_keepsTheFilesPendingAndClosesTheConnectionWhenTheKillCannotBeWritten() {
    val session = session { it.failWrites = true }
    session.dramFiles.add("JAAAA_0.PCX")

    val error = assertFailsWith<PrinterException> { session.open("AA:BB", 1_000, resetAfterFailure = false) }

    assertEquals(PrinterErrorCode.CONNECTION_LOST, error.code)
    assertTrue(transports.single().closed)
    assertEquals(listOf("JAAAA_0.PCX"), session.dramFiles.pending())
  }

  @Test
  fun runAtomic_deletesTheLeftoversBeforeAnyByteOfTheJob() {
    val session = session { it.autoReply = true }
    session.dramFiles.add("JAAAA_0.PCX")

    session.atomicJob()

    val written = String(transports.single().written.toByteArray(), Charsets.US_ASCII)
    assertTrue(written.startsWith("KILL \"JAAAA_0.PCX\"\r\nJOB"), written)
    assertTrue(session.dramFiles.pending().isEmpty())
  }

  @Test
  fun runAtomic_deletesTheFilesOfTheJobAfterTheConfirmationAndBeforeClosing() {
    val session = session { it.autoReply = true }

    session.atomicJob { conn ->
      session.dramFiles.add("JBBBB_0.PCX")
      conn.write("JOB".toByteArray(), 1_000)
    }

    val transport = transports.single()
    val written = String(transport.written.toByteArray(), Charsets.US_ASCII)
    assertTrue(written.endsWith("OUT \"ENDLINE\"\r\nKILL \"JBBBB_0.PCX\"\r\n"), written)
    assertTrue(session.dramFiles.pending().isEmpty())
    assertTrue(transport.closed)
  }

  @Test
  fun runJob_withClosePortDeletesTheFilesAfterTheConfirmation() {
    val session = session { it.autoReply = true }
    session.open("AA:BB", 1_000, resetAfterFailure = false)

    session.runJob(closePort = true, limits = limits) {
      session.dramFiles.add("JBBBB_0.PCX")
      it.write("JOB".toByteArray(), 1_000)
    }

    val written = String(transports.single().written.toByteArray(), Charsets.US_ASCII)
    assertTrue(written.endsWith("OUT \"ENDLINE\"\r\nKILL \"JBBBB_0.PCX\"\r\n"), written)
    assertTrue(session.dramFiles.pending().isEmpty())
  }

  @Test
  fun runAtomic_withoutConfirmationKeepsTheFilesPendingUntilTheNextOpen() {
    val session = session { it.autoReply = true }

    session.runAtomic("AA:BB", 1_000, confirmCompletion = false, limits = limits, phases = PhaseTimer()) {
      session.dramFiles.add("JBBBB_0.PCX")
      it.write("JOB".toByteArray(), 1_000)
    }

    assertFalse(String(transports.single().written.toByteArray(), Charsets.US_ASCII).contains("KILL"))
    assertEquals(listOf("JBBBB_0.PCX"), session.dramFiles.pending())

    session.open("AA:BB", 1_000, resetAfterFailure = false)

    assertEquals("KILL \"JBBBB_0.PCX\"\r\n", String(transports.last().written.toByteArray(), Charsets.US_ASCII))
    assertTrue(session.dramFiles.pending().isEmpty())
  }

  @Test
  fun runAtomic_withoutConfirmationStillWaitsForTheAcknowledgmentOfEveryDownload() {
    val session = session { it.autoAckOut = true }

    session.runAtomic("AA:BB", 1_000, confirmCompletion = false, limits = limits, phases = PhaseTimer()) {
      it.acknowledgeDownload("JBBBB_0.PCX", 1_000)
    }

    assertTrue(String(transports.single().written.toByteArray(), Charsets.US_ASCII).startsWith("OUT \"JBBBB_0\"\r\n"))
  }

  @Test
  fun runAtomic_withoutConfirmationFailsWithTimeoutWhenADownloadIsNotAcknowledged() {
    val session = session()

    val error = assertFailsWith<PrinterException> {
      session.runAtomic("AA:BB", 1_000, confirmCompletion = false, limits = limits, phases = PhaseTimer()) {
        it.acknowledgeDownload("JBBBB_0.PCX", 50)
      }
    }

    assertEquals(PrinterErrorCode.TIMEOUT, error.code)
    assertTrue(transports.single().closed)
  }

  @Test
  fun runAtomic_aKillThatCannotBeWrittenAfterTheConfirmationDoesNotFailTheJob() {
    val session = session {
      it.autoReply = true
      it.failWritesAfterCompletion = true
    }

    val result = session.atomicJob { conn ->
      session.dramFiles.add("JBBBB_0.PCX")
      conn.write("JOB".toByteArray(), 1_000)
    }

    assertEquals("Success", result)
    assertEquals(listOf("JBBBB_0.PCX"), session.dramFiles.pending())
    assertTrue(transports.single().closed)
  }

  @Test
  fun runAtomic_waitsTheGraceTimeAfterTheKillBeforeTheConnectionCloses() {
    val slept = mutableListOf<Long>()
    val session = session(sleeper = { slept.add(it) }, closeGraceMs = PrinterSession.CLOSE_GRACE_MS) {
      it.autoReply = true
    }

    session.atomicJob { conn ->
      session.dramFiles.add("JBBBB_0.PCX")
      conn.write("JOB".toByteArray(), 1_000)
    }

    assertTrue(String(transports.single().written.toByteArray(), Charsets.US_ASCII).contains("KILL \"JBBBB_0.PCX\"\r\n"))
    assertEquals(PrinterSession.CLOSE_GRACE_MS, slept.sum())
    assertTrue(transports.single().closed)
  }

  @Test
  fun runAtomic_aCancelDuringTheGraceTimeAfterTheKillIsReported() {
    lateinit var session: PrinterSession
    session = session(sleeper = { session.cancel() }, closeGraceMs = PrinterSession.CLOSE_GRACE_MS) {
      it.autoReply = true
    }

    val error = assertFailsWith<PrinterException> {
      session.atomicJob { conn ->
        session.dramFiles.add("JBBBB_0.PCX")
        conn.write("JOB".toByteArray(), 1_000)
      }
    }

    assertEquals(PrinterErrorCode.CANCELLED, error.code)
    assertTrue(session.dramFiles.pending().isEmpty())
  }

  /** In-memory transport whose blocking calls end only when it is closed, like a socket. */
  private class FakeTransport : PrinterTransport {
    @Volatile var closed = false
    @Volatile var failConnect = false
    @Volatile var blockConnect = false
    @Volatile var blockWrites = false

    /** Answers `OUT "<name>"` by sending the name back. */
    @Volatile var autoAckOut = false

    /** Every write fails with an IOException, as a link that dropped. */
    @Volatile var failWrites = false

    /** After it answers the completion request, every later write fails. */
    @Volatile var failWritesAfterCompletion = false

    /** Runs after the first byte of the bytes written, once. Tests cancel from here. */
    @Volatile var onBlockWrite: (() -> Unit)? = null

    /** Runs inside [close], before it marks the transport closed. */
    @Volatile var onClose: () -> Unit = {}

    /** Waits until [close] has run. */
    fun awaitClosed() {
      assertTrue(closedLatch.await(2, TimeUnit.SECONDS), "the transport was not closed")
    }

    /** Answers the completion request the way a TSPL printer does. */
    @Volatile var autoReply = false

    /** Answers the probe after this many milliseconds; null never answers it. */
    @Volatile var probeAnswerDelayMs: Long? = null

    /** true once the answer to the probe is ready to be read. */
    @Volatile var probeAnswered = false

    /** Runs when the whole probe was written. */
    @Volatile var onProbe: () -> Unit = {}
    val written = ByteArrayOutputStream()
    private val incoming = ConcurrentLinkedQueue<Byte>()
    private val closedLatch = CountDownLatch(1)

    override fun connect() {
      if (failConnect) throw IOException("refused")
      if (blockConnect) {
        closedLatch.await(10, TimeUnit.SECONDS)
        throw IOException("socket closed")
      }
    }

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
        if (failWrites) throw IOException("link lost")
        if (blockWrites) {
          closedLatch.await(10, TimeUnit.SECONDS)
          throw IOException("socket closed")
        }
        written.write(b)
        onBlockWrite?.let {
          onBlockWrite = null
          it()
        }
        if (String(written.toByteArray(), Charsets.US_ASCII).endsWith("OUT \"READY\"\r\n")) {
          onProbe()
          answerProbe()
        }
        if (autoAckOut && b == '\n'.code) {
          val tail = String(written.toByteArray(), Charsets.US_ASCII).takeLast(80)
          Regex("OUT \"([^\"]+)\"\r\n$").find(tail)?.let { m -> m.groupValues[1].toByteArray().forEach { incoming.add(it) } }
        }
        if (autoReply && String(written.toByteArray(), Charsets.US_ASCII).endsWith("OUT \"ENDLINE\"\r\n")) {
          "COMPLETED\r\nENDLINE\r\n".toByteArray().forEach { incoming.add(it) }
          if (failWritesAfterCompletion) failWrites = true
        }
      }
    }

    private fun answerProbe() {
      val delayMs = probeAnswerDelayMs ?: return
      val answer = {
        "READY".toByteArray().forEach { incoming.add(it) }
        probeAnswered = true
      }
      if (delayMs == 0L) {
        answer()
      } else {
        thread {
          Thread.sleep(delayMs)
          answer()
        }
      }
    }

    override fun close() {
      onClose()
      closed = true
      closedLatch.countDown()
    }
  }

  private companion object {
    const val SHORT_PROBE_MS = 100L
    const val PROBE_ANSWER_MS = 400L
  }
}
