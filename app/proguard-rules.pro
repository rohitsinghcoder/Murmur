# Preserve line numbers for crash diagnostics.
-keepattributes SourceFile,LineNumberTable

# sherpa-onnx ships an empty proguard.txt; keep every JNI class, field, and constructor
# accessed by libsherpa-onnx-jni.so via FindClass / GetFieldID / GetMethodID.
-keep class com.k2fsa.sherpa.onnx.OnlineRecognizer { *; }
-keep class com.k2fsa.sherpa.onnx.OnlineRecognizer$** { *; }
-keep class com.k2fsa.sherpa.onnx.OnlineRecognizerConfig { *; }
-keep class com.k2fsa.sherpa.onnx.OnlineRecognizerResult { *; }
-keep class com.k2fsa.sherpa.onnx.OnlineStream { *; }
-keep class com.k2fsa.sherpa.onnx.OnlineStream$** { *; }
-keep class com.k2fsa.sherpa.onnx.OnlineModelConfig { *; }
-keep class com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig { *; }
-keep class com.k2fsa.sherpa.onnx.OnlineParaformerModelConfig { *; }
-keep class com.k2fsa.sherpa.onnx.OnlineZipformer2CtcModelConfig { *; }
-keep class com.k2fsa.sherpa.onnx.OnlineNeMoCtcModelConfig { *; }
-keep class com.k2fsa.sherpa.onnx.OnlineToneCtcModelConfig { *; }
-keep class com.k2fsa.sherpa.onnx.OnlineCtcFstDecoderConfig { *; }
-keep class com.k2fsa.sherpa.onnx.OnlineLMConfig { *; }
-keep class com.k2fsa.sherpa.onnx.QnnConfig { *; }
-keep class com.k2fsa.sherpa.onnx.FeatureConfig { *; }
-keep class com.k2fsa.sherpa.onnx.EndpointConfig { *; }
-keep class com.k2fsa.sherpa.onnx.EndpointRule { *; }
-keep class com.k2fsa.sherpa.onnx.HomophoneReplacerConfig { *; }
-keepclasseswithmembernames,includedescriptorclasses class com.k2fsa.sherpa.onnx.** {
    native <methods>;
}

# Optional codecs & platform integrations referenced reflectively by commons-compress / OkHttp.
-dontwarn org.apache.commons.compress.**
-dontwarn org.tukaani.xz.**
-dontwarn com.github.luben.zstd.**
-dontwarn org.brotli.dec.**
-dontwarn javax.annotation.**
-dontwarn org.conscrypt.**
-dontwarn org.openjsse.**
-dontwarn org.bouncycastle.**
-dontwarn okhttp3.internal.platform.**
-dontwarn okio.**
