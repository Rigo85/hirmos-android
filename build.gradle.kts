plugins {
    id("com.android.application") version "9.5.3" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.4.21" apply false
    id("com.google.devtools.ksp") version "2.3.14" apply false
}
allprojects {
    providers.environmentVariable("HIRMOS_ANDROID_BUILD_ROOT").orNull?.let { root ->
        layout.buildDirectory.set(file("$root/${project.name}"))
    }
    dependencyLocking { lockAllConfigurations() }
}
