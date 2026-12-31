plugins { id("com.android.application") }

android {
    namespace = "org.legado.plus"
    compileSdk = 35
    // Features share the existing Java package. Keep package-private APIs internal.
    val features = file("src/main/features").listFiles().orEmpty()
        .filter { it.isDirectory && !it.name.startsWith(".") }
        .sortedBy { it.name }
    sourceSets.getByName("main").java.srcDirs(features)
    sourceSets.getByName("main").jniLibs.srcDir(rootProject.file(".build/parser/jniLibs"))
    packaging.jniLibs {
        useLegacyPackaging = true
        keepDebugSymbols += "**/libplus*.so"
    }
    defaultConfig {
        applicationId = "org.legado.plus"
        minSdk = 26
        targetSdk = 35
        versionCode = 7
        versionName = "0.1.5"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
dependencies {
    implementation(project(":assistant"))
    implementation("com.google.zxing:core:3.5.3")
    implementation("androidx.webkit:webkit:1.12.1")
}

val buildParser by tasks.registering(Exec::class) {
    workingDir = rootProject.projectDir
    commandLine("bash", "parser/build.sh", providers.gradleProperty("plusAbi").orElse("arm64-v8a").get())
}
tasks.named("preBuild").configure { dependsOn(buildParser) }
