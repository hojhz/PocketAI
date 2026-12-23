# PocketMoE keeps the JNI bridge accessible by its fixed class/method names.
-keep class com.pocketmoe.app.nativebridge.LlamaJni { *; }
-keepclasseswithmembernames class * { native <methods>; }

