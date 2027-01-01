# Aggressive R8 shrinking with zero runtime/UI impact
-repackageclasses ''
-allowaccessmodification
-overloadaggressively

# Strip verbose/debug/info logs from release builds (keep warnings & errors)
-assumenosideeffects class android.util.Log {
    public static int v(...);
    public static int d(...);
    public static int i(...);
}

# Strip redundant Kotlin runtime null-check intrinsics
-assumenosideeffects class kotlin.jvm.internal.Intrinsics {
    public static void checkNotNull(...);
    public static void checkNotNullExpressionValue(...);
    public static void checkNotNullParameter(...);
    public static void checkExpressionValueIsNotNull(...);
    public static void checkParameterIsNotNull(...);
    public static void checkReturnedValueIsNotNull(...);
    public static void checkFieldIsNotNull(...);
}
-keep class com.ncell.mod.ClaimWorker { public <init>(android.content.Context, androidx.work.WorkerParameters); }
-keep class androidx.work.impl.WorkDatabase_Impl { *; }
