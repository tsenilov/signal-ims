package win.tshm.signalims.control

import win.tshm.signalims.R
import win.tshm.signalims.localized
import android.content.Context
import android.os.Build
import android.util.AtomicFile
import com.flyfishxu.kadb.Kadb
import java.io.File

internal const val FOREGROUND_READ = 3

internal fun profileCommand(nonce: String): String {
    require(java.util.UUID.fromString(nonce).toString() == nonce)
    return "$PROFILE_INSTRUMENT -e request $nonce win.tshm.signalims/.control.ProfileInstrumentation"
}

internal class ProfileFile(context: Context, id: Identity) : ProfileStore {
    private val file = AtomicFile(File(context.noBackupFilesDir, "profile-" + id.fileName))
    override fun load(): ProfileRecord? {
        val data = try { file.readFully() } catch (missing: java.io.FileNotFoundException) {
            if (file.baseFile.exists()) throw missing
            return null
        }
        require(data.size in 1..256)
        return ProfileRecord.parse(data.decodeToString())
    }
    override fun save(record: ProfileRecord?) {
        if (record == null) {
            file.delete()
        } else {
            val stream = file.startWrite()
            try {
                stream.write(record.encode().toByteArray())
                stream.fd.sync()
                file.finishWrite(stream)
            } catch (error: Exception) {
                file.failWrite(stream)
                throw error
            }
        }
        if (load() != record) throw ControlError(localized(R.string.profile_could_not_save_sim_settings, "Не удалось сохранить настройки SIM."))
    }
}

internal class ProfileDevice(private val app: Context, private val adb: Kadb, private val id: Identity,
                             private val shownExtension: String? = null) : CarrierPort {
    override fun extensionBase(): String {
        val current = app.voicePolicy(id.subId, includeExtension = true).extension
        if (current == null || current != shownExtension || id !in app.activeLines() || !app.idle())
            throw ControlError(NoticeKind.STALE)
        return current
    }

    // Refuse a known conflict before journalling a pending write. Both writers
    // independently repeat this check just before removing the old overlay.
    override fun preflightReplacement(intent: ProfileRecord) {
        val config = app.appliedConfig(id.subId, LTE_HIDE, *profileKeys.toTypedArray(), *extensionKeys.toTypedArray())
            ?: throw ControlError(NoticeKind.STALE)
        if (!canRemoveForReplacement(requireNotNull(intent.applied), intent.next, intent.extension, intent.base, config::carrierValue))
            throw ControlError(NoticeKind.STALE)
    }

    override fun settings() = Device(app, adb, id).read()
    override fun inspect(record: ProfileRecord?) = runTool(record, 0, null)
    override fun install(record: ProfileRecord, plan: Plan) {
        if (runTool(record, 1, plan) != Check(plan)) throw ControlError(ProfileTransaction.STALE)
    }
    override fun remove(record: ProfileRecord, plan: Plan) {
        if (!runTool(record, 2, plan).cleared(record)) throw ControlError(ProfileTransaction.STALE)
    }

    private fun runTool(record: ProfileRecord?, op: Int, plan: Plan?): Check {
        if (op != 0 && Build.VERSION.SDK_INT >= 34) {
            val request = ProfileRequest(id, requireNotNull(record), requireNotNull(plan), op == 2)
            if (id !in app.activeLines() || !app.idle()) throw ControlError(ProfileTransaction.STALE)
            profileQueue.write(request) { nonce ->
                val result = adb.shell(profileCommand(nonce))
                result.output.takeIf { result.exitCode == 0 }
            }
            return awaitProfile(request.expected(), { Thread.sleep(250) }, record.takeIf { request.remove }) { inspect(record) }
        }
        return Check.parse(shellOutput(record, op, plan))
    }

    // Both reports come from the same subscription and one app_process.
    // Writes and their independent verification still use the original protocol.
    fun foreground(record: ProfileRecord?): String = shellOutput(record, FOREGROUND_READ, null)

    private fun shellOutput(record: ProfileRecord?, op: Int, plan: Plan?): String {
        val apk = app.applicationInfo.sourceDir
        require(apk.startsWith("/") && !apk.contains('\'') && !apk.contains('\n'))
        val args = listOfNotNull(id.subId, id.slot, record?.token ?: "0".repeat(32), record?.base ?: "0".repeat(64),
            record?.applied?.code ?: 0, record?.next?.code ?: 0, op, plan?.code ?: 0, record?.extension).joinToString(" ")
        if (id !in app.activeLines()) throw ControlError(localized(R.string.profile_sim_list_changed_refresh_the_data, "Состав SIM изменился. Обновите данные."))
        if (op in 1..2 && !app.idle()) throw ControlError(localized(R.string.device_end_the_call_first, "Сначала завершите звонок."))
        val command = "CLASSPATH='$apk' app_process /system/bin win.tshm.signalims.control.ProfileTool $args"
        // The shell and elapsedRealtime share the boot clock. Preserve the tool's exit code.
        val result = if (op != FOREGROUND_READ) adb.shell(command) else {
            val start = monotonicMs()
            adb.shell("read -r a rest < /proc/uptime; $command; rc=\$?; " +
                "read -r b rest < /proc/uptime; echo SHELL_SEC \$a \$b; exit \$rc").also {
                shellDurations(it.output, monotonicMs() - start)?.let { row ->
                    android.util.Log.d("SignalTiming", row)
                }
            }
        }
        if (result.exitCode != 0) throw ControlError(localized(R.string.profile_profile_access_unconfirmed, "Android не подтвердил доступ к профилю."))
        return result.output
    }
}
