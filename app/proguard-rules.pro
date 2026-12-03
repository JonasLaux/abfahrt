# Glance runs on WorkManager, which creates these classes by reflection.
# AGP 9's full-mode R8 strips their constructors despite the library's own rules.
-keep class * extends androidx.room.RoomDatabase { <init>(); }
-keep class * extends androidx.work.InputMerger { <init>(); }
-keep class * extends androidx.work.ListenableWorker { <init>(android.content.Context, androidx.work.WorkerParameters); }
