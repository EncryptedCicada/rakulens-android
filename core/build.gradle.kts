// Phone-side protocol logic that doesn't need Android: format negotiation, the session state
// machine, the shared writer and the transport loop. Unit tested on the desktop JVM; the app
// module adds Camera2/MediaCodec and the service around it.
plugins {
    kotlin("jvm")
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
    api(project(":protocol"))
    testImplementation(kotlin("test"))
}

tasks.test {
    useJUnitPlatform()
}
