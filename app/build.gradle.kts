plugins { id("com.android.application") }

android {
    namespace = "org.legado.plus"
    compileSdk = 35
    sourceSets.getByName("main").java.srcDir(rootProject.file("main"))
    sourceSets.getByName("main").jniLibs.srcDir(rootProject.file(".build/parser/jniLibs"))
    packaging.jniLibs {
        useLegacyPackaging = true
        keepDebugSymbols += "**/libplus*.so"
    }
    defaultConfig {
        applicationId = "org.legado.plus"
        minSdk = 26
        targetSdk = 35
        versionCode = 5
        versionName = "0.1.3"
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
