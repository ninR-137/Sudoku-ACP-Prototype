# Code Guide: every Java file, explained

This guide walks through each Java file the app runs, plus its two test classes: what the file is for, what every method does, who calls it, why it is written that way, and the questions a reviewer is likely to ask about it.

It complements [PROJECT_DOCUMENTATION.md](../PROJECT_DOCUMENTATION.md), which explains *what the app does* and keeps the change log. This guide explains *the code*. Line links point to the code as of 6 December 2026 (commit `4fc196d`); if a link lands a few lines off after later edits, search for the method name.

**How to study with it:** read section 1 and the diagram first, then the files in the order they run (section 3 follows that order). For each method, open the code next to the explanation. The best test of understanding is the "Likely questions" at the end of each file: answer them out loud before reading the answer.

All Java files live in `app/src/main/java/com/example/v2_sudoku_acp_android/`, tests in `app/src/androidTest/java/com/example/v2_sudoku_acp_android/`.

## Contents

1. [The big picture](#1-the-big-picture)
2. [Patterns used everywhere](#2-patterns-used-everywhere)
3. Files, in the order they run
   - [MainActivity](#mainactivity): home screen, camera/gallery entry, image enhancement
   - [ProcessingActivity](#processingactivity): find the board in the photo and flatten it
   - [EditImageActivity](#editimageactivity) and [PaintView](#paintview): manual touch-up
   - [SolverActivity](#solveractivity): read the grid, let the user correct it, solve it
   - [SudokuOcr](#sudokuocr): reads 9x9 boards
   - [LargeGridOcr](#largegridocr): reads 16x16 and 25x25 boards (two-digit numbers)
   - [DigitRecognizer](#digitrecognizer): the TensorFlow Lite digit model
   - [Where Java ends: native-lib.cpp](#where-java-ends-native-libcpp)
   - [OcrAccuracyTest](#ocraccuracytest) and [SolverActivityTest](#solveractivitytest)
4. [Files that are not used](#4-files-that-are-not-used)
5. [Quick reference: who calls whom](#5-quick-reference-who-calls-whom)

---

## 1. The big picture

The app turns a photo of a Sudoku into a solved grid in four stages: **find** the board, **clean** the image, **read** the digits, **solve**. Each stage is one screen (Activity) or one class.

```mermaid
flowchart TD
    U([User]) -->|Camera or Gallery button| MA[MainActivity]
    MA -->|photo: camera_photo.jpg or gallery URI| PA[ProcessingActivity]
    PA -->|findBoardCandidates, user taps a board,<br/>warpBoard to 2000/3200/4000 px| PA
    PA -->|preprocessed_sudoku.png + grid_size| MA
    MA -->|updateImageThreshold: normalize, blur,<br/>sharpen, close, invert| MA
    MA <-->|captured_sudoku.png| EI[EditImageActivity + PaintView]
    MA -->|Process Grid: captured_sudoku.png + grid_size| SA[SolverActivity]
    SA -->|readBoard| OCR[SudokuOcr]
    OCR -->|n = 9: extractDigitForMnist| DR[DigitRecognizer.recognize]
    OCR -->|n = 16 or 25| LG[LargeGridOcr]
    LG -->|one or two digits per cell| DR2[DigitRecognizer.probabilities]
    DR --> TF[(TFLite model, 28x28 → 10 scores)]
    DR2 --> TF
    SA -->|user corrects, presses Solve:<br/>buildPuzzleString| JNI[native-lib.cpp]
    JNI -->|Board + ParallelSudokuAntSystem, 10 s| MCAS[(MCAS solver, C++)]
    MCAS -->|solution string| SA
```

In words:

1. **MainActivity** opens the phone's camera app or the photo picker.
2. **ProcessingActivity** loads the photo, finds four-cornered outlines that could be the board, lets the user tap one, flattens it to a square, lets the user pick the grid size (9/16/25) and optional filters, and returns a clean square image.
3. **MainActivity** shows the image with a second set of enhancement controls (blur, sharpen, close gaps, invert). The user can also crop, paint over marks (EditImageActivity), or rotate.
4. **SolverActivity** cuts the image into cells and reads each one (SudokuOcr → LargeGridOcr → DigitRecognizer), shows the result in an editable grid, checks it, and sends it to the C++ solver through JNI.

Screens pass data to each other as **an image file plus two intent extras**: `image_path` (where the file is) and `grid_size` (9, 16 or 25). The files are in the app's private storage (`getExternalFilesDir(null)`):

| File | Written by | Read by |
|---|---|---|
| `camera_photo.jpg` | the phone's camera app | ProcessingActivity |
| `preprocessed_sudoku.png` | ProcessingActivity (Finish) | MainActivity |
| `captured_sudoku.png` | MainActivity (`saveProcessedImage`), EditImageActivity, the crop tool | SolverActivity, EditImageActivity, crop tool |
| `ocr_fixtures/board_NxN_<time>.png/.txt` | SolverActivity (long-press Solve) | you, copied into the tests |

---

## 2. Patterns used everywhere

Recognising these once makes every file easier to read.

**OpenCV `Mat`.** A `Mat` is an image (a matrix of pixels) whose memory lives in native C++ code, not in Java. Java's garbage collector does not see that memory, so the code calls `mat.release()` when it is done with one. That is why almost every method ends with a few `release()` calls. A `submat` is a view into part of another `Mat` (no copy); a `clone()` is a full copy.

**Gray, binary, RGB.** Photos are loaded as RGB (3 channels). Most processing uses grayscale (1 channel, 0 = black, 255 = white). Thresholding turns gray into binary (each pixel 0 or 255). The OCR uses `THRESH_BINARY_INV`, so **ink becomes white (255) and paper black (0)**: that is the layout the digit model expects (MNIST: white digit on black).

**Background threads.** Android draws the screen on the main (UI) thread; anything slow there freezes the app, and after about 5 seconds Android shows "App not responding". Slow work (loading a 12 MP photo, warping, solving) runs on a single-thread `ExecutorService`, and the result is handed back with `runOnUiThread(...)`, because only the main thread may touch views.

**Activity results.** One screen opens another and waits for its answer with `registerForActivityResult(...)`, which returns an `ActivityResultLauncher`. The lambda passed to it runs when the other screen finishes. MainActivity has six of these (camera, photo picker, ProcessingActivity, editor, crop tool, permission).

**Cell index.** Cells are numbered row by row: `index = row * n + column`, so `row = index / n`, `column = index % n`. All OCR results and the solver string use this order.

**Special cell values.** `SudokuOcr.EMPTY = -1` (no digit) and `SudokuOcr.UNREADABLE = -2` (something is there, but the model is not sure). Any other value is the number read.

---

## 3. Files, in the order they run

### MainActivity

[MainActivity.java](../app/src/main/java/com/example/v2_sudoku_acp_android/MainActivity.java) · 419 lines · layout `activity_main.xml`

**Role.** The launcher screen and the hub of the app. It starts every other screen, holds the board image between them, and runs the second enhancement pipeline (the sliders and switches under the image). It is also where OpenCV is loaded.

**Uses:** ProcessingActivity, EditImageActivity, SolverActivity, the phone's camera app, the photo picker, the system crop tool. **Used by:** Android (it is the launcher activity in `AndroidManifest.xml`).

**Key fields**

| Field | Meaning |
|---|---|
| `originalWarpedMat` | The board as it came back from ProcessingActivity (or after editing/cropping/rotating). The enhancement always starts from this, so moving a slider never stacks filters. |
| `latestProcessed` | The result of the enhancement, shown on screen and written to `captured_sudoku.png` when another screen needs it. |
| `detectedGridSize` | The grid size the user chose in ProcessingActivity (despite the name, it is chosen, not detected), passed on to SolverActivity. |

**Methods**

- [`onCreate`](../app/src/main/java/com/example/v2_sudoku_acp_android/MainActivity.java#L58) — Sets up the screen: edge-to-edge layout, `OpenCVLoader.initLocal()` (loads OpenCV's native library; nothing OpenCV-related works before this), finds all views, and wires every button and slider. Any slider or switch change calls `updateImageThreshold()`. Camera checks the permission first, then calls `openPhoneCamera()`; Gallery launches the photo picker; Edit, Crop and Process Grid first call `saveProcessedImage()` so the file they open is current. Ends by asking for the camera permission.
- [`rotateImage(clockwise)`](../app/src/main/java/com/example/v2_sudoku_acp_android/MainActivity.java#L159) — Rotates `originalWarpedMat` by 90° with `Core.rotate` and re-runs the enhancement. For a board photographed sideways.
- [`checkCameraPermission`](../app/src/main/java/com/example/v2_sudoku_acp_android/MainActivity.java#L172) / [`showCameraRationaleDialog`](../app/src/main/java/com/example/v2_sudoku_acp_android/MainActivity.java#L182) / [`requestPermissionLauncher`](../app/src/main/java/com/example/v2_sudoku_acp_android/MainActivity.java#L194) — Standard Android permission flow: if not granted, explain why (if Android says to) and ask. The camera permission is needed even though the app uses the phone's camera app, because the manifest declares `CAMERA`, and Android refuses to open the camera app for an app that declares it without having it.
- [`cameraPhotoFile`](../app/src/main/java/com/example/v2_sudoku_acp_android/MainActivity.java#L220) — The path of `camera_photo.jpg`.
- [`openPhoneCamera`](../app/src/main/java/com/example/v2_sudoku_acp_android/MainActivity.java#L225) — Turns that path into a `content://` URI with `FileProvider` (another app may not write to a plain file path of yours) and launches the camera app with `TakePicture`.
- [`takePictureLauncher`](../app/src/main/java/com/example/v2_sudoku_acp_android/MainActivity.java#L235) — When the camera app returns with a saved photo, opens ProcessingActivity with `image_path`.
- [`pickMedia`](../app/src/main/java/com/example/v2_sudoku_acp_android/MainActivity.java#L372) — Photo picker result: opens ProcessingActivity with the image's URI (and permission to read it).
- [`galleryResultLauncher`](../app/src/main/java/com/example/v2_sudoku_acp_android/MainActivity.java#L260) → [`handleProcessingResult`](../app/src/main/java/com/example/v2_sudoku_acp_android/MainActivity.java#L269) — Receives the flattened board from ProcessingActivity (used for both camera and gallery photos, despite the name). Loads it in grayscale into `originalWarpedMat`, stores the grid size, shows the controls, resets the sliders, and runs the enhancement. The image is already at its final size, so it is not enlarged.
- [`updateImageThreshold`](../app/src/main/java/com/example/v2_sudoku_acp_android/MainActivity.java#L298) — **The enhancement pipeline.** On a copy of `originalWarpedMat`:
  1. `normalize` stretches the brightness to the full 0–255 range;
  2. optional median blur (removes salt-and-pepper noise; kernel = slider × 2 + 1, always odd);
  3. bilateral filter (smooths paper texture but keeps edges sharp);
  4. `sharpenMat` (unsharp mask);
  5. optional morphological close (fills small gaps in strokes and lines; kernel = slider + 1);
  6. optional invert.

  The result is shown and kept in `latestProcessed`. It is **not** written to disk here: encoding a 2000–4000 px PNG on every slider movement is slow.
- [`sharpenMat`](../app/src/main/java/com/example/v2_sudoku_acp_android/MainActivity.java#L365) — Unsharp masking: `1.5 × image − 0.5 × blurred image`. Subtracting a blurred copy boosts edges.
- [`processedFile`](../app/src/main/java/com/example/v2_sudoku_acp_android/MainActivity.java#L346) / [`saveProcessedImage`](../app/src/main/java/com/example/v2_sudoku_acp_android/MainActivity.java#L353) — Writes `latestProcessed` to `captured_sudoku.png` (PNG compression level 1: fast, still lossless). Returns false, with a message, if there is nothing to save or the write fails, so callers can stop.
- [`editResultLauncher`](../app/src/main/java/com/example/v2_sudoku_acp_android/MainActivity.java#L247) — After the paint editor saves, reloads its image as the new `originalWarpedMat` and re-runs the enhancement.
- [`startCropIntent`](../app/src/main/java/com/example/v2_sudoku_acp_android/MainActivity.java#L382) / [`cropResultLauncher`](../app/src/main/java/com/example/v2_sudoku_acp_android/MainActivity.java#L410) — Opens the phone's crop tool on `captured_sudoku.png`, square aspect, output at the current size (the reader's settings assume that size). Not every phone has this tool, hence the try/catch. On return, reloads the file.

**Design decisions**

- *Phone camera app instead of the in-app CameraX screen:* better photos (the camera app's processing, HDR, focus) and much less code. The CameraX screen is kept, commented out, in `CameraActivity.java`. See "Camera capture" in the change log.
- *No enlargement:* the board arrives at its final size from ProcessingActivity; enlarging a small image adds no detail. See "Board image quality".
- *PNG, written on demand:* JPEG compression adds artifacts around edges, which is exactly where digits are.

**Weak spots to know:** the edit and crop launchers replace `originalWarpedMat` without releasing the old one, and there is no `onDestroy` releasing `originalWarpedMat`/`latestProcessed` (small native-memory leaks). The enhancement runs on the main thread; on a 4000 px board, moving a slider can feel slow.

**Likely questions**

- *Why are there two sets of filters, here and in ProcessingActivity?* ProcessingActivity's filters are all optional and are applied once when the board is flattened (they can turn it into pure black and white or edges). Here, normalize, bilateral filter and sharpening are always applied, with a few optional toggles, to the final board right before reading. Be ready to say which ones you actually use and why.
- *What does the bilateral filter do that a Gaussian blur doesn't?* It averages only neighbours of similar brightness, so it smooths paper texture without blurring the edge between ink and paper.
- *Why `FileProvider`?* Since Android 7, an app may not hand another app a `file://` path; it must share a `content://` URI with a temporary permission.

---

### ProcessingActivity

[ProcessingActivity.java](../app/src/main/java/com/example/v2_sudoku_acp_android/ProcessingActivity.java) · 622 lines · layout `activity_processing.xml`

**Role.** "Pick your board." Loads the photo, finds every four-cornered outline that could be a Sudoku, lets the user tap one, shows a flattened 1000 px preview to choose the grid size and optional filters, and on **Finish** flattens the board again from the full photo at the size the reader expects. This is the computer-vision heart of image acquisition.

**Uses:** OpenCV. **Used by:** MainActivity (both camera and gallery paths). `findBoardCandidates`, `warpBoard` and `boardSizeFor` are `static` so they can be called from tests without a screen.

**Constants** (top of the class, each with a comment explaining its value)

| Constant | Value | Meaning |
|---|---|---|
| `DETECTION_SIZE` | 1000 | Boards are searched on a copy shrunk to 1000 px: averages out sensor noise and makes the threshold behave the same for any photo size. |
| `MAX_PHOTO_SIDE` | 4032 | Larger photos (50–200 MP) are shrunk to about 12 MP on load; Android cannot display bitmaps over about 100 MB. |
| `PREVIEW_SIZE` | 1000 | Side of the on-screen preview. |
| `MIN_/MAX_BOARD_AREA_FRACTION` | 1.6% / 95% | A board must cover between these fractions of the image. Above 95% it is the image's own edge. |
| `STRETCH_BELOW_RANGE` | 100 | Only very flat (underexposed) images get their contrast stretched. |
| `THRESHOLD_C` | 5 | Adaptive threshold offset for detection. |
| `NESTED_PART_RATIO` / `NESTED_DUPLICATE_RATIO` | 8.0 / 0.8 | Rules for dropping outlines inside other outlines (see `findBoardCandidates`). |

**Fields:** `originalFullMat` (the full photo, RGB), `warpedBaseMat` (1000 px flattened preview), `currentMat` (preview with filters), `boardCorners` (the chosen board's 4 corners in the full photo), `detectedRectangles` (the candidates), plus the filter on/off flags and parameters.

**Methods: loading and detection**

- [`onCreate`](../app/src/main/java/com/example/v2_sudoku_acp_android/ProcessingActivity.java#L95) — Finds views, wires the grid-size buttons, filter buttons, sliders and Finish, sets a touch listener on the transparent overlay above the image (that is how taps on a board are caught), and calls `loadImage()`.
- [`loadImage`](../app/src/main/java/com/example/v2_sudoku_acp_android/ProcessingActivity.java#L166) — On the background thread: loads from `image_path` (camera, `Imgcodecs.imread`, which also applies the photo's EXIF rotation) or from the URI (gallery, via `BitmapFactory`), converts to RGB, and shrinks it if its longest side exceeds 4032 px (with `INTER_AREA`, which averages pixels). Then `detectRectangles()` on the UI thread.
- [`detectRectangles`](../app/src/main/java/com/example/v2_sudoku_acp_android/ProcessingActivity.java#L208) — Converts to gray, calls `findBoardCandidates`, logs one line ("Board detection: image WxH … N candidate(s)", tag `Processing`; the first thing to check when detection fails). If **nothing** was found, it adds the whole image as the only candidate and says so: screenshots and tightly cropped scans have no margin, so the board's outline is the image edge. Then draws the candidates.
- [`findBoardCandidates(gray)`](../app/src/main/java/com/example/v2_sudoku_acp_android/ProcessingActivity.java#L240) — **Board detection.** Step by step:
  1. Shrink to 1000 px (`INTER_AREA`).
  2. If the brightness range (max − min) is under 100, stretch it to 0–255. Only for very flat images: stretching normal dim photos amplifies grain and breaks the outline.
  3. Adaptive threshold, `THRESH_BINARY_INV` (lines become white). The block size is relative to the image (width / 50, odd, at least 11), so it suits any resolution.
  4. Morphological close with a 3×3 cross: joins small gaps in the outer border.
  5. `findContours` with `RETR_TREE`: finds **all** outlines including ones inside others (a board inside a page border, or inside a dark blob).
  6. Keep outlines whose area is 1.6–95% of the image, simplify each with `approxPolyDP` (2% of its perimeter), and keep those with exactly 4 corners that are convex.
  7. **Nesting filter:** an outline inside a larger one is dropped if it is less than 1/8 of that one's area (a box or cell of the board) or at least 80% of it (the inner edge of the same thick border).
  8. Sort largest first and scale the corners back to the full photo's coordinates.
- [`isInside`](../app/src/main/java/com/example/v2_sudoku_acp_android/ProcessingActivity.java#L320) — True if all four corners of one outline are inside another (`pointPolygonTest`).
- [`drawDetectionUI`](../app/src/main/java/com/example/v2_sudoku_acp_android/ProcessingActivity.java#L327) — Draws each candidate in red with a "#1", "#2" label.

**Methods: selection and preview**

- [`handleTap(x, y)`](../app/src/main/java/com/example/v2_sudoku_acp_android/ProcessingActivity.java#L339) — Converts the tap from screen coordinates to image coordinates (inverse of the ImageView's scaling matrix), then picks the **smallest** candidate containing the tap: candidates are sorted largest first, so the last hit wins. That way tapping a board inside a page border picks the board.
- [`sortCorners`](../app/src/main/java/com/example/v2_sudoku_acp_android/ProcessingActivity.java#L392) — Orders 4 corners as top-left, top-right, bottom-right, bottom-left. Top-left has the smallest x + y, bottom-right the largest; top-right has the largest x − y, bottom-left the smallest.
- [`performInitialWarp`](../app/src/main/java/com/example/v2_sudoku_acp_android/ProcessingActivity.java#L361) — Sorts the corners, stores them in `boardCorners`, warps a 1000 px preview in the background, then shows the grid-size picker, filter buttons and Finish. Preselects 16 or 25 if the (disabled) live camera passed a detected size; otherwise 9.
- [`selectGridSize`](../app/src/main/java/com/example/v2_sudoku_acp_android/ProcessingActivity.java#L384) — Stores the size, highlights its button, redraws (the grid overlay depends on it).
- [`setupFilterButtons`](../app/src/main/java/com/example/v2_sudoku_acp_android/ProcessingActivity.java#L143), [`updateButtonState`](../app/src/main/java/com/example/v2_sudoku_acp_android/ProcessingActivity.java#L161), [`resetPipeline`](../app/src/main/java/com/example/v2_sudoku_acp_android/ProcessingActivity.java#L405), [`sliderListener`](../app/src/main/java/com/example/v2_sudoku_acp_android/ProcessingActivity.java#L521), [`show…Sliders`](../app/src/main/java/com/example/v2_sudoku_acp_android/ProcessingActivity.java#L539) — UI plumbing: each filter button toggles a flag and shows the slider(s) for that filter; `activeTool` tells the shared sliders which parameter they control; every change calls `updatePipeline()`.
- [`updatePipeline`](../app/src/main/java/com/example/v2_sudoku_acp_android/ProcessingActivity.java#L411) — Applies the filters to the preview, draws the grid lines on a copy, displays it.
- [`applyFilters(base, scale)`](../app/src/main/java/com/example/v2_sudoku_acp_android/ProcessingActivity.java#L426) — The optional filters, in a fixed order: gray, median blur, adaptive threshold, morphological close, Canny edges, Gaussian blur. `scale` is the final image's size relative to the 1000 px preview: a 5-px kernel on the preview must be about 16 px on a 3200 px board to have the same effect.
- [`scaledOdd`](../app/src/main/java/com/example/v2_sudoku_acp_android/ProcessingActivity.java#L453) — Scales a kernel size and keeps it odd (OpenCV requires odd sizes for blur and threshold windows, so the window has a centre pixel).
- [`drawGridOnMat`](../app/src/main/java/com/example/v2_sudoku_acp_android/ProcessingActivity.java#L499) / [`displayMatNoGrid`](../app/src/main/java/com/example/v2_sudoku_acp_android/ProcessingActivity.java#L515) — Draws n + 1 evenly spaced lines each way; converts a `Mat` to a `Bitmap` for the ImageView.

**Methods: the final board**

- [`boardSizeFor(gridSize)`](../app/src/main/java/com/example/v2_sudoku_acp_android/ProcessingActivity.java#L460) — 2000 px for 9×9, 3200 for 16×16, 4000 for 25×25 (cells of about 220, 200 and 160 px). These are the sizes the reader's pixel-based settings were tuned on.
- [`warpBoard(src, corners, size)`](../app/src/main/java/com/example/v2_sudoku_acp_android/ProcessingActivity.java#L469) — **Perspective correction.** `getPerspectiveTransform` computes the 3×3 matrix that maps the 4 photo corners to the 4 corners of a square; `warpPerspective` applies it, so a board photographed at an angle becomes a flat square. If the board in the photo is larger than the target, the photo is first shrunk with `INTER_AREA`, because `warpPerspective` does not average pixels when shrinking (thin strokes would turn jagged).
- [`saveAndReturn`](../app/src/main/java/com/example/v2_sudoku_acp_android/ProcessingActivity.java#L571) — Finish. In the background: warps the board **again from the full photo** at `boardSizeFor(gridSize)`, re-applies the chosen filters with scaled kernels, burns in the grid lines, converts to gray, saves `preprocessed_sudoku.png`, and returns its path and the grid size to MainActivity.
- [`onDestroy`](../app/src/main/java/com/example/v2_sudoku_acp_android/ProcessingActivity.java#L615) — Stops the executor and releases the three big `Mat`s.

**Design decisions**

- *Shrink to 1000 px for detection, but warp from the full photo:* detection needs only the outline, and a small copy is faster and less noisy; reading digits needs every pixel of detail.
- *`RETR_TREE` + nesting filter instead of "largest outline":* the largest outline is often the page, a table edge or a shadow. See "Board detection in low light" in the change log.
- *Conditional contrast stretch:* a blanket stretch fixed one simulated low-light image but broke 5 of 6 real photos.
- *Whole-image fallback:* added for screenshots and cropped scans (no margin, so no outline inside the image).
- *Grid lines burned in:* on Finish, the same even grid shown in the preview is drawn into the saved image (the code comment says only "as requested"; the reason was not recorded). The lines fall on the cell borders the OCR cuts along, which it then blanks, so they do not reach the digit reader. Be ready to explain this choice or reconsider it.

**Likely questions**

- *What is a perspective transform?* A mapping that takes any four points to any other four points (a homography). It undoes the tilt of the camera, as long as the page is flat.
- *Why `approxPolyDP` with 2% of the perimeter?* Real outlines have hundreds of points with small wiggles; this simplifies them to straight segments, and a board simplifies to 4 corners. 2% is a common tolerance: large enough to ignore wiggles, small enough not to cut real corners.
- *What happens on a curved page?* The warp assumes a flat page, so on a bowed page the cells are not quite even. The OCR has a grid-line check for that (see SudokuOcr), and "cut cells along detected grid lines" is an open action point.

---

### EditImageActivity

[EditImageActivity.java](../app/src/main/java/com/example/v2_sudoku_acp_android/EditImageActivity.java) · 110 lines · layout `activity_edit_image.xml`

**Role.** A simple paint screen to fix the board by hand before reading: paint black to repair a broken digit, paint white to erase a stain or stray mark. **Used by:** MainActivity (pencil button). **Uses:** PaintView.

**Methods**

- [`onCreate`](../app/src/main/java/com/example/v2_sudoku_acp_android/EditImageActivity.java#L32) — Loads the image named by `image_path` into the PaintView and wires the controls: mode (paint ↔ zoom/pan), colour (black ↔ white), brush size slider, undo and save. Starts in paint mode, black, 20 px brush.
- [`saveAndFinish`](../app/src/main/java/com/example/v2_sudoku_acp_android/EditImageActivity.java#L95) — Writes the edited bitmap back over the same file as PNG and returns its path to MainActivity.

**Likely question:** *Doesn't editing the image defeat automatic recognition?* It is a fallback for damaged paper; the normal path needs no editing, and wrong cells can also be corrected directly in the solver grid.

---

### PaintView

[PaintView.java](../app/src/main/java/com/example/v2_sudoku_acp_android/PaintView.java) · 168 lines

**Role.** A custom `View` that shows a bitmap and lets the user draw on it, zoom and pan, and undo. **Used by:** EditImageActivity (declared in its layout).

**How it works.** It keeps a mutable copy of the image (`bitmap`) and a `Canvas` that draws into that bitmap. `drawMatrix` holds the current zoom and pan; on screen, the bitmap is drawn through that matrix. A finger position on screen is converted back to bitmap coordinates with the **inverse** matrix, so strokes land in the right place however far you have zoomed.

**Methods**

- [Constructor](../app/src/main/java/com/example/v2_sudoku_acp_android/PaintView.java#L39) — Configures the brush (round, anti-aliased stroke) and the two gesture detectors (pinch and scroll).
- [`setImage`](../app/src/main/java/com/example/v2_sudoku_acp_android/PaintView.java#L51) — Copies the bitmap as mutable (a decoded bitmap is read-only), creates the drawing canvas, clears undo.
- [`getBitmap`](../app/src/main/java/com/example/v2_sudoku_acp_android/PaintView.java#L58), [`setMode`](../app/src/main/java/com/example/v2_sudoku_acp_android/PaintView.java#L62), [`setColor`](../app/src/main/java/com/example/v2_sudoku_acp_android/PaintView.java#L66), [`setStrokeWidth`](../app/src/main/java/com/example/v2_sudoku_acp_android/PaintView.java#L71) — Simple accessors.
- [`saveUndoState`](../app/src/main/java/com/example/v2_sudoku_acp_android/PaintView.java#L83) / [`undo`](../app/src/main/java/com/example/v2_sudoku_acp_android/PaintView.java#L75) — Before each stroke, pushes a full copy of the bitmap on a stack (at most 10); undo pops it back.
- [`onDraw`](../app/src/main/java/com/example/v2_sudoku_acp_android/PaintView.java#L93) — Draws the bitmap through `drawMatrix`.
- [`onTouchEvent`](../app/src/main/java/com/example/v2_sudoku_acp_android/PaintView.java#L104) — In zoom mode, passes the touch to the gesture detectors; in paint mode, to `handlePaintTouch`.
- [`handlePaintTouch`](../app/src/main/java/com/example/v2_sudoku_acp_android/PaintView.java#L122) — Down: save undo state and start a path. Move: draw a line segment from the last point to this one into the bitmap. Up: finish.
- [`ScaleListener`](../app/src/main/java/com/example/v2_sudoku_acp_android/PaintView.java#L150) / [`GestureListener`](../app/src/main/java/com/example/v2_sudoku_acp_android/PaintView.java#L160) — Pinch zooms around the fingers' midpoint; dragging pans.

**Weak spot:** each undo step is a full copy of the bitmap. A 3200 px board is about 41 MB per copy, so 10 undo steps can reach about 400 MB and run out of memory on a 16×16 or 25×25 board.

---

### SolverActivity

[SolverActivity.java](../app/src/main/java/com/example/v2_sudoku_acp_android/SolverActivity.java) · 400 lines · layout `activity_solver.xml`

**Role.** The last screen. Reads the board image with the OCR, shows the result as an editable grid, validates it, sends it to the C++ solver, and shows the solution. It also holds the two debugging tools: long-press a cell to see what the model saw, long-press Solve to export a test fixture.

**Uses:** SudokuOcr, DigitRecognizer, the native library `native-lib`. **Used by:** MainActivity (Process Grid) and SolverActivityTest (launched with no image, to type puzzles in).

**The native connection.** Two lines connect Java to C++:
- [`static { System.loadLibrary("native-lib"); }`](../app/src/main/java/com/example/v2_sudoku_acp_android/SolverActivity.java#L49) loads `libnative-lib.so` (built by CMake from `app/src/main/cpp/`) when the class is first used.
- [`public native String solveSudokuNative(String puzzleStr, int algorithm, int threads);`](../app/src/main/java/com/example/v2_sudoku_acp_android/SolverActivity.java#L53) has no Java body: `native` tells Java the body is a C function. Java finds it by name, `Java_<package>_<class>_<method>` (see [native-lib.cpp](#where-java-ends-native-libcpp)).

**Methods: setup and reading**

- [`onCreate`](../app/src/main/java/com/example/v2_sudoku_acp_android/SolverActivity.java#L55) — Reads `grid_size` and `image_path`, creates the DigitRecognizer (loads the model) and SudokuOcr, builds the grid of `n × n` cells, wires Solve (tap: solve; long-press: export fixture), and if there is an image, reads it.
- [`createBoard`](../app/src/main/java/com/example/v2_sudoku_acp_android/SolverActivity.java#L163) — Creates one `EditText` per cell in a `GridLayout`, each `(screen width − 64) / n` px square. 9×9 cells use 18 sp text and accept one character; 16×16 and 25×25 cells drop the EditText's default padding and size the text to 45% of the cell, otherwise the padding leaves no room and the text is clipped away (on a 1080 px screen a 16×16 cell is only 63 px). Alternate boxes get a gray background. Each cell's long-press shows its debug image.
- [`processFullBoard`](../app/src/main/java/com/example/v2_sudoku_acp_android/SolverActivity.java#L96) — Loads the image in grayscale, calls `sudokuOcr.readBoard(image, n)`, and fills the grid: empty → blank, unreadable → red "NA", a value → blue. Then marks conflicts.
- [`onDestroy`](../app/src/main/java/com/example/v2_sudoku_acp_android/SolverActivity.java#L87) — Stops the executor and closes the model.

**Methods: validation and solving**

- [`cellValue(index)`](../app/src/main/java/com/example/v2_sudoku_acp_android/SolverActivity.java#L126) — What a cell holds: 0 if empty, the number if it is 1..n, −1 for anything else ("NA", 0, 17 on a 16×16…).
- [`markConflicts`](../app/src/main/java/com/example/v2_sudoku_acp_android/SolverActivity.java#L138) — Compares every pair of filled cells; if two hold the same value in the same row, column or box (box = `row / √n` and `column / √n` both equal), both turn red. Returns whether any conflict exists.
- [`solveWithMCAS`](../app/src/main/java/com/example/v2_sudoku_acp_android/SolverActivity.java#L223) — Builds and validates the puzzle string; if valid, locks the screen and calls `solveSudokuNative(puzzle, 2, 4)` on the background executor (algorithm 2 = MCAS, 4 threads = 4 ant colonies), then shows the result on the UI thread (unless the screen was closed meanwhile).
- [`setSolving`](../app/src/main/java/com/example/v2_sudoku_acp_android/SolverActivity.java#L239) — Disables the button and cells and shows "Solving..." (and the reverse).
- [`buildPuzzleString`](../app/src/main/java/com/example/v2_sudoku_acp_android/SolverActivity.java#L267) — **The gate before the solver.** Rejects unsupported sizes; clears old red marks; converts every cell to one solver character (`.` for empty), marking invalid cells red; stops if any cell is invalid or any value repeats. Returns the string, or null to cancel.
- [`toSolverChar`](../app/src/main/java/com/example/v2_sudoku_acp_android/SolverActivity.java#L303) / [`fromSolverChar`](../app/src/main/java/com/example/v2_sudoku_acp_android/SolverActivity.java#L309) — Translate between the screen's numbers and the C++ solver's one-character alphabet:

  | Grid | Value 1 | Value 9 | Value 10 | Value 16 | Value 25 |
  |---|---|---|---|---|---|
  | 9×9 | `1` | `9` | — | — | — |
  | 16×16 | `0` | `8` | `9` | `f` | — |
  | 25×25 | `a` | `i` | `j` | `p` | `y` |

  The solver needs exactly one character per cell, because it infers the grid size from the string's length (81 / 256 / 625).
- [`showSolution(puzzle, solution)`](../app/src/main/java/com/example/v2_sudoku_acp_android/SolverActivity.java#L248) — An empty or wrong-length string means no solution within the 10 s timeout. Otherwise fills every cell: original clues in blue, solved cells in black.

**Methods: debugging tools**

- [`exportOcrFixture`](../app/src/main/java/com/example/v2_sudoku_acp_android/SolverActivity.java#L317) — Long-press Solve. Only before solving, and only if every cell is valid. Copies the scanned image byte for byte and writes the grid as text (one row per line, `.` for empty) into `files/ocr_fixtures/`. You correct the grid by hand first, so the pair is a ground-truth test case for OcrAccuracyTest.
- [`imageExtension`](../app/src/main/java/com/example/v2_sudoku_acp_android/SolverActivity.java#L358) — Keeps the original extension, so the copied bytes match the file name.
- [`showDebugCell`](../app/src/main/java/com/example/v2_sudoku_acp_android/SolverActivity.java#L363) / [`saveBitmapToGallery`](../app/src/main/java/com/example/v2_sudoku_acp_android/SolverActivity.java#L380) — Long-press a cell: shows the exact image the model received (28×28, or 56×28 for two digits), with an option to save it to `Pictures/SudokuDebug`.

**Design decisions**

- *Validate before calling C++:* an invalid character changes the string's length, and the C++ code then silently rejects the board, showing only "No solution found". See "Board validation before solving".
- *Background thread:* the solver can take up to 10 s; on the main thread the app would freeze and Android would show "App not responding".
- *Decimal numbers on screen, letters only for the solver:* users and the OCR think in numbers 1..n.

**Weak spots:** `processFullBoard` runs the OCR on the main thread inside `onCreate` (about 1.5 s for 256 cells on the emulator; longer for 625). The native solve cannot be cancelled: if you leave the screen, it still runs to its timeout.

**Likely questions**

- *What exactly crosses the Java/C++ boundary?* One string in (the puzzle), two ints (algorithm, threads), one string out (the solution, or empty).
- *What is the time complexity of `markConflicts`?* It compares all pairs of cells, O((n²)²): about 195,000 comparisons for 25×25, which is instant.
- *Why 4 threads?* Each thread runs one ant colony. The value is fixed in the code and the reason was not recorded; it has not been tuned on a phone. The on-device benchmark (an open action point) is where to justify it, for example against the phone's number of cores.

---

### SudokuOcr

[SudokuOcr.java](../app/src/main/java/com/example/v2_sudoku_acp_android/SudokuOcr.java) · 393 lines

**Role.** Reads a flattened, square, grayscale board: cuts it into cells, decides which cells are empty, isolates the digit in the others, formats it for the model, and returns one value per cell. It has **no UI code**, which is what lets OcrAccuracyTest run it on test images. It reads **only 9×9** itself; 16×16 and 25×25 go to LargeGridOcr, so changes for big grids cannot break 9×9.

**Uses:** DigitRecognizer, LargeGridOcr. **Used by:** SolverActivity, OcrAccuracyTest.

**Constants:** the empty-cell cutoffs, each tuned and recorded in the change log:

| Constant | Value | What it rejects |
|---|---|---|
| `MIN_INK_CONTRAST` | 40 | Blobs less than 40 gray levels darker than the surrounding paper: paper grain, print showing through. |
| `MIN_DIGIT_HEIGHT_RATIO` | 0.25 | Blobs shorter than 25% of the cell: dots, dashes. (35% was too strict for a small handwritten 5.) |
| `BORDER_BAND` | 6 px | Frame blanked on each cell edge to remove grid lines. |
| `GRID_LINE_SPAN_RATIO` | 0.9 | A blob starting at the blanked frame and running 90% along that edge is a grid line (curved pages). |

**`Result`** ([line 39](../app/src/main/java/com/example/v2_sudoku_acp_android/SudokuOcr.java#L39)) holds two arrays indexed by cell: `values` (EMPTY, UNREADABLE or the number) and `cellImages` (the model input, for the long-press debug view; null for empty cells). LargeGridOcr returns the same type.

**Methods**

- [Constructor](../app/src/main/java/com/example/v2_sudoku_acp_android/SudokuOcr.java#L55) — Keeps the recognizer and creates the LargeGridOcr.
- [`readBoard(grayBoard, n)`](../app/src/main/java/com/example/v2_sudoku_acp_android/SudokuOcr.java#L60) — If n is not 9, hands over to LargeGridOcr. Otherwise: normalizes brightness, splits the image into an even 9×9 grid, cuts each cell with a **5% inset** (skips the grid lines), and runs `extractDigitForMnist`. For a returned digit image, asks `DigitRecognizer.recognize`; a predicted 0 or a low-confidence answer becomes UNREADABLE (0 is never valid on 9×9).
- [`extractDigitForMnist(cell, index)`](../app/src/main/java/com/example/v2_sudoku_acp_android/SudokuOcr.java#L113) — **The per-cell pipeline.** Returns a 28×28 image, or null for an empty cell:
  1. Gaussian blur 3×3 (smooths sensor noise).
  2. Adaptive threshold, Gaussian-weighted, block 49 px, C = 3, inverted: a pixel becomes ink if it is more than 3 gray levels darker than the weighted average of its 49×49 neighbourhood. Local, so shadows across the page do not matter.
  3. `clearBorderBand`: blank a 6 px frame (grid-line remnants).
  4. Morphological open 3×3: removes isolated specks.
  5. `findContours` (`RETR_EXTERNAL`, outer outlines only) and filter each blob: area 0.5–70% of the cell, width ≥ 4% of the cell, height ≥ 25%, aspect ratio 0.1–1.5, and not a grid line. Keep the **largest** valid blob. None → empty (and log why the largest blob was rejected).
  6. **Contrast check:** mean gray of the paper minus mean gray of the blob's pixels must be ≥ 40. Otherwise → empty.
  7. **MNIST formatting:** scale the blob so its longer side is 20 px (keeping its aspect ratio) and centre it on a black 28×28 canvas.

  The commented-out blocks inside are the history of earlier attempts (Otsu, flood-fill border clearing); the change log explains each.
- [`clearBorderBand`](../app/src/main/java/com/example/v2_sudoku_acp_android/SudokuOcr.java#L356) — Draws four filled black rectangles along the edges of a binary image.

**Design decisions**

- *Adaptive threshold, block 49, not Otsu:* a small block (15 px) left thick strokes hollow; Otsu fixed that but invented "ghost digits" in empty cells, because Otsu always splits a cell into two groups even when it is only paper. A large adaptive block avoids both.
- *Decide "empty" before the model runs:* the model has no "empty" class; given noise, it must still pick a digit. Three cheap checks (height, grid line, contrast) prevent that.
- *Fixed 6 px band instead of flood fill:* flood fill also erased any digit touching a grid line.
- *Why 20 px in a 28×28 box:* that is how the MNIST dataset the model was trained on is formatted. Matching the training format matters more than anything else for accuracy.

**Likely questions**

- *What is the accuracy?* On the 7 labelled 9×9 test images, 567/567 cells (100%), measured by OcrAccuracyTest. Be clear these are few images, tuned on the same set.
- *What is `THRESH_BINARY_INV` for?* It makes ink white on black, the MNIST layout, and it is what `findContours` treats as the object.
- *Why `RETR_EXTERNAL` here but `RETR_TREE` in board detection?* In a cell we want whole digits, not the holes inside a 0, 6, 8 or 9. For the board, we want outlines inside other outlines.
- *Why are the thresholds in pixels?* They were tuned on boards of 2000 px; that is why ProcessingActivity always produces boards at that scale. Making them relative to the cell size is a possible improvement.

---

### LargeGridOcr

[LargeGridOcr.java](../app/src/main/java/com/example/v2_sudoku_acp_android/LargeGridOcr.java) · 441 lines

**Role.** Reads 16×16 and 25×25 boards, where a cell can hold a **two-digit number** (10 to n). The model only knows single digits 0–9, so this class finds one or two digit blobs per cell, reads each separately, and combines them into the most likely number **that is valid on the board**. It reuses SudokuOcr's thresholding and empty-cell checks unchanged. The approach comes from [sudoku-app-handoff.md](sudoku-app-handoff.md).

**Uses:** DigitRecognizer (`probabilities`, not `recognize`). **Used by:** SudokuOcr (`readBoard` when n ≠ 9).

**Constants** (in addition to SudokuOcr's four, same values):

| Constant | Value | Meaning |
|---|---|---|
| `PARTNER_HEIGHT_RATIO` | 0.6 | A second blob is the other digit only if it is at least 60% as tall as the first… |
| `PARTNER_VERTICAL_OVERLAP` | 0.5 | …and overlaps it vertically by half the shorter one (same line). Rejects specks and marks. |
| `MERGE_OVERLAP` | 0.5 | Pieces overlapping horizontally by half the narrower one are one digit in two strokes. |
| `WIDE_RATIO` | 0.9 | A single blob wider than 0.9 × its height may be two touching digits. |
| `MIN_STRENGTH` | 0.30 | Below this per-digit confidence the cell is UNREADABLE (same as DigitRecognizer). |

**`Reading`** ([line 58](../app/src/main/java/com/example/v2_sudoku_acp_android/LargeGridOcr.java#L58)) is one way of reading a cell: the value, its strength, and the 28×28 model inputs (kept for the debug image).

**Methods**

- [`readBoard`](../app/src/main/java/com/example/v2_sudoku_acp_android/LargeGridOcr.java#L75) — Same cell cutting as SudokuOcr (normalize, even grid, 5% inset), then `readCell` for each cell.
- [`readCell`](../app/src/main/java/com/example/v2_sudoku_acp_android/LargeGridOcr.java#L107) — Binarize, find the digit blobs; none or low contrast → EMPTY. Otherwise build the **options**: the blobs as found, plus, if there is one wide blob, the same blob split in two. Read each option, keep the one with the highest strength, and store its value (or UNREADABLE if the strength is under 0.30) and a debug image.
- [`read(thresh, digitRects, n)`](../app/src/main/java/com/example/v2_sudoku_acp_android/LargeGridOcr.java#L153) — **The decoding step.** Formats each blob for the model and gets its 10 probabilities. Then scores every number that can appear:
  - one digit: values 1–9, score = P(digit);
  - two digits: values 10–n, score = P(first digit) × P(second digit).

  It keeps the highest-scoring **valid** number instead of each digit's own top guess, so impossible readings such as 73 or a lone 0 are never chosen, and a misread second digit falls back to the next likely valid number. **Strength** = score^(1/number of digits) (the geometric mean per digit), so a one-digit reading and a two-digit reading can be compared fairly; otherwise two-digit readings, being products, would always look weaker.
- [`binarize`](../app/src/main/java/com/example/v2_sudoku_acp_android/LargeGridOcr.java#L199) — Steps 1–4 of SudokuOcr's pipeline (blur, adaptive threshold, border band, open).
- [`findDigitBlobs`](../app/src/main/java/com/example/v2_sudoku_acp_android/LargeGridOcr.java#L224) — Same blob filter as SudokuOcr, except the aspect limit is 2.5 instead of 1.5 (two touching digits make one wide blob), and it keeps **all** valid blobs. Merges overlapping pieces, takes the tallest as the main digit, then the first other piece that passes the partner test. Returns them left to right.
- [`mergeOverlapping`](../app/src/main/java/com/example/v2_sudoku_acp_android/LargeGridOcr.java#L316) — Sorts boxes left to right; a box overlapping the previous one horizontally by more than half the narrower width is joined to it.
- [`splitWideBlob`](../app/src/main/java/com/example/v2_sudoku_acp_android/LargeGridOcr.java#L339) — For a blob wider than 0.9 × its height: sums the ink in each column (a vertical projection), finds the column with the least ink in the middle 30–70%, and cuts there. Returns the two halves (tightened to their ink), or null.
- [`tighten`](../app/src/main/java/com/example/v2_sudoku_acp_android/LargeGridOcr.java#L367) — The bounding box of the ink inside an area.
- [`inkContrast`](../app/src/main/java/com/example/v2_sudoku_acp_android/LargeGridOcr.java#L383) — SudokuOcr's contrast check, over all the cell's blobs.
- [`toMnist`](../app/src/main/java/com/example/v2_sudoku_acp_android/LargeGridOcr.java#L398) — SudokuOcr's MNIST formatting, for one blob.
- [`debugImage`](../app/src/main/java/com/example/v2_sudoku_acp_android/LargeGridOcr.java#L419) — The model inputs side by side (`hconcat`): 28×28 for one digit, 56×28 for two.
- [`clearBorderBand`](../app/src/main/java/com/example/v2_sudoku_acp_android/LargeGridOcr.java#L428) — Same as SudokuOcr's.

**Design decisions**

- *A separate class, copying some code:* it guarantees that two-digit work cannot change how 9×9 boards are read. The cost is that a fix to the shared steps must be made in both classes.
- *Split into digits instead of training a 25-class model:* no dataset of labelled 10–25 cells exists; two digits squeezed into 28×28 lose detail; and a whole-cell model would have to learn digit order ("12" vs "21"). The existing model is about 99% accurate per digit and needs no retraining.
- *Decode with the 1..n rule:* uses Sudoku's own constraints to correct the model.

**Results:** on the three labelled 16×16 test images, 768/768 cells (100%), including 124 two-digit numbers, up from 84% before. The lowest strength was 0.86. **Untested:** phone photos, handwriting, 25×25 boards, and the touching-digit split (it never triggered on these fonts).

**Likely questions**

- *Why multiply the two probabilities?* Treating the two digits as independent, the probability of "13" is P(first = 1) × P(second = 3).
- *How do you avoid reading a speck next to a 7 as "17"?* The partner must be at least 60% as tall and on the same line; specks fail both.
- *What if digits touch?* The wide-blob split offers both readings and keeps the more confident one. It is implemented but not yet exercised by any test image.

---

### DigitRecognizer

[DigitRecognizer.java](../app/src/main/java/com/example/v2_sudoku_acp_android/DigitRecognizer.java) · 164 lines

**Role.** Wraps the TensorFlow Lite (LiteRT) digit model: loads it from `assets/`, and turns a 28×28 image into either one digit or 10 probabilities. **Used by:** SudokuOcr (`recognize`), LargeGridOcr (`probabilities`); created by SolverActivity and OcrAccuracyTest.

**The model:** `tflite_model_Translation0.05_Rotation0.05_Zoom0.05_Patience8_LR0.001.tflite`, a neural network trained on MNIST (handwritten) plus TMNIST (printed digits in about 3,000 fonts), with small random shifts, rotations and zooms (5%) as augmentation. Input `float32[1, 28, 28, 1]` in 0–1, white digit on black; output 10 softmax probabilities. About 99% accurate on its test set; weakest classes 1 and 7. Only `MODEL_FILE` decides which model is used; the three `tmnist_x_mnist*.tflite` files in assets are older, unused versions.

**Methods**

- [Constructor](../app/src/main/java/com/example/v2_sudoku_acp_android/DigitRecognizer.java#L32) — Creates the TFLite `Interpreter` with 2 threads and XNNPACK (an optional CPU accelerator) off. If loading fails it logs the error and every later call returns "no answer" instead of crashing.
- [`loadModelFile`](../app/src/main/java/com/example/v2_sudoku_acp_android/DigitRecognizer.java#L48) — Memory-maps the model file from the APK (no copy into Java memory).
- [`recognize(bitmap, index)`](../app/src/main/java/com/example/v2_sudoku_acp_android/DigitRecognizer.java#L59) — Converts the 28×28 bitmap to 784 floats (gray = average of R, G, B, divided by 255), runs the model, and returns the most probable digit, or −1 if its probability is under `CONFIDENCE_THRESHOLD` (0.30). Logs every score (verbose; useful when debugging, noisy otherwise).
- [`probabilities(bitmap)`](../app/src/main/java/com/example/v2_sudoku_acp_android/DigitRecognizer.java#L135) — Same input preparation, returns all 10 probabilities. Added for LargeGridOcr, which needs every score to combine two digits; `recognize` was left unchanged so 9×9 behaves exactly as before.
- [`close`](../app/src/main/java/com/example/v2_sudoku_acp_android/DigitRecognizer.java#L157) — Frees the interpreter.

**Likely questions**

- *Why 0.30 as the threshold?* It was adjusted by hand over several iterations (the reasons were not recorded). It is the point below which the model's answer is treated as a guess and shown as NA for the user to fix.
- *Is the probability calibrated?* Not necessarily: softmax outputs of neural networks tend to be overconfident. They are used to rank, not as true probabilities.
- *Why TFLite and not a server?* It runs offline, on the device, in milliseconds per cell.

---

### Where Java ends: native-lib.cpp

[native-lib.cpp](../app/src/main/cpp/native-lib.cpp) · 65 lines (C++, explained briefly here because SolverActivity depends on it)

The one C++ function Java calls. Its name, `Java_com_example_v2_1sudoku_1acp_1android_SolverActivity_solveSudokuNative`, is how the JVM finds it: `Java_` + package (dots → `_`, and `_` in the name escaped as `_1`) + class + method. **Renaming the package, the class or the method breaks this link at run time**, not at compile time.

What it does:
1. Copies the Java string into a C++ `std::string` and builds a `Board` from it (`Board` reads the grid size from the length: 81, 256 or 625).
2. Creates a solver: `algorithm` 2 = `ParallelSudokuAntSystem` (MCAS: `threads` colonies of 25 ants each, with inter-colony communication and simulated annealing), 1 = `BacktrackSearch`, otherwise `SudokuAntSystem` (single colony). The ant-colony parameters are fixed in the code.
3. Runs `Solve(board, 10.0f)`: 10 second timeout.
4. On success, converts each cell back to the one-character alphabet; on failure returns an empty string. Deletes the solver.

The solver itself is in `app/src/main/cpp/src/` (see section 4.8 of PROJECT_DOCUMENTATION.md).

---

### OcrAccuracyTest

[OcrAccuracyTest.java](../app/src/androidTest/java/com/example/v2_sudoku_acp_android/OcrAccuracyTest.java) · 205 lines · instrumented (runs on a device, because OpenCV and TFLite are native)

**Role.** The measurement tool for the OCR. Runs `SudokuOcr.readBoard` over every labelled image in `app/src/androidTest/assets/ocr_fixtures/` and reports, per image and in total, how many cells were read correctly, classifying every error. Run it after any change to SudokuOcr, LargeGridOcr or DigitRecognizer.

**Methods**

- [`setUp`](../app/src/androidTest/java/com/example/v2_sudoku_acp_android/OcrAccuracyTest.java#L64) / [`tearDown`](../app/src/androidTest/java/com/example/v2_sudoku_acp_android/OcrAccuracyTest.java#L73) — Loads OpenCV, opens the test assets, creates the recognizer and OCR; closes the model afterwards.
- [`cellAccuracyAcrossFixtures`](../app/src/androidTest/java/com/example/v2_sudoku_acp_android/OcrAccuracyTest.java#L78) — The test. For each `.txt` fixture: reads the true grid, infers n from its size, reads the image, runs the OCR, compares cell by cell. Each error is one of:
  - **false positive:** the cell is empty but a value was read;
  - **missed:** a digit was there but the cell was read as empty;
  - **unreadable:** read as NA;
  - **misread:** the wrong number.

  Logs the report under tag `OcrAccuracy` and fails only if total accuracy is below `MIN_ACCURACY` (currently 0.0, so it is a report, not a gate).
- [`describe`](../app/src/androidTest/java/com/example/v2_sudoku_acp_android/OcrAccuracyTest.java#L158), [`readGrid`](../app/src/androidTest/java/com/example/v2_sudoku_acp_android/OcrAccuracyTest.java#L164), [`readImage`](../app/src/androidTest/java/com/example/v2_sudoku_acp_android/OcrAccuracyTest.java#L177), [`readAsset`](../app/src/androidTest/java/com/example/v2_sudoku_acp_android/OcrAccuracyTest.java#L194) — Helpers: format a value for the report; parse a `.txt` grid; find and decode the image (`.jpg`, `.jpeg` or `.png`) in grayscale; read a test asset into bytes.

**Current result:** 10 images (7 × 9×9, 3 × 16×16), 1335/1335 cells correct.

**Likely question:** *Isn't 100% suspicious?* Yes, as a sign of a small test set: the constants were tuned on these same images. The honest claim is "correct on every labelled image so far, with more varied photos needed". The value of the test is catching regressions: any change that breaks a working image shows up immediately.

---

### SolverActivityTest

[SolverActivityTest.java](../app/src/androidTest/java/com/example/v2_sudoku_acp_android/SolverActivityTest.java) · 194 lines · instrumented

**Role.** Drives the solver screen like a user would, without an image: types a puzzle into the grid, presses Solve, and checks the outcome. Covers the validation, the background solve, the solver integration and the result display.

**Tests**

| Test | Checks |
|---|---|
| [`solves9x9`](../app/src/androidTest/java/com/example/v2_sudoku_acp_android/SolverActivityTest.java#L60) | A 9×9 puzzle from the instances database is solved validly. |
| [`solves16x16WithTwoDigitValues`](../app/src/androidTest/java/com/example/v2_sudoku_acp_android/SolverActivityTest.java#L65) | Same for 16×16, which exercises the letter alphabet conversion. |
| [`rejectsRepeatedValue`](../app/src/androidTest/java/com/example/v2_sudoku_acp_android/SolverActivityTest.java#L70) | Two 3s in a row: both turn red and the solver is not called. |
| [`rejectsUnreadableCell`](../app/src/androidTest/java/com/example/v2_sudoku_acp_android/SolverActivityTest.java#L76) | An "NA" cell is marked red and blocks solving. |
| [`rejectsOutOfRangeValue`](../app/src/androidTest/java/com/example/v2_sudoku_acp_android/SolverActivityTest.java#L81) | A 0 is marked red and blocks solving. |

**Helpers**

- [`assertSolves`](../app/src/androidTest/java/com/example/v2_sudoku_acp_android/SolverActivityTest.java#L86) — Fills the grid, clicks Solve, checks the button is disabled right after (proves the solve runs in the background), waits, then checks every cell: filled, clues unchanged, clues blue and solved cells black, and the whole grid a valid Sudoku.
- [`assertRejected`](../app/src/androidTest/java/com/example/v2_sudoku_acp_android/SolverActivityTest.java#L119) — Fills, clicks, checks the button stayed enabled (no solve started) and the given cells are red, then after 500 ms checks nothing changed.
- [`launch`](../app/src/androidTest/java/com/example/v2_sudoku_acp_android/SolverActivityTest.java#L147), [`waitUntilIdle`](../app/src/androidTest/java/com/example/v2_sudoku_acp_android/SolverActivityTest.java#L153) (polls every 100 ms for up to 15 s), [`fill`](../app/src/androidTest/java/com/example/v2_sudoku_acp_android/SolverActivityTest.java#L163), [`cell`](../app/src/androidTest/java/com/example/v2_sudoku_acp_android/SolverActivityTest.java#L169), [`solveButton`](../app/src/androidTest/java/com/example/v2_sudoku_acp_android/SolverActivityTest.java#L174).
- [`assertValidSolution`](../app/src/androidTest/java/com/example/v2_sudoku_acp_android/SolverActivityTest.java#L178) — Checks every row, column and box contains each value once. The box formula maps "the k-th cell of box `unit`" to its row and column.

**Likely question:** *Why not unit tests?* The interesting parts depend on Android views, OpenCV and the native library, which only exist on a device; these instrumented tests run the real code on the emulator or phone.

---

## 4. Files that are not used

They compile but nothing in the running app reaches them.

| File | Status |
|---|---|
| `CameraActivity.java` + `activity_camera.xml` | The earlier in-app CameraX camera with live board detection. Entirely commented out, as is its manifest entry; restore steps are at the top of the file. Replaced by the phone's camera app. The CameraX libraries are still in `build.gradle.kts`. |
| `GalleryActivity.java` + `QuadrilateralSelectionView.java` + `activity_gallery.xml` | An earlier manual 4-corner selection screen. Registered in the manifest, but nothing opens it; ProcessingActivity replaced it. |
| `ExampleUnitTest.java`, `ExampleInstrumentedTest.java` | Android Studio's template tests. |

---

## 5. Quick reference: who calls whom

| Class | Calls | Called by |
|---|---|---|
| MainActivity | ProcessingActivity, EditImageActivity, SolverActivity, camera app, photo picker, crop tool | Android (launcher) |
| ProcessingActivity | OpenCV | MainActivity |
| EditImageActivity | PaintView | MainActivity |
| PaintView | — | EditImageActivity |
| SolverActivity | SudokuOcr, DigitRecognizer, `solveSudokuNative` (C++) | MainActivity, SolverActivityTest |
| SudokuOcr | DigitRecognizer.recognize, LargeGridOcr | SolverActivity, OcrAccuracyTest |
| LargeGridOcr | DigitRecognizer.probabilities | SudokuOcr |
| DigitRecognizer | TFLite Interpreter | SudokuOcr, LargeGridOcr (created by SolverActivity, OcrAccuracyTest) |
| native-lib.cpp | Board, ParallelSudokuAntSystem / BacktrackSearch / SudokuAntSystem | SolverActivity |

**Where to look when something goes wrong**

| Symptom | Look at | Tool |
|---|---|---|
| No board highlighted | `ProcessingActivity.findBoardCandidates` | logcat tag `Processing` |
| A cell read wrong | `SudokuOcr.extractDigitForMnist` / `LargeGridOcr.readCell` | long-press the cell; logcat tags `SudokuOcr`, `LargeGridOcr` |
| A digit missing | the empty-cell checks (height, grid line, contrast) | logcat "bestRect == null" / "no blob" lines |
| Cells red before solving | `SolverActivity.markConflicts` / `cellValue` | — |
| "No solution found" | `buildPuzzleString`, `native-lib.cpp` | SolverActivityTest |
| Accuracy changed after an edit | — | OcrAccuracyTest, logcat tag `OcrAccuracy` |
