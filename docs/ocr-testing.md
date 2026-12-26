# OCR test status and how to run the tests

The app and the device test both use
[NutritionLabelOcr](../src/main/java/com/example/nutritioninfo/NutritionLabelOcr.kt)
to read nutrition labels with ML Kit, then
[NutritionLabelParser](../src/main/java/com/example/nutritioninfo/NutritionLabelParser.kt)
turns the recognised text into values per 100 g. The device test
[SampleLabelOcrTest](../src/androidTest/java/com/example/nutritioninfo/SampleLabelOcrTest.kt)
runs both steps on every label image in [samples](../samples) (wired into `debug` and `androidTest` assets only) and
compares the result with
[expected_results.json](../samples/expected_results.json).

## Current status

Recorded on 25 December 2026 on a local Windows Android 14 emulator (API 34,
`google_apis`, x86_64, WHPX) via `.\scripts\run-ocr-tests.ps1`: **29 of 29
labels pass** (**9 of 9** original labels pass; **20 of 20** newly added
BigBasket labels pass, up from 8 of 20 on the initial expanded run).

| Label | Product / Layout | Result |
|---|---|---|
| `nutritionallabel-1.jpg` | Table with a unit column | Pass |
| `nutritionallabel-2.png` | Small table, names and values in separate columns | Pass |
| `nutritionallabel-3.png` | Two-column table, white on purple | Pass |
| `nutritionallabel-4.png` | Paragraph | Pass |
| `nutritionallabel-5.png` | Dense table with per 100 g, % RDA and with-milk columns | Pass |
| `nutritionallabel-6.png` | Table with % RDA column | Pass |
| `nutritionallabel-7.png` | Simple table with footnotes | Pass |
| `nutritionallabel-8.png` | Two nutrient tables side by side | Pass |
| `nutritionallabel-9.png` | US/Canada Nutrition Facts panel | Pass |
| `nutritionallabel-10.png` | Britannia Nutri Choice Digestive Zero — Per 100 g & % RDA table | Pass |
| `nutritionallabel-11.png` | Cadbury Oreo Original — Per 100 g dotted-leader list | Pass |
| `nutritionallabel-12.png` | Lay's Magic Masala — Per 100 g table with dual-oil Saturated Fat | Pass |
| `nutritionallabel-13.png` | Kurkure Masala Munch — Per 100 g table with dual-oil Saturated Fat | Pass |
| `nutritionallabel-14.png` | Haldiram's Bhujia Sev — Per 100 g & % RDA table | Pass |
| `nutritionallabel-15.png` | Maggi 2-Minute Masala Noodles — Per 100 g / Per Serve / % GDA table | Pass |
| `nutritionallabel-16.png` | Knorr Thick Tomato Soup — Per 100 g / Per Serve / % RDA table | Pass |
| `nutritionallabel-17.png` | Kellogg's Original Corn Flakes — Dense yellow 3-column table | Pass |
| `nutritionallabel-18.png` | Quaker Rolled Oats — Per 100 g / Per Serve / % RDA table | Pass |
| `nutritionallabel-19.png` | Bagrry's Crunchy Muesli — White-on-red 3-column table | Pass |
| `nutritionallabel-20.png` | Cadbury Dairy Milk Silk Oreo — White-on-purple circle | Pass |
| `nutritionallabel-21.png` | Pintola Crunchy Peanut Butter — Per 100 g & % RDA table | Pass |
| `nutritionallabel-22.png` | Kissan Mixed Fruit Jam — Multi-column paragraph (`UNIT` in parens) | Pass |
| `nutritionallabel-23.png` | Tropicana 100% Orange Juice — Per 100 ml & % RDA table | Pass |
| `nutritionallabel-24.png` | Cadbury Bournvita — Per 100 g & % RDA table with vitamins | Pass |
| `nutritionallabel-25.png` | Paper Boat Dry Fruit Chikki — Per 100 g table with `NMT` bounds | Pass |
| `nutritionallabel-26.png` | Amul Taaza Toned Milk — Simple Per 100 g table | Pass |
| `nutritionallabel-27.png` | Kissan Fresh Tomato Ketchup — Multi-column paragraph (`UNIT` in parens) | Pass |
| `nutritionallabel-28.png` | Veeba Eggless Veg Mayonnaise — Per 100 g & % RDA table | Pass |
| `nutritionallabel-29.png` | Pringles Scorchin' Red Hot Chilli — Table beside Ingredients list | Pass |

The device test checks units and allows an absolute difference of 0.05 for
exact values. The app displays one decimal place.

### What changed

- ML Kit first reads the original image. For small images with narrow, isolated
  text it retries at 3x width and 2x height. For very small type it also tries
  2.5x height, retaining values from the wider scan where the taller scan
  misses a cell. The test failure report includes the scans used for parsing.
- The table parser groups cells by vertical position relative to text height,
  sorts them left to right and looks for values only within the nutrient's row
  and column. It ignores percentages and parenthesised factors, and handles
  amounts before the name in phrases such as `Includes 8g Added Sugars`.
- The parser corrects digit/unit confusions such as `Og`, `6:61g` and `589`
  for `58g`. Repeated damaged gram suffixes and saturated fat exceeding total
  fat provide evidence for lost decimal points. These are heuristics, not a
  guarantee for other images.

### Original failures (before the fix)

Each failure has one of two causes: **OCR**, where ML Kit's text is already
wrong, or **parser**, where the text is right but the wrong value is picked.

#### Label 2

| Nutrient | Parsed | Expected |
|---|---|---|
| Saturated Fat | missing | 9.8 g |
| Trans Fat | 2.19 g | 0 g |
| Carbohydrate | 73.46 g | 73.4 g |
| Sugars | 73.46 g | 37 g |
| Added Sugars | 37 g | 35.2 g |
| Protein | 49.2 g | 4.7 g |
| Sodium | 18 mg | 118 mg |

- **OCR:** the image is small (500 × 500) and the values column is misread:
  `4.7 g` → `47g`, `73.4 g` → `7346`, `19.9 g` → `199ğ`, `9.8 g` → `98ğ`,
  `2.1 g` → `2.19`, `0 g` → `09`, `118 mg` → `18 mg`.
- **Parser:** ML Kit returns all nutrient names first and all values later, so
  matching by row lines up the wrong value with several nutrients.

#### Label 5

| Nutrient | Parsed | Expected |
|---|---|---|
| Energy | 0 kcal | 373 kcal |
| Saturated Fat | missing | 1.2 g |
| Trans Fat | missing | 0 g |
| Carbohydrate | missing | 81 g |
| Sugars | 21.5 g | 27.5 g |
| Added Sugars | missing | 27 g |
| Protein | 10 g | 9 g |
| Fibre | 0 g | 7 g |
| Sodium | missing | 250 mg |

- **OCR:** small, low-contrast text on a busy background. Names come back
  garbled (`SATURATED BAITYACDS`, `TANS FAITY AC0S`, `S0DIUM`), `kcal` reads as
  `ka`, and `27.5` reads as `215`.
- **Parser:** values and names are in separate blocks, and values from the
  per 100 g, % RDA and with-milk columns are mixed together.

#### Label 8

| Nutrient | Parsed | Expected |
|---|---|---|
| Saturated Fat | missing | 22.7 g |
| Protein | 6.25 g | 6.61 g |

- **Parser:** for `Protein(N x 6.25)` it takes the `6.25` from the label name.
- **OCR:** `6.61g` is read as `6:61g`, so the real value is not recognised as a
  number either.
- **Parser:** `Saturated Fatty Acids` and its value `22.7g` are on different
  ML Kit lines and are not matched.

#### Label 9

| Nutrient | Parsed | Expected |
|---|---|---|
| Trans Fat | 16 g | 0 g |
| Carbohydrate | 58.9 g | 58 g |

- **OCR:** `0g` is read as `Og` (letter O), and `58g` as `589`.
- **Parser:** with no number on the trans fat row, it takes `16` from the
  saturated fat row next to it. `589` is above 100 g, so the parser divides it
  by 10, giving 58.9.

After a fix, rerun the device tests on all labels. Add parser regression cases to
[NutritionLabelParserTest](../src/test/java/com/example/nutritioninfo/NutritionLabelParserTest.kt)
or
[ParagraphNutritionParserTest](../src/test/java/com/example/nutritioninfo/ParagraphNutritionParserTest.kt)
so they can be checked without a device.

## Running the tests locally (Windows)

### Quick start (persistent PowerShell scripts)

Use the PowerShell scripts in [scripts/](../scripts/) to create a permanent
local setup (JDK 21, Android SDK, `local.properties`, and the `ocr_test`
Windows Android emulator) and run the OCR tests without temporary session
directories:

```powershell
# 1. One-time persistent setup (installs JDK 21 + Android SDK + API 34 AVD under %LOCALAPPDATA%\Android)
.\scripts\setup-android-env.ps1 -PersistUserEnv

# 2. Run unit tests + boot emulator + run all ML Kit OCR tests + print summary + stop emulator
.\scripts\run-ocr-tests.ps1
```

Useful options:
- `.\scripts\run-ocr-tests.ps1 -SkipUnitTests -KeepEmulatorRunning` — iterate quickly without restarting the emulator.
- `.\scripts\start-emulator.ps1 -ShowWindow -WithCamera` — launch the emulator with a visible window and emulated cameras for manual UI testing.
- `.\scripts\stop-emulator.ps1` — cleanly shut down the emulator.

### Prerequisites (manual setup)

- **JDK 21.** Set `JAVA_HOME`, for example to Android Studio's bundled JDK
  (`C:\Program Files\Android\Android Studio\jbr`).
- **Android SDK** with `platform-tools`, `platforms;android-36`,
  `build-tools;36.0.0`, `emulator` and `system-images;android-34;google_apis;x86_64`.
  Set `ANDROID_HOME` to the SDK folder, or create `local.properties` with
  `sdk.dir=C:\\path\\to\\Android\\Sdk`. `local.properties` is git-ignored.
- **Virtualisation** for the emulator: Windows Hypervisor Platform must be
  enabled. Check with `& "$env:ANDROID_HOME\emulator\emulator.exe" -accel-check`.
  It should report that WHPX is usable.

Android Studio sets all of this up. Install the packages from
**Tools → SDK Manager**, and create the emulator from **Tools → Device Manager**.

### Unit tests (no device needed)

```powershell
.\gradlew.bat testDebugUnitTest
```

The report is in `build\reports\tests\testDebugUnitTest\index.html`.

### Device OCR tests

1. Create an emulator once. In PowerShell:

   ```powershell
   $sdk = $env:ANDROID_HOME
   & "$sdk\cmdline-tools\latest\bin\sdkmanager.bat" "emulator" "platform-tools" "system-images;android-34;google_apis;x86_64"
   "no" | & "$sdk\cmdline-tools\latest\bin\avdmanager.bat" create avd -n ocr_test -k "system-images;android-34;google_apis;x86_64"
   ```

2. Start it. You can also start it from the Device Manager or use a phone with
   USB debugging turned on.

   ```powershell
   & "$env:ANDROID_HOME\emulator\emulator.exe" -avd ocr_test -no-audio -no-boot-anim -camera-back none -camera-front none
   ```

3. When `adb devices` lists the device as `device`, run:

   ```powershell
   .\gradlew.bat connectedDebugAndroidTest
   ```

   If more than one device is connected, choose one first, for example
   `$env:ANDROID_SERIAL = "emulator-5554"`.

4. Open `build\reports\androidTests\connected\debug\index.html`. Each image is a
   separate test, and each failure lists the wrong, missing or unexpected
   nutrients, followed by ML Kit's raw text. Raw XML results are in
   `build\outputs\androidTest-results\connected\debug\`.

To run only the OCR test class:

```powershell
.\gradlew.bat connectedDebugAndroidTest "-Pandroid.testInstrumentationRunnerArguments.class=com.example.nutritioninfo.SampleLabelOcrTest"
```

In Android Studio, you can also open `SampleLabelOcrTest` and click the run icon
next to the class.

The device tests do not need a camera. To check the app UI, start the emulator
with `-camera-back emulated -camera-front emulated` instead of the two `none`
options above. The activity also starts CameraX when displaying sample images.
Choose an image with **Prev**/**Next**, tap **Recognize Text**, and watch the
raw OCR text with `adb logcat -s NutritionInfo`.

### Adding a label image

1. Put the image (`.jpg`, `.jpeg` or `.png`) in `samples/tune/` (for active
   heuristic development) or `samples/holdout/` (reserved for unbiased
   generalisation checks).
2. Add an entry under `images` in `samples/expected_results.json`, using the
   relative path (for example `"tune/nutritionallabel-30.jpg"` or
   `"holdout/nutritionallabel-31.jpg"`). Put exact per-100 g values under
   `nutrients`. For values printed as a maximum (for example `<0.5 g`), use
   `upperBounds`. Use the nutrient names and units listed under `units`.
3. Update `samples/ocr_baseline.json` when intentionally expanding the baseline
   pass counts.
4. Run the device tests. The test fails if an image has no entry, or an entry
   has no image. `SampleLabelOcrTest` logs per-nutrient exact-match % and MAE
   separately for `tune`, `holdout`, and `overall`.

## Running the tests on GitHub Actions

The [Android CI workflow](../.github/workflows/android-ci.yml) runs automatically
on every push to `main` and on every pull request into `main`. It:

1. Builds the app and test APKs and runs the unit tests.
2. Enables KVM and starts an Android 14 (API 34, `google_apis`, x86_64)
   emulator, waiting up to 10 minutes for it to boot.
3. Runs `connectedDebugAndroidTest`.
4. Uploads the reports as the `test-reports` artifact, even if tests fail.

The whole job times out after 45 minutes. A newer push to the same branch
cancels a run that is still in progress.

### Starting a run manually

On GitHub, open **Actions → Android CI → Run workflow** and choose a branch. With
the GitHub CLI:

```powershell
gh workflow run android-ci.yml --ref main
gh run watch
```

### Reading the results

- Open the run on the **Actions** tab. The job summary shows which step failed:
  build and unit tests, emulator startup, or device tests.
- Download the `test-reports` artifact from the run page, or use
  `gh run download <run-id> -n test-reports`. Open
  `reports/androidTests/connected/debug/index.html` for the same per-image report
  as a local run.
- If the emulator step fails before any tests run, the problem is the runner or
  the emulator, not OCR. Rerun the job once. If it fails again, check the step
  log for KVM or boot timeout errors.

### Notes

- The results above are local emulator results, not a GitHub Actions run.
- ML Kit's text recognition model is bundled in the app, so results should match
  between local and CI emulators. Small differences are still possible across
  system images. Compare against the same API level (34) when investigating a
  difference.
