plugins { id("nacre.app") }

android {
    ndkVersion = "30.0.16248370"
    defaultConfig.ndk.abiFilters += listOf("arm64-v8a", "x86_64")
    compileOptions.isCoreLibraryDesugaringEnabled = true
    packaging {
        jniLibs.excludes += "**/libsignal_jni_testing.so"
        resources.excludes += listOf("**/*.dylib", "**/*.dll", "**/libsignal_jni*.so")
    }
}

dependencies {
    coreLibraryDesugaring(libs.desugar)
    implementation(libs.camera.camera2)
    implementation(libs.camera.lifecycle)
    implementation(libs.camera.view)
    implementation(libs.iptproxy)
    implementation(libs.libsignal)
    implementation(libs.tor.android)
    implementation(libs.zxing)
}
