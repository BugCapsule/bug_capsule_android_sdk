plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
}

description = "BugCapsule for Android: replayable .bugcapsule capsules plus error, session, performance and feedback monitoring"

android {
    namespace = "dev.bugcapsule.android"
}

dependencies {
    api(libs.lifecycle.viewmodel)
    // Preferences DataStore checkpoints are optional: apps that use
    // BugCapsuleDataStore bring datastore-preferences (1.1+) themselves.
    compileOnly(libs.datastore.preferences.core)
    compileOnly(libs.coroutines.core)
    implementation("androidx.annotation:annotation:1.11.0")
    // Frame metrics (slow/frozen frames) of screen transactions. JankStats
    // pins an old androidx.core at runtime; the app's (newer) one wins.
    implementation(libs.metrics.performance)
    implementation(libs.core.ktx)
    // Fragment spans are added only when the app uses AndroidX Fragments.
    compileOnly(libs.fragment.ktx)
    compileOnly(libs.activity.ktx)

    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    // EA-59: RecyclerView geometry tests (test only; the SDK reads RecyclerView through ScrollingView).
    testImplementation("androidx.recyclerview:recyclerview:1.4.0")
    testImplementation(libs.androidx.test.core)
    testImplementation(libs.datastore.preferences.core)
    testImplementation(libs.coroutines.core)
    testImplementation(libs.okhttp.mockwebserver)
    testImplementation(libs.fragment.ktx)
    // Experience Analytics screen tests with a real NavHostFragment and the navigation integration.
    testImplementation(libs.navigation.fragment)
    testImplementation(project(":bugcapsule-navigation"))
}

// The shared spec fixtures (../spec-fixtures) are read from the file system
// by the tests; see SpecFixtures.kt.
tasks.withType<Test>().configureEach {
    systemProperty("bugcapsule.specFixtures", rootProject.file("spec-fixtures").absolutePath)
    systemProperty(
        "bugcapsule.upstreamFixtures",
        rootProject.file("../bug_capsule_flutter_sdk/spec/fixtures").absolutePath,
    )
}

// StartupTest installs a SecurityManager to prove BugCapsule.init touches no file on the calling thread.
tasks.withType<Test>().configureEach {
    jvmArgs("-Djava.security.manager=allow")
}
