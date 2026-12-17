package win.tshm.signalims.control

import win.tshm.signalims.R
import win.tshm.signalims.localized
import android.content.Context
import android.util.AtomicFile
import java.io.File
import java.security.MessageDigest

internal data class Identity(val subId: Int, val slot: Int, val carrier: Int, val embedded: Boolean) {
    // No phone number, IMSI or ICCID. Moving a profile to a new slot never re-targets a write.
    val fileName: String
        get() {
            val value = "v1/$subId/$slot/$carrier/$embedded"
            return "ims-" + MessageDigest.getInstance("SHA-256").digest(value.toByteArray())
                .joinToString("") { "%02x".format(it) }
        }
}

internal class RecoveryStore(context: Context, id: Identity) : Store {
    private val file = AtomicFile(File(context.noBackupFilesDir, id.fileName))

    override fun load(): Record? {
        val data = try {
            file.readFully()
        } catch (missing: java.io.FileNotFoundException) {
            if (file.baseFile.exists()) throw missing
            return null
        }
        require(data.size == 4 && data[0].toInt() == 1)
        return Record(
            Settings.decode(data[1].toInt()),
            Settings.decode(data[2].toInt()),
            data[3].toInt().takeUnless { it == -1 }?.let { Settings.decode(it) },
        )
    }

    override fun save(value: Record?) {
        if (value == null) {
            file.delete()
        } else {
            val output = file.startWrite()
            try {
                output.write(byteArrayOf(1, value.original.bits.toByte(), value.confirmed.bits.toByte(),
                    (value.pending?.bits ?: -1).toByte()))
                output.fd.sync()
                file.finishWrite(output)
            } catch (failure: Exception) {
                file.failWrite(output)
                throw failure
            }
        }
        if (load() != value) throw ControlError(localized(R.string.change_could_not_save_call_settings, "Не удалось сохранить настройки звонков."))
    }
}
