# Copilot cloud agent setup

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
