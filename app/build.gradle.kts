import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.multiplatform")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.compose")
}

/** The release both apps carry; server/common.py VERSION names the same release. */
val pocketVersion = "0.7.3"

// The desktop app reads its version from a generated constant.
val desktopBuild by tasks.registering {
    val out = layout.buildDirectory.dir("generated/desktopBuild")
    val version = pocketVersion
    inputs.property("version", version)
    outputs.dir(out)
    doLast {
        val file = out.get().file("dev/pocketade/DesktopBuild.kt").asFile
        file.parentFile.mkdirs()
        file.writeText("package dev.pocketade\n\ninternal object DesktopBuild { const val VERSION = \"$version\" }\n")
    }
}

// One module, two apps: Android (src/androidMain) and desktop JVM (src/desktopMain) share src/commonMain.
kotlin {
    androidTarget { compilerOptions { jvmTarget.set(JvmTarget.JVM_17) } }
    jvm("desktop") { compilerOptions { jvmTarget.set(JvmTarget.JVM_17) } }
    sourceSets {
        commonMain.dependencies {
            implementation(compose.runtime)
            implementation(compose.foundation)
            implementation(compose.material3)
            implementation(compose.ui)
            implementation(compose.components.resources)
            implementation("org.jetbrains.compose.material:material-icons-core:1.7.3")
            implementation("org.jetbrains.androidx.lifecycle:lifecycle-viewmodel-compose:2.9.0")
            implementation("org.jetbrains.androidx.lifecycle:lifecycle-runtime-compose:2.9.0")
            implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
            implementation("com.hierynomus:sshj:0.39.0")
            implementation("org.bouncycastle:bcprov-jdk18on:1.80")
            implementation("org.bouncycastle:bcpkix-jdk18on:1.80")
            implementation("org.slf4j:slf4j-nop:2.0.16")
        }
        androidMain.dependencies {
            implementation(project.dependencies.platform("androidx.compose:compose-bom:2025.04.01"))
            implementation("androidx.activity:activity-compose:1.10.1")
            implementation("androidx.webkit:webkit:1.13.0")
            implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
        }
        androidUnitTest.dependencies { implementation("junit:junit:4.13.2") }
        val desktopMain by getting {
            dependencies {
                implementation(compose.desktop.currentOs)
                // `-PallOs`: one JAR that runs on Windows, macOS and Linux (each OS's Skia graphics library inside).
                if (project.hasProperty("allOs")) listOf(compose.desktop.linux_x64, compose.desktop.linux_arm64, compose.desktop.windows_x64,
                    compose.desktop.macos_x64, compose.desktop.macos_arm64).forEach { implementation(it) }
                implementation("org.jetbrains.kotlinx:kotlinx-coroutines-swing:1.10.2")
                implementation("org.json:json:20250107")
                // The terminal emulator IntelliJ uses; Swing, embedded with SwingPanel. 3.72 is the last built with Kotlin 2.1.
                implementation("org.jetbrains.jediterm:jediterm-core:3.72")
                implementation("org.jetbrains.jediterm:jediterm-ui:3.72")
            }
            kotlin.srcDir(desktopBuild)
        }
    }
}

android {
    namespace = "dev.pocketade"
    compileSdk = 35
    defaultConfig {
        applicationId = "dev.pocketade"
        minSdk = 28
        targetSdk = 35
        versionCode = 21
        versionName = pocketVersion
    }
    buildFeatures { compose = true; buildConfig = true }
    buildTypes {
        getByName("release") {
            isMinifyEnabled = true
            isShrinkResources = true
            // No signingConfig: the owner signs with scripts/sign-release.sh, whose key agents cannot use.
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    packaging { resources.excludes += setOf("META-INF/INDEX.LIST", "META-INF/DEPENDENCIES", "META-INF/*.SF", "META-INF/*.RSA", "META-INF/*.DSA", "META-INF/versions/**/OSGI-INF/MANIFEST.MF") }
}

// Icons shared by every platform live in src/commonMain/composeResources and are reached through Res.
compose.resources {
    packageOfResClass = "dev.pocketade.res"
    generateResClass = always
}

dependencies {
    debugImplementation("androidx.compose.ui:ui-tooling")
}

// Desktop: `./gradlew :app:run`; one JAR for every OS with `:app:packageUberJarForCurrentOS -PallOs` (needs Java 17+);
// an installer with `:app:packageDeb` (Linux), `packageMsi` (Windows) or `packageDmg` (macOS), each built on that OS.
compose.desktop {
    application {
        mainClass = "dev.pocketade.MainKt"
        nativeDistributions {
            targetFormats(TargetFormat.Deb, TargetFormat.Rpm, TargetFormat.Msi, TargetFormat.Exe, TargetFormat.Dmg)
            packageName = "Pocket ADE"
            packageVersion = pocketVersion
            description = "Your Linux PC's AI conversations, code and terminals"
            vendor = "Pocket ADE"
            modules("java.naming", "jdk.crypto.ec", "java.management", "jdk.unsupported")
            linux { packageName = "pocket-ade"; menuGroup = "Development"; iconFile.set(project.file("packaging/icon.png")) }
            windows { menuGroup = "Pocket ADE"; upgradeUuid = "6f2f5a7e-1c0b-4c55-9a3e-2b8d6f0c4e71"; iconFile.set(project.file("packaging/icon.ico")) }
            macOS {
                bundleID = "dev.pocketade.desktop"
                iconFile.set(project.file("packaging/icon.icns"))
                // A Mac bundle's major version must be above 0, so 0.x.y ships there as 1.x.y.
                packageVersion = "1." + pocketVersion.substringAfter('.')
            }
        }
    }
}

// Merged into one JAR, BouncyCastle's signature files no longer match and Java refuses to start; leave them out.
tasks.matching { it.name == "packageUberJarForCurrentOS" }.configureEach {
    (this as org.gradle.jvm.tasks.Jar).exclude("META-INF/*.SF", "META-INF/*.DSA", "META-INF/*.RSA", "META-INF/*.EC")
}
