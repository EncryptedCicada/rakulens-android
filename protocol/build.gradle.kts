// Rakulens wire protocol for the phone side: Wire-generated control messages plus the byte
// framing from rakulens-proto/README.md. No Android dependencies, so it is unit tested on the
// desktop JVM against the shared golden vectors.
plugins {
    kotlin("jvm")
    id("com.squareup.wire")
}

wire {
    sourcePath {
        srcDir(rootProject.file("rakulens-proto/proto"))
    }
    kotlin {}
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

dependencies {
    testImplementation(kotlin("test"))
}

tasks.test {
    useJUnitPlatform()
    // Golden vectors shared with the Rust host (see rakulens-proto/testdata/README.md).
    systemProperty("rakulens.testdata", rootProject.file("rakulens-proto/testdata").absolutePath)
}
