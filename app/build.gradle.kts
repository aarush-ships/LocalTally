plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.ksp)
}

android {
    testOptions {
        unitTests {
            isIncludeAndroidResources = true
        }
    }
    namespace = "com.aarush.localtally"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.aarush.localtally"
        minSdk = 26
        targetSdk = 36
        // CI passes the run number so every published build can install over the last one.
        versionCode = (System.getenv("LOCALTALLY_VERSION_CODE") ?: "1").toInt()
        versionName = System.getenv("LOCALTALLY_VERSION_NAME") ?: "1.0.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    // Release signing comes from CI secrets; nothing secret lives in the repo.
    val releaseKeystore = System.getenv("LOCALTALLY_KEYSTORE_PATH")
    signingConfigs {
        if (releaseKeystore != null) {
            create("release") {
                storeFile = file(releaseKeystore)
                storePassword = System.getenv("LOCALTALLY_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("LOCALTALLY_KEY_ALIAS")
                keyPassword = System.getenv("LOCALTALLY_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            if (releaseKeystore != null) signingConfig = signingConfigs.getByName("release")
            isDebuggable = false
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

ksp {
    // Export Room schemas so every database version is recorded in git and
    // migrations can be written and tested against it. Commit app/schemas/.
    arg("room.schemaLocation", "$projectDir/schemas")
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.ui)
    implementation(libs.androidx.ui.graphics)
    implementation(libs.androidx.ui.tooling.preview)
    implementation(libs.androidx.material3)
    implementation(libs.androidx.material.icons.extended)
    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)
    implementation(libs.androidx.work.runtime.ktx)
    implementation(libs.kotlinx.coroutines.android)

    testImplementation(libs.junit)
    // Robolectric + Room tests for reboot, restore, upgrade and approval paths
    testImplementation("org.robolectric:robolectric:4.14.1")
    testImplementation("androidx.test:core-ktx:1.6.1")
    testImplementation("androidx.test.ext:junit-ktx:1.2.1")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
}

// Robolectric downloads its Android runtime jar itself at test time, and that download
// fails on GitHub runners. Let Gradle fetch it (cached, with retries) and run Robolectric
// offline against the copy. Keep the version in step with robolectric + sdk in
// src/test/resources/robolectric.properties.
//
// One configuration per jar: in a single configuration Gradle would keep only the newest
// version of android-all-instrumented. SDK 34 runs the tests; Robolectric also loads app
// resources with its newest SDK (35).
val robolectricRuntimes = listOf(
    "14-robolectric-10818077-i7",
    "15-robolectric-12650502-i7",
).map { version ->
    configurations.create("robolectricRuntime-$version") { isTransitive = false }.also {
        dependencies.add(it.name, "org.robolectric:android-all-instrumented:$version")
    }
}
val robolectricJarsDir = layout.buildDirectory.dir("robolectric-jars")
val copyRobolectricJars by tasks.registering(Copy::class) {
    from(robolectricRuntimes)
    into(robolectricJarsDir)
    doLast {
        val jars = robolectricJarsDir.get().asFile.listFiles().orEmpty().map { "${it.name} (${it.length()} bytes)" }
        check(jars.size == robolectricRuntimes.size) { "Expected ${robolectricRuntimes.size} Robolectric runtime jars, found: $jars" }
        logger.lifecycle("Robolectric runtime jars: $jars")
    }
}
tasks.withType<Test>().configureEach {
    dependsOn(copyRobolectricJars)
    systemProperty("robolectric.offline", "true")
    systemProperty("robolectric.dependency.dir", robolectricJarsDir.get().asFile.absolutePath)
    // Print the full failure message in CI logs instead of just the exception class.
    testLogging { exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
}
