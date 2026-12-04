package com.urbanconnections.printer_flutter

import kotlin.random.Random

/**
 * The names of the files a `dramBatch` job downloads into the printer's memory, and the list of
 * files the printer still holds because no `KILL` was confirmed for them. Plain Kotlin, no Android
 * types, so it is tested on the JVM. The list lives in memory, so it is lost when the app restarts.
 *
 * Used from the plugin's job thread; the methods are synchronized so a reader on another thread
 * never sees a half-updated list.
 */
class DramFiles(private val randomId: () -> Int = { Random.nextInt(ID_SPACE) }) {
  private val pending = LinkedHashSet<String>()

  /**
   * Returns the id of a new job: [ID_LENGTH] hex characters, so `J<id>_<n>.PCX` fits an 8.3 name for
   * up to 100 pages. An id whose files the printer may still hold is never reused.
   */
  @Synchronized
  fun newJobId(): String {
    while (true) {
      val id = "%0${ID_LENGTH}X".format(randomId().mod(ID_SPACE))
      if (pending.none { it.startsWith("J${id}_") }) return id
    }
  }

  /** The name of page [page] (counted from 0) of job [jobId]. */
  fun fileName(jobId: String, page: Int): String = "J${jobId}_$page.PCX"

  /** Records that the printer holds [file], or may hold it, until a `KILL` for it is written. */
  @Synchronized
  fun add(file: String) {
    pending.add(file)
  }

  /** Forgets [file]: its `KILL` was written. */
  @Synchronized
  fun remove(file: String) {
    pending.remove(file)
  }

  /** A copy of the files that no `KILL` has been written for, in the order they were added. */
  @Synchronized
  fun pending(): List<String> = pending.toList()

  /**
   * Deletes with `KILL` every file of the list, one by one, and forgets each one right after its
   * `KILL` was written. [kill] throws when it cannot write: the files not killed yet stay in the
   * list and the exception goes up.
   */
  fun killPending(kill: (String) -> Unit) {
    for (file in pending()) {
      kill(file)
      remove(file)
    }
  }

  companion object {
    const val ID_LENGTH = 4
    private const val ID_SPACE = 1 shl (4 * ID_LENGTH)

    /** The `OUT` command that makes the printer send [text] back. */
    fun outCommand(text: String): ByteArray = "OUT \"$text\"\r\n".toByteArray(Charsets.US_ASCII)

    /** The `KILL` command that deletes [file] from the printer's memory. */
    fun killCommand(file: String): ByteArray = "KILL \"$file\"\r\n".toByteArray(Charsets.US_ASCII)

    /** The name of [file] without its extension: what the printer sends back to acknowledge it. */
    fun baseName(file: String): String = file.substringBeforeLast('.')
  }
}

/**
 * Asks the printer to send back the base name of [file] and waits for it, at most [timeoutMs]:
 * the printer answers `OUT` only after it processed the `DOWNLOAD` before it. A printer that does
 * not answer in time fails with [PrinterErrorCode.TIMEOUT] and the connection is closed.
 */
fun PrinterConnection.acknowledgeDownload(file: String, timeoutMs: Long) {
  val name = DramFiles.baseName(file)
  write(DramFiles.outCommand(name), timeoutMs)
  awaitMarker(name, timeoutMs)
}

/**
 * Deletes [file] from the printer's memory. The `KILL` is written like any other write: after a
 * cancel or a close it throws and the file stays on the pending list until the next open or atomic
 * call.
 */
fun PrinterConnection.killDownload(file: String, timeoutMs: Long) {
  write(DramFiles.killCommand(file), timeoutMs)
}

/**
 * The downloads of one `dramBatch` job: each file gets a name unique to the job, is sent as one
 * block and acknowledged before the next one. [acknowledge] receives the file name and returns when
 * the printer answered; [kill] deletes a file from the printer. Plain Kotlin, tested with a fake
 * transport.
 */
class DramBatchFlow(
  private val files: DramFiles,
  private val sender: PrintSender,
  private val acknowledge: (String) -> Unit,
  private val kill: (String) -> Unit,
  val jobId: String = files.newJobId(),
) {
  private val downloaded = mutableListOf<String>()

  /**
   * Downloads page [page] and waits for its acknowledgment. The file is on the pending list before
   * the first byte is sent, so a download that is cut still gets deleted later. Returns the name.
   */
  fun download(page: Int, bytes: ByteArray): String {
    val file = files.fileName(jobId, page)
    files.add(file)
    downloaded.add(file)
    sender.download(file, bytes)
    acknowledge(file)
    return file
  }

  /**
   * Deletes the files of this job while the connection still accepts writes. It stops at the first
   * `KILL` that cannot be written (the connection is closed or cancelled): that file and the rest
   * stay on the pending list for the next `openPort` or atomic call.
   */
  fun discard() {
    try {
      for (file in downloaded) {
        kill(file)
        files.remove(file)
      }
    } catch (_: Exception) {
      // The connection cannot take more writes; the files stay pending.
    }
  }
}
