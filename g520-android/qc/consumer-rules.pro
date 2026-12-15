# ONNX Runtime 通过反射加载，避免被 R8 裁掉。
-keep class ai.onnxruntime.** { *; }
-dontwarn ai.onnxruntime.**
