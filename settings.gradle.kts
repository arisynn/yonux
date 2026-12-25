pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        maven("https://maven-central.storage-download.googleapis.com/maven2/")
        mavenCentral()
    }
}

rootProject.name = "Yonux"
include(":app")
include(":terminal-emulator")
include(":terminal-view")
include(":lorie")
include(":shell-loader:stub")

project(":lorie").projectDir = file("third_party/termux-x11/lorie")
project(":shell-loader:stub").projectDir = file("third_party/termux-x11/shell-loader/stub")
