# R8 full mode rules (kept minimal; expand only when reflection/JNI is verified).
-assumenosideeffects class android.util.Log {
    public static int v(...);
    public static int d(...);
}
