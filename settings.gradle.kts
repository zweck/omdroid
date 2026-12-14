pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "EDM LLM"

include(":app")

// Required Android terminal and X11 dependencies used by the existing host runtime.
include(":terminal-emulator")
project(":terminal-emulator").projectDir = file("termux-app/terminal-emulator")

include(":terminal-view")
project(":terminal-view").projectDir = file("termux-app/terminal-view")

include(":termux-shared")
project(":termux-shared").projectDir = file("termux-app/termux-shared")

include(":termux-x11-stub")
project(":termux-x11-stub").projectDir = file("termux-x11/shell-loader/stub")

include(":termux-x11-app")
project(":termux-x11-app").projectDir = file("termux-x11/lorie")
