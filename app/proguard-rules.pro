# Keep source locations in R8 mapping files so release stack traces can be retraced.
-keepattributes SourceFile,LineNumberTable

# ML Kit discovers component registrars by class name and calls their public no-arg constructors.
-keep class * implements com.google.firebase.components.ComponentRegistrar {
    public <init>();
}

# Kii Secure Auth uses reflective Kotlin APIs and JNI native entry points.
-keepattributes Signature,InnerClasses,EnclosingMethod,*Annotation*
-keep class com.kii.** { *; }
-keep class kr.co.kii.** { *; }
-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}
