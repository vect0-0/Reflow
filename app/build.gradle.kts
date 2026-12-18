plugins { id("com.android.application"); id("org.jetbrains.kotlin.plugin.compose") }
android {
 namespace = "cn.yuegou.app"
 compileSdk = 36
 defaultConfig { minSdk = 26; testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"; applicationId = "cn.yuegou.app"; targetSdk = 36; versionCode = 6; versionName = "2.1.1" }
 buildFeatures { compose = true }
 buildTypes {
     release {
         isMinifyEnabled = true
         isShrinkResources = true
         proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
     }
 }
}
dependencies {
 implementation("ru.noties:jlatexmath-android:0.2.0")
 implementation("com.squareup.okhttp3:okhttp:4.12.0")
 implementation("org.jsoup:jsoup:1.21.2")
 implementation("org.commonmark:commonmark:0.25.0")
 implementation("org.commonmark:commonmark-ext-gfm-tables:0.25.0")
 implementation("com.tom-roush:pdfbox-android:2.0.27.0")
 testImplementation("junit:junit:4.13.2")
 androidTestImplementation("androidx.test.ext:junit:1.3.0")
 androidTestImplementation("androidx.test:runner:1.7.0")
 androidTestImplementation("com.tom-roush:pdfbox-android:2.0.27.0")
 implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
 implementation(project(":engine"))
 implementation(project(":storage"))
 implementation("androidx.compose.material3:material3:1.3.2")
 implementation("androidx.activity:activity-compose:1.10.1")
 implementation("androidx.navigation:navigation-compose:2.9.0")
 implementation("androidx.datastore:datastore-preferences:1.1.7")
 androidTestImplementation("androidx.test.uiautomator:uiautomator:2.3.0")
}
