plugins {
    id("com.android.application")
    kotlin("android")
    kotlin("plugin.compose")
    kotlin("plugin.serialization")
    kotlin("kapt")
    id("com.google.dagger.hilt.android")
    id("androidx.room")
}

val signingNames = listOf("ANDROID_KEYSTORE_PATH", "ANDROID_KEYSTORE_PASSWORD", "ANDROID_KEY_ALIAS", "ANDROID_KEY_PASSWORD")
val signingReady = signingNames.all { !System.getenv(it).isNullOrBlank() }
val useTestSigning = providers.gradleProperty("repoLedgerTestSigning").orNull == "true"
check(!useTestSigning || signingNames.none { !System.getenv(it).isNullOrBlank() }) {
    "Do not combine public test signing with external signing credentials."
}
fun githubClientId(name: String): String {
    val value = System.getenv(name).orEmpty().trim()
    require(value.matches(Regex("[A-Za-z0-9_.-]*"))) { "$name must be a GitHub App client ID." }
    return "\"$value\""
}

val oauthHost = System.getenv("REPO_LEDGER_OAUTH_HOST").orEmpty().trim()
require(oauthHost.isEmpty() || oauthHost.matches(Regex("[a-z0-9](?:[a-z0-9.-]*[a-z0-9])?\\.[a-z]{2,63}"))) {
    "REPO_LEDGER_OAUTH_HOST must be a hostname without a scheme, port or path."
}

android {
    namespace = "dev.repositorytracker"
    compileSdk = 35
    defaultConfig {
        applicationId = "dev.repositorytracker"
        minSdk = 26
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        targetSdk = 35
        versionCode = 4
        versionName = "1.3.0"
        manifestPlaceholders["oauthHost"] = oauthHost.ifEmpty { "repo-ledger.invalid" }
        manifestPlaceholders["oauthEnabled"] = oauthHost.isNotEmpty().toString()
        buildConfigField("String", "OAUTH_HOST", "\"$oauthHost\"")
        buildConfigField("String", "GITHUB_READ_CLIENT_ID", githubClientId("GITHUB_READ_CLIENT_ID"))
        buildConfigField("String", "GITHUB_WRITE_CLIENT_ID", githubClientId("GITHUB_WRITE_CLIENT_ID"))
    }
    signingConfigs {
        // This key is deliberately public. Never use it to establish a production identity.
        val testKey = rootProject.file("signing/repo-ledger-test.p12")
        getByName("debug").apply {
            storeFile = testKey
            storeType = "PKCS12"
            storePassword = "repo-ledger-public-test"
            keyAlias = "repo-ledger-test"
            keyPassword = "repo-ledger-public-test"
        }
        create("release") {
            if (signingReady) {
                storeFile = file(System.getenv("ANDROID_KEYSTORE_PATH"))
                storePassword = System.getenv("ANDROID_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("ANDROID_KEY_ALIAS")
                keyPassword = System.getenv("ANDROID_KEY_PASSWORD")
            }
        }
    }
    buildTypes {
        release {
            isDebuggable = false
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName(if (useTestSigning) "debug" else "release")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures { compose = true; buildConfig = true }
    testOptions { unitTests.isIncludeAndroidResources = true }
    lint { abortOnError = true; checkReleaseBuilds = true }
    packaging { resources.excludes += "/META-INF/{AL2.0,LGPL2.1}" }
}
kotlin { jvmToolchain(17) }
kapt { correctErrorTypes = true }
room { schemaDirectory("$projectDir/schemas") }

val requireReleaseSigning = tasks.register("requireReleaseSigning") {
    doLast {
        check(signingReady || useTestSigning) { "Release signing is required. Configure the four Android signing secrets for GitHub Actions or supply the equivalent signing environment variables locally." }
    }
}
tasks.matching { it.name in setOf("packageRelease", "packageReleaseBundle", "validateSigningRelease") }.configureEach {
    dependsOn(requireReleaseSigning)
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2025.05.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.9.0")
    implementation("androidx.core:core-ktx:1.16.0")
    implementation("androidx.browser:browser:1.8.0")
    implementation("androidx.room:room-runtime:2.7.1")
    implementation("androidx.room:room-ktx:2.7.1")
    kapt("androidx.room:room-compiler:2.7.1")
    implementation("androidx.datastore:datastore-preferences:1.1.7")
    implementation("androidx.work:work-runtime-ktx:2.10.1")
    implementation("androidx.hilt:hilt-work:1.2.0")
    kapt("androidx.hilt:hilt-compiler:1.2.0")
    implementation("com.google.dagger:hilt-android:2.56.2")
    kapt("com.google.dagger:hilt-android-compiler:2.56.2")
    implementation("com.squareup.retrofit2:retrofit:2.11.0")
    implementation("com.squareup.retrofit2:converter-kotlinx-serialization:2.11.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.8.1")
    implementation("io.coil-kt:coil-compose:2.7.0")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation(platform("androidx.compose:compose-bom:2025.05.01"))
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.14.1")
    testImplementation("androidx.test:core:1.6.1")
    testImplementation("androidx.work:work-testing:2.10.1")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
}
