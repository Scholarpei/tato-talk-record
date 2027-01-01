import java.security.MessageDigest

plugins {
    id("com.android.application")
    kotlin("android")
    id("org.jetbrains.kotlin.plugin.compose")
}

val tatoJniDir = layout.buildDirectory.dir("generated/tatoSource/jniLibs")

android {
    namespace = "com.scholarpei.tatorecord"
    compileSdk = 35
    buildToolsVersion = "35.0.1"
    ndkVersion = "27.0.12077973"

    defaultConfig {
        applicationId = "com.scholarpei.tatorecord"
        manifestPlaceholders["appLabel"] = "映迹"
        minSdk = 26
        targetSdk = 35
        versionCode = 3
        versionName = "0.1.2"
    }
    buildTypes {
        create("daily") {
            // Match the signing identity of the original installed app for in-place updates.
            signingConfig = signingConfigs.getByName("debug")
            matchingFallbacks += "debug"
            isDebuggable = true
        }
        getByName("debug") {
            applicationIdSuffix = ".acceptance"
            versionNameSuffix = "-debug"
            manifestPlaceholders["appLabel"] = "映迹·调试"
            manifestPlaceholders["accountTarget"] = "com.scholarpei.tatorecord.acceptance"
        }
    }
    buildFeatures { compose = true }
    testOptions.unitTests.isIncludeAndroidResources = true
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    packaging.resources.excludes += setOf("META-INF/LICENSE*", "META-INF/NOTICE*")
    packaging.jniLibs.keepDebugSymbols += setOf("**/libsqliteJni.so", "**/libandroidx.graphics.path.so")
    sourceSets["main"].jniLibs.srcDir(tatoJniDir)
}

androidComponents.beforeVariants(androidComponents.selector().withBuildType("release")) {
    it.enable = false
}

// Freeze both outputs together. Publishing must never rebuild a newer working tree.
tasks.register("assembleCandidate") {
    dependsOn("assembleDebug", "assembleDaily")
    val apkRoot = layout.buildDirectory.dir("outputs/apk")
    val candidate = rootProject.layout.projectDirectory.dir(".work/android-candidate")
    doLast {
        fun sha256(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().buffered().use { stream ->
                val buffer = ByteArray(65536)
                while (true) {
                    val count = stream.read(buffer)
                    if (count < 0) break
                    digest.update(buffer, 0, count)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }
        val root = apkRoot.get().asFile
        val debugHash = sha256(root.resolve("debug/android-debug.apk"))
        val daily = root.resolve("daily/android-daily.apk")
        val dailyHash = sha256(daily)
        val dir = candidate.asFile
        dir.mkdirs()
        daily.copyTo(dir.resolve(daily.name), overwrite = true)
        root.resolve("daily/output-metadata.json").copyTo(dir.resolve("output-metadata.json"), overwrite = true)
        dir.resolve("sha256.properties").writeText("debug=$debugHash\ndaily=$dailyHash\n")
    }
}

kotlin {
    compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
}

dependencies {
    implementation(project(":core"))
    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.activity:activity-compose:1.10.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.media3:media3-exoplayer:1.5.1")
    implementation("androidx.media3:media3-session:1.5.1")
    implementation("androidx.media3:media3-ui:1.5.1")
    implementation("androidx.work:work-runtime-ktx:2.10.0")
    implementation("io.coil-kt:coil-compose:2.7.0")

    testImplementation(kotlin("test-junit"))
    testImplementation("org.robolectric:robolectric:4.14.1")
    testImplementation("androidx.compose.ui:ui-test-junit4")
}

// Local Android tests run on the host JVM and need its SQLite native library.
configurations.matching { it.name.endsWith("UnitTestRuntimeClasspath") }.configureEach {
    resolutionStrategy.dependencySubstitution {
        substitute(module("androidx.sqlite:sqlite-bundled"))
            .using(module("androidx.sqlite:sqlite-bundled-jvm:2.5.2"))
    }
}

tasks.register<Exec>("buildTatoSource") {
    workingDir = rootProject.file("source")
    environment("ANDROID_NDK_HOME", android.ndkDirectory.absolutePath)
    inputs.file(rootProject.file("source/Cargo.toml"))
    inputs.file(rootProject.file("source/Cargo.lock"))
    inputs.dir(rootProject.file("source/src"))
    inputs.file(rootProject.file("source/vendor/tatotalk-cli/Cargo.toml"))
    inputs.dir(rootProject.file("source/vendor/tatotalk-cli/src"))
    outputs.dir(tatoJniDir)
    commandLine(
        "cargo", "ndk",
        "-t", "arm64-v8a",
        "-o", tatoJniDir.get().asFile.absolutePath,
        "build", "--release", "--lib", "--locked"
    )
}

// Robolectric keeps classloader-local executors and exception handlers alive across test
// classes. Isolate each class in its own test JVM so one class cannot starve the next.
tasks.withType<Test>().configureEach {
    forkEvery = 1
}

// Only APK/AAB packaging consumes the arm64 library. JVM tests need no NDK.
tasks.matching { it.name.startsWith("merge") && it.name.endsWith("JniLibFolders") }.configureEach {
    dependsOn("buildTatoSource")
}
