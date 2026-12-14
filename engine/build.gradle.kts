plugins { id("com.android.library") }
android {
 namespace = "cn.yuegou.engine"
 compileSdk = 36
 defaultConfig { minSdk = 26; testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner" }
}
dependencies {
 implementation("org.commonmark:commonmark:0.27.1")
 implementation("org.commonmark:commonmark-ext-gfm-tables:0.27.1")
 implementation("com.tom-roush:pdfbox-android:2.0.27.0")
 testImplementation("junit:junit:4.13.2")
 androidTestImplementation("androidx.test.ext:junit:1.3.0")
 androidTestImplementation("androidx.test:runner:1.7.0")
 implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
}
