plugins {
    id("org.jetbrains.kotlin.jvm")
    id("npn.toolchain")
    alias(libs.plugins.kotlinxSerialization)
}

// The command line of the desktop app: commands over core's facets, the host that runs them in
// the app or on its own, and the agent skill it prints. No UI dependency, so it needs no display.
dependencies {
    implementation(projects.core)
    implementation(libs.clikt.core)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)

    testImplementation(kotlin("test"))
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.pdfbox)
}

tasks.test {
    useJUnit()
}
