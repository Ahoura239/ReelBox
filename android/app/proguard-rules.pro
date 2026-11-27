# There are no Android deferred components in this app. Flutter's embedding
# includes an optional Play Store loader; R8 must remove it from the APK.
-dontwarn com.google.android.play.core.**
-dontoptimize
-dontobfuscate
-keep class !io.flutter.embedding.android.FlutterPlayStoreSplitApplication,!io.flutter.embedding.engine.deferredcomponents.PlayStoreDeferredComponentManager*,** { *; }