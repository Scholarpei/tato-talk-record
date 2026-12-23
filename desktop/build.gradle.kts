plugins {
    kotlin("jvm")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.compose") version "1.7.3"
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}
kotlin { compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }

dependencies {
    implementation(project(":core"))
    implementation(compose.desktop.currentOs)
    implementation(compose.material3)
    implementation(compose.materialIconsExtended)
    implementation("net.java.dev.jna:jna-platform:5.16.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-swing:1.9.0")
    testImplementation(kotlin("test-junit"))
}

compose.desktop {
    application {
        mainClass = "tato.DesktopKt"
        nativeDistributions {
            packageName = "TatoRecord"
            packageVersion = "0.1.0"
            modules("java.sql", "jdk.crypto.ec", "jdk.unsupported", "java.net.http", "jdk.charsets", "java.naming")
        }
    }
}
