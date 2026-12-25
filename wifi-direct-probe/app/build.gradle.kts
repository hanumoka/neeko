plugins { id("com.android.application") }

android {
    namespace = "dev.hanumoka.wifiprobe"
    compileSdk = 36
    defaultConfig {
        applicationId = "dev.hanumoka.wifiprobe"
        minSdk = 29
        // 37부터는 같은 네트워크 통신에 별도 권한이 필요하므로 시험 앱은 36을 쓴다.
        targetSdk = 36
        versionCode = 1
        versionName = "0.1"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies { implementation(project(":probe-server")) }
