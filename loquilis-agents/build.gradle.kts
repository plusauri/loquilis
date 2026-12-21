plugins {
    kotlin("multiplatform")
    id("com.vanniktech.maven.publish")
}

description = "Loquilis agent adapters: a parser and a session for each agent (Claude Code, Grok, OpenCode over ACP, OpenAI-style local chat through Ollama), turning each agent's event stream into model entries."

kotlin {
    explicitApi()
    jvm()

    jvmToolchain(17)

    sourceSets {
        commonMain.dependencies {
            api(project(":loquilis-model"))
            api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
            implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")
        }

        commonTest.dependencies {
            implementation(kotlin("test"))
        }

        jvmTest {
            // The recorded take the parsers are tested on (sample/, CC BY 4.0), shared with the app and the other tests.
            resources.srcDir("../sample")
            dependencies {
                implementation("org.junit.jupiter:junit-jupiter-api:5.11.4")
                // Fake agents that run on every system (FakeAgent).
                implementation(project(":loquilis-testing"))
            }
        }
    }
}

// A test that talks to the real `claude` runs only when asked: LOQUILIS_LIVE=1.
tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    environment("LOQUILIS_LIVE", System.getenv("LOQUILIS_LIVE") ?: "")
    testLogging.showStandardStreams = System.getenv("LOQUILIS_LIVE") == "1"
}
