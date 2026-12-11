import java.io.DataInputStream
import java.io.File as JavaFile
import java.security.MessageDigest

plugins {
    alias(libs.plugins.android.application)
}

fun detectKeystoreType(file: JavaFile): String {
    val stream = DataInputStream(file.inputStream())
    val magic = try { stream.readInt() } catch (_: Exception) { 0 }
    stream.close()
    return if (magic == 0xFEEDFEED.toInt()) "JKS" else "PKCS12"
}

fun sha256(file: JavaFile): String = MessageDigest.getInstance("SHA-256")
    .digest(file.readBytes())
    .joinToString("") { "%02x".format(it) }

android {
    namespace = "salu.Kandoraq.Miauterm"
    compileSdk {
        version = release(37) {
            minorApiLevel = 2
        }
    }

    ndkVersion = "26.1.10909125"

    defaultConfig {
        applicationId = "salu.Kandoraq.Miauterm"
        minSdk = 29

        targetSdk = 36
        versionCode = 30021
        versionName = "0.2.1"
    }

    flavorDimensions += "abi"
    productFlavors {
        create("arm64") {
            dimension = "abi"
            ndk { abiFilters += "arm64-v8a" }
            buildConfigField("String", "GUEST_ARCH", "\"arm64\"")
            buildConfigField(
                "String",
                "ROOTFS_SHA256",
                "\"${sha256(file("src/arm64/assets/debian-arm64.tar.zst"))}\""
            )
        }
        create("armv7") {
            dimension = "abi"
            ndk { abiFilters += "armeabi-v7a" }
            buildConfigField("String", "GUEST_ARCH", "\"armv7\"")
            buildConfigField(
                "String",
                "ROOTFS_SHA256",
                "\"${sha256(file("src/armv7/assets/debian-armhf.tar.zst"))}\""
            )
        }
        create("x64") {
            dimension = "abi"
            ndk { abiFilters += "x86_64" }
            buildConfigField("String", "GUEST_ARCH", "\"x64\"")
            buildConfigField(
                "String",
                "ROOTFS_SHA256",
                "\"${sha256(file("src/x64/assets/debian-amd64.tar.zst"))}\""
            )
        }
    }

    buildFeatures {
        buildConfig = true
        viewBinding = true
    }

    androidResources {
        noCompress += listOf("zst")
    }

    val releaseStoreFile = System.getenv("RELEASE_STORE_FILE")
    val releaseStorePassword = System.getenv("RELEASE_STORE_PASSWORD")
    val releaseKeyAlias = System.getenv("RELEASE_KEY_ALIAS")
    val releaseKeyPassword = System.getenv("RELEASE_KEY_PASSWORD")
    val resolvedCustomKeystore = if (!releaseStoreFile.isNullOrEmpty()) {
        val candidate = file(releaseStoreFile)
        if (candidate.exists()) candidate else rootProject.file(releaseStoreFile)
    } else {
        null
    }

    val signingConfigured = resolvedCustomKeystore != null &&
        resolvedCustomKeystore.exists() &&
        !releaseStorePassword.isNullOrEmpty() &&
        !releaseKeyAlias.isNullOrEmpty() &&
        !releaseKeyPassword.isNullOrEmpty()
    val activeKeystore: JavaFile? = if (signingConfigured) resolvedCustomKeystore else null
    val activeStorePass: String? = if (signingConfigured) releaseStorePassword else null
    val activeAlias: String? = if (signingConfigured) releaseKeyAlias else null
    val activeKeyPass: String? = if (signingConfigured) releaseKeyPassword else null
    val hasReleaseSigning = activeKeystore != null

    if (!hasReleaseSigning) {
        project.tasks.matching {
            it.name.matches(Regex("^(assemble|bundle|package).*Release$"))
        }.configureEach {
            doFirst {
                throw GradleException(
                    "Release build requires the release signing environment variables (RELEASE_STORE_FILE, RELEASE_STORE_PASSWORD, RELEASE_KEY_ALIAS, RELEASE_KEY_PASSWORD)."
                )
            }
        }
    }

    signingConfigs {
        create("release") {
            if (activeKeystore != null && activeStorePass != null && activeAlias != null && activeKeyPass != null) {
                storeType = detectKeystoreType(activeKeystore)
                storeFile = activeKeystore
                storePassword = activeStorePass
                keyAlias = activeAlias
                keyPassword = activeKeyPass
            } else {
                storeFile = rootProject.file("release-keystore-not-configured.p12")
                storePassword = "not-configured"
                keyAlias = "not-configured"
                keyPassword = "not-configured"
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfig = signingConfigs.getByName("release")
        }
        debug {
            applicationIdSuffix = ".debug"
            isDebuggable = true
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }

    testOptions {
        unitTests {
            // Plain JUnit suites (runtime/session) call android.system.Os and
            // android.util.Log stubs directly; Robolectric suites shadow them.
            // The blanket default stays scoped to this module only.
            isReturnDefaultValues = true

            isIncludeAndroidResources = true
            all {
                it.maxHeapSize = "2g"

                // Robolectric downloads Android SDK jars outside Gradle's repository resolver.
                // Use Maven Central's canonical endpoint so CI can fetch the matching checksums.
                it.systemProperty(
                    "robolectric.dependency.repo.url",
                    "https://repo.maven.apache.org/maven2"
                )

                it.testLogging.exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
            }
        }
    }

    lint {
        checkReleaseBuilds = true
        abortOnError = true
    }
}

dependencies {
    implementation(project(":core:terminal-engine"))
    implementation("androidx.annotation:annotation:1.11.0")
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.material)
    implementation(libs.androidx.preference)
    implementation(libs.androidx.drawerlayout)
    implementation(libs.androidx.recyclerview)
    implementation(libs.androidx.activity)

    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
}
