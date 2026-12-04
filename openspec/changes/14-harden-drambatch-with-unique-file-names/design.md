# Design

## Context

See proposal.md for motivation. `PdfPrintHelper.printDramBatch` downloads `P<i>.PCX`, sleeps through `pauseUnlessCancelled`, sends a fixed `KILL "P*.PCX"` first and never deletes afterwards. `PrintSender.download` sends a file as one block, so a cancel never cuts it. `PrinterConnection.awaitMarker` waits for a marker the printer sends back and closes the connection on timeout (`PrinterErrorCode.TIMEOUT`). `PrinterSession` owns the connection, opens it in `open` and `runAtomic`, and confirms completion in `awaitCompletion`. Cancel closes the transport on the watchdog thread, so after a cancel no byte can be sent on that connection.

## Goals / Non-Goals

**Goals:**
- Name generation, the acknowledgment flow and the cleanup list are plain Kotlin, tested on the JVM with a fake transport (C3).
- No socket or stream is left open on any path (C2).

**Non-Goals:**
- Any change to the Dart API, channel method names or argument maps.
- Querying the printer's file list (`FILES`): leftovers are tracked in memory by the plugin.

## Decisions

- **`DramFiles`** (new plain Kotlin class): `newJobId()` returns a short random id of 4 hex characters (so `J<id>_<n>.PCX` fits 8.3-style names for up to 99 pages); `fileName(jobId, n)`; and the list of files the printer holds that no `KILL` has confirmed yet (`add`, `remove`, `pending`). One instance lives in `PrinterSession` and is passed to the helper. Alternative: random UUID names, rejected because printer filesystems limit name length.
- **Acknowledgment**: after `PrintSender.download`, the helper calls an `acknowledge` callback that writes `OUT "<file base name>"\r\n` and waits for that text with `awaitMarker(marker, writeTimeoutMs)`. A timeout propagates as `TIMEOUT` and the connection is already closed by `awaitMarker`. The sleeps (`pauseUnlessCancelled`) and the `println` lines are removed. The cancel check stays in `PrintSender`.
- **Cleanup on the job's own connection**: a `kill` callback writes `KILL "<file>"\r\n` without the cancel check. `printDramBatch` calls it for the files it downloaded in a `finally` when the job was cancelled or failed while the connection still accepts writes; each deleted file leaves the pending list. When the write fails (a cancel already closed the transport) the file stays in the pending list. On success of the whole job, `PrinterSession` deletes the files after `awaitCompletion`, before it closes the connection; with `confirmCompletion` false there is no confirmation, so the files stay pending until the next open.
- **Leftovers**: `PrinterSession.open` and `runAtomic` send `KILL` for every pending file once the new connection is open and before any job byte; a file leaves the list only after its `KILL` was written. A failure here closes the connection like any other failure of the call.
- **Fixed `KILL "P*.PCX"`** is removed: a wildcard could delete files of other apps on the printer.

## Risks / Trade-offs

- [A cancel closes the transport, so the cancel-time `KILL` may not reach the printer] → the file stays pending and is deleted at the next `openPort` or atomic call (scenario "Leftovers of a failed job").
- [The pending list lives in memory, so it is lost when the app restarts] → the next job uses new names, so a stale file is never printed; it only occupies DRAM until the printer is switched off.
- [A printer that does not answer `OUT`] → the download times out as `TIMEOUT`; the README says `dramBatch` needs a printer that answers `OUT`.

## Assumptions

- The acknowledgment marker is the file base name sent back by `OUT "<name>"`; the printer echoes it as `READY` does today in the probe.
- The job id is generated once per `printPdf` call.
## From the issue: Decisions

### D1. `dramBatch` stays, hardened
Decided: keep it as an explicit strategy.
Why: `DOWNLOAD` without `F,` writes to volatile DRAM and does not wear the flash; it is the only strategy that does not resend pages for several copies. A cut `DOWNLOAD` is what shows `Downloading...`, which the safe-cancel issue prevents.
Discarded: removing it.

### D8. Unique names, acknowledgment and cleanup
Decided: names `J<id>_<n>.PCX`, an `OUT` acknowledgment after each download, deletion when the job ends or is cancelled, and deletion of leftovers at the next open.
Why: fixed names plus fixed sleeps can print a page of an earlier job and overflow the printer's buffer.
Discarded: keeping the sleeps.

## From the issue: Constraints

- C2: Sockets and streams are closed on every path.
- C3: Name generation and the acknowledgment flow are plain Kotlin tested on the JVM with a fake transport.
- C7: Never use `F,` in `DOWNLOAD`.

## From the issue: Code pointers

- `android/src/main/kotlin/com/urbanconnections/printer_flutter/PdfPrintHelper.kt`: `printDramBatch`, with the sleeps, the `println` lines and the fixed `KILL "P*.PCX"`.
- `android/src/main/kotlin/com/urbanconnections/printer_flutter/PrinterConnection.kt`: `awaitMarker`.
- `README.md`: says that `dramBatch` needs a printer that answers `OUT`.

## From the issue: Verification

- On the RT-320 PB, print a multi-page PDF with `dramBatch` and 2 copies: every page prints the right number of times.
- Cancel a `dramBatch` job between pages, print another job, and check no page of the first appears.

Depends-on: #11
Depends-on: #13
Related: #1
