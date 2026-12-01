# ProGuard rules for Issue Tracker - Agent A
-keepattributes *Annotation*
-keepclassmembers class * {
    @kotlinx.serialization.SerialName <fields>;
}
