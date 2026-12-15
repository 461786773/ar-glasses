# 宿主开启 minify 时保留反射入口（ONNX / ActivityThread Context）
-keep class com.biai.glasses.** { *; }
-dontwarn ai.onnxruntime.**
