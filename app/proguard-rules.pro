-keep class io.github.greyxp1.veil.Hook { *; }

# Its native code looks these up by name.
-keep class ai.onnxruntime.** { *; }

# copyExif lists these by reflection.
-keepclassmembers class androidx.exifinterface.media.ExifInterface { public static final java.lang.String TAG_*; }
