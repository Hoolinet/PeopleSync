# Keep TDLib JNI and generated API bindings intact.
-keep class org.drinkless.tdlib.** { *; }
-keep class com.google.i18n.phonenumbers.** { *; }
# Preserve Android components and Compose runtime entry points.
-keep class com.paxios.sync.MainActivity { *; }
