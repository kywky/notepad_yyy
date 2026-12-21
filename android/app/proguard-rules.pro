# NotepadFiles is invoked from JavaScript through the Capacitor bridge,
# which looks plugin classes and methods up by name/annotation.
-keep class com.kywky.notepadyyy.** { *; }
-keepclassmembers class ** {
    @com.getcapacitor.PluginMethod <methods>;
    @com.getcapacitor.annotation.ActivityCallback <methods>;
    @android.webkit.JavascriptInterface <methods>;
}
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod

# JSch (SSH) uses reflection for crypto providers.
-keep class com.jcraft.jsch.** { *; }
-dontwarn com.jcraft.jsch.**
