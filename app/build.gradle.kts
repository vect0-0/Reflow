plugins { id("com.android.application"); id("org.jetbrains.kotlin.plugin.compose") }
android {
 namespace = "cn.yuegou.app"
 compileSdk = 36
 defaultConfig { minSdk = 26; testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"; applicationId = "cn.yuegou.app"; targetSdk = 36; versionCode = 2; versionName = "0.2.0" }
 buildFeatures { compose = true }
}
dependencies {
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
