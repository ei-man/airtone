# JNI entry points are resolved by name at runtime; R8 must not rename or
# strip the classes declaring external functions or their native methods.
-keepclasseswithmembernames,includedescriptorclasses class com.airtone.dsp.** {
    native <methods>;
}
