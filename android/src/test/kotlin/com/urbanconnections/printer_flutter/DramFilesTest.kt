package com.urbanconnections.printer_flutter

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** Names, ids and the pending list of the files a `dramBatch` job downloads. */
class DramFilesTest {
  @Test
  fun aJobIdIsFourUpperCaseHexCharactersAndTheNamesFollowIt() {
    val files = DramFiles(randomId = { 0x0A1F })

    val id = files.newJobId()

    assertEquals("0A1F", id)
    assertEquals("J0A1F_0.PCX", files.fileName(id, 0))
    assertEquals("J0A1F_99.PCX", files.fileName(id, 99))
    assertTrue(files.fileName(id, 99).length <= 12, "fits an 8.3 name for 100 pages")
  }

  @Test
  fun anIdFromTheRealGeneratorHasTheRightShape() {
    val id = DramFiles().newJobId()

    assertTrue(Regex("[0-9A-F]{4}").matches(id), id)
  }

  @Test
  fun anIdWhoseFilesArePendingIsNotReused() {
    val ids = ArrayDeque(listOf(0x1234, 0x1234, 0x5678))
    val files = DramFiles(randomId = { ids.removeFirst() })
    files.add(files.fileName("1234", 0))

    assertEquals("5678", files.newJobId())
  }

  @Test
  fun pendingKeepsTheOrderAndForgetsRemovedFiles() {
    val files = DramFiles()
    files.add("JAAAA_0.PCX")
    files.add("JAAAA_1.PCX")
    files.add("JAAAA_0.PCX")

    assertEquals(listOf("JAAAA_0.PCX", "JAAAA_1.PCX"), files.pending())
    files.remove("JAAAA_0.PCX")
    assertEquals(listOf("JAAAA_1.PCX"), files.pending())
  }

  @Test
  fun theCommandsUseTheExactNames() {
    assertContentEquals("KILL \"JAAAA_0.PCX\"\r\n".toByteArray(), DramFiles.killCommand("JAAAA_0.PCX"))
    assertContentEquals("OUT \"JAAAA_0\"\r\n".toByteArray(), DramFiles.outCommand("JAAAA_0"))
    assertEquals("JAAAA_0", DramFiles.baseName("JAAAA_0.PCX"))
  }

  @Test
  fun killPendingForgetsAFileOnlyAfterItsKillWasWritten() {
    val files = DramFiles()
    listOf("JAAAA_0.PCX", "JAAAA_1.PCX", "JAAAA_2.PCX").forEach(files::add)
    val killed = mutableListOf<String>()

    assertFailsWith<IllegalStateException> {
      files.killPending {
        if (it == "JAAAA_1.PCX") throw IllegalStateException("closed")
        killed += it
      }
    }

    assertEquals(listOf("JAAAA_0.PCX"), killed)
    assertEquals(listOf("JAAAA_1.PCX", "JAAAA_2.PCX"), files.pending())
  }
}
