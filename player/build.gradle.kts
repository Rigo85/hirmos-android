import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.sin

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.devtools.ksp")
}

// Untagged builds keep the installed test app's identity. Only a tagged release
// can use the distribution package. Never let it opt into the emulator transport.
val labHttp = providers.gradleProperty("hirmosLabHttp").orNull?.toBooleanStrict() ?: false
val distribution = providers.gradleProperty("hirmosReleaseTag").orNull?.let { tag ->
    require(!labHttp) { "Distribution builds require HTTPS" }
    val match = Regex("""v(0|[1-9][0-9]{0,3})\.(0|[1-9][0-9]{0,2})\.(0|[1-9][0-9]{0,2})""")
        .matchEntire(tag) ?: error("Expected a stable tag vMAJOR.MINOR.PATCH")
    val (major, minor, patch) = match.destructured
    require(major.toInt() <= 2099) { "Version exceeds the supported Android versionCode range" }
    val code = major.toInt() * 1_000_000 + minor.toInt() * 1_000 + patch.toInt()
    require(code > 0) { "v0.0.0 is not a release" }
    tag.drop(1) to code
}

android {
    namespace = "org.hirmos.android"
    compileSdk { version = release(37) { minorApiLevel = 2 } }
    defaultConfig {
        applicationId = "org.example.hirmos.lab"
        minSdk = 29
        targetSdk = 37
        versionCode = 1
        versionName = "0.1.0-lab"
        buildConfigField("boolean", "ALLOW_LAB_HTTP", labHttp.toString())
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures { compose = true; buildConfig = true }
    if (labHttp) {
        for (build in listOf("debug", "release")) {
            sourceSets.getByName(build).res.directories.add("src/labHttp/res")
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
}
androidComponents.onVariants(androidComponents.selector().withBuildType("release")) { variant ->
    distribution?.let { (name, code) ->
        variant.applicationId.set("org.hirmos.android")
        variant.outputs.forEach { output ->
            output.versionName.set(name)
            output.versionCode.set(code)
        }
    }
}
ksp { arg("room.schemaLocation", "$projectDir/schemas") }

// Original deterministic PCM fixtures, generated at build time, no network/audio conversion.
abstract class GenerateFixtures : DefaultTask() {
    @get:OutputDirectory abstract val outputDirectory: DirectoryProperty
    @TaskAction fun generate() {
        val folder = outputDirectory.get().asFile.resolve("raw").apply { mkdirs() }
        val sampleRate = 44100
        val seconds = 18
        for ((name, root) in listOf("signal_a" to 220.0, "signal_b" to 329.6276)) {
            val samples = sampleRate * seconds
            val bytes = samples * 2
            val buffer = ByteBuffer.allocate(44 + bytes).order(ByteOrder.LITTLE_ENDIAN)
            buffer.put("RIFF".toByteArray()).putInt(36 + bytes).put("WAVEfmt ".toByteArray())
            buffer.putInt(16).putShort(1).putShort(1).putInt(sampleRate).putInt(sampleRate * 2)
            buffer.putShort(2).putShort(16).put("data".toByteArray()).putInt(bytes)
            repeat(samples) { i ->
                val t = i.toDouble() / sampleRate
                val envelope = minOf(1.0, t / 0.04, (seconds - t) / 0.08)
                val pulse = 0.7 + 0.3 * sin(2 * PI * t / 3)
                val note = sin(2 * PI * root * t) + 0.3 * sin(2 * PI * root * 1.5 * t)
                buffer.putShort((note * envelope * pulse * 2200).toInt().toShort())
            }
            folder.resolve("$name.wav").writeBytes(buffer.array())
        }
    }
}
val generateFixtures = tasks.register<GenerateFixtures>("generateFixtures") {
    outputDirectory.set(layout.buildDirectory.dir("generated/fixtures/assets"))
}
androidComponents.onVariants { variant ->
    // Keep PCM data in the instrumentation APK only. Neither app variant ships it.
    variant.androidTest?.sources?.assets?.addGeneratedSourceDirectory(generateFixtures, GenerateFixtures::outputDirectory)
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2026.11.01"))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.11.1")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.11.1")
    implementation("androidx.media3:media3-exoplayer:1.11.1")
    implementation("androidx.media3:media3-session:1.11.1")
    implementation("androidx.media3:media3-datasource-okhttp:1.11.1")
    implementation("androidx.room:room-runtime:2.8.5")
    implementation("com.squareup.okhttp3:okhttp:5.5.1")
    implementation("io.socket:socket.io-client:2.1.2") {
        exclude(group = "org.json", module = "json")
    }
    ksp("androidx.room:room-compiler:2.8.5")
    testImplementation("junit:junit:4.13.2")
    testImplementation("com.squareup.okhttp3:mockwebserver3:5.5.1")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test:core-ktx:1.7.0")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    androidTestImplementation("com.squareup.okhttp3:mockwebserver3:5.5.1")
}
