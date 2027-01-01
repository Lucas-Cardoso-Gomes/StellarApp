# Keep JNI bridge & progress callback invoked from native C++
-keep class com.astrostacker.nativebridge.NativeStackerBridge { *; }
-keep interface com.astrostacker.nativebridge.StackProgressCallback { *; }

# Keep kotlinx.serialization telemetry & library metadata classes
-keepattributes *Annotation*, InnerClasses
-keepclassmembers class com.astrostacker.data.model.** {
    *;
}
-keepclassmembers class com.astrostacker.storage.** {
    *;
}
