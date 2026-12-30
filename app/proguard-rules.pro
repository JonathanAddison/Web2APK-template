# Keep line information for useful crash reports without retaining debug-only code.
-keepattributes SourceFile,LineNumberTable

# The WebView invokes this bridge from JavaScript by annotation/reflection.
-keepclassmembers class dev.lightwrap.client.PageTranslationBridge {
    @android.webkit.JavascriptInterface <methods>;
}
