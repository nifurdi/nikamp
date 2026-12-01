# ONNX Runtime poziva Java klase iz nativnog koda
-keep class ai.onnxruntime.** { *; }
-dontwarn ai.onnxruntime.**
# Guava i anotacije koje se ne koriste u radu aplikacije
-dontwarn com.google.errorprone.annotations.**
-dontwarn com.google.j2objc.annotations.**
-dontwarn org.checkerframework.**
-dontwarn javax.annotation.**
-dontwarn sun.misc.**
-dontwarn java.lang.ClassValue
