# JNI entry points are exported by their Java names.
-keep class dev.okhsunrog.yamu.NativeBridge { *; }

# The Rust verifier loads these classes by their fully-qualified names through JNI.
-keep class org.rustls.platformverifier.** { *; }

# Keep youtubedl-android, Jackson mappers, and zip archivers for R8 release builds.
-keep class com.yausername.** { *; }
-keep class com.fasterxml.jackson.core.** { *; }
-keep class com.fasterxml.jackson.annotation.** { *; }
-keep class com.fasterxml.jackson.databind.** { *; }
-keep class org.apache.commons.compress.archivers.zip.** { *; }

# Optional dependencies referenced reflectively or by unused formats in commons-compress/Jackson/OkHttp.
-dontwarn org.tukaani.xz.**
-dontwarn org.brotli.dec.**
-dontwarn com.github.luben.zstd.**
-dontwarn org.apache.commons.codec.**
-dontwarn javax.xml.**
-dontwarn org.w3c.dom.**
-dontwarn java.beans.**
-dontwarn org.codehaus.mojo.animal_sniffer.**
-dontwarn org.conscrypt.**
-dontwarn org.openjsse.**
-dontwarn org.bouncycastle.**
-dontwarn okhttp3.internal.platform.**
