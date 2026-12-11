plugins {
    id("com.android.application") version "8.5.2" apply false
    id("com.android.library") version "8.5.2" apply false
    id("org.jetbrains.kotlin.android") version "1.9.24" apply false
    // Applied by :app and :receiver only when their google-services.json exists (see each module's build file).
    id("com.google.gms.google-services") version "4.4.2" apply false
}
