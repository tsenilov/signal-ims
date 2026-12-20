package win.tshm.signalims.ui

import android.content.Context
import android.util.AtomicFile
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileNotFoundException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import win.tshm.signalims.R
import win.tshm.signalims.control.Option
import win.tshm.signalims.control.Plan

internal const val PRESET_LIMIT = 12

// Store only the visible selections. No subscription identities, previous profile,
// authorization, boot checkbox or system-level calling preferences.
internal data class Preset(val name: String, val mask: Int) {
    init {
        require(validPresetName(name))
        Plan.session(mask)
    }

    fun usable(dual: Boolean) = dual || mask and Option.CROSS.bit == 0
}

internal fun validPresetName(value: String) = value.isNotBlank() && value.length <= 40 &&
    value == value.trim() && value.none {
        it.isISOControl() || it in '\u202a'..'\u202e' || it in '\u2066'..'\u2069' || it in '\u2028'..'\u2029'
    }

internal object Presets {
    private fun file(context: Context) = AtomicFile(File(context.noBackupFilesDir, "presets-v1"))

    @Synchronized
    fun load(context: Context): List<Preset> {
        val input = try { file(context).openRead() } catch (_: FileNotFoundException) { return emptyList() }
        return DataInputStream(input.buffered()).use { data ->
            val count = data.readInt()
            require(count in 0..PRESET_LIMIT)
            val rows = List(count) { Preset(data.readUTF(), data.readInt()) }
            require(data.read() == -1 && rows.distinctBy { it.name }.size == count)
            rows
        }
    }

    @Synchronized
    fun save(context: Context, previous: List<Preset>, next: List<Preset>) {
        require(next.size <= PRESET_LIMIT && next.distinctBy { it.name }.size == next.size)
        check(load(context) == previous)
        val storage = file(context)
        val stream = storage.startWrite()
        try {
            val out = DataOutputStream(stream.buffered())
            out.writeInt(next.size)
            next.forEach { out.writeUTF(it.name); out.writeInt(it.mask) }
            out.flush()
            storage.finishWrite(stream)
        } catch (e: Exception) {
            storage.failWrite(stream)
            throw e
        }
        check(load(context) == next)
    }
}

@Composable
internal fun PresetPage(draft: Int, dual: Boolean, editable: Boolean, back: () -> Unit, select: (Int) -> Unit) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var rows by remember { mutableStateOf(emptyList<Preset>()) }
    var name by remember { mutableStateOf("") }
    var loading by remember { mutableStateOf(true) }
    var failed by remember { mutableStateOf(false) }
    var remove by remember { mutableStateOf<Preset?>(null) }
    suspend fun refresh(next: List<Preset>? = null) {
        val old = rows
        val result = withContext(Dispatchers.IO) {
            runCatching {
                if (next != null) Presets.save(context, old, next)
                Presets.load(context)
            }
        }
        failed = result.isFailure
        result.getOrNull()?.let { rows = it; name = "" }
        loading = false
    }
    LaunchedEffect(context) { refresh() }
    fun write(next: List<Preset>) {
        if (loading) return
        loading = true
        scope.launch { refresh(next) }
    }
    val t = MaterialTheme.typography
    fun labels(mask: Int) = Option.entries.filter { it.bit and mask != 0 }.joinToString { it.title }
    DetailPage(stringResource(R.string.preset_title), back) {
        Text(stringResource(R.string.preset_info), style = t.bodyMedium, modifier = Modifier.padding(horizontal = 10.dp))
        if (failed) Text(stringResource(R.string.preset_error), color = MaterialTheme.colorScheme.error)
        if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (draft != 0 && rows.size < PRESET_LIMIT && !failed) {
            SettingsGroup(stringResource(R.string.preset_current)) {
                Text(labels(draft), style = t.bodyMedium)
                val clean = name.trim()
                val duplicate = rows.any { it.name.equals(clean, ignoreCase = true) }
                OutlinedTextField(value = name, onValueChange = { if (it.length <= 40) name = it },
                    singleLine = true, label = { Text(stringResource(R.string.preset_name)) },
                    isError = duplicate || (clean.isNotEmpty() && !validPresetName(clean)),
                    modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp).testTag("presetName"))
                if (duplicate) Text(stringResource(R.string.preset_duplicate), style = t.bodySmall)
                FilledTonalButton(enabled = !loading && validPresetName(clean) && !duplicate,
                    onClick = { write(listOf(Preset(clean, draft)) + rows) },
                    modifier = Modifier.testTag("savePreset")) {
                    Text(stringResource(R.string.preset_save))
                }
            }
        }
        if (draft == 0 && !loading) Text(stringResource(R.string.preset_empty), style = t.bodyMedium)
        if (rows.size == PRESET_LIMIT) Text(stringResource(R.string.preset_full), style = t.bodyMedium)
        for (row in rows) {
            SettingsGroup(row.name) {
                Text(labels(row.mask), style = t.bodyMedium)
                if (!row.usable(dual)) Text(stringResource(R.string.need_second_sim), style = t.bodySmall)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(onClick = { select(row.mask) },
                        enabled = editable && row.usable(dual) && !loading, modifier = Modifier.weight(1f)) {
                        Text(stringResource(R.string.preset_load))
                    }
                    TextButton(onClick = { remove = row }, enabled = !loading, modifier = Modifier.weight(1f)) {
                        Text(stringResource(R.string.preset_delete))
                    }
                }
            }
        }
    }
    remove?.let { row ->
        AlertDialog(onDismissRequest = { remove = null }, title = { Text(stringResource(R.string.preset_delete)) },
            text = { Text(row.name) },
            confirmButton = { TextButton(onClick = { remove = null; write(rows - row) }) {
                Text(stringResource(R.string.preset_delete))
            } },
            dismissButton = { TextButton(onClick = { remove = null }) { Text(stringResource(R.string.restore_cancel)) } })
    }
}
