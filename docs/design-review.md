# Design review and improvement plan

**Scope:** the last commit `5c6be54` ("feat: Add document scanning functionality and enhance OCR processing") and the overall design of the app as of 25 December 2026.
**Areas covered:** last-commit review, architecture, performance, core OCR pipeline, Nutri-Score correctness, UI/UX (Material 3 / Android platform guidelines / accessibility), dependencies and build, testing and CI.

> [!NOTE]
> The OCR accuracy baseline quoted here (29/29 labels passing) comes from [ocr-testing.md](ocr-testing.md). The tests were **not** re-run during this review. All line references are to the tree at `5c6be54`.

---

## Contents

1. [Executive summary](#1-executive-summary)
2. [Current design at a glance](#2-current-design-at-a-glance)
3. [Review of the last commit](#3-review-of-the-last-commit-5c6be54)
4. [Correctness bugs found](#4-correctness-bugs-found)
5. [Architecture](#5-architecture)
6. [Performance](#6-performance)
7. [Core functionality: OCR and parsing](#7-core-functionality-ocr-and-parsing)
8. [On-device GenAI fallback](#8-on-device-genai-fallback)
9. [Nutri-Score and nutrition scoring](#9-nutri-score-and-nutrition-scoring)
10. [UI and UX](#10-ui-and-ux)
11. [Packages, versions and build configuration](#11-packages-versions-and-build-configuration)
12. [Testing and CI](#12-testing-and-ci)
13. [Prioritised roadmap](#13-prioritised-roadmap)

---

## 1. Executive summary

The app has a solid, well-tested **parsing core**. The deterministic parser is covered by unit tests and by a parameterised device test over 29 real labels with an asset/expectation parity check, which is better than most hobby or early-stage OCR projects. The last commit adds two good capabilities: the ML Kit Document Scanner, which corrects perspective and needs no camera permission, and an optional Gemini Nano fallback.

Everything around the parser has not caught up yet. These are the main problems:

| # | Finding | Impact | Severity |
|---|---|---|---|
| 1 | 15.6 MB of test images and `expected_results.json` live in `src/main/assets`, so they ship in every APK, and the production UI browses them | Install size, Play listing, mixed debug/production UI | **High** |
| 2 | Full-resolution bitmaps are decoded **on the main thread** (scanner output, assets, camera JPEG) | Jank or ANR, OOM risk with 12 MP+ scans | **High** |
| 3 | No cancellation or request identity for OCR and GenAI jobs. A late result can overwrite the result for a newer image | Wrong values shown to the user | **High** |
| 4 | Nutri-Score bugs: an empty parse shows grade **B**, the saturated-fat table is wrong at >6 g, the protein cap rule is missing, the beverage algorithm is ignored, and the algorithm predates the 2023 revision | Incorrect health guidance | **High** |
| 5 | Denying camera permission **closes the app**, although the scanner and gallery import need no permission | Guideline violation, lost users | **High** |
| 6 | No edge-to-edge or insets handling while targeting SDK 36. `statusBarColor` is ignored, content draws under the system bars, and hard-coded light colours break dark mode | Broken layout on Android 15+ | **High** |
| 7 | `MainActivity` is a ~370-line class that handles the camera, scanner, OCR orchestration, scoring and rendering, with no ViewModel. State is lost on rotation | Maintainability, bugs | Medium |
| 8 | OCR heuristics use absolute pixel thresholds and are tuned and evaluated on the same 29 images | Overfitting risk for real camera photos | Medium |
| 9 | GenAI fallback almost never runs (no model download path), gets duplicated multi-scan text, and merges values with no grounding or provenance | Feature value and hallucination risk | Medium |
| 10 | No version catalog, no R8, lifecycle is 2 minor versions behind, Java 11 target is inconsistent with the JDK 21 toolchain, and some AGP 9 opt-out flags are left on | Build hygiene | Low–Medium |

The [roadmap](#13-prioritised-roadmap) orders the fixes so that the cheap, high-impact ones come first. Phase 0 takes about a day and fixes items 1–6.

---

## 2. Current design at a glance

```mermaid
flowchart TD
    subgraph UI["MainActivity (single class)"]
        A1["Prev / Next asset browser"]
        A2["Recognize Text button<br/>(asset OR camera shutter)"]
        A3["Scan button"]
        A4["Thumbs up / down (Logcat only)"]
    end
    A2 -->|asset| D1["BitmapFactory.decodeStream<br/>(main thread, full size)"]
    A2 -->|camera| C1["CameraX ImageCapture<br/>JPEG decode on main thread"]
    A3 --> S1["GMS Document Scanner"]
    S1 -->|failure| C1
    S1 -->|page URI| D1
    D1 --> O["NutritionLabelOcr.recognize"]
    C1 --> O
    O --> R1["ML Kit pass 1 (new client per call)"]
    R1 --> H{"Heuristics:<br/>narrow cells / condensed /<br/>glitch regex / size ≤ 800–1200 px"}
    H -->|retry| R2["Upscaled pass(es) 2–3"]
    H -->|no retry| P
    R2 --> P["NutritionLabelParser<br/>(paragraph first, then table)"]
    P --> UI2["processTextBlock → TextView + Nutri-Score"]
    P -->|"< 4 nutrients"| G["GenAiNutritionParser<br/>(only if AICore AVAILABLE)"]
    G -->|putIfAbsent merge| UI2
```

**Code layout.** Everything is in one package. One file, [ParagraphNutritionParser.kt](../src/main/java/com/example/nutritioninfo/ParagraphNutritionParser.kt), holds the `NutrientData` model, the keyword dictionary, the label matcher and the paragraph parser. A stray file at the repo root, [MainActivity.kt](../MainActivity.kt), contains pseudo-code that does not compile. It is outside the source set, so the build ignores it, but it confuses readers and tools. **Delete it.**

---

## 3. Review of the last commit (`5c6be54`)

37 files, +1705/−74. The commit includes a new feature (scanner), a new subsystem (GenAI), parser heuristics, 20 binary test images, 4 PowerShell scripts, dependency bumps and a `minSdk` change.

### 3.1 What is good

- **Document Scanner was the right choice.** It provides edge detection, perspective correction, gallery import and cleanup filters without a camera permission. These preprocessing steps help OCR the most, and you didn't have to write them.
- **Test corpus grew from 9 to 29 images** with `upperBounds` for `<0.5 g`-style values, and the test enforces that every asset has an expectation. Failure messages include the raw ML Kit text, which helps a lot with debugging.
- **Parser regressions also have JVM unit tests** (`parsesDottedLeadersMergedHeadersZeroNineAndSplitCells`, etc.), so most fixes can be checked without an emulator.
- **The GenAI path is defensive.** It is gated on `FeatureStatus.AVAILABLE`, uses `temperature = 0`, extracts JSON leniently, validates ranges, and swallows exceptions so the app stays offline-safe.
- **Reproducible tooling.** `setup-android-env.ps1` and `run-ocr-tests.ps1` with an XML summary lower the barrier to running device tests.
- **Docs were updated** together with the code.

### 3.2 Issues in the commit

| Severity | Issue | Where | Recommendation |
|---|---|---|---|
| High | 20 new PNGs (~14 MB) were added to `src/main/assets`. They ship in the release APK, and `loadAssetImageList()` exposes them in the production UI | [assets](../src/main/assets), [MainActivity.kt#L125-L136](../src/main/java/com/example/nutritioninfo/MainActivity.kt#L125-L136) | Move them to a `samples/` folder wired only into the `debug` and `androidTest` source sets (see [§6.1](#61-apk-size-move-test-assets-out-of-main)). Consider Git LFS for binaries |
| High | `processScannedImage` decodes the full-resolution scanner JPEG on the main thread | [MainActivity.kt#L234-L250](../src/main/java/com/example/nutritioninfo/MainActivity.kt#L234-L250) | Decode on `Dispatchers.IO` with downsampling (see [§6.2](#62-bitmap-decoding-off-the-main-thread-with-downsampling)) |
| High | The GenAI coroutine has no job handle. If the user taps Next or scans again, the older AI result still calls `processTextBlock` and overwrites the new screen. `processTextBlock` also reads the *current* `currentAssetIndex` for the `FILE:` header | [MainActivity.kt#L252-L268](../src/main/java/com/example/nutritioninfo/MainActivity.kt#L252-L268) | Keep a single in-flight `Job` in a ViewModel, cancel on new input, and tag results with a request id |
| Medium | On scanner failure the app calls `takePhoto()` **straight away**. The user has had no chance to frame the label, so a random frame is captured | [MainActivity.kt#L225-L231](../src/main/java/com/example/nutritioninfo/MainActivity.kt#L225-L231) | Switch to the camera preview and show a "Tap the shutter when the label is in frame" hint, or fall back to the Photo Picker |
| Medium | GenAI receives `result.text`, which for retried images is *both* scans joined by `--- Retry scan ---`. Duplicated, partly conflicting text wastes the small on-device context and confuses the model | [NutritionLabelOcr.kt#L42-L56](../src/main/java/com/example/nutritioninfo/NutritionLabelOcr.kt#L42-L56) | Return the chosen scan's text separately from the debug transcript |
| Medium | `condensedCellCount` is documented as a "scale-independent detector" but uses absolute pixel ranges (`box.height() in 10..26`). `narrowCellHeights` does the same (`<= 18`, `< 12`) | [NutritionLabelOcr.kt#L131-L148](../src/main/java/com/example/nutritioninfo/NutritionLabelOcr.kt#L131-L148) | Normalise by image height or median line height (see [§7.2](#72-replace-fixed-scale-factors-with-measured-glyph-size)) |
| Medium | `ocrGlitchPattern` contains `(?<=\d)9\b`, which matches every number ending in 9 (`19 g`, `39 kcal`, `2019`). It triggers retries and biases `selectBetterParse` on legitimate text | [NutritionLabelOcr.kt#L19](../src/main/java/com/example/nutritioninfo/NutritionLabelOcr.kt#L19) | Restrict it to `(?<=\d)9(?=\s*$)` when it sits in a gram column *without* any `g` suffix, or score glitches per cell instead of over the whole text |
| Medium | Heuristics were tuned on the same 29 images they are evaluated on. 29/29 measures fit, not generalisation | parser + OCR | Keep a held-out set (see [§12](#12-testing-and-ci)) |
| Low | `minSdk` 24 → 26 is not explained in the commit. It is required by `genai-prompt` | [build.gradle.kts#L11](../build.gradle.kts#L11) | Add a comment in the build file |
| Low | `compileOptions` sets Java **11** while `kotlin { jvmToolchain(21) }` uses JDK 21 | [build.gradle.kts#L19-L38](../build.gradle.kts#L19-L38) | Align both on 17 (or 21) explicitly (see [§11](#11-packages-versions-and-build-configuration)) |
| Low | `GenAiNutritionParser` wraps already-suspending ML Kit calls in `withContext(Dispatchers.IO)`. `initialized = true` is set before `checkStatus()`, so the name is misleading | [GenAiNutritionParser.kt#L21-L59](../src/main/java/com/example/nutritioninfo/GenAiNutritionParser.kt#L21-L59) | Remove the `withContext`. Rename the flag to `clientCreated`, or drop it and use `lazy`'s `isInitialized()` |
| Process | One commit mixes six concerns | — | Split into: scanner feature / GenAI / parser heuristics + tests / test corpus / tooling / dependency bumps. This makes bisecting OCR regressions possible |

---

## 4. Correctness bugs found

These are concrete defects. Each should get a unit test when it is fixed.

1. **Empty result shows "Nutri-Score: B".** `processTextBlock` always calls `calculateNutriScoreFromMap`. With no nutrients every input is 0, the score is 0, and the grade is **B**. → Show "Not enough data" unless at least energy, sugars, saturated fat and sodium/salt are present. ([MainActivity.kt#L294-L315](../src/main/java/com/example/nutritioninfo/MainActivity.kt#L294-L315))
2. **Partial data is treated as zero.** A missing sugar value counts as 0 g, which makes the grade look better than it should. → Require the mandatory inputs, or show the grade as a range (best case to worst case).
3. **Saturated fat points table is wrong.** `g > 6 -> 5` should be `-> 6`. ([MainActivity.kt#L319](../src/main/java/com/example/nutritioninfo/MainActivity.kt#L319))
4. **Protein cap rule is missing.** In the 2017 algorithm, protein points do not count when negative points are ≥ 11 (unless the fruit/veg points are 5). The 2023 algorithm has a similar rule with a threshold of 11 for general foods. Without it, high-protein junk food scores too well.
5. **Beverages use the food algorithm.** `isLiquid` is detected but not used for scoring. Nutri-Score has a separate beverage algorithm.
6. **Denying permission calls `finish()`.** ([MainActivity.kt#L284-L292](../src/main/java/com/example/nutritioninfo/MainActivity.kt#L284-L292)) See [§10.3](#103-permissions-flow).
7. **Activity leak and crash risk on rotation.** The OCR `Task` listeners capture the Activity and `viewBinding`. A result that arrives after a configuration change updates the destroyed instance, and the new instance never gets the result.
8. **The Recognize button means two things.** With no assets it acts as a camera shutter. With assets it re-runs OCR on the asset. Once the scanner sets `currentAssetIndex = -1`, the next tap captures from the camera, which is surprising.
9. **The paragraph parser always wins over the table parser.** If `ParagraphNutritionParser` finds two or more nutrients, the table parser never runs ([NutritionLabelParser.kt#L47-L60](../src/main/java/com/example/nutritioninfo/NutritionLabelParser.kt#L47-L60)). A table that OCR merged into long lines can be parsed as a paragraph and lose values. → Run both and choose the better result with the plausibility score in [§7.4](#74-plausibility-scoring-to-choose-between-candidates).

---

## 5. Architecture

### 5.1 Problems

- **God Activity.** UI, camera lifecycle, scanner, image I/O, OCR orchestration, AI fallback, scoring and formatting all live in [MainActivity.kt](../src/main/java/com/example/nutritioninfo/MainActivity.kt). The scoring logic cannot be unit-tested, and there are no tests for it today, which is how bug 3 slipped in.
- **No state holder.** Results, the current index and in-flight work are Activity fields, so they are lost on rotation, dark-mode toggle, locale change or resizing a foldable or desktop window.
- **Mixed async models.** GMS `Task` chains (`onSuccessTask`) are used for OCR and coroutines for GenAI. Cancellation is impossible on the Task side.
- **Stringly-typed domain.** Nutrients are `Map<String, NutrientData>` keyed by display names (`"Saturated Fat"`), and units are free strings. Typos compile, and localising names is awkward.

### 5.2 Target structure

```mermaid
flowchart LR
    subgraph ui["ui"]
        SA["ScanScreen / Activity"] --> VM["ScanViewModel<br/>StateFlow&lt;ScanUiState&gt;"]
        RS["ResultScreen"] --> VM
    end
    subgraph domain["domain (pure Kotlin, JVM-testable)"]
        LA["AnalyzeLabelUseCase"]
        NS["NutriScoreCalculator<br/>(2023 foods + beverages)"]
        PL["PlausibilityScorer"]
        NP["NutritionLabelParser"]
    end
    subgraph data["data / platform"]
        IL["ImageLoader<br/>(IO, downsampling)"]
        OCR["TextRecognizerSource<br/>(singleton, Task.await)"]
        AI["GenAiReconciler"]
        HIS["ScanHistory (Room)"]
    end
    VM --> LA
    LA --> IL
    LA --> OCR
    LA --> NP
    LA --> PL
    LA --> AI
    VM --> NS
    VM --> HIS
```

Key changes:

```kotlin
enum class Nutrient(val unit: NutrientUnit, @StringRes val label: Int) {
    ENERGY(KCAL, R.string.energy), FAT(G, R.string.fat), SATURATED_FAT(G, R.string.sat_fat), /* … */
}
data class NutrientValue(val nutrient: Nutrient, val per100: Double, val source: Source, val confidence: Float)
enum class Source { OCR_TABLE, OCR_PARAGRAPH, AI_SUGGESTED, USER_EDITED }

sealed interface ScanUiState {
    data object Idle : ScanUiState
    data class Processing(val stage: Stage, val preview: Bitmap?) : ScanUiState   // READING, ENHANCING, AI_ASSIST
    data class Result(val requestId: Long, val label: LabelResult, val score: ScoreResult) : ScanUiState
    data class Error(val message: UiText, val retry: (() -> Unit)?) : ScanUiState
}

class ScanViewModel(private val analyze: AnalyzeLabelUseCase) : ViewModel() {
    private val _state = MutableStateFlow<ScanUiState>(ScanUiState.Idle)
    val state = _state.asStateFlow()
    private var job: Job? = null

    fun analyze(source: ImageSource) {
        job?.cancel()                       // one in-flight request; stale results are impossible
        job = viewModelScope.launch {
            analyze(source).collect { _state.value = it }   // emits Processing → Result (→ AI-refined Result)
        }
    }
}
```

- Use `kotlinx-coroutines-play-services` (`Task.await()`) so the whole pipeline is a cancellable `suspend` function.
- Move the dev sample browser (Prev/Next/thumbs) into a **debug-only** screen or a `debug` source set.
- Split `ParagraphNutritionParser.kt` into `model/`, `keywords/`, `parser/`.

---

## 6. Performance

### 6.1 APK size: move test assets out of `main`

The release APK carries ~15.6 MB of PNGs plus the bundled ML Kit Latin model, with no R8 shrinking. Put the images in one folder and add it only to the variants that need it:

```kotlin
// build.gradle.kts
android {
    sourceSets {
        getByName("debug").assets.srcDir("samples")        // in-app sample browser (debug only)
        getByName("androidTest").assets.srcDir("samples")  // SampleLabelOcrTest
    }
}
```

In `SampleLabelOcrTest`, read from `InstrumentationRegistry.getInstrumentation().context.assets`, which is the test APK, when the images live only in `androidTest`. Keep `targetContext` if you use the shared debug folder.

Then turn on shrinking for release:

```kotlin
release {
    isMinifyEnabled = true
    isShrinkResources = true
    proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
}
```

(`proguard-rules.pro` is referenced but does not exist yet. ML Kit and CameraX ship consumer rules, so an empty file is enough to start.)

### 6.2 Bitmap decoding off the main thread with downsampling

All three entry points call `BitmapFactory.decode*` on the UI thread at full resolution ([L147](../src/main/java/com/example/nutritioninfo/MainActivity.kt#L147), [L199](../src/main/java/com/example/nutritioninfo/MainActivity.kt#L199), [L237](../src/main/java/com/example/nutritioninfo/MainActivity.kt#L237), [L274](../src/main/java/com/example/nutritioninfo/MainActivity.kt#L274)). A 12 MP scan uses ~48 MB as ARGB_8888 and takes hundreds of milliseconds to decode.

ML Kit's guidance is that Latin characters need about **16×16 px** and that accuracy does not improve beyond about **24×24 px**. A long edge of 2,000–2,500 px is therefore plenty for a cropped label. Decode twice if needed: once at screen size for the `ImageView`, and once at the OCR size.

```kotlin
suspend fun decodeForOcr(resolver: ContentResolver, uri: Uri, maxEdge: Int = 2400): Bitmap =
    withContext(Dispatchers.IO) {
        if (Build.VERSION.SDK_INT >= 28) {
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(resolver, uri)) { d, info, _ ->
                val s = maxEdge.toFloat() / maxOf(info.size.width, info.size.height)
                if (s < 1f) d.setTargetSize((info.size.width * s).toInt(), (info.size.height * s).toInt())
                d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE   // ML Kit needs a CPU-readable bitmap
            }
        } else {
            // minSdk 26–27: two-pass BitmapFactory with inJustDecodeBounds + inSampleSize
            decodeSampled(resolver, uri, maxEdge)
        }
    }
```

For the camera path, call `ImageProxy.toBitmap()` (CameraX 1.3+) on a background executor instead of decoding the JPEG on `getMainExecutor`.

### 6.3 Reuse the ML Kit recognizer

`TextRecognition.getClient(...)` is created and closed on **every** `recognize` call ([NutritionLabelOcr.kt#L23](../src/main/java/com/example/nutritioninfo/NutritionLabelOcr.kt#L23)). Creating the client loads the model each time. Hold one recognizer for the lifetime of the app (or the ViewModel) and close it in `onCleared()`.

### 6.4 Hot-path allocations and logging

| Location | Issue | Fix |
|---|---|---|
| [ParagraphNutritionParser.kt#L53](../src/main/java/com/example/nutritioninfo/ParagraphNutritionParser.kt#L53) | `NutrientLabels(keywords)` compiles ~40 regexes on every parse | Use one shared instance |
| [NutritionLabelParser.kt#L205](../src/main/java/com/example/nutritioninfo/NutritionLabelParser.kt#L205) | `Regex("\bor\b")` is compiled inside a loop | Make it a `private val` |
| `GenAiNutritionParser.parseJsonResponse` | A number regex is compiled per key | Hoist it |
| `NutrientLabels.findIn` | Runs ~40 separate regexes per row | Build one alternation regex with named groups, or a single `Regex` over sorted aliases |
| [NutritionLabelParser.kt#L39](../src/main/java/com/example/nutritioninfo/NutritionLabelParser.kt#L39) | Logs the full OCR text on every parse, including release builds and up to three times per image | Guard with `BuildConfig.DEBUG`, or strip with R8 `-assumenosideeffects class android.util.Log { d(...); v(...); }` |

### 6.5 Camera lifecycle

- CameraX is bound in `onCreate` **even while a static image is shown**. The preview is just `GONE`, so the camera keeps running and draining battery. Bind only when the camera view is visible, or drop the in-app camera (see [§10.2](#102-recommended-flow)).
- `ImageCapture.Builder().build()` uses defaults. For text, set `CAPTURE_MODE_MAXIMIZE_QUALITY` and a `ResolutionSelector` targeting about 4:3 at 3–5 MP. More megapixels only cost time.
- Add tap-to-focus and a torch toggle. Glossy packaging in low light is the most common real-world failure.

### 6.6 Startup and build performance

- Startup currently lists assets, decodes the first image and initialises the camera in `onCreate`. After the changes above, add a **Baseline Profile** (`androidx.baselineprofile` plugin + `profileinstaller`) and a Macrobenchmark for cold start and time to result.
- In `gradle.properties` add `org.gradle.configuration-cache=true`, `org.gradle.caching=true` and `org.gradle.parallel=true`. The file currently ends with a dangling comment, `# Improves project import performance`, with no setting after it.

---

## 7. Core functionality: OCR and parsing

The current approach is OCR the whole image, retry with fixed upscales if heuristics fire, then parse by row and column geometry. It works on the 29 e-commerce images, most of which are small (≤1,200 px) and flat. Real camera photos fail differently: the label covers a small part of a large frame, and there is glare, curvature and skew. The changes below make the pipeline less dependent on hand-tuned constants.

### 7.1 Two-stage ROI crop and re-OCR

```mermaid
flowchart LR
    I["Input image"] --> P1["Pass 1: ML Kit on downsampled image"]
    P1 --> ROI["Find label ROI:<br/>union of lines with nutrient keywords<br/>+ numeric columns aligned with them"]
    ROI --> M["Measure median glyph height in ROI"]
    M --> C["Crop ROI + margin, scale so glyphs ≈ 20–24 px"]
    C --> P2["Pass 2: ML Kit on crop"]
    P2 --> CAND["Candidates: pass1, pass2, (variants)"]
    CAND --> S["Plausibility scorer → best parse"]
```

**Why.** The current retry is skipped for any image whose edge is above 800/1,200 px ([NutritionLabelOcr.kt#L16-L17](../src/main/java/com/example/nutritioninfo/NutritionLabelOcr.kt#L16-L17)), which covers every camera photo. In those photos the table can still have tiny glyphs. Cropping to the region of interest (ROI) gives ML Kit the resolution where it is needed and removes distractors such as ingredient lists and marketing text. Label 29 ("table beside ingredients list") is an example.

### 7.2 Replace fixed scale factors with measured glyph size

Retry factors like `3f×2f`, `3f×2.5f`, `2.4f×1.5f` and thresholds like `height in 10..26` or `< 12` only work at one resolution. Derive them from the measured text instead:

```kotlin
val lineHeights = text.textBlocks.flatMap { it.lines }.mapNotNull { it.boundingBox?.height() }
val median = lineHeights.sorted().getOrNull(lineHeights.size / 2) ?: return null
val scale = (TARGET_LINE_PX / median.toFloat()).coerceIn(1f, 3.5f)   // TARGET_LINE_PX ≈ 30
// Condensed font detector, scale-free: width-per-char relative to that line's own height
val condensed = box.width().toFloat() / line.text.length < box.height() * 0.46f
```

Keep the anisotropic stretch (wider than tall) for condensed fonts, because it is a real insight from labels 17 and 11. Trigger it on *relative* measures only.

### 7.3 Use ML Kit's richer geometry and confidence

ML Kit Text Recognition v2 exposes `Line.angle`, `Line.confidence`, `cornerPoints`, and **per-element / per-symbol bounding boxes**. The parser currently:

- estimates number x-positions by **character-index interpolation** across the line box (`readingsIn`, `LabelLine.slice`), which is wrong for proportional fonts and dot leaders. → Use the `Text.Element` box of the numeric token directly.
- groups rows by raw `centerY` ([NutritionLabelParser.kt#L108-L120](../src/main/java/com/example/nutritioninfo/NutritionLabelParser.kt#L108-L120)), which breaks on a 3–5° skew across a wide table. → Rotate centres by the median `Line.angle` before grouping.
- ignores confidence. → Carry `confidence` into each `Reading`, use it to break ties between scans, and show low-confidence values in the UI.

### 7.4 Plausibility scoring to choose between candidates

`selectBetterParse` already uses a few consistency checks. Make this a general **scorer** over all candidates (pass 1, pass 2, paragraph vs table, raw vs digit-corrected readings) instead of a growing set of special-case fixes in `convert()`:

| Constraint | Rule | Catches |
|---|---|---|
| Hierarchy | sat ≤ fat, sugars ≤ carbs, added ≤ sugars, fibre ≤ carbs (EU) | Lost decimal points, row shifts |
| Mass balance | fat + carbs + protein + fibre + salt ≤ ~102 g/100 g | `589` → 58.9 vs 58, `199ğ` |
| **Atwater energy** | \( E_{kcal} \approx 9F + 4C + 4P + 2\,\text{fibre} \) within ±15–20% (US: carbs include fibre) | Wrong energy column, kJ/kcal mix-ups, misread macro |
| Salt ↔ sodium | salt ≈ sodium × 2.5 / 1000 when both are printed | Wrong column, mg/g confusion |
| Ranges | per-nutrient plausible ranges (e.g. sodium < 40,000 mg) | Garbage tokens |
| OCR quality | mean element confidence, count of suspicious tokens per cell | Choosing a damaged scan |

Score = Σ(satisfied constraints × weight) + confidence − penalties. Choose the highest. This turns many existing one-off rules, such as `mergedUnits`, `oneDecimalGramColumn` and the sat-fat ÷10 fix, into general constraints that also apply to labels you haven't seen.

### 7.5 Image enhancement variants (validate with the harness)

Labels 3, 19 and 20 are white on purple or red. Try candidates such as luminance-only + contrast stretch, and inverted when the ROI background is darker than the text. Add one variant at a time and keep it **only if** held-out accuracy improves ([§12](#12-testing-and-ci)). Each variant costs one more ML Kit pass, about 100–300 ms on mid-range devices, so run variants only when the best candidate's plausibility score is low.

### 7.6 Multi-frame consensus (camera path)

If a live camera path is kept, use CameraX `ImageAnalysis` with `camera-mlkit-vision`'s `MlKitAnalyzer` to read 3–5 frames and **vote per nutrient**. OCR misreads are mostly random between frames, so a majority vote removes most of them. The same stream can drive live guidance such as "Move closer", "Hold steady" or "Reduce glare", plus an overlay showing which rows were recognised.

### 7.7 Barcode-first lookup (feature)

Most packaged foods have an EAN/UPC barcode. Running ML Kit Barcode Scanning first and querying **Open Food Facts** returns verified, often Nutri-Score-graded data. Use OCR as the fallback and for products that are missing from the database, and let users contribute corrections. This is the biggest accuracy gain available, at the cost of optional network access. Keep it opt-in to preserve the fully offline mode.

### 7.8 Smaller parser items

- Keyword list: `"\\btrans\\b"`, `"carbo"` and `"sal"` are broad and can match ingredient text. Weight matches by their position inside the detected table ROI.
- `nutrientKeywords` mixes English, Spanish and Portuguese. Indian labels sometimes print Hindi alongside English. Consider a Devanagari recognizer as an optional second pass if Hindi-only tables appear in the corpus.
- Detect and report the **basis** (per 100 g, per 100 ml, per serving converted) and show it, so the user knows when values were scaled from a serving size.

---

## 8. On-device GenAI fallback

### 8.1 Current gaps

1. **It almost never activates.** When `checkStatus()` returns `DOWNLOADABLE` or `DOWNLOADING`, the parser simply returns `null`. Nothing ever starts `download()`, so on most supported devices Gemini Nano is never fetched for this app.
2. **The input is noisy.** Concatenated scans and debug separators are sent ([§3.2](#32-issues-in-the-commit)).
3. **No grounding.** Values are merged with `putIfAbsent` after only range checks. An LLM can produce plausible numbers that appear nowhere on the label.
4. **No provenance.** AI-filled values look exactly like OCR values in the UI and feed the Nutri-Score.
5. **Arbitrary trigger.** `nutrients.size < 4` ignores *which* nutrients are missing and whether the parse is implausible.

### 8.2 Recommended design: AI as a reconciler, not a generator

```kotlin
// 1) Availability: check once, offer download explicitly (Wi-Fi, user-visible), cache status.
when (model.checkStatus()) {
    FeatureStatus.DOWNLOADABLE -> offerAiDownload()          // settings toggle / one-time prompt
    FeatureStatus.AVAILABLE    -> model.warmup()             // cut first-token latency (where supported)
    else -> Unit
}

// 2) Trigger on low plausibility or missing *Nutri-Score inputs*, not raw count.
if (best.plausibility < THRESHOLD || best.missing.any { it in SCORE_INPUTS }) reconcile(best)

// 3) Grounding check: accept an AI value only if its number occurs in the chosen scan's OCR text
fun grounded(v: Double, ocr: String) = numberTokens(ocr).any { abs(it - v) < 0.051 } ||
    numberTokens(ocr).any { abs(it / 4.184 - v) < 1.0 }      // kJ printed, kcal requested
```

- Prompt with **only the chosen scan**, preferably the ROI text in reading order. Include the parser's candidate values and ask the model to *choose or correct* them. Choosing from candidates is more reliable than free-form extraction.
- Run the AI output through the same plausibility scorer, and keep it only if the score improves.
- Mark AI-supplied values with `Source.AI_SUGGESTED`. Show a subtle "AI-assisted" chip, and let users confirm or edit.
- Keep `GenAiNutritionParser` in the ViewModel/app scope rather than the Activity, so it isn't closed and re-created on every rotation.

---

## 9. Nutri-Score and nutrition scoring

### 9.1 Algorithm

The implementation follows the original (2017) general-foods algorithm, with the bugs listed in [§4](#4-correctness-bugs-found). The Nutri-Score scientific committee published a revised algorithm (2022 foods, 2023 beverages). Its main changes for general foods:

| Component | 2017 (current code) | Revised algorithm |
|---|---|---|
| Sugars | 0–10 pts, 4.5 g steps | 0–15 pts, ≈3.4 g steps, max > 51 g |
| Sodium / salt | 0–10 pts, 90 mg sodium steps | 0–20 pts on **salt**, 0.2 g steps, max > 4 g |
| Saturated fat | 0–10 pts, 1 g steps | unchanged for general foods |
| Protein | 0–5 pts | 0–7 pts, ≈2.4 g steps (red meat capped) |
| Fibre | 0–5 pts, AOAC 0.9 g steps | 0–5 pts, revised thresholds (≈3 g → 7.4 g) |
| Beverages | — | separate algorithm; only water can be A |
| Fats/oils, cheese | — | specific categories |

**Recommendation.** Move scoring into a pure `NutriScoreCalculator` with a `version` parameter and `category` (food / beverage / fats-oils-nuts / cheese). Verify thresholds against the official Santé publique France specification document rather than secondary sources, and pin them with table-driven unit tests. Use `isLiquid` to select the beverage algorithm by default, and let the user override the category.

### 9.2 Inputs the app cannot read

The fruit/vegetable/legume percentage comes from the ingredients list, not the nutrition table, so it is implicitly 0. That biases fruit-based products (juices, jams, chikki) towards worse grades. Either parse `"Tomato (60%)"`-style percentages from the ingredients block, or label the result **"Estimated – excludes fruit & vegetable content"**.

### 9.3 Presentation and labelling

- *Nutri-Score* is a registered collective trademark, and the official logo has usage rules. Show your own A–E scale rendering labelled "Estimated score". Don't imitate the official artwork unless the usage terms permit it.
- Most of the test corpus is Indian products. Consider also showing **UK FSA-style traffic lights** (per-nutrient high/medium/low), which are more actionable at the shelf, and keep the scoring pluggable for regional schemes.

---

## 10. UI and UX

### 10.1 Current issues against platform guidelines

| Area | Issue | Guideline | Fix |
|---|---|---|---|
| **Edge-to-edge** | targetSdk 36 enforces edge-to-edge. `android:statusBarColor` ([themes.xml#L13](../src/main/res/values/themes.xml#L13)) is ignored, and the image container and Nutri-Score bar draw under the status and navigation bars | Android 15+ edge-to-edge | `enableEdgeToEdge()` plus `ViewCompat.setOnApplyWindowInsetsListener` on the root (top inset on the image, bottom on the score bar) |
| **Theme** | `Theme.MaterialComponents` (M2) with template purple/teal, and the action bar hidden in code | Material 3 | `Theme.Material3.DayNight.NoActionBar` + `DynamicColors.applyToActivitiesIfAvailable` |
| **Dark mode** | Hard-coded `#F5F5F5`, `#E0E0E0`, `#FFFFFF`, `#212121` in a DayNight theme | M3 colour roles | `?attr/colorSurface`, `?attr/colorSurfaceContainer`, `?attr/colorOnSurface` |
| **Hierarchy** | Six equal-weight text buttons in one non-scrolling row, which overflows on narrow phones and at large font scales | M3 button emphasis | One primary action ("Scan label"), one secondary ("Choose photo"), with dev controls moved out |
| **Feedback** | No progress indicator during multi-pass OCR (1–3 s) or AI (several seconds), and buttons stay enabled, which leads to repeated taps and races | Communicate system status | `LinearProgressIndicator` with stage text ("Reading label…", "Enhancing…", "Checking with on-device AI…"); disable actions while busy |
| **Errors** | Toasts only, with no recovery path | M3 Snackbar | Snackbar with **Retry** / **Try another photo** |
| **Results** | Raw text dump with a `FILE:` debug header | Readability | Structured table: nutrient · value · unit · traffic-light chip · source/confidence marker |
| **Accessibility** | Emoji-only buttons (`👍`/`👎`) with no `contentDescription`. Results don't announce when updated. White text on Nutri-Score B (`#8FBC8F`) has a **~2.2:1** contrast ratio (fails WCAG even for large text) | WCAG 2.2 AA, Android a11y | Icon buttons with labels, `accessibilityLiveRegion="polite"` on results, dark text on B/C/D |
| **Large screens** | Fixed 300 dp image height, single pane | Adaptive layouts (Android 16 ignores orientation/resizability limits on ≥600 dp) | Two-pane layout (image \| results) on expanded widths with `WindowSizeClass` |
| **Localisation** | `"--- VALUES PER"`, `"FILE:"`, nutrient names and `"Nutri-Score"` grade letters built in code. Several strings in `strings.xml` are unused | i18n | Move all of these to resources and remove the dead strings |
| **Play filtering** | `<uses-feature android.hardware.camera.any>` defaults to `required="true"` | Device reach | `android:required="false"`, because gallery import works without a camera |

### 10.2 Recommended flow

The Document Scanner already provides capture, framing, edge detection, cropping and gallery import, without needing the camera permission. Making it the **primary** path lets the app drop CameraX, the `CAMERA` permission and most of the lifecycle code, unless live multi-frame OCR ([§7.6](#76-multi-frame-consensus-camera-path)) is pursued.

```mermaid
flowchart TD
    H["Home<br/>• Scan label (primary)<br/>• Choose photo (Photo Picker)<br/>• Recent scans"] -->|Scan| DS["ML Kit Document Scanner"]
    H -->|Choose photo| PP["Photo Picker<br/>(no permission)"]
    DS --> PR["Processing<br/>image preview + staged progress"]
    PP --> PR
    PR -->|success| R["Result<br/>• Estimated grade + explanation<br/>• Per-100 g table with traffic lights<br/>• Low-confidence / AI values highlighted"]
    PR -->|unreadable| E["Error with tips<br/>(lighting, flat label, crop)<br/>Retry / Choose another"]
    R -->|tap value| ED["Edit value<br/>(recompute score)"]
    R -->|"Values wrong?"| FB["Report: saves image + parse locally<br/>(opt-in export for test corpus)"]
    DS -.->|"Scanner unavailable"| PP
```

Notes on the flow:

- **Fallback order:** Scanner → Photo Picker (`ActivityResultContracts.PickVisualMedia`), with no permission needed. Use the CameraX screen only if you keep it.
- **Human in the loop:** OCR will never be 100% accurate. Letting users fix a value in two taps does more for trust than another heuristic. Feed corrections back as test cases with consent, which closes the loop the thumbs buttons were meant to provide (they currently write only to Logcat).
- **Scan history:** save the result, thumbnail and timestamp in Room, so users can compare products. This is a core use case for a nutrition app.
- **Explain the score:** show the points breakdown ("Sugars +7, Salt +5, Fibre −2"). Users trust and learn from scores they can understand.
- **Pre-download the scanner module:** call `ModuleInstallClient.installModules(...)` on first launch, or declare `com.google.mlkit.vision.DEPENDENCIES = document_ui` in the manifest, so the first Scan tap doesn't wait for a download.

### 10.3 Permissions flow

The current flow requests `CAMERA` in `onCreate` with the legacy API and **closes the app when the user denies it**. This goes against the Android permission guidelines: request in context, explain why, degrade gracefully, and never punish denial.

- If CameraX is kept: use `registerForActivityResult(RequestPermission())` only when the user opens the camera screen, show a rationale when `shouldShowRequestPermissionRationale` is true, and keep the scanner and picker available when access is denied.
- If the scanner and picker become the primary path, remove the permission entirely.

### 10.4 Views or Compose

The UI needs a near-complete rewrite either way (state-driven screens, results table, edit sheet, history). **Jetpack Compose with Material 3** is the recommended toolkit for new Android UI. It also makes edge-to-edge (`Scaffold`, `safeDrawingPadding`), adaptive layouts and previews/screenshot tests simpler. The smaller step is to stay on Views and switch to an M3 theme, `MaterialToolbar`, `RecyclerView` and insets listeners. Either way, use the ViewModel/StateFlow layer from [§5](#5-architecture) so the UI layer can be swapped later.

### 10.5 Nutri-Score colours (accessible)

| Grade | Current | Suggested | Text colour | Contrast |
|---|---|---|---|---|
| A | `#008000` | `#038141` | white | ≈5.0:1 ✓ |
| B | `#8FBC8F` + **white** | `#85BB2F` | **dark** (`#1B1B1B`) | white would be ≈2.3:1 ✗ |
| C | `#FFFF00` | `#FECB02` | dark | ✓ |
| D | `#FFA500` | `#EE8100` | dark | ✓ |
| E | `#FF0000` | `#E63E11` | white (22 sp bold = large text) | ≈4.1:1 ✓ for large |

Never rely on colour alone: always show the letter, and add a text explanation for screen readers ("Estimated score C, moderate").

---

## 11. Packages, versions and build configuration

### 11.1 Dependency review

| Dependency | Current | Assessment | Action |
|---|---|---|---|
| Android Gradle Plugin | 9.1.0 | Current major. Uses AGP 9's built-in Kotlin (no explicit Kotlin plugin) | Keep. Remove the opt-out flags below |
| Gradle wrapper | 9.4.1 | Current | Keep. Verify the wrapper checksum (`distributionSha256Sum`) |
| Kotlin | implicit (AGP built-in) | The Kotlin version is not visible in the build | Document it, or pin it via the version catalog if you need language features or a specific compiler |
| JDK toolchain / Java target | 21 / **11** | Inconsistent | Use `JavaVersion.VERSION_17` (or 21) in `compileOptions` to match the toolchain, and set `kotlin { compilerOptions { jvmTarget = JVM_17 } }` |
| `androidx.core:core-ktx` | 1.18.0 | Fine | — |
| `androidx.appcompat` | 1.7.1 | Check for updates; drop it if moving to Compose (`ComponentActivity`) | Add `androidx.activity:activity-ktx` explicitly (`enableEdgeToEdge`, result APIs) |
| `material` | 1.13.0 | Fine, but the theme still uses M2 | Switch the theme to Material3 |
| `constraintlayout` | 2.2.1 | Fine | — |
| CameraX (4 artifacts) | 1.7.0 | Recent | Keep only if the camera path stays. If so, add `camera-mlkit-vision` and consider `LifecycleCameraController` to simplify |
| `mlkit:text-recognition` (bundled) | 16.0.1 | Bundled model gives deterministic CI results but adds several MB per ABI | Keep bundled for reproducibility, or switch to `play-services-mlkit-text-recognition` (unbundled) to shrink the APK. The app already depends on GMS for the scanner. Document the choice |
| `play-services-mlkit-document-scanner` | 16.0.0 | Latest known | Add module pre-download (§10.2) |
| `mlkit:genai-prompt` | 1.0.0 | API surface is still evolving | Check release notes for newer versions. Add the download/warmup flow (§8) |
| `lifecycle-runtime-ktx` | 2.9.0 | **2.11.x stable is available** | Upgrade. Add `lifecycle-viewmodel-ktx` (+ `-compose` if adopting Compose) |
| `kotlinx-coroutines-android` | 1.10.2 | Check for a newer patch | Add `kotlinx-coroutines-play-services` (`Task.await()`); add `kotlinx-coroutines-test` for tests |
| `junit` | 4.13.2 | Fine | Consider Truth for readable assertions and Robolectric for Activity/ViewModel tests |
| `org.json:json` (test) | 20250517 | Needed only because `android.jar` stubs `JSONObject` on the JVM | OK. Alternatively, parse with `kotlinx.serialization` in production, which also removes the stub problem |
| `androidx.test.ext:junit` / `espresso-core` | 1.3.0 / 3.7.0 | Fine | Add UI tests once screens are stable |
| foojay resolver | 1.0.0 | Fine | — |

### 11.2 Build hygiene

- **Add a version catalog** (`gradle/libs.versions.toml`) and a **BOM-style grouping** for CameraX and lifecycle so related artifacts move together. Then enable **Dependabot or Renovate** for Gradle and GitHub Actions.
- **AGP 9 opt-outs** in [gradle.properties](../gradle.properties): `android.uniquePackageNames=false`, `android.dependency.useConstraints=false` and `android.r8.strictFullModeForKeepRules=false` disable new defaults. Record why each one is needed and plan to remove them. In particular, re-enable strict R8 full mode once R8 is turned on.
- **Project layout:** the app module is the root project, with no `app/` module. That is fine for now. If you add `:core:ocr` (pure Kotlin parser + scorer) and `:app`, the parser tests run without AGP, and the parser could be reused elsewhere, for example in a backend that builds the test corpus.
- **Remove** the stray root `MainActivity.kt`, and decide whether the `.idea/` files should be committed. Keep only shared code styles if so.
- **Versioning:** `versionCode = 1` / `versionName = "1.0"` are hard-coded. Derive them from git tags in CI before the first release.

---

## 12. Testing and CI

### 12.1 Test strategy

| Layer | Today | Add |
|---|---|---|
| Parser (JVM) | ✓ good regression tests | Property-style tests for unit and decimal correction, and plausibility scorer tests |
| Nutri-Score | **none** (logic lives in the Activity) | Table-driven tests for every threshold boundary and category (bugs 1–5 would have been caught) |
| GenAI parsing | ✓ JSON parsing | Grounding-check tests |
| OCR end-to-end (device) | ✓ 29 images, pass/fail | **Held-out split** (`tune/` vs `holdout/`), **per-nutrient accuracy metrics** (exact-match %, MAE) and a job summary in CI, so a heuristic that fixes one label but breaks two others is caught |
| Real-world corpus | e-commerce product images only | 20–30 **phone photos** of physical packs (curved, glossy, angled, low light) and scanner outputs |
| UI | none | Robolectric/Compose tests for state rendering, plus screenshot tests for light/dark and font scale 2.0 |
| Performance | none | Macrobenchmark: cold start, image → result time per test image |

**Avoid overfitting.** Every heuristic added in `5c6be54` was validated on the image it was written for. With a held-out set that is never used while tuning, the pass rate means something. Report accuracy per nutrient instead of per image, because one wrong value currently fails the whole image and hides partial progress.

### 12.2 CI

- [android-ci.yml](../.github/workflows/android-ci.yml) is solid (concurrency, KVM, report upload). Improvements:
  - Add `./gradlew lint` and a static analyser (detekt or ktlint) to the first job.
  - Cache the AVD snapshot (the `reactivecircus/android-emulator-runner` docs show an `avd-cache` pattern) to cut 3–6 minutes of boot time.
  - Pin third-party actions by **commit SHA** rather than a major tag (supply-chain hardening), and let Dependabot bump them.
  - Publish the OCR accuracy summary to `$GITHUB_STEP_SUMMARY` and fail on regression against a stored baseline, not only on any failure.
  - Build `assembleRelease` with R8 in CI, so missing keep rules surface early.

---

## 13. Prioritised roadmap

| Phase | Item | Effort | Impact |
|---|---|---|---|
| **0 – Quick wins** (≈1 day) | Move samples to `debug`/`androidTest` source sets; enable R8 | S | APK −15 MB+ |
| | Fix Nutri-Score bugs 1–5 (extract calculator + tests) | S | Correct guidance |
| | Decode bitmaps on IO with downsampling; reuse the TextRecognizer | S | No jank, less memory |
| | Edge-to-edge + insets; theme colours instead of hex; fix B contrast | S | Android 15+ layout, dark mode, a11y |
| | Graceful permission denial (no `finish()`); `camera.any required=false` | S | Retention, reach |
| | Delete stray root `MainActivity.kt`; guard debug logs | XS | Hygiene |
| **1 – Architecture** (≈1 week) | ViewModel + `StateFlow` UI state; single in-flight job; `Task.await()` | M | Fixes races and rotation loss |
| | Typed `Nutrient` model with provenance and confidence | M | Safer code, enables UI markers |
| | Version catalog, lifecycle 2.11, Java 17 alignment, Dependabot | S | Build hygiene |
| | Progress states, Snackbar errors, debug-only sample browser | S | UX |
| **2 – OCR accuracy** (1–2 weeks) | Held-out set + per-nutrient metrics in CI (**do first** in this phase) | M | Measurable progress |
| | Plausibility scorer (Atwater, hierarchy, mass balance) and candidate selection | M | Generalisation |
| | ROI crop + glyph-size-driven rescale; element-level geometry; angle-aware rows | M–L | Camera photo accuracy |
| | GenAI as grounded reconciler; download/warmup flow; provenance in UI | M | Safer AI assist |
| **3 – UX redesign** (1–2 weeks) | Scanner-first flow, Photo Picker fallback, results table, edit values, score explanation | L | Core experience |
| | Scan history (Room); adaptive two-pane layout | M | Retention, large screens |
| | Revised Nutri-Score (2023) + beverage category; fruit/veg disclaimer or ingredient parsing | M | Up-to-date scoring |
| **4 – Expansion** | Barcode → Open Food Facts lookup (opt-in network) | M | Largest accuracy gain |
| | Live multi-frame OCR with guidance overlay (if the camera path is kept) | L | Real-world robustness |
| | Baseline profile + Macrobenchmark | S | Startup |

**Suggested order:** Phase 0 → Phase 1 → the metrics item of Phase 2 → everything else. Without per-nutrient metrics on a held-out set, later OCR work cannot be measured.
