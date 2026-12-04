## MODIFIED Requirements

### Requirement: Pre-buffering rendered PDF pages in TSPL DRAM
When `strategy` is `"dramBatch"`, the native printer helper SHALL render each PDF page to monochrome bytes using PCX encoding with Floyd-Steinberg dithering support (when `enableDithering: true`) and upload each page to printer DRAM before triggering print execution. Each file SHALL have a name unique to the job, `J<id>_<n>.PCX`, and SHALL be downloaded without the `F,` flash prefix.

#### Scenario: Uploading page bitmaps to DRAM with dithering
- **WHEN** PDF is processed with `dramBatch` strategy and `enableDithering: true`
- **THEN** system applies Floyd-Steinberg error diffusion dithering when encoding each page into 1-bit PCX binary format
- **THEN** system downloads `J<id>_<n>.PCX` files into printer DRAM via `DOWNLOAD` commands
- **THEN** system queues `PUTPCX 0,0,"J<id>_<n>.PCX"` commands for continuous printing

#### Scenario: Unique file names per job
- **WHEN** a `dramBatch` job downloads its pages
- **THEN** each file has a name unique to that job, `J<id>_<n>.PCX`
- **THEN** a page of an earlier job is never printed by this job

#### Scenario: No flash prefix
- **WHEN** a page is downloaded
- **THEN** the `DOWNLOAD` command does not use the `F,` flash prefix

## ADDED Requirements

### Requirement: Acknowledgment of every DRAM download
After each page download the system SHALL send `OUT` and wait for the printer's answer before it sends the next page, and SHALL NOT use fixed delays for this. The wait applies whatever the value of `confirmCompletion`.

#### Scenario: Page acknowledged before the next page
- **WHEN** a page finishes downloading
- **THEN** the plugin sends `OUT` and waits for the answer before the next page

#### Scenario: Acknowledgment with confirmCompletion false
- **WHEN** `confirmCompletion` is `false`
- **THEN** `dramBatch` still waits for the acknowledgment of every download
- **THEN** the option only affects the wait at the end of the job

#### Scenario: Download not acknowledged
- **WHEN** a download is not acknowledged within `writeTimeoutMs`
- **THEN** the call fails with `PrinterErrorType.timeout` and the connection closes

### Requirement: Cleanup of DRAM files
The system SHALL delete the files of a `dramBatch` job with `KILL` when the job is confirmed complete and when it is cancelled at a safe boundary, and SHALL delete the files that a failed job left at the start of the next `openPort` or atomic call. The system SHALL NOT send a fixed `KILL "P*.PCX"`.

#### Scenario: Job confirmed complete
- **WHEN** the job is confirmed complete
- **THEN** its files are deleted with `KILL`

#### Scenario: Job cancelled at a safe boundary
- **WHEN** the job is cancelled at a safe boundary
- **THEN** the files it already downloaded are deleted with `KILL` before the connection closes

#### Scenario: Leftovers of a failed job
- **WHEN** a job failed and left files
- **THEN** they are deleted at the start of the next `openPort` or atomic call
