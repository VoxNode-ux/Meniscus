plugins {
    id("com.android.application")   // AGP 9 bundles Kotlin support (Kotlin 2.4.21 via built-in)
}

android {
    namespace = "dev.meniscus.app"
    compileSdk = 37

    defaultConfig {
        applicationId = "dev.meniscus.app"
        minSdk = 30
        targetSdk = 37
        versionCode = 1
        versionName = "0.1.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    // Release signing comes from the environment (CI secrets); falls back to the debug key for local builds.
    val ksPath = System.getenv("KEYSTORE_PATH")
    signingConfigs {
        if (ksPath != null) create("ci") {
            storeFile = file(ksPath)
            storePassword = System.getenv("KEYSTORE_PASSWORD")
            keyAlias = System.getenv("KEY_ALIAS")
            keyPassword = System.getenv("KEY_PASSWORD")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("ci") ?: signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    androidResources { localeFilters += "en" }

    lint {
        abortOnError = true            // lint errors fail the build
        checkReleaseBuilds = true
        checkDependencies = true
        warningsAsErrors = false       // flip to true once the first clean baseline exists
        lintConfig = file("lint.xml")
        htmlReport = true
        sarifReport = true
    }

    testOptions {
        unitTests {
            // android.util.Half / Choreographer stubs return 0/null instead of throwing, so the pure-JVM
            // proofs can load FluidEngine. Nothing in the OFF path may actually touch them (the test asserts it).
            isReturnDefaultValues = true
            all { it.useJUnitPlatform() }
        }
    }
}

kotlin { jvmToolchain(21) }

dependencies {
    // Test-only. Nothing here reaches the APK: the runtime classpath stays empty (verify_release.sh enforces it).
    testImplementation(platform("org.junit:junit-bom:6.1.3"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
}

// Note: the Kotlin stdlib is added implicitly (the code uses kotlin.math / coerceIn);
// the dependencies {} block stays empty and R8 shrinks the stdlib to only what is used.
