# Keep source locations in R8 mapping files so release stack traces can be retraced.
-keepattributes SourceFile,LineNumberTable

# ML Kit discovers component registrars by class name and calls their public no-arg constructors.
-keep class * implements com.google.firebase.components.ComponentRegistrar {
    public <init>();
}
