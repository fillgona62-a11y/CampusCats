plugins {
    id("com.android.application") version "8.11.1"
    id("org.jetbrains.kotlin.android") version "2.2.20"
    id("org.jetbrains.kotlin.plugin.compose") version "2.2.20"
    id("org.jetbrains.kotlin.kapt") version "2.2.20"
}

val releaseCode = providers.gradleProperty("campusVersionCode")
val releaseName = providers.gradleProperty("campusVersionName")
val isolatedDebug = providers.gradleProperty("campusIsolatedDebug").map(String::toBoolean).orElse(false)
val campusOrigin = providers.gradleProperty("campusOrigin").orElse("https://thickearth.online")
val amapKey = providers.environmentVariable("CAMPUS_ANDROID_AMAP_KEY").orElse("")
val releaseKeystorePath = providers.environmentVariable("CAMPUS_ANDROID_KEYSTORE").orNull

android {
    namespace = "campus.cats"
    compileSdk = 35

    defaultConfig {
        applicationId = "campus.cats"
        minSdk = 26
        targetSdk = 35
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        versionCode = releaseCode.get().toInt()
        versionName = releaseName.get()
        buildConfigField("String", "CAMPUS_ORIGIN", "\"${campusOrigin.get()}\"")
        buildConfigField("boolean", "HAS_AMAP_KEY", amapKey.get().isNotBlank().toString())
        manifestPlaceholders["amapKey"] = amapKey.get()
    }

    signingConfigs {
        if (releaseKeystorePath != null) {
            create("campusRelease") {
                storeFile = file(releaseKeystorePath)
                storePassword = providers.environmentVariable("CAMPUS_ANDROID_STORE_PASSWORD").get()
                keyAlias = providers.environmentVariable("CAMPUS_ANDROID_KEY_ALIAS").get()
                keyPassword = providers.environmentVariable("CAMPUS_ANDROID_KEY_PASSWORD").get()
            }
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = if (isolatedDebug.get()) ".experience" else ".debug"
            versionNameSuffix = "-debug"
        }
        release {
            signingConfig = signingConfigs.findByName("campusRelease")
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2025.04.01"))
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended:1.7.8")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.navigation:navigation-compose:2.8.9")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.exifinterface:exifinterface:1.3.7")
    implementation("androidx.camera:camera-camera2:1.4.2")
    implementation("androidx.camera:camera-lifecycle:1.4.2")
    implementation("androidx.camera:camera-view:1.4.2")
    implementation("androidx.room:room-runtime:2.7.0")
    implementation("androidx.room:room-ktx:2.7.0")
    kapt("androidx.room:room-compiler:2.7.0")
    implementation("com.amap.api:3dmap:10.0.600")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test:core:1.6.1")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
}
