# Room constructs WorkManager's generated database reflectively during startup.
-keep class androidx.work.impl.WorkDatabase_Impl {
    <init>();
}
