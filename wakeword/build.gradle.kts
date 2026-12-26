plugins { id("com.android.library") }

android.defaultConfig.consumerProguardFiles("consumer-rules.pro")
android.defaultConfig.testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

dependencies {
    api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    androidTestImplementation("androidx.test:runner:1.7.0")
}
