plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.ahura.miniruntime"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.ahura.miniruntime"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "1.0.0"
        // The runtime is built for 64-bit ARM phones (target device: Galaxy A31, arm64-v8a).
        ndk {
            abiFilters += "arm64-v8a"
        }
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    // The executor and agent sources live in their own folders (executor/, agent/) as
    // listed in the project layout, and are compiled into the app module.
    sourceSets.getByName("main") {
        java.setSrcDirs(listOf("src/main/java", "../executor", "../agent"))
    }

    packaging {
        jniLibs {
            // extractNativeLibs=true (manifest) + legacy packaging: Android extracts
            // libahura_busybox.so and libahura_proc.so into the read-only native
            // library directory at install time, where execve is allowed on Android 10+.
            useLegacyPackaging = true
        }
        resources {
            excludes += setOf("META-INF/*.version", "META-INF/*.kotlin_module", "DebugProbesKt.bin")
        }
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // Signed with the debug key so the release APK is installable for testing.
            // Replace with your own release key for distribution.
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }

    testOptions {
        unitTests {
            isIncludeAndroidResources = false
            all { test ->
                // Host-built libahura_proc.so (scripts/test-host.sh builds it).
                test.systemProperty("ahura.native.library", rootProject.file("native/host/build/libahura_proc.so").absolutePath)
                test.systemProperty("ahura.host.busybox", rootProject.file("runtime/out/host/busybox").absolutePath)
                test.maxHeapSize = "512m"
            }
        }
    }

    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }
}

dependencies {
    // Long-running background jobs. The foreground service uses only framework APIs.
    implementation("androidx.work:work-runtime:2.9.1")

    testImplementation("junit:junit:4.13.2")

    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test:rules:1.6.1")
}
