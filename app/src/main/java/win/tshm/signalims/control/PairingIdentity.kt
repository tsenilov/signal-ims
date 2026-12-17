package win.tshm.signalims.control

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import com.flyfishxu.kadb.cert.KadbCert
import com.flyfishxu.kadb.cert.KadbCertPolicy
import com.flyfishxu.kadb.cert.KadbPrivateKeyStore
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** The ADB library needs a PEM in memory. Persist it only under a device-bound wrapping key. */
internal class PairingIdentity(context: Context) : KadbPrivateKeyStore {
    private val sealed = AtomicFile(File(context.noBackupFilesDir, "local-pairing-v1"))
    private val key: SecretKey by lazy {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey) ?: KeyGenerator
            .getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
                init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256).build())
                generateKey()
            }
    }

    override fun readPrivateKeyPem(): ByteArray? {
        if (!sealed.baseFile.exists()) return null
        val data = sealed.readFully()
        require(data.size > 28)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, data, 0, 12))
        return cipher.doFinal(data, 12, data.size - 12)
    }

    override fun writePrivateKeyPemAtomic(privateKeyPem: ByteArray) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        require(cipher.iv.size == 12)
        val ciphertext = cipher.doFinal(privateKeyPem)
        val stream = sealed.startWrite()
        try {
            stream.write(cipher.iv)
            stream.write(ciphertext)
            stream.fd.sync()
            sealed.finishWrite(stream)
        } catch (error: Exception) {
            sealed.failWrite(stream)
            throw error
        }
    }

    override fun clear() = sealed.delete()

    companion object {
        private const val ALIAS = "signal-ims.wireless.v1"
        private var ready = false

        @Synchronized fun prepare(context: Context) {
            if (ready) return
            KadbCert.configure(PairingIdentity(context), KadbCertPolicy(autoHealInvalidPrivateKey = false))
            KadbCert.ensureReady()
            ready = true
        }
    }
}
