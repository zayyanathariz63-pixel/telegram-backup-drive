# Keep official TDLib JNI bindings and callback classes intact
-keep class org.drinkless.tdlib.** { *; }
-keepclasseswithmembernames class org.drinkless.tdlib.** {
    native <methods>;
}
