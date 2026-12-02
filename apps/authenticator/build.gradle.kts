plugins { id("nacre.app") }

dependencies {
    implementation(libs.camera.camera2)
    implementation(libs.camera.lifecycle)
    implementation(libs.camera.view)
    implementation(libs.zxing)
    implementation(libs.kotpass)
    testImplementation(libs.junit)
    testImplementation(libs.json)
}
