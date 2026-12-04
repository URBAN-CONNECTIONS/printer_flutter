# Tasks

## 1. DramBatch hardening

- [ ] 1.1 Add `DramFiles` (job id, `J<id>_<n>.PCX` names, pending-file list) and rework `printDramBatch`: unique names, `OUT` acknowledgment after each download with `writeTimeoutMs`, no sleeps, no `println`, no fixed `KILL "P*.PCX"`, no `F,` prefix, cancel/failure cleanup of downloaded files; verify with JVM tests (`DramFilesTest`, `DramBatchFlowTest` with a fake transport) covering names, ack order, timeout, `confirmCompletion` false and cancel.
- [ ] 1.2 Wire the cleanup into `PrinterSession` and `PrinterFlutterPlugin`: delete the job's files after `awaitCompletion`, delete pending leftovers at the start of `open` and `runAtomic`, close the connection on every path; verify with `PrinterSessionTest` cases (leftover killed at next open and atomic call, files killed after confirmation, kept pending when `confirmCompletion` is false or the write fails).
- [ ] 1.3 Document the change: README says `dramBatch` needs a printer that answers `OUT`, `CHANGELOG.md` has an entry; verify with `dart format .`, `flutter analyze` and `flutter test` all clean.
