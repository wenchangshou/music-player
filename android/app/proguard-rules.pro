# Keep application components & local IPC binder
-keep public class com.tidalgui.player.PlayerNetwork
-keep public class com.tidalgui.player.MainActivity
-keep public class com.tidalgui.player.ServerSwitchActivity
-keep public class com.tidalgui.player.PlaybackService
-keep public class com.tidalgui.player.PlaybackService$LocalBinder
-keep public class com.tidalgui.player.MusicWidgetProvider

# Keep HiFi DSP / AudioProcessor / Extractor / DirectOutput classes
-keep class com.tidalgui.player.DirectOutput** { *; }
-keep class com.tidalgui.player.PeqAudioProcessor** { *; }
-keep class com.tidalgui.player.BitPackingAudioProcessor** { *; }
-keep class com.tidalgui.player.DsdExtractor** { *; }
-keep class com.tidalgui.player.DsdDecimator** { *; }
-keep class com.tidalgui.player.SpectrumTap** { *; }
-keep class com.tidalgui.player.SmbDataSource** { *; }

# Media3 / ExoPlayer reflection & session constructors
-keep class androidx.media3.** { *; }
-dontwarn androidx.media3.**

# OkHttp & Okio
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn javax.annotation.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
-keepnames class okhttp3.internal.publicsuffix.PublicSuffixDatabase

# jcifs-ng SMB client (uses reflection for dialect/handlers & optional SLF4J/BC)
-keep class jcifs.** { *; }
-dontwarn jcifs.**
-dontwarn org.slf4j.**
-dontwarn javax.naming.**
-dontwarn java.lang.management.**

# Preserve line numbers for readable crash traces
-keepattributes SourceFile,LineNumberTable
