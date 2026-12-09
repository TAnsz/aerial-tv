# Accessibility service and activities are referenced from the manifest; AGP keeps them.

# R8 inlines OnBackPressedDispatcher$Api34Impl into the dispatcher's constructor, so the class
# that implements OnBackAnimationCallback (API 34) is resolved on every Android version. ART on
# Android 8.0 fails that class and logs NoClassDefFoundError on each Home (XGIMI Z6X, issue #303).
# Kept, the reference stays in a class that only API 34+ loads.
-keep class androidx.activity.OnBackPressedDispatcher$Api34Impl { *; }
-keep class androidx.activity.OnBackPressedDispatcher$Api33Impl { *; }

# The Shizuku user service is loaded from this APK by name, in a process we do not control:
# Shizuku's server reflects on the class and calls a constructor with or without a Context. R8
# cannot see that reference, so both the class and its constructors would be renamed or removed.
-keep class app.orchard.tv.shizuku.VoiceShell { *; }
# The AIDL stub and proxy are looked up by class name in that other process too.
-keep class app.orchard.tv.shizuku.IVoiceShell { *; }
-keep interface app.orchard.tv.shizuku.IVoiceShell { *; }
# Shizuku's own client classes are reached from its provider path.
-keep class rikka.shizuku.** { *; }
