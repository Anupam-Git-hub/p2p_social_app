# Keep JavaScript bridge class and annotated methods intact under R8
-keepattributes JavascriptInterface
-keepclassmembers class com.p2proom.app.P2PNativeBridge {
    @android.webkit.JavascriptInterface <methods>;
}
-keep class com.p2proom.app.P2PNativeBridge { *; }
-keep class com.p2proom.app.model.** { *; }

# Keep coroutines internals safe
-dontwarn kotlinx.coroutines.**
