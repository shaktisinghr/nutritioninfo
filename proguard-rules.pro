# R8 / ProGuard rules for Nutrition Info.
# ML Kit, CameraX, and AndroidX ship their own consumer ProGuard rules.

# Strip verbose and debug Log calls from release builds.
-assumenosideeffects class android.util.Log {
    public static int d(...);
    public static int v(...);
}
