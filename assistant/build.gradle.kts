plugins { id("com.android.library") }

android {
    namespace = "org.legado.companion"
    compileSdk = 35
    defaultConfig { minSdk = 26 }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
dependencies { implementation("com.google.zxing:core:3.5.3") }
