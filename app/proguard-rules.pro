# Keep Android entry points referenced by AndroidManifest.xml
-keep class com.example.installer.MainActivity { *; }
-keep class com.example.installer.InstallService { *; }
-keep class com.example.installer.InstallStatusReceiver { *; }

# Suppress harmless warnings from Play Services / coroutines
-dontwarn kotlinx.coroutines.**
-dontwarn com.google.android.gms.**
