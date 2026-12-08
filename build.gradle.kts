// Versions in one place. The protocol schema itself comes from the rakulens-proto submodule.
plugins {
    // AGP 9 compiles Kotlin for Android modules itself (no separate Kotlin Android plugin).
    id("com.android.application") version "9.3.2" apply false
    kotlin("jvm") version "2.2.10" apply false
    id("com.squareup.wire") version "7.2.2" apply false
}
