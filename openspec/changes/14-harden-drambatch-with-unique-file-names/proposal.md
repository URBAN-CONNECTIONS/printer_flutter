# Proposal

## Why

`dramBatch` downloads each page into the printer's memory with fixed names (`P0.PCX`, `P1.PCX`...), waits with fixed `sleep` calls and never deletes the files. A failed job can leave a stale page that a later job prints, and a fixed delay can overflow the printer's buffer.

## What Changes

- Each `dramBatch` job names its files `J<id>_<n>.PCX`, unique to the job.
- After each download the plugin sends `OUT` and waits for the answer before the next page, replacing the fixed sleeps.
- The files are deleted with `KILL` when the job is confirmed complete, or when it is cancelled at a safe boundary.
- Files a failed job left behind are deleted at the start of the next `openPort` or atomic call.
- The `Thread.sleep(200)` and `Thread.sleep(300)` pauses, the `println` debug lines and the fixed `KILL "P*.PCX"` are removed.

## Capabilities

### New Capabilities

None.

### Modified Capabilities

- `pdf-dram-batch-printing`: unique file names, acknowledgment after every download, deletion of the files at the end of the job, when it is cancelled and at the next open.

## Non-goals

- Changing when `dramBatch` is chosen: it stays an explicit choice of the app.
- Using the `F,` flash prefix in `DOWNLOAD`.
- Changing `unifiedRoll` or `pageByPage`.

## Impact

Android Kotlin only (`PdfPrintHelper`, `PrinterSession`, `PrinterConnection` call sites in `PrinterFlutterPlugin`) plus `README.md` and `CHANGELOG.md`. No change to the Dart API or the channel method names and argument maps.
