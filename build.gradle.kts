plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
    // Select the compiler used by AGP built-in Kotlin without applying a second Android plugin.
    alias(libs.plugins.kotlin.jvm) apply false
}

// Make jitpack available to all subprojects (required by termux-shared → hiddenapibypass)
allprojects {
    repositories {
        google()
        mavenCentral()
        maven(url = "https://jitpack.io")
    }
}

// Finalize after each embedded module's own DSL so its upstream template cannot
// overwrite the host compile SDK. Target SDK remains a separate behavior choice.
subprojects {
    pluginManager.withPlugin("com.android.application") {
        extensions.configure<com.android.build.api.variant.ApplicationAndroidComponentsExtension> {
            finalizeDsl { it.compileSdk { version = release(37) { minorApiLevel = 2 } } }
        }
    }
    pluginManager.withPlugin("com.android.library") {
        extensions.configure<com.android.build.api.variant.LibraryAndroidComponentsExtension> {
            finalizeDsl { it.compileSdk { version = release(37) { minorApiLevel = 2 } } }
        }
    }
}
