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
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"
    }
    buildFeatures { compose = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    packaging.resources.excludes += setOf("META-INF/LICENSE*", "META-INF/NOTICE*")
    packaging.jniLibs.keepDebugSymbols += setOf("**/libsqliteJni.so", "**/libandroidx.graphics.path.so")
    sourceSets["main"].jniLibs.srcDir(tatoJniDir)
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
    implementation("androidx.media3:media3-ui:1.5.1")
    implementation("androidx.work:work-runtime-ktx:2.10.0")
    implementation("io.coil-kt:coil-compose:2.7.0")
}

tasks.register<Exec>("buildTatoSource") {
    workingDir = rootProject.file("source")
    environment("ANDROID_NDK_HOME", android.ndkDirectory.absolutePath)
    inputs.file(rootProject.file("source/Cargo.toml"))
    inputs.file(rootProject.file("source/Cargo.lock"))
    inputs.dir(rootProject.file("source/src"))
    outputs.dir(tatoJniDir)
    commandLine(
        "cargo", "ndk",
        "-t", "arm64-v8a",
        "-o", tatoJniDir.get().asFile.absolutePath,
        "build", "--release", "--lib"
    )
}

tasks.named("preBuild").configure {
    dependsOn("buildTatoSource")
}
