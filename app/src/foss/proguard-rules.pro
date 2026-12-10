# The Shizuku user service is instantiated by name in another process, so R8
# sees no reference to it.
-keep class com.airtone.shizuku.ConsentOpsService { *; }
-keep interface com.airtone.shizuku.IConsentOps { *; }
