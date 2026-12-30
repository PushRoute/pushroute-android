package pushroute

import java.io.File
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * What an app needs to use the SDK. A build of an app fails, before any line of it runs, when the SDK
 * asks for a newer Kotlin, Android or library than the app has; and the apps of React Native and Flutter
 * are often a year behind.
 */
class CompatibilityTest {
    /** Gradle runs the tests in the folder of the module. */
    private val root = generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "settings.gradle.kts").exists() }

    /** A compiler reads what a compiler one version newer wrote, and no more: 2.0 is read from Kotlin 1.9 on. */
    @Test fun `the classes can be read by an app on Kotlin 1_9`() {
        for (type in listOf(TagValue::class.java, PushNotification::class.java, PushState::class.java, LoginProofProvider::class.java)) {
            val version = type.getAnnotation(Metadata::class.java).metadataVersion
            assertTrue(version[0] < 2 || version[0] == 2 && version[1] == 0, "${type.simpleName} has the metadata of Kotlin ${version.joinToString(".")}")
        }
    }

    /** What the SDK asks for is the least an app gets: a higher one forces every app up with it. */
    @Test fun `the libraries are floors that old apps already have`() {
        val versions = File(root, "gradle/libs.versions.toml").readLines()
            .mapNotNull { Regex("""^([a-z-]+) = "([0-9.]+)"""").find(it.trim())?.destructured?.let { (name, version) -> name to version } }.toMap()
        // Coroutines 1.10 and later are read only from Kotlin 2.0 on; 1.9 from 1.9.
        assertAtMost("1.9.0", versions.getValue("coroutines"))
        // 1.15 and later make the app compile against Android 15; 1.17 and later, Android 16 with AGP 8.9.1.
        assertAtMost("1.13.1", versions.getValue("androidx-core"))
    }

    private fun assertAtMost(most: String, actual: String) {
        val (a, b) = listOf(actual, most).map { version -> version.split('.').map(String::toInt) }
        val compared = a.zip(b).map { (x, y) -> x.compareTo(y) }.firstOrNull { it != 0 } ?: 0
        assertTrue(compared <= 0, "$actual is newer than $most")
    }
}
