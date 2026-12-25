import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

// Signaturschlüssel für Release-Builds – liegt nicht im Git (siehe .gitignore)
val keystoreProps = Properties().apply {
    rootProject.file("keystore.properties").takeIf { it.exists() }?.inputStream()?.use { load(it) }
}
// Optionale OAuth-Client-IDs für Cloud-Anbieter (aus local.properties, nicht im Git)
val localProps = Properties().apply {
    rootProject.file("local.properties").takeIf { it.exists() }?.inputStream()?.use { load(it) }
}
fun propString(key: String): String = localProps.getProperty(key, "").trim().replace("\"", "\\\"")
val gdriveClientIdRaw = localProps.getProperty("cloud.gdrive.clientId", "").trim()
val gdriveRedirectScheme = if (gdriveClientIdRaw.endsWith(".apps.googleusercontent.com")) {
    "com.googleusercontent.apps." + gdriveClientIdRaw.removeSuffix(".apps.googleusercontent.com")
} else {
    "de.trei.cambackup.gdrive"
}

android {
    namespace = "de.trei.cambackup"
    compileSdk = 35

    defaultConfig {
        applicationId = "de.trei.cambackup"
        // API 30 (Android 11) wird für MediaStore.createWriteRequest benötigt
        minSdk = 30
        targetSdk = 35
        versionCode = 6
        versionName = "1.1.1"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        buildConfigField("String", "CLOUD_GDRIVE_CLIENT_ID", "\"${propString("cloud.gdrive.clientId")}\"")
        buildConfigField("String", "CLOUD_GDRIVE_CLIENT_SECRET", "\"${propString("cloud.gdrive.clientSecret")}\"")
        buildConfigField("String", "CLOUD_ONEDRIVE_CLIENT_ID", "\"${propString("cloud.onedrive.clientId")}\"")
        buildConfigField("String", "CLOUD_DROPBOX_CLIENT_ID", "\"${propString("cloud.dropbox.clientId")}\"")
        manifestPlaceholders["gdriveRedirectScheme"] = gdriveRedirectScheme
    }

    signingConfigs {
        if (keystoreProps.isNotEmpty()) {
            create("release") {
                storeFile = file(keystoreProps.getProperty("storeFile"))
                storePassword = keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias")
                keyPassword = keystoreProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release")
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
    implementation(libs.androidx.documentfile)
    implementation(libs.androidx.browser)
    implementation(libs.okhttp)
    implementation(libs.androidx.work.runtime.ktx)
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.androidx.exifinterface)
    implementation(libs.androidx.media3.transformer)
    implementation(libs.androidx.media3.effect)
    implementation(libs.androidx.media3.common)
    implementation(libs.androidx.media3.muxer)
    implementation(libs.androidx.media3.container)
    implementation(libs.androidx.media3.exoplayer)
    implementation(libs.androidx.media3.ui)
    implementation(libs.androidx.material.icons.core)
    implementation(libs.kotlinx.serialization.json)

    testImplementation(libs.junit)
    testImplementation(libs.mockk)

    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.ui.test.junit4)

    debugImplementation(libs.androidx.ui.tooling)
    debugImplementation(libs.androidx.ui.test.manifest)
}
