plugins {
    kotlin("multiplatform")
}

// Test support shared by the modules' tests: a fake agent that runs on every system. Not published.
kotlin {
    jvm()

    jvmToolchain(17)
}
