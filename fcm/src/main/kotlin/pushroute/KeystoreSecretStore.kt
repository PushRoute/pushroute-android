package pushroute

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.io.File
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import pushroute.core.SecretStore

/**
 * The device secret, encrypted with AES-256-GCM under a key that lives in the
 * Android Keystore and never leaves it. The file holds only the result.
 *
 * Some devices have a keystore that fails. There the secret is kept as it is, in
 * the same file: private to the app and outside its backups, which is what the
 * rest of the state gets. A secret that can no longer be read is as good as
 * none: the device then starts again as a new one.
 */
internal class KeystoreSecretStore(private val file: File, private val sealer: Sealer = KeystoreSealer) : SecretStore {
    override fun read(): String? {
        val text = try { file.readText() } catch (_: IOException) { return null }
        return when {
            text.startsWith(PLAIN) -> text.removePrefix(PLAIN).takeIf { it.isNotEmpty() }
            text.startsWith(SEALED) -> open(text.removePrefix(SEALED))
            else -> null
        }
    }

    /** Some keystores fail now and then, as while they are busy: giving up at the first would cost the device its identity. */
    private fun open(sealed: String): String? {
        repeat(TRIES - 1) {
            sealer.open(sealed)?.let { return it }
            Thread.sleep(BETWEEN_TRIES)
        }
        return sealer.open(sealed)
    }

    override fun write(secret: String) {
        val sealed = sealer.seal(secret)
        if (sealed == null) PushLog.warn("the keystore of this device does not work: the device secret is kept without encryption, in the app's private files")
        try {
            file.parentFile?.mkdirs()
            val new = File(file.path + ".new")
            new.writeText(sealed?.let { SEALED + it } ?: (PLAIN + secret))
            new.renameTo(file)
        } catch (_: IOException) {
            // A full disk: the secret lasts for this run, and the next one starts a new device.
        }
    }

    private companion object {
        const val SEALED = "k1:"
        const val PLAIN = "p1:"
        const val TRIES = 3
        const val BETWEEN_TRIES = 100L
    }
}

/** Encrypts a text so that it can be on the disk. */
internal interface Sealer {
    /** Null when this device cannot. */
    fun seal(text: String): String?
    /** Null when it can no longer be read. */
    fun open(sealed: String): String?
}

/** AES-256-GCM, under a key that lives in the Android Keystore. */
internal object KeystoreSealer : Sealer {
    override fun seal(text: String): String? = try {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        encode(cipher.iv) + ":" + encode(cipher.doFinal(text.toByteArray(Charsets.UTF_8)))
    } catch (_: GeneralSecurityException) {
        null
    } catch (_: IOException) {
        null
    } catch (_: RuntimeException) {
        // Broken keystores throw whatever they like.
        null
    }

    override fun open(sealed: String): String? = try {
        val parts = sealed.split(':')
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, Base64.decode(parts[0], Base64.NO_WRAP)))
        String(cipher.doFinal(Base64.decode(parts[1], Base64.NO_WRAP)), Charsets.UTF_8).takeIf { it.isNotEmpty() }
    } catch (_: GeneralSecurityException) {
        null
    } catch (_: IOException) {
        null
    } catch (_: RuntimeException) {
        null
    }

    private fun key(): SecretKey {
        val store = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).setKeySize(256).build(),
        )
        return generator.generateKey()
    }

    private fun encode(bytes: ByteArray): String = Base64.encodeToString(bytes, Base64.NO_WRAP)

    private const val KEYSTORE = "AndroidKeyStore"
    private const val ALIAS = "pushroute.device"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
}
