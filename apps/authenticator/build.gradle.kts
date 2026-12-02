plugins { id("nacre.app") }

dependencies {
    implementation(libs.camera.camera2)
    implementation(libs.camera.lifecycle)
    implementation(libs.camera.view)
    implementation(libs.zxing)
    testImplementation(libs.junit)
    testImplementation(libs.json)
}
