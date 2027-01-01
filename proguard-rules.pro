# jsoup's optional regex engine is not shipped
-dontwarn com.google.re2j.**
# org.json comes from the platform
-dontwarn org.json.**
# TinyASR JNI methods resolved by name from libsparkbox_tinyasr.so
-keep class me.venkatesh.saveobsidian.LocalAsr {
    native <methods>;
}

