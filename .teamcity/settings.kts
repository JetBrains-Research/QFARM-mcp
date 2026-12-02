import java.io.File
import java.util.Properties
import jetbrains.buildServer.configs.kotlin.*
import jetbrains.buildServer.configs.kotlin.buildFeatures.perfmon
import jetbrains.buildServer.configs.kotlin.buildSteps.gradle
import jetbrains.buildServer.configs.kotlin.buildSteps.script
import jetbrains.buildServer.configs.kotlin.triggers.vcs

/*
 * qfarm-mcp: test the server against the pinned QFARM engine and build the AWS deploy bundle.
 *
 * The engine is pinned in engine.properties next to this file -- the same file scripts/fetch-engine.sh
 * and scripts/build-bundle.sh read -- and arrives through an artifact dependency on the engine's own
 * build configuration. That records which engine build went into every bundle, and keeps that build
 * from being cleaned up while bundles depend on it.
 *
 * Agent requirements: Linux, Docker with buildx, and a JDK 21 (the Gradle step runs on it; see the
 * jdk21.home parameter).
 */

version = "2024.03"

val engine = Properties().apply {
    File(DslContext.baseDir, "engine.properties").reader(Charsets.UTF_8).use { load(it) }
}

fun pin(key: String): String = engine.getProperty(key)?.trim()?.takeIf { it.isNotEmpty() }
    ?: error(".teamcity/engine.properties has no $key")

project {
    buildType(Bundle)
}

object Bundle : BuildType({
    id("QfarmMcp_Bundle")
    name = "qfarm-mcp bundle"
    description = "Tests against the pinned QFARM engine and builds the Docker-image deploy bundle"

    buildNumberPattern = "%build.counter%+engine-${pin("QFARM_VERSION")}"
    artifactRules = "dist/*.tar.gz"

    vcs {
        root(DslContext.settingsRoot)
        cleanCheckout = true
    }

    params {
        // Target platform of the bundle's images: linux/amd64, or linux/arm64 for Graviton instances.
        param("env.PLATFORM", "linux/amd64")
        // JDK 21 on the agent; adjust to the agent's own JDK parameter name if it differs.
        param("jdk21.home", "%env.JDK_21_0%")
    }

    dependencies {
        artifacts(AbsoluteId(pin("QFARM_TC_BUILD_TYPE"))) {
            buildRule = build(pin("QFARM_TC_BUILD_NUMBER"))
            // The target of an artifact rule is a directory; the next step installs the jar under its
            // fixed name after checking it against the pinned checksum.
            artifactRules = "${pin("QFARM_ARTIFACT")} => engine/"
            cleanDestination = true
        }
    }

    steps {
        script {
            name = "Install pinned engine"
            scriptContent = """
                set -eu
                scripts/fetch-engine.sh --from "engine/${pin("QFARM_ARTIFACT")}"
                rm -f "engine/${pin("QFARM_ARTIFACT")}"
            """.trimIndent()
        }
        gradle {
            name = "Test"
            // Includes EngineContractTest, which runs the delivered engine jar.
            tasks = "clean test"
            jdkHome = "%jdk21.home%"
        }
        script {
            name = "Build bundle"
            scriptContent = "scripts/build-bundle.sh"
        }
    }

    triggers {
        vcs {
            branchFilter = "+:<default>"
        }
    }

    requirements {
        equals("teamcity.agent.jvm.os.name", "Linux")
        exists("docker.server.version")
    }

    features {
        perfmon {}
    }
})
