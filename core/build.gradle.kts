plugins { id("com.android.library") }

android.defaultConfig.consumerProguardFiles("consumer-rules.pro")
android.defaultConfig.testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

dependencies {
    api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
    api("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.google.code.gson:gson:2.15.0")
    implementation("org.bouncycastle:bcprov-jdk18on:1.87")
    testImplementation(project(":media-rtc"))
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.11.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20261213")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    androidTestImplementation("androidx.test:runner:1.7.0")
}

tasks.register("interopClasspath") {
    val tests = tasks.named<Test>("testDebugUnitTest")
    dependsOn(tests.map { it.classpath })
    doLast {
        layout.buildDirectory.file("interop-classpath.txt").get().asFile.writeText(tests.get().classpath.asPath)
    }
}

// tools/interop/verify_interop.py runs the calls, chats and downloads that unit tests cannot: count its coverage too.
val interopAgent = tasks.register<Copy>("interopCoverageAgent") {
    from({ configurations["jacocoAgent"].map(::zipTree) }) { include("jacocoagent.jar") }
    into(layout.buildDirectory.dir("interop-coverage"))
}
tasks.named("interopClasspath") { dependsOn(interopAgent) }

tasks.register<JacocoReport>("interopCoverageReport") {
    description = "Reports what the last run of verify_interop.py covered."
    executionData(layout.buildDirectory.file("interop-coverage/interop.exec"))
    for (module in listOf("core", "media-rtc")) {
        val classes = "intermediates/built_in_kotlinc/debug/compileDebugKotlin/classes"
        classDirectories.from(project(":$module").layout.buildDirectory.dir(classes))
        sourceDirectories.from(rootProject.file("$module/src/main/java"))
    }
    reports {
        xml.required = true
        xml.outputLocation = layout.buildDirectory.file("interop-coverage/report.xml")
        html.required = false
    }
}
