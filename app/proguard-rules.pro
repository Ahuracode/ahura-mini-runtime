# JNI entry points: native/src/ahura_proc.c exports
# Java_com_ahura_miniruntime_executor_NativeProcess_<method>, so the class, its
# package and its native method names must stay exactly as written.
-keep class com.ahura.miniruntime.executor.NativeProcess {
    native <methods>;
    *;
}

# RuntimeExecutor / agent seams are looked up by interface, and the self-test and
# instrumentation hooks are reached by reflection-free direct calls; keep the public
# API surface of the runtime packages with readable names for stack traces and logs.
-keepnames class com.ahura.miniruntime.executor.** { *; }
-keepnames class com.ahura.miniruntime.agent.** { *; }

# WorkManager instantiates workers by class name from its own manifest metadata.
-keep class com.ahura.miniruntime.RuntimeJobWorker { <init>(android.content.Context, androidx.work.WorkerParameters); }

# Keep line numbers for useful crash reports without keeping the whole source.
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile
