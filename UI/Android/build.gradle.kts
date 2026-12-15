import java.util.Properties

plugins {
    id("com.android.application") version "8.11.0"
    id("org.jetbrains.kotlin.android") version "2.1.20"
}

// With -PladybirdNativeBuildDir=<CMake build directory>, Gradle packages a native build made beforehand (with
// UI/Android/build-native.sh) instead of running CMake itself, which saves building everything a second time.
val prebuiltNativeBuildDir = providers.gradleProperty("ladybirdNativeBuildDir").orNull

// The version is in version.properties, which release.sh sets. Android orders the versions of an app by their version
// code, which major.minor.patch[.fix] gives as major * 100000000 + minor * 100000 + patch * 100 + fix. Versions before
// 0.3.3.1 had major * 1000000 + minor * 1000 + patch, which is below all of these.
val appVersion: String = Properties().apply { file("version.properties").inputStream().use { load(it) } }.getProperty("version")
val appVersionCode: Int = appVersion.split('.').let { parts ->
    require(parts.size in 3..4 && parts.all { it.toIntOrNull() != null }) { "version.properties: '$appVersion' isn't major.minor.patch[.fix]" }
    parts[0].toInt() * 100_000_000 + parts[1].toInt() * 100_000 + parts[2].toInt() * 100 + (parts.getOrNull(3)?.toInt() ?: 0)
}

// Release APKs are signed with the key in the keystore that LADYBIRD_KEYSTORE names, by LADYBIRD_KEY_ALIAS, with the
// passwords in LADYBIRD_KEYSTORE_PASSWORD and LADYBIRD_KEY_PASSWORD. Without it, they're left unsigned.
val releaseKeystore: String? = System.getenv("LADYBIRD_KEYSTORE")

android {
    namespace = "org.serenityos.ladybird"
    compileSdk = 35
    // FIXME: Replace the NDK version to a stable one (this is r29 beta 2)
    ndkVersion = "29.0.13599879"

    defaultConfig {
        // The app's own ID, apart from the Kotlin package that the code (and its JNI names) keep from upstream's port.
        applicationId = "org.unllock.ladybird"
        minSdk = 30
        targetSdk = 35
        versionCode = appVersionCode
        versionName = appVersion

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        if (prebuiltNativeBuildDir == null) {
            externalNativeBuild {
                cmake {
                    cppFlags += "-std=c++23"
                    arguments += listOf(
                        "-DANDROID_STL=c++_shared",
                        "-DLADYBIRD_VCPKG_TYPE=release",
                        "-DVCPKG_TARGET_ANDROID=ON",
                        "-DBUILD_SHARED_LIBS=ON",
                        "-DCMAKE_SKIP_INSTALL_RULES=ON"
                    )
                }
            }
        }
        ndk {
            // Specifies the ABI configurations of your native
            // libraries Gradle should build and package with your app.
            // armeabi-v7a is for 32-bit ARM devices, which the engine builds for with an interpreter for JavaScript,
            // as its optimizing JIT generates code for 64-bit targets only.
            abiFilters += listOf("armeabi-v7a", "x86_64", "arm64-v8a")
        }
    }

    if (releaseKeystore != null) {
        signingConfigs {
            create("release") {
                storeFile = file(releaseKeystore)
                storePassword = System.getenv("LADYBIRD_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("LADYBIRD_KEY_ALIAS")
                keyPassword = System.getenv("LADYBIRD_KEY_PASSWORD") ?: System.getenv("LADYBIRD_KEYSTORE_PASSWORD")
            }
        }
    }

    buildTypes {
        debug {
            versionNameSuffix = "-dev"
            if (prebuiltNativeBuildDir == null) externalNativeBuild {
                cmake {
                    // A CMake Debug build compiles with -ggdb3, which makes each LibWeb object ~12 MB and every
                    // binary that links LibWeb several GB. Line tables (-g1) still give symbolized backtraces.
                    arguments += "-DCMAKE_BUILD_TYPE=RelWithDebInfo"
                    // The Lagom tools are exported without a configuration (NOCONFIG), which vcpkg's default
                    // RelWithDebInfo mapping does not fall back to.
                    arguments += "-DCMAKE_MAP_IMPORTED_CONFIG_RELWITHDEBINFO=RelWithDebInfo;Release;None;NOCONFIG;"
                }
            }
        }
        release {
            signingConfig = signingConfigs.findByName("release")
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    kotlinOptions {
        jvmTarget = "11"
    }
    if (prebuiltNativeBuildDir == null) {
        externalNativeBuild {
            cmake {
                path = file("../../CMakeLists.txt")
                version = "3.23.0+"
            }
        }
    }

    // The helper processes are executables, which Android only lets an app run from its native library directory.
    // CMake builds them as lib<Name>.so into build/helpers, and they're installed (extracted) like any library.
    // A prebuilt native build's libraries are gathered into build/prebuilt-jni by build-native.sh.
    sourceSets {
        getByName("main") {
            jniLibs.srcDir("build/helpers")
            if (prebuiltNativeBuildDir != null)
                jniLibs.srcDir("build/prebuilt-jni")
        }
    }
    // The app speaks English only, so the libraries' translations would only make a few of their words differ.
    androidResources {
        localeFilters += "en"
    }
    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
        // Compressed, as the system compiles the code when it installs the app anyway.
        dex {
            useLegacyPackaging = true
        }
    }

    buildFeatures {
        buildConfig = true
        viewBinding = true
        prefab = true
    }
}

// Releases are for phones, so a release APK carries the ABIs phones run: arm64-v8a and, for 32-bit devices,
// armeabi-v7a, even when build/helpers and build/prebuilt-jni also hold an x86_64 build for the emulator.
// -PladybirdReleaseAbis=x86_64 (or a comma-separated list) makes a release APK of other ABIs, such as one to try R8's
// shrinking on the emulator.
val releaseAbis = providers.gradleProperty("ladybirdReleaseAbis").orNull?.split(',')?.map { it.trim() } ?: listOf("arm64-v8a", "armeabi-v7a")
androidComponents {
    onVariants(selector().withBuildType("release")) { variant ->
        for (abi in listOf("arm64-v8a", "armeabi-v7a", "x86", "x86_64") - releaseAbis.toSet())
            variant.packaging.jniLibs.excludes.add("lib/$abi/**")
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.6.1")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("androidx.swiperefreshlayout:swiperefreshlayout:1.1.0")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.browser:browser:1.8.0")
    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test.ext:junit:1.1.5")
    androidTestImplementation("androidx.test.ext:junit-ktx:1.1.5")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.5.1")
}
