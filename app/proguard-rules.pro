# JNI entry points are resolved by name at runtime; R8 must not rename or
# strip the classes declaring external functions or their native methods.
-keepclasseswithmembernames,includedescriptorclasses class com.airtone.dsp.** {
    native <methods>;
}

# The Shizuku user service is instantiated by name in another process, so R8
# sees no reference to it. `foss` only; a no-op in `play`.
-keep class com.airtone.shizuku.ConsentOpsService { *; }
-keep interface com.airtone.shizuku.IConsentOps { *; }

# Logs and the technical detail name exceptions by class; keep those readable.
-keepnames class * extends java.lang.Throwable
