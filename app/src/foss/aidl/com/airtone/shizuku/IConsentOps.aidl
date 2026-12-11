package com.airtone.shizuku;

/** What AirTone asks a shell-privileged process to do with `PROJECT_MEDIA`. */
interface IConsentOps {

    // Numbered because destroy is: aidl wants ids on every method or none.
    boolean allowCaptureConsent(String packageName) = 1;
    boolean resetCaptureConsent(String packageName) = 2;

    // The fixed code Shizuku sends on unbind; without it the process outlives the call.
    void destroy() = 16777114;
}
