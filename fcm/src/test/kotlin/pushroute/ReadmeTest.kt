package pushroute

import java.io.File
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The code of the README and of the guide is code that compiles, and that of the backend runs. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ReadmeTest {
    /** Gradle runs the tests in the folder of the module. */
    private val root = generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "settings.gradle.kts").exists() }
    private val readme = File(root, "README.md").readText()
    private val guide = File(root, "docs/guide.md").readText()

    /** The lines that say something, without their indentation. */
    private fun lines(text: String) = text.lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("import ") }
    private fun blocks(language: String, text: String = guide) = text.split("```$language\n").drop(1).map { lines(it.substringBefore("```")) }
    private fun List<String>.has(block: List<String>) = block.isNotEmpty() && windowed(block.size).any { it == block }

    @Test fun `every block of Kotlin is compiled`() {
        val source = listOf("fcm/src/test/kotlin/pushroute", "calls/src/test/kotlin/pushroute/calls").flatMap { lines(File(root, "$it/ReadmeSnippets.kt").readText()) }
        // The scripts of Gradle are those of an app.
        val all = (blocks("kotlin") + blocks("kotlin", readme)).filterNot { "gradle.kts" in it[0] }
        assertTrue(all.size > 20)
        for (block in all) assertTrue("not in ReadmeSnippets.kt:\n" + block.joinToString("\n"), source.has(block))
    }

    @Test fun `the code of the backend is in the example`() {
        for ((language, file) in listOf("js" to "proof.mjs", "go" to "proof.go", "python" to "proof.py")) {
            assertTrue(language, lines(File(root, "example/backend/$file").readText()).has(blocks(language).single()))
        }
    }

    /** One address of the platform in every example, the form the documentation and the iOS SDK use. */
    @Test fun `every example has the same address`() {
        for (path in listOf("README.md", "docs/guide.md", "fcm/src/main/kotlin/pushroute/Push.kt", "example/build.gradle.kts", "example/README.md")) {
            val found = Regex("""https://[a-z0-9.-]*api\.pushroute\.dev[^"\s)`]*""").findAll(File(root, path).readText()).map { it.value }.toSet()
            assertEquals(path, setOf("https://api.pushroute.dev"), found)
        }
    }

    /** The same list is in the tests of the SDK for iOS: whoever knows one guide finds the way in the other. */
    @Test fun `the sections are those of the other SDK`() {
        assertEquals(
            listOf(
                "Five minutes", "Install", "The calls", "The login proof, in your backend", "My notification does not arrive",
                "Waiting and trying again", "What a notification looks like", "What the SDK adds to an app", "Privacy", "What differs between iOS and Android",
                "From an earlier version", "Tests", "License",
            ),
            guide.lines().filter { it.startsWith("## ") }.map { it.removePrefix("## ") },
        )
    }

    @Test fun `the proofs of the backend hold`() {
        val keys = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        val pem = "-----BEGIN PRIVATE KEY-----\n" + Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(keys.private.encoded) + "\n-----END PRIVATE KEY-----\n"
        val python = System.getenv("PUSH_TEST_PYTHON") ?: "python3"
        val programs = listOf(
            listOf("node", "--version") to listOf("node", "proof.mjs"),
            listOf("go", "version") to listOf("go", "run", "proof.go"),
            listOf(python, "-c", "import jwt, cryptography") to listOf(python, "proof.py"),
        )
        var tried = 0
        for ((check, command) in programs) {
            if (run(check, "").first != 0) {
                println("SKIPPED: ${command.last()}: ${check[0]} is not on this machine, or lacks what it imports")
                continue
            }
            val (status, output) = run(command + listOf("user-1", "my-app"), pem)
            assertEquals(command.toString(), 0, status)
            val (header, claims, signature) = output.trim().split('.')
            val decoder = Base64.getUrlDecoder()
            val holds = Signature.getInstance("SHA256withECDSAinP1363Format").apply { initVerify(keys.public); update("$header.$claims".toByteArray()) }.verify(decoder.decode(signature))
            assertTrue(command.toString(), holds)
            assertEquals("ES256", JSONObject(String(decoder.decode(header))).getString("alg"))
            val said = JSONObject(String(decoder.decode(claims)))
            assertEquals(setOf("sub", "aud", "iat", "exp"), said.keys().asSequence().toSet())
            assertEquals("user-1" to "my-app", said.getString("sub") to said.getString("aud"))
            assertTrue(said.getLong("exp") - System.currentTimeMillis() / 1_000 in 500..601)
            assertEquals(600, said.getLong("exp") - said.getLong("iat"))
            tried++
        }
        assumeTrue("no node, go nor python3 on this machine", tried > 0)
    }

    private fun run(command: List<String>, key: String): Pair<Int, String> = try {
        val process = ProcessBuilder(command).directory(File(root, "example/backend")).redirectError(File("/dev/null"))
            .apply { environment()["PUSH_LOGIN_KEY"] = key }.start()
        val output = process.inputStream.readBytes().toString(Charsets.UTF_8)
        if (process.waitFor(60, TimeUnit.SECONDS)) process.exitValue() to output else -1 to ""
    } catch (_: java.io.IOException) {
        -1 to ""
    }
}
