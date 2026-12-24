# Workflows and device tests

## Android CI

The [Android CI workflow](workflows/android-ci.yml) runs on every push and pull
request to `main`, and can be started manually. It builds the app, runs the unit
tests, then boots an Android 14 (API 34) emulator and runs the device tests.

[SampleLabelOcrTest](../src/androidTest/java/com/example/nutritioninfo/SampleLabelOcrTest.kt)
runs ML Kit text recognition on each label image in
[src/main/assets](../src/main/assets), parses the text with the app's parser, and
compares the result with
[expected_results.json](../src/main/assets/expected_results.json). Each image is
reported as a separate test. A failure lists each wrong, missing or unexpected
nutrient, followed by ML Kit's raw text. If a number in that raw text is wrong,
the error is in OCR; otherwise it is in the parser. HTML reports are uploaded as
the `test-reports` artifact.

When you add a label image, add its expected per-100 g values to
`expected_results.json`. The test fails if an image has no entry.

See [OCR test status and how to run the tests](../docs/ocr-testing.md) for
current results, the original failures and step-by-step local and GitHub instructions.

To run the device tests locally, start an emulator or connect a phone, then run
`./gradlew connectedDebugAndroidTest`.

## Copilot cloud agent setup

The [setup workflow](workflows/copilot-setup-steps.yml) installs Java and the Android SDK,
emulator, and API 34 system image without booting a device. This keeps emulator
startup from blocking agent sessions that do not need device tests.

On the Linux runner, if you need a device and no emulator is already running,
run `bash .github/start-android-emulator.sh` from the repository root. Once it
reports that `emulator-5554` is ready, run `./gradlew connectedDebugAndroidTest`.
If the emulator exits or does not boot within three minutes, the script returns
an error and prints its log. Continue with device-independent checks such as
`./gradlew testDebugUnitTest`, and report that device tests could not run.

GitHub reads the setup workflow from the default branch. After a setup fix lands
there, start a new Copilot cloud-agent session to verify that it reaches
`Processing Request`.
