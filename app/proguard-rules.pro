-dontobfuscate

# Injekt reads the injected type from the generic superclass of its type tokens
-keepattributes Signature
-keep,allowshrinking class * extends uy.kohesive.injekt.api.FullTypeReference

# RK: no app package is kept whole, so code only reflection, JS or another class loader reaches needs
# a targeted keep like the ones below. See .claude/rules/architecture.md, Minification.
# RK: the debug menu lists and calls these by reflection, so nothing else reaches them (as Komikku keeps them).
-keep,allowoptimization class exh.debug.DebugFunctions { public *; }

# RK: keep @JavascriptInterface bridge methods. They are invoked only from JS (the WebView novel
# renderer's reader.js -> window.ReikaiWeb), so R8's shrinker sees them as unreachable and strips them in
# minified builds (nightly/release), silently killing the whole bridge: taps, position, progress and
# read-aloud all stop working. Debug builds aren't minified, so it is invisible in the dev loop.
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}

# Keep common dependencies used in extensions
-keep,allowoptimization class androidx.preference.** { public protected *; }
-keep,allowoptimization class kotlin.** { public protected *; }
-keep,allowoptimization class kotlinx.coroutines.** { public protected *; }
-keep,allowoptimization class kotlinx.serialization.** { public protected *; }
-keep,allowoptimization class kotlin.time.** { public protected *; }
-keep,allowoptimization class okhttp3.** { public protected *; }
-keep,allowoptimization class okio.** { public protected *; }
-keep,allowoptimization class org.jsoup.** { public protected *; }
-keep,allowoptimization class rx.** { public protected *; }
-keep,allowoptimization class app.cash.quickjs.** { public protected *; }
-keep,allowoptimization class uy.kohesive.injekt.** { public protected *; }
-keep,allowoptimization class com.squareup.zstd.** { public protected *; }

-keepclassmembers class * implements java.io.Serializable {
    java.lang.Object writeReplace();
    java.lang.Object readResolve();
}

# Provided by the OEM at runtime when supported
-dontwarn androidx.window.extensions.**
-dontwarn androidx.window.sidecar.**

##---------------Begin: proguard configuration for RxJava 1.x  ----------
-dontwarn sun.misc.**

-keepclassmembers class rx.internal.util.unsafe.*ArrayQueue*Field* {
   long producerIndex;
   long consumerIndex;
}

-keepclassmembers class rx.internal.util.unsafe.BaseLinkedQueueProducerNodeRef {
    rx.internal.util.atomic.LinkedQueueNode producerNode;
}

-keepclassmembers class rx.internal.util.unsafe.BaseLinkedQueueConsumerNodeRef {
    rx.internal.util.atomic.LinkedQueueNode consumerNode;
}

-dontnote rx.internal.util.PlatformDependent
##---------------End: proguard configuration for RxJava 1.x  ----------

##---------------Begin: proguard configuration for okhttp  ----------
-keepclasseswithmembers class okhttp3.MultipartBody$Builder { *; }
##---------------End: proguard configuration for okhttp  ----------

##---------------Begin: proguard configuration for kotlinx.serialization  ----------
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.** # core serialization annotations

# kotlinx-serialization-json specific. Add this if you have java.lang.NoClassDefFoundError kotlinx.serialization.json.JsonObjectSerializer
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}

-keep,includedescriptorclasses class eu.kanade.**$$serializer { *; }
-keepclassmembers class eu.kanade.** {
    *** Companion;
}
-keepclasseswithmembers class eu.kanade.** {
    kotlinx.serialization.KSerializer serializer(...);
}

-keep class kotlinx.serialization.**
-keepclassmembers class kotlinx.serialization.** {
    <methods>;
}
##---------------End: proguard configuration for kotlinx.serialization  ----------

# XmlUtil
-keep public enum nl.adaptivity.xmlutil.EventType { *; }

# Firebase
-keep class com.google.firebase.installations.** { *; }
-keep interface com.google.firebase.installations.** { *; }
# RK: ML Kit builds its component registrars by reflection from names in the manifest, so R8's full mode drops their
#     constructors and the registry comes up empty: ML Kit translation and language identification then fail
-keep class * implements com.google.firebase.components.ComponentRegistrar { <init>(); }
# RK: ONNX Runtime's native code finds its Java classes, constructors and fields by name over JNI, so R8 renaming
#     or dropping any of them aborts the process the first time a page model runs
-keep class ai.onnxruntime.** { *; }

# KotlinX Datetime
-keep,allowoptimization class kotlinx.datetime.** { public protected *; }

# RK: IReader novel extensions are compiled against IReader's API and the libraries it exposes, and
#     call them by name from another class loader, so R8 must not rename or drop them. Koin is left
#     out of the build, and only IReader's unused bypass module refers to it. The API itself is kept
#     without allowoptimization, like source-api's extended types: extensions subclass HttpSource and
#     ParsedHttpSource, and an optimized build makes methods nothing in the app overrides final, so
#     every extension failed to load with a LinkageError.
-keep class ireader.** { public protected *; }
-keep,allowoptimization class io.ktor.** { public protected *; }
-keep,allowoptimization class kotlinx.io.** { public protected *; }
-keep,allowoptimization class com.fleeksoft.ksoup.** { public protected *; }
-keep,allowoptimization class co.touchlab.kermit.** { public protected *; }
-dontwarn org.koin.**

# Methods called by Shizuku only
-keepclassmembers class mihon.app.shizuku.ShellInterface {
    public <init>();
    public void destroy();
}

# RK: tap layouts: upstream's ViewerNavigation.equals compares javaClass, so a layout merged into another
# reads as no change and the reader's state flow drops the switch.
-keep,allowshrinking class * extends eu.kanade.tachiyomi.ui.reader.viewer.ViewerNavigation
