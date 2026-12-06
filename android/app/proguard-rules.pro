# Keep JNI bridge called from native-lib.cpp
-keep class dev.p2pbeam.app.NodeRuntimeBridge {
    *;
}
-keepclasseswithmembernames class * {
    native <methods>;
}

# Avoid non-fatal warnings from Java 8+/JDK annotations in dependencies
-dontwarn java.lang.invoke.StringConcatFactory
-dontwarn org.codehaus.mojo.animal_sniffer.IgnoreJRERequirement
