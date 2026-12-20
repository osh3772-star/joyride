plugins { id("com.android.application") }

// CI passes GITHUB_RUN_NUMBER so every build installs over the previous one.
val run = providers.environmentVariable("GITHUB_RUN_NUMBER").orNull?.toIntOrNull() ?: 1

android {
    namespace = "star.osh3772.musephone"
    compileSdk = 37
    dependenciesInfo { includeInApk = false }
    defaultConfig {
        applicationId = "star.osh3772.musephone"
        minSdk = 34
        targetSdk = 37
        versionCode = run
        versionName = "0.1.$run"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    // Fixed release key from GitHub Secrets so updates install over old versions.
    val store = providers.environmentVariable("MUSEPHONE_STORE").orNull
    if (store != null) {
        signingConfigs.create("fixed") {
            storeFile = file(store)
            storeType = "pkcs12"
            storePassword = providers.environmentVariable("MUSEPHONE_PASSWORD").get()
            keyAlias = "musephone"
            keyPassword = storePassword
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = if (store != null) signingConfigs.getByName("fixed") else signingConfigs.getByName("debug")
        }
    }
    testOptions { unitTests.isReturnDefaultValues = true }
    lint { abortOnError = false; checkReleaseBuilds = false }
}

dependencies {
    implementation("org.java-websocket:Java-WebSocket:1.6.0")
    testImplementation("junit:junit:4.13.2")
    // android.jar only has stubs of org.json for local tests.
    testImplementation("org.json:json:20240303")
}
