# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.
Reading 16×16 and 25×25 puzzles (numbers 1–25): follow docs/sudoku-app-handoff.md. Keep the existing 10-digit .tflite model; do not train a 25-class model.

## What this is

Thesis prototype: an Android app (Java, single `:app` module, package `com.example.v2_sudoku_acp_android`) that photographs a Sudoku grid (9x9, 16x16 or 25x25), extracts it with OpenCV, reads the digits with a TFLite classifier, and solves it with the **MCAS** C++ solver (multithreaded Ant Colony System + constraint propagation + simulated annealing) through JNI.

## Commands

`gradlew` is checked in without the executable bit, so invoke it through `sh` (or `chmod +x gradlew` first). `local.properties` must point `sdk.dir` at an Android SDK with NDK and CMake 3.22.1 installed.

```bash
sh gradlew assembleDebug            # build APK; also compiles libnative-lib.so via CMake for 4 ABIs
sh gradlew installDebug             # install on a connected device/emulator
sh gradlew lint                     # Android lint
sh gradlew :app:externalNativeBuildDebug   # rebuild only the C++ solverq
sh gradlew testDebugUnitTest --tests "com.example.v2_sudoku_acp_android.ExampleUnitTest"
sh gradlew connectedDebugAndroidTest       # instrumented tests, needs a device
```

The debug APK with all four ABIs is about 180 MB and may not fit on an emulator. Add `-Pandroid.injected.build.abi=arm64-v8a` (what Android Studio does) to build and install only the device's ABI.

### OCR accuracy test

`OcrAccuracyTest` (instrumented, because OpenCV and TFLite need a device) runs `SudokuOcr` over every fixture in `app/src/androidTest/assets/ocr_fixtures/` and logs per-image and total cell accuracy, with each wrong cell classified as false positive, missed, misread or unreadable. Run it after any change to `SudokuOcr` or `DigitRecognizer`:

```bash
sh gradlew installDebug installDebugAndroidTest -Pandroid.injected.build.abi=arm64-v8a
adb shell am instrument -w -e class com.example.v2_sudoku_acp_android.OcrAccuracyTest com.example.v2_sudoku_acp_android.test/androidx.test.runner.AndroidJUnitRunner
adb logcat -d -s OcrAccuracy:I      # the report
```

Prefer this over `connectedDebugAndroidTest`, which uninstalls the app from the device afterwards. The test only fails below `MIN_ACCURACY` (currently 0.0, so it is a report, not a gate).

A fixture is the image exactly as `SolverActivity` receives it plus a same-named `.txt` with the true grid (one row per line, space-separated, `.` for empty). To add one: scan in the app, correct any wrong cells by hand, long-press the Solve button (before solving), then copy the pair out:

```bash
adb pull /sdcard/Android/data/com.example.v2_sudoku_acp_android/files/ocr_fixtures app/src/androidTest/assets/
```

`SolverActivityTest` (also instrumented) launches the solver screen without an image, types in a 9x9 and a 16x16 puzzle and checks the solved board, and checks that invalid boards are rejected. Drop the `-e class ...` argument from the `am instrument` command to run every instrumented test.

The other tests are the template `ExampleUnitTest` / `ExampleInstrumentedTest`.

Toolchain: AGP 8.7.3, Gradle 8.12, Java 11 source level (daemon JVM 21 via foojay), compileSdk/targetSdk 35, minSdk 24, C++17. Dependency versions live in `gradle/libs.versions.toml`; the `tensorflow-lite*` aliases actually resolve to `com.google.ai.edge.litert` artifacts.

## Architecture

### Activity flow

All hand-offs are an image file in `getExternalFilesDir(null)` (lossless PNG for the board images; the camera photo is the camera app's JPEG) plus the intent extras `image_path` and `grid_size` (9/16/25).

- **MainActivity** — launcher. Opens the phone's own camera app (`ActivityResultContracts.TakePicture`, saving to `camera_photo.jpg` through the FileProvider; the photo is then passed to `ProcessingActivity`) or `ProcessingActivity` (gallery pick, passed as a content URI) for a result (the board arrives at its final size, no upscaling), and applies the tunable preview pipeline in `updateImageThreshold()` (normalize, optional median blur, bilateral filter, unsharp mask, optional morphological close, optional invert). The result is kept in memory and written to `captured_sudoku.png` (`saveProcessedImage()`) only when the solver, editor or crop tool opens; that is the file `SolverActivity` reads. Also where `OpenCVLoader.initLocal()` is called.
- **CameraActivity** — *disabled*: the whole file is commented out, as is its manifest entry and its launcher in `MainActivity` (restore steps at the top of the file). The CameraX libraries and `activity_camera.xml` are still in the project. When enabled it is a CameraX `ImageAnalysis` loop for live feedback only: adaptive-thresholds each frame, outlines the largest 4-corner contour on the grayscale frame, and estimates grid size from the median width of child contours (majority vote over the last 20 frames, or a user lock). Capture saves a full-resolution color photo (capped near 12 MP via `ResolutionSelector`, orientation in EXIF, which `Imgcodecs.imread` applies) as `camera_photo.jpg` and returns its path plus the detected size (0 if none). Board selection is then done in `ProcessingActivity`, which preselects that size.
- **ProcessingActivity** — used for both camera and gallery images. Photos with a longest side over 4032 px are shrunk on load (camera apps can save 50–200 MP photos, beyond Android's ~100 MB bitmap limit). `findBoardCandidates` (static, so tests can call it) finds candidate quadrilaterals on a copy reduced to 1000 px (contrast-stretched only if its brightness range is under 100, since stretching normal dim photos breaks detection), adaptive-thresholded with an image-relative block size, gap-closed, using nested contours (`RETR_TREE`) filtered so boxes/cells of a board and inner-edge duplicates are dropped; corners are scaled back to the full photo. The user taps one (the smallest candidate containing the tap wins), a 1000x1000 preview is warped for choosing the grid size and filters. On Finish the board is warped again from the full photo straight to its final size (`boardSizeFor`: 2000/3200/4000 px for 9/16/25, the scale the OCR's pixel-based constants were tuned on; `warpBoard` area-shrinks first), the filters are re-applied with kernels scaled from the preview, the grid lines are drawn, and it is saved as `preprocessed_sudoku.png`.
- **EditImageActivity** + `PaintView` — manual paint/erase touch-up of `captured_sudoku.png` (saved back as PNG).
- **SolverActivity** — hands the image to `SudokuOcr`, shows the result in an editable `GridLayout` of `EditText`s (red for unreadable cells and for values that repeat in a row, column or box), and calls the native solver. Long-pressing a cell shows the 28x28 image that was fed to the model (the main OCR debugging tool); long-pressing Solve exports an OCR test fixture.
- `GalleryActivity` + `QuadrilateralSelectionView` (manual 4-corner selection) are registered in the manifest but nothing launches them; `ProcessingActivity` replaced that path.

### OCR (`SudokuOcr` → `DigitRecognizer`)

`SudokuOcr.readBoard(Mat gray, int n)` has no UI dependencies and returns a per-cell value (`EMPTY`, `UNREADABLE` or the digit) plus the 28x28 model inputs.

`SudokuOcr` itself reads only 9x9 boards, which work well; keep changes for 16x16 and 25x25 out of it. `readBoard` hands those sizes to `LargeGridOcr`, which uses the same thresholding and empty-cell checks (below) but then reads two-digit numbers: it keeps the tallest blob plus a second one of similar height on the same line, merges horizontally overlapping pieces, also tries splitting a single wide blob (touching digits), reads each digit with `DigitRecognizer.probabilities`, and picks the most likely number valid on the board (1-9 for one digit, 10-n for two). Its debug image is the model inputs side by side (56x28 for two digits).

Per cell (`extractDigitForMnist`): 5% inset, Gaussian blur, adaptive threshold (block 49, C 3), `clearBorderBand` zeroes a frame to remove grid lines, a 3x3 morphological open removes specks, then the largest contour passing the area/size/aspect filters is taken as the digit. Empty cells are decided here, before the model runs, by three checks whose cutoffs are the constants at the top of the class: minimum blob height, a grid-line test (blob starts at the blanked frame and spans most of that edge), and minimum grey-level contrast between the blob and the paper. The surviving blob is scaled to fit 20px and centered on a 28x28 black canvas (MNIST layout, white digit on black).

`DigitRecognizer` loads the model named by `MODEL_FILE` from `app/src/main/assets/` (several `.tflite` iterations are kept there; only that constant decides which one is used), feeds 28x28 float32 in [0,1], expects a 10-class output, and returns -1 below `CONFIDENCE_THRESHOLD`, which the UI renders as a red `NA`.

The threshold constants here have been tuned by hand across several commits (Otsu was tried and reverted because of ghost digits); the commented-out blocks are that history. Each was fixed against a single photo, so re-run the accuracy test rather than judging a change on one image.

### Native solver (`app/src/main/cpp/`)

`CMakeLists.txt` builds `native-lib` from `native-lib.cpp` plus everything globbed from `src/*.cpp` except `solvermain.cpp` (the desktop CLI `main`). New files dropped into `src/` are compiled automatically.

`native-lib.cpp` exposes one function, `SolverActivity.solveSudokuNative(String puzzle, int algorithm, int threads)`. The JNI symbol name encodes the Java package and class, so renaming either breaks linking at runtime. It builds a `Board`, picks a `SudokuSolver` implementation, and runs it with a hardcoded 10 s timeout and hardcoded ACS parameters:

| `algorithm` | Class | Notes |
|---|---|---|
| 0 | `SudokuAntSystem` | single-colony ACS |
| 1 | `BacktrackSearch` | exact baseline |
| 2 | `ParallelSudokuAntSystem` | MCAS, one colony per thread, with inter-colony communication and SA; what the app uses (4 threads) |

**Puzzle string contract** (`Board::Board(const string&)` in `src/board.cpp`): one character per cell, row-major, `.` for empty; the string length selects the order (81 / 256 / 625). The alphabet depends on size and is shared by input and returned solution:

- 9x9: `1`-`9`
- 16x16: `0`-`9` then `a`-`f`, where `0` means value 1
- 25x25: `a`-`y`

The UI works in decimal: every cell holds a number from 1 to n. `SolverActivity.buildPuzzleString()` validates the board (each cell empty or 1..n, no value repeated in a row, column or box; offenders are marked red and the native call is skipped) and `toSolverChar` / `fromSolverChar` translate to and from the alphabet above. An empty return string means failure or timeout.

The solve runs on a single-thread executor; the button and cells are disabled until it returns. The native call cannot be cancelled, so it runs to completion (at most the 10 s timeout) even if the activity is destroyed.

Two-digit reading for 16x16 and 25x25 (`LargeGridOcr`) has only been tested on three clean 16x16 screen captures so far, not on phone photos, handwriting or 25x25 boards.

`Board` holds a `ValueSet` (bitset of candidates) per cell; `SetCell` propagates constraints, which is the "constraint propagation" part of MCAS that both ACS variants rely on.

### Vendored research repo

The rest of `app/src/main/cpp/` is the upstream MCAS research repository copied in wholesale and is not part of the Android build: `scripts/run_general.py` (batch experiment runner), `webapp/` (Flask) and `webapp_improved/` (Vite + React), `vs2017/` (Visual Studio project with checked-in Windows binaries), `instances/` (about 2,700 puzzle files) and `results/` (experiment CSVs). `app/src/main/cpp/README.md` documents how to run those on Windows. Exclude `instances/` and `results/` when searching the tree.

## Existing docs

- `docs/CODE_GUIDE.md` — walkthrough of every active Java file and method, with a call-flow diagram, design decisions and likely review questions. Line links are as of commit 4fc196d; update them when the code moves.
- `app/src/main/cpp/SOLVER_INTEGRATION_README.md` — JNI integration notes; accurate.
- `IMAGE_PROCESSING_DOCUMENTATION.md` — partly stale: it describes a Java backtracking `SudokuSolver`, a `PolygonSelectionView`, and OpenCV 4.13, none of which match the code (solver is native MCAS, OpenCV is 4.10.0). Trust the code over it.
