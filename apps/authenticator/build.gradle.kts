plugins { id("nacre.app") }

dependencies {
    implementation(libs.camera.camera2)
    implementation(libs.camera.lifecycle)
    implementation(libs.camera.view)
    implementation(libs.zxing)
    implementation(libs.kotpass)
    implementation(libs.credentials)
    testImplementation(libs.junit)
    testImplementation(libs.json)
}
