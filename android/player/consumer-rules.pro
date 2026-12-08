# Nova (avos) native code calls these Java classes, fields and methods by name over JNI.
-keep class com.archos.** { *; }
-keepclassmembers class com.archos.** { native <methods>; }
-dontwarn com.archos.**
