# Error text falls back to an exception's class name when it has no message
# (javaClass.simpleName), so exception classes keep their names.
-keepnames class * extends java.lang.Throwable

# Glance runs the widget on WorkManager, which creates two classes by reflection with
# Class.newInstance(): its Room database (WorkDatabase_Impl) at every process start, and each
# work's input merger (OverwritingInputMerger) before the work runs. The rules of Room 2.2.5 and
# WorkManager 2.7.1 keep those classes but not their constructors, and R8 full mode then removes
# the constructors.
-keep class * extends androidx.room.RoomDatabase { <init>(); }
-keep class * extends androidx.work.InputMerger { <init>(); }
