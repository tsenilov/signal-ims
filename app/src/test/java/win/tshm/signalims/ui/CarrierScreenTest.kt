package win.tshm.signalims.ui

import win.tshm.signalims.R
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.*
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Recomposer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.concurrent.TimeUnit
import win.tshm.signalims.control.*

/** Render production Compose views on an isolated Android test runtime.
 * Only constant fixture data is used. No network, pairing or subscriber data.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "ru-rRU-w412dp-h892dp-port-mdpi")
// The Android app packages an Android-only Conscrypt JNI library. This
// isolated renderer needs no TLS and uses Robolectric's JVM crypto provider.
@ConscryptMode(ConscryptMode.Mode.OFF)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CarrierScreenTest {
    @Test fun delayedCellTechnologyRefinesOnlyItsOwnEventAndSurvivesReopening() {
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        val at = System.currentTimeMillis() - 3_000L
        val ids = listOf(Identity(10, 0, 100, false), Identity(11, 1, 200, true))
        val histories = ids.map { VoiceJournal(app, it) }
        val events = ids.map { LiveIms(it, true, Bearer.CELL, true, at, 23L, 4000L) }
        for ((i, event) in events.withIndex()) {
            val journal = histories[i]
            journal.rememberStatus(at, event.snapshot(0), event.order)
            journal.rememberStatus(at, event.snapshot(13), event.order + 1)
            assertEquals(PastVoice(at, 0), journal.lastStatus)
            assertEquals(0L, journal.lastLteSuccess)
        }
        for ((i, event) in events.withIndex()) {
            val journal = histories[i]
            journal.rememberStatus(at, event.snapshot(if (i == 0) 13 else 20), event.order)
            journal.rememberStatus(at, event.snapshot(0), event.order)
            journal.rememberStatus(at, event.snapshot(if (i == 0) 20 else 13), event.order)
            val fresh = VoiceJournal(app, event.identity)
            assertEquals(PastVoice(at, if (i == 0) 1 else 4), fresh.lastStatus)
            assertEquals(if (i == 0) at else 0L, fresh.lastLteSuccess)
            if (i == 0) assertEquals(PastVoice(at, 0), VoiceJournal(app, ids[1]).lastStatus)
            assertNull(fresh.lastStatus!!.display(i, at + CACHE_MS).registered)
            fresh.clear()
            fresh.rememberStatus(at, event.snapshot(13), event.order)
            assertNull(VoiceJournal(app, event.identity).lastStatus)
            assertEquals(0L, VoiceJournal(app, event.identity).lastLteSuccess)
        }
    }

    @Test fun retryRecoverySurvivesRestartPerSimAndIsClearedWithHistory() {
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        val id = Identity(31, 1, 21, true)
        val second = id.copy(subId = 32, slot = 0)
        val now = System.currentTimeMillis()
        val event = ImsFailure(now - 4_000L, SetupRoute.LTE, SetupCause.ERROR_UNSPECIFIED, 13_111_000L)
        val network = NetworkFindings(failures = listOf(event))
        val row = LineState(1, true, true, true, wifiVoice = true, availableVoice = 3, findings = network)
        val journal = VoiceJournal(app, id)
        journal.recordNetwork(network)
        journal.rememberStatus(now - 3_000L, Snapshot.parse("SIGNAL2 111100"))
        journal.rememberStatus(now - 2_000L, Snapshot.parse("SIGNAL2 111010"))
        val reopened = VoiceJournal(app, id)
        assertEquals(listOf(event), reopened.failures)
        assertNull(row.mobileRetry(reopened.failures, reopened.lastLteSuccess, now))
        assertEquals(0L, VoiceJournal(app, second).lastLteSuccess)
        assertEquals(0L, VoiceJournal(app, id.copy(subId = 33)).lastLteSuccess)
        reopened.recordNetwork(NetworkFindings(lastLteSuccess = now - 1_000L))
        assertEquals(now - 1_000L, VoiceJournal(app, id).lastLteSuccess)
        reopened.clear()
        assertEquals(0L, reopened.lastLteSuccess)
        assertEquals(0L, VoiceJournal(app, id).lastLteSuccess)
        reopened.undo(emptyList())
        assertEquals(now - 1_000L, VoiceJournal(app, id).lastLteSuccess)
        assertEquals(listOf(event), VoiceJournal(app, id).failures)
        val other = VoiceJournal(app, second)
        other.recordNetwork(NetworkFindings(lastLteSuccess = now + 60_000L))
        assertEquals(0L, other.lastLteSuccess)
        other.rememberStatus(now + 60_000L, Snapshot.parse("SIGNAL2 111100"))
        assertEquals(0L, VoiceJournal(app, second).lastLteSuccess)
        other.rememberStatus(now - 500L, Snapshot.parse("SIGNAL2 111100"))
        assertEquals(now - 500L, VoiceJournal(app, second).lastLteSuccess)
    }

    @Test fun upgradeRespectsAnUndoFrom1123WithoutReopeningOtherClearedFailures() {
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        val id = Identity(61, 1, 21, true)
        val other = id.copy(subId = 62, slot = 0)
        val now = System.currentTimeMillis()
        val cutoff = now - 1_000L
        val event = ImsFailure(now - 4_000L, SetupRoute.LTE, SetupCause.ERROR_UNSPECIFIED, 13_111_000L)
        // Literal legacy prefs: undo restored failed_ but left cleared_ unchanged.
        val prefs = app.getSharedPreferences("voice_history_v1", 0)
        assertTrue(prefs.edit().putLong("cleared_" + id.fileName, cutoff)
            .putLong("cleared_" + other.fileName, cutoff)
            .putString("failed_" + id.fileName, "${event.at},LTE,ERROR_UNSPECIFIED,13111000")
            .putString("voice_" + id.fileName, "${now - 2_000L},2").commit())
        val read = NetworkFindings(failures = listOf(event.copy(retryMs = null)))
        fun retry(history: VoiceJournal, findings: NetworkFindings = read) =
            LineState(history.id.slot, true, true, true, wifiVoice = true, availableVoice = 3, findings = findings)
                .mobileRetry(history.failures, history.lastLteSuccess, System.currentTimeMillis(), history.clearedAt)
        val upgraded = VoiceJournal(app, id)
        assertEquals(event, retry(upgraded))
        assertNull(retry(upgraded, NetworkFindings()))
        assertNull(retry(upgraded, read.copy(lastLteSuccess = event.at)))
        assertNull(retry(VoiceJournal(app, other), NetworkFindings(failures = listOf(event))))
        val old = listOf(event.copy(at = cutoff), event.copy(route = SetupRoute.WIFI_TO_CELL),
            event.copy(cause = SetupCause.USER_AUTHENTICATION))
        val mixed = read.copy(failures = old + read.failures)
        upgraded.recordNetwork(mixed)
        val reopened = VoiceJournal(app, id)
        assertEquals(cutoff, reopened.clearedAt)
        assertEquals(listOf(event), reopened.failures)
        val shown = mixed.forMobileDisplay(reopened.failures, reopened.lastLteSuccess, now, reopened.clearedAt)
        assertEquals(listOf(event), shown.recentLteFailures(now))
        val report = Diagnosis(3, true, true, Snapshot.parse("SIGNAL2 111010"), false, false, network = shown)
        assertEquals(event, report.partialFailure(now))
        assertTrue(report.supportText(now).contains("ERROR_UNSPECIFIED"))
        reopened.clear()
        reopened.recordNetwork(mixed)
        assertNull(retry(VoiceJournal(app, id), mixed))
        reopened.undo(emptyList())
        assertEquals(event, retry(VoiceJournal(app, id), mixed))
    }

    @Test fun legacyUndoCanLearnAnExactDelayButANewerFailureStillWins() {
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        val id = Identity(63, 1, 21, true)
        val now = System.currentTimeMillis()
        val cutoff = now - 1_000L
        val event = ImsFailure(now - 4_000L, SetupRoute.LTE, SetupCause.ERROR_UNSPECIFIED, 60_000L)
        assertTrue(app.getSharedPreferences("voice_history_v1", 0).edit()
            .putLong("cleared_" + id.fileName, cutoff)
            .putString("failed_" + id.fileName, "${event.at},LTE,ERROR_UNSPECIFIED,0").commit())
        val journal = VoiceJournal(app, id)
        journal.importFailures(listOf(event.copy(cause = SetupCause.USER_AUTHENTICATION), event))
        assertEquals(listOf(event), VoiceJournal(app, id).failures)
        val newer = event.copy(at = cutoff + 1L, retryMs = null)
        journal.importFailures(listOf(newer))
        val reopened = VoiceJournal(app, id)
        assertEquals(listOf(newer, event), reopened.failures)
        val shorter = NetworkFindings(failures = listOf(event))
        assertTrue(shorter.forMobileDisplay(reopened.failures, 0L, now, reopened.clearedAt).failures.isEmpty())
    }

    @Test fun clearingHidesCachedFailuresAndUndoRestoresTheOriginalWatermark() {
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        val id = Identity(41, 1, 21, true)
        val journal = VoiceJournal(app, id)
        fun advance(): Long {
            shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.MILLISECONDS)
            return System.currentTimeMillis()
        }
        journal.clear()
        journal.expireUndo()
        val baseline = journal.clearedAt
        val event = ImsFailure(advance(), SetupRoute.LTE, SetupCause.ERROR_UNSPECIFIED, 60_000L)
        val network = NetworkFindings(failures = listOf(event))
        val row = LineState(1, true, true, true, wifiVoice = true, availableVoice = 3, findings = network)
        fun retry(history: VoiceJournal) = row.mobileRetry(history.failures, history.lastLteSuccess,
            System.currentTimeMillis(), history.clearedAt)
        journal.recordNetwork(network)
        assertEquals(event, retry(journal))
        journal.clear()
        journal.recordNetwork(network)
        assertNull(retry(journal))
        assertNull(retry(VoiceJournal(app, id)))
        assertTrue(journal.failures.isEmpty())
        val next = event.copy(at = advance())
        journal.importFailures(listOf(next))
        val recovery = advance()
        journal.rememberStatus(recovery, Snapshot.parse("SIGNAL2 111100"))
        journal.clear()
        val recent = event.copy(at = advance())
        journal.importFailures(listOf(recent))
        journal.undo(emptyList())
        val reopened = VoiceJournal(app, id)
        assertEquals(baseline, reopened.clearedAt)
        assertEquals(listOf(recent, next, event), reopened.failures)
        assertEquals(recovery, reopened.lastLteSuccess)
        assertEquals(recovery, reopened.lastStatus?.at)
        reopened.clear()
        reopened.expireUndo()
        reopened.undo(emptyList())
        assertNull(retry(VoiceJournal(app, id)))
        assertTrue(reopened.failures.isEmpty())
    }

    @Test fun unselectedLineRecoveryUsesOnlyValidatedCurrentLteAndKeepsTheLastStatus() {
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        val id = Identity(51, 1, 21, true)
        val journal = VoiceJournal(app, id)
        val other = VoiceJournal(app, id.copy(slot = 0, subId = 52))
        val session = RouteSession(id, WifiPhase.ONLINE, 100L, journal::append)
        val now = System.currentTimeMillis()
        val failure = ImsFailure(now - 5000L, SetupRoute.LTE, SetupCause.OTHER, 60_000L)
        val row = LineState(1, true, true, true, wifiVoice = true, availableVoice = 3,
            findings = NetworkFindings(failures = listOf(failure)))
        journal.rememberStatus(now - 4000L, Snapshot.parse("SIGNAL2 111010"))
        val status = journal.lastStatus
        val signal = LiveIms(id, true, Bearer.CELL, true, now - 2000L, 3L, 150L)
        fun reading(e: LiveIms, network: Int = 13) =
            OfflineReading(e.identity, e.snapshot(network), e.observedAt, e.order, e.elapsed)
        assertFalse(session.accepts(id, 1L, 99L))
        session.otherLine(signal, reading(signal), other)
        session.otherLine(signal, reading(signal).copy(order = 4L), journal)
        val future = signal.copy(observedAt = now + 60_000L)
        session.otherLine(future, reading(future), journal)
        session.otherLine(signal.copy(order = 2L), reading(signal.copy(order = 2L), 20), journal)
        assertEquals(0L, journal.lastLteSuccess)
        assertEquals(0L, other.lastLteSuccess)
        session.otherLine(signal, reading(signal), journal)
        assertFalse(session.accepts(id, 3L, 151L))
        val stale = signal.copy(observedAt = now - 1000L)
        session.otherLine(stale, reading(stale), journal)
        val wifi = signal.copy(order = 4L, observedAt = now - 500L, bearer = Bearer.WIFI)
        session.otherLine(wifi, reading(wifi), journal)
        val reopened = VoiceJournal(app, id)
        assertEquals(signal.observedAt, reopened.lastLteSuccess)
        assertEquals(status, reopened.lastStatus)
        assertNull(row.mobileRetry(emptyList(), reopened.lastLteSuccess, now))
        assertEquals(0L, VoiceJournal(app, other.id).lastLteSuccess)
    }

    @Test fun adaptiveIconAndThemedLayersUseTheSameSafeSilhouette() {
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        val adaptive = app.getDrawable(win.tshm.signalims.R.mipmap.ic_launcher) as android.graphics.drawable.AdaptiveIconDrawable
        val mono = checkNotNull(adaptive.monochrome)
        val art = Bitmap.createBitmap(324, 324, Bitmap.Config.ARGB_8888)
        val mask = Bitmap.createBitmap(324, 324, Bitmap.Config.ARGB_8888)
        fun render(layer: android.graphics.drawable.Drawable, bitmap: Bitmap) {
            layer.setBounds(0, 0, 324, 324)
            layer.draw(Canvas(bitmap))
        }
        render(adaptive.foreground, art)
        render(mono, mask)
        var filled = 0
        for (x in 0 until 324) for (y in 0 until 324) {
            val alpha = art.getPixel(x,y) ushr 24
            assertEquals(alpha, mask.getPixel(x,y) ushr 24)
            if (alpha > 0) {
                val dx = x - 162
                val dy = y - 162
                assertTrue(dx*dx + dy*dy < 99*99)
                filled++
            }
        }
        assertTrue(filled > 8000)
        val preview = Bitmap.createBitmap(480, 160, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(preview)
        val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
        for (i in 0..2) {
            canvas.save()
            canvas.translate(i * 160f + 80f, 80f)
            paint.color = intArrayOf(0xffe4efff.toInt(),0xffd0e9db.toInt(),0xff34324b.toInt())[i]
            canvas.drawCircle(0f,0f,72f,paint)
            val layer = if (i == 0) adaptive.foreground else mono.mutate()
            if (i != 0) layer.setTint(if (i == 1) 0xff143d33.toInt() else 0xffddd8ff.toInt())
            layer.setBounds(-108,-108,108,108)
            layer.draw(canvas)
            canvas.restore()
        }
        val output = ByteArrayOutputStream()
        assertTrue(preview.compress(Bitmap.CompressFormat.PNG,100,output))
        println("SIGNAL_ICON=" + Base64.getEncoder().encodeToString(output.toByteArray()))
    }

    @Test fun missingSelectionIsNeverAssignedToTheOtherSimOrASlotReplacement() {
        val first = SimTab("one", 0, "A")
        val second = SimTab("two", 1, "B")
        val replacement = second.copy(token = "three")
        val both = listOf(first, second)
        val tabs = SimTabs(emptyList(), emptyList(), "two").update(both)
        val partial = tabs.update(listOf(first))
        assertEquals("two", partial.selected)
        assertEquals(listOf(second), partial.missing)
        assertEquals(tabs, partial.update(both))
        val changed = partial.update(listOf(first, replacement))
        assertEquals("two", changed.selected)
        assertTrue(changed.active.none { it.token == changed.selected })
        assertEquals("two", changed.update(emptyList()).update(listOf(first)).selected)
        assertTrue(changed.copy(selected = "three").update(changed.active).missing.isEmpty())
        val initial = SimTabs(emptyList(), emptyList(), null).update(both)
        assertEquals("one", initial.update(listOf(second)).selected)
    }

    @Test fun diagnosticNavigationNeverRepeatsAnOpenOnTabChange() {
        val nav = DiagnosisNavigation()
        val first = Identity(1, 0, 100, true)
        val second = first.copy(carrier = 101)
        nav.open(first)
        assertTrue(nav.requestedFor(first))
        assertFalse(nav.requestedFor(second))
        nav.consume()
        assertTrue(nav.visible)
        assertFalse(nav.requestedFor(first))
        assertFalse(nav.requestedFor(second))
        nav.close()
        assertFalse(nav.visible)
    }

    @Test fun localeResourcesAndCarrierAssetsArePackaged() {
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        for ((language, label) in mapOf(
            "ru" to "Применить", "en" to "Apply", "zh-Hans" to "应用",
            "hi" to "लागू करें", "es" to "Aplicar", "ar" to "تطبيق",
            "fr" to "Appliquer", "bn" to "প্রয়োগ করুন", "pt" to "Aplicar",
            "id" to "Terapkan", "ur" to "لاگو کریں", "kk" to "Қолдану", "be" to "Ужыць",
        )) {
            val config = android.content.res.Configuration(app.resources.configuration)
            config.setLocale(java.util.Locale.forLanguageTag(language))
            val context = app.createConfigurationContext(config)
            assertEquals(language, label, context.getString(R.string.editor_apply))
            assertTrue(context.getString(R.string.sim_slot_1, 2).contains("2"))
            assertTrue(context.getString(R.string.help_about_1, "43").contains("43"))
            assertTrue(context.getString(R.string.voice_ims_registered).contains("IMS"))
            assertTrue(context.getString(R.string.sim_temporarily_unavailable, "SIM2").contains("SIM2"))
            for (resource in listOf(R.string.trace_attempt, R.string.checked_seconds)) {
                val rendered = context.getString(resource, 23)
                assertEquals("$language: $rendered", listOf(2, 3), rendered.mapNotNull { it.digitToIntOrNull() })
            }
            val progress = context.getString(R.string.update_downloaded_1, "57")
            assertTrue(language, "57" in progress && progress.count { it == '%' } == 1)
            val previous = context.getString(R.string.editor_before_changes_nvolte_1_vowifi_2, "LTE1", "WIFI2")
            assertTrue(language, previous.substringBefore('\n', "").isNotBlank())
            val services = previous.substringAfter('\n')
            assertTrue(language, "VoLTE — LTE1" in services && "VoWiFi — WIFI2" in services)
        }
        val logos = operators.values.mapNotNull { it.logo }.distinct()
        assertTrue(logos.size >= 29)
        for (res in logos) assertNotNull(app.getDrawable(res))
    }

    @Test @Config(qualifiers = "ar-rEG-w412dp-h892dp-port-mdpi")
    fun arabicCalls() = render("arabic", false, false, 1f)

    @Test @Config(qualifiers = "en-rUS-w412dp-h892dp-port-mdpi")
    fun englishCalls() = render("english", false, false, 1f)

    @Test fun carrierComparisonsHaveSpaceAtLargeText() = render("networkReadOnly", true, true, 1.4f, 340)
    @Test fun savedSelectionsStaySeparateFromTheApplyAction() = render("presets", false, false, 1f)
    @Test fun displayChoicesUseOneRowPerSetting() = render("displaySettings", false, false, 1f)
    @Test fun liveServicesAndPrioritiesAreDistinct() = render("diagnosisServices", false, false, 1f)
    @Test fun networkSettingsStartWithCarrierAndStayIndependent() = render("network", false, false, 1f)

    @Test fun readyUpdateNeedsOnlyOnePress() = render("update", false, false, 1f)
    @Test fun readyUpdateAtLargeText() = render("updateLarge", false, true, 1.4f, 340)
    @Test fun permissionRequiredDoesNotInstall() = render("updatePermission", false, false, 1f)

    @Test fun noAccessHidesUnavailableGroups() = render("diagnosisAccess", false, false, 1f)
    @Test fun partialDiagnosisLargeText() = render("diagnosisLarge", false, true, 1.4f, 340)
    @Test fun rejectedProfileKeepsOneDiagnosticEntryWithoutFooter() = render("rejected", false, false, 1f)
    @Test fun dualFailureAtLargeText() = render("diagnosisFailure", false, false, 1.25f, 360)
    @Test fun wifiRegistrationWithFailedMobileAttempts() = render("diagnosisMobile", false, false, 1f)
    @Test fun oneTapDiagnosisResults() = render("diagnosis", false, false, 1f)
    @Test fun timeoutAndMissingResponseOnlyOfferReadingTheSameLine() = render("readTimeout", true, false, 1f)
    @Test fun replyAtTheDeadlineDoesNotRestoreTheOldReading() = render("readDeadline", true, false, 1f)
    @Test fun backgroundCancelsTheDeadlineAndDoesNotReplayARead() = render("readPause", true, false, 1f)
    @Test fun startupShowsSavedThenVerifiedVoiceWithoutAnEditor() = render("startup", true, false, 1f)
    @Test fun diagnosticsGroupsAndBackNavigation() = render("tools", false, false, 1f)
    @Test fun unchangedSimKeepsHandoverAndClearUndoAcrossSubscriptionChanges() =
        render("changingSims", false, false, 1f)
    @Test fun tenSwitchesWithLargeText() = render("historyLarge", false, true, 1.4f, 340)
    @Test fun historyWithMeasuredAndUnknownTime() = render("history", false, false, 1f)

    @Test fun guideFindsCarriersWithoutChangingTheSim() = render("directory", true, false, 1f)
    @Test fun guideWithLargeTextAndDarkTheme() = render("directoryLarge", true, true, 1.4f, 340)
    @Test fun operatorExamples() = render("operators", false, false, 1f, 600)

    @Test fun presetOnCleanProfile() = render("preset", false, false, 1f)
    @Test fun externalVoiceInDarkMode() = render("wifi", true, true, 1f)
    @Test fun compactDeviceAndLargeText() = render("large", false, false, 1.4f, 340)

    @Test fun interruptedEditPausesOnlyTheChosenSimAcrossProcessRestarts() {
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        val first = Identity(10, 0, 100, false)
        val second = Identity(11, 1, 200, true)
        val plan = BootPlan(app)
        plan.set(first, true)
        plan.set(second, true)
        plan.pauseEdit(first)
        val reloaded = BootPlan(app)
        assertFalse(reloaded.enabled(first))
        assertTrue(reloaded.paused(first))
        assertTrue(reloaded.enabled(second))
        assertEquals(setOf(second.fileName), reloaded.due(reloaded.boot() + 1))
        reloaded.set(first, true)
        assertFalse(plan.paused(first))
        assertFalse(plan.due(plan.boot()).contains(first.fileName))
        assertTrue(plan.due(plan.boot() + 1).contains(first.fileName))
        plan.disableAll()
        assertTrue(plan.members().isEmpty())
    }

    @Test fun stableProfilePositionAcrossHandover() = render("handover", false, false, 1f)
    @Test fun checkingMasksTheOldReading() = render("checking", false, false, 1f)
    @Test fun offlineDarkSwitches() = render("offline", false, true, 1f)
    @Test fun lteOnReturn() = render("lte", false, false, 1f)
    @Test fun confirmedNr() = render("nr", false, false, 1f)
    @Test fun mobileImsWhileSettingsStayReadOnly() = render("cell", false, false, 1f)
    @Test fun registrationAloneDoesNotClaimLte() = render("registered", false, false, 1f)
    @Test fun lastRestoreIsVisible() = render("restore", false, false, 1f)

    @Test fun bootHistoryIsIsolatedAndSurvivesAChangeOfPreferences() {
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        val first = Identity(10, 0, 100, false)
        val second = Identity(11, 1, 200, true)
        val plan = BootPlan(app)
        plan.set(first, true)
        plan.set(second, true)
        plan.rememberResult(first.fileName, Notice(NoticeKind.CURRENT, slot = 1))
        assertNull(plan.lastFor(second))
        plan.set(second, false)
        assertEquals(NoticeKind.CURRENT, BootPlan(app).lastFor(first)?.notice?.kind)
        assertNull(plan.lastFor(first)?.notice?.slot)
        plan.disableAll()
        assertNull(plan.lastFor(first))
    }
    @Test fun wifiLossWithActiveProfile() = render("paused", false, false, 1f)
    @Test fun wifiWithActiveProfile() = render("day", false, false, 1f)
    @Test fun activeProfileOnlyShowsActionsAfterEditing() = render("active", false, true, 1f)
    @Test fun actionsStayBelowScrollAndCancelRestoresSelection() = render("edited", false, false, 1f)

    private fun root(view: View): RootForTest? {
        if (view is RootForTest) return view
        if (view is ViewGroup) for (i in 0 until view.childCount) root(view.getChildAt(i))?.let { return it }
        return null
    }

    private fun SemanticsNode.descendants(): List<SemanticsNode> = listOf(this) + children.flatMap { it.descendants() }

    private fun render(name: String, external: Boolean, dark: Boolean, scale: Float, width: Int = 412) {
        val owner = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        // Use the same deterministic frame source for input, recomposition and animation.
        val clock = BroadcastFrameClock()
        val scope = CoroutineScope(Dispatchers.Main.immediate + clock)
        val recomposer = Recomposer(scope.coroutineContext)
        val frames = scope.launch { recomposer.runRecomposeAndApplyChanges() }
        try {
            owner.windowFocusChanged(true)
            val activity = owner.get()
            val controller = ImsController(activity.application)
            val sim = SimSummary(1, 1, "MegaFon VoWifi", true, profileFlags(true) { external },
                observedOptions { key ->
                    when (key) {
                        NR_MODES -> intArrayOf(2, 1)
                        NR_ICONS -> "connected:5G,connected_mmwave:5G_Plus"
                        NR_BANDWIDTH -> 110000
                        NR_THRESHOLDS -> intArrayOf(-128, -118, -108, -98)
                        else -> if (key.endsWith("_int")) 4 else external
                    }
                }, identifyOperator("MegaFon VoWifi", "250", "ru"), Identity(1,1,100,true),
                if (name == "network") NrPolicy.Nsa else NrPolicy.Both, setOf(Option.NR_SIGNAL))
            if (name == "restore") {
                val plan = BootPlan(activity.application)
                val id = checkNotNull(sim.identity)
                plan.set(id, true)
                plan.rememberResult(id.fileName, Notice(NoticeKind.RESTORED, live = Snapshot.parse("SIGNAL2 111010")))
            }
            val sample = LineState(1, true, external, external, profileBase = if (external) null else "a".repeat(64),
                profileError = if (external) ExternalProfile().message else null, externalProfile = external,
                lteVoice = false, wifiVoice = external, availableVoice = if (external) 3 else 1)
            val paused = name in listOf("paused", "offline")
            val checking = name == "checking"
            val active = name in listOf("network", "presets", "displaySettings") || name.startsWith("update") || name == "handover" || name == "tools" || name in listOf("active", "edited", "paused", "day", "checking", "offline", "lte", "nr", "cell", "registered", "restore")
            val initialLine = if (active) sample.copy(
                // Keep stale positive flags on purpose. The UI must mask them while access is suspended.
                registered = true, wifiVoice = name != "lte" && name != "nr", vowifi = true, availableVoice = 3,
                nrVoice = name == "nr", lteVoice = name == "lte",
                checkedAt = 1736158540000L, blocked = if (paused) NO_WIFI else null,
                profileCode = Plan.session(quickMask).code, profileSaved = true, autoRestore = true
            ) else if (external) sample else sample.copy(vowifi = true, availableVoice = 0,
                profileSaved = true, profilePending = true, profileMissing = true,
                initialCalls = Settings(true,false), nextCode = 3)
            val line = when (name) {
                "rejected" -> sample.copy(registered = false, vowifi = true, availableVoice = 3,
                    profileCode = Plan.session(quickMask).code, profileSaved = true, autoRestore = true,
                    checkedAt = 1736158544000L, findings = NetworkFindings(true, true, 1736158544000L, 1736158444000L))
                "cell", "registered" -> initialLine.offline(OfflineReading(checkNotNull(sim.identity),
                    Snapshot.parse(if (name == "cell") "SIGNAL2 111100" else "SIGNAL1 111??"), 1736158540000L))
                else -> initialLine
            }
            if (!external && !active && name != "rejected") assertTrue(line.quickApply(line.initialSelection()))
            val shown = androidx.compose.runtime.mutableStateOf(line)
            val changing = androidx.compose.runtime.mutableStateOf(checking)
            val reconnecting = androidx.compose.runtime.mutableStateOf(false)
            val state = ControlState(connected = true, autoCount = 1, lines = mapOf(1 to line))
            val history = VoiceJournal(activity, checkNotNull(sim.identity)).apply {
                clear()
                expireUndo()
                if (name.startsWith("history")) {
                    shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.MILLISECONDS)
                    val failed = ImsFailure(System.currentTimeMillis(), SetupRoute.LTE, SetupCause.ERROR_UNSPECIFIED, 7200000L)
                    importFailures(listOf(failed, failed))
                    importFailures(listOf(failed.copy(retryMs = null)))
                    assertEquals(listOf(failed), failures)
                }
                repeat(if (name == "historyLarge") 5 else 2) { i ->
                    append(Transition(Route.VoWiFi, Route.VoLTE, 1736158544000L + i * 240000,
                        if (i == 0) null else 2100L))
                    append(Transition(Route.VoLTE, Route.VoWiFi, 1736158664000L + i * 240000, 22100L + i * 200, 3100L))
                }
            }
            val alternate = androidx.compose.runtime.mutableStateOf(false)
            val navigation = DiagnosisNavigation()
            val reads = mutableListOf<Pair<Identity, Boolean>>()
            val readTest = name in listOf("readTimeout", "readDeadline", "readPause")
            if (readTest) navigation.open(sim.identity)
            val displayed = androidx.compose.runtime.mutableStateOf<win.tshm.signalims.control.HeaderFrame?>(null)
            val yandex = sim.copy(subId = 2, slot = 0, identity = Identity(2, 0, 200, true),
                operator = identifyOperator("Яндекс Сим", "250", "ru"))
            val refreshingDiagnosis = androidx.compose.runtime.mutableStateOf(false)
            val expiredRetry = androidx.compose.runtime.mutableStateOf(false)
            val diagnosisAt = androidx.compose.runtime.mutableLongStateOf(System.currentTimeMillis() - 3_000)
            val settingsAt = androidx.compose.runtime.mutableLongStateOf(diagnosisAt.longValue)
            val historyAt = androidx.compose.runtime.mutableStateOf<Long?>(null)
            val yandexRegistered = androidx.compose.runtime.mutableStateOf(false)
            var selectedGuide: CarrierEntry? = null
            val activeIds = androidx.compose.runtime.mutableStateOf(listOf(checkNotNull(sim.identity)))
            val since = androidx.compose.runtime.mutableLongStateOf(1L)
            var histories = emptyMap<Identity, LineHistory>()
            var installs = 0
            var details = 0
            activity.setContent(parent = recomposer) {
                CompositionLocalProvider(LocalDensity provides Density(1f, scale)) {
                    MaterialTheme(colorScheme = if (dark) darkColorScheme() else lightColorScheme()) {
                        Surface(Modifier.fillMaxSize()) {
                            if (name == "changingSims") {
                                val lines = rememberLineHistories(activity, activeIds.value, WifiPhase.ONLINE, true, since.longValue)
                                androidx.compose.runtime.SideEffect { histories = lines }
                                HistoryPage(lines.getValue(checkNotNull(sim.identity)).journal, sim.name) {}
                            } else if (name == "startup") {
                                val id = checkNotNull(sim.identity)
                                val now = System.currentTimeMillis()
                                val saved = PastVoice(diagnosisAt.longValue, 2)
                                val startup = if (alternate.value) LineState(id.slot, true, true, true,
                                    lteVoice = true, checkedAt = saved.at + 1000L, voiceOrder = 5L, voiceElapsed = 200L)
                                    .startupVoice(id, true, null, StartupRead(10L, 100L), 300L) else null
                                val pending = ControlState(busy = true, preview = startup)
                                val voice = pending.previewFor(id) ?: LineState(id.slot, null, null, null,
                                    voiceOrder = if (changing.value) 4L else 0L)
                                Column {
                                    VoiceHeader(sim, voice.startupDisplay(saved, false, now),
                                        busy = true, watching = false, checking = false, refresh = {},
                                        showRefresh = false, displayTime = now,
                                        header = displayed, registering = changing.value)
                                    WirelessAccess(pending, controller, true, false)
                                }
                            } else if (readTest) {
                                val selected = if (alternate.value) yandex else sim
                                val id = checkNotNull(selected.identity)
                                androidx.compose.runtime.key(id) {
                                    DiagnosisPage(selected.name, id, controller, true,
                                        line = LineState(id.slot, true, true, true, wifiVoice = true,
                                            checkedAt = diagnosisAt.longValue, voiceOrder = 1L),
                                        sim = selected, navigation = navigation, read = { target, _, allowRecent ->
                                            reads += target to allowRecent
                                            val report = Diagnosis(3, true, true, Snapshot.parse("SIGNAL2 111100"),
                                                false, false, order = 2L)
                                            when (reads.size) {
                                                1 -> kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                                                    kotlinx.coroutines.delay(if (name == "readDeadline") DIAGNOSIS_TIMEOUT_MS else 20_000L)
                                                    report
                                                }
                                                2 -> report.copy(issue = DiagnosticIssue.NO_RESPONSE,
                                                    voice = null, settingsAt = 0L)
                                                else -> report
                                            }
                                        }, back = navigation::close)
                                }
                            } else if (name.startsWith("diagnosis")) {
                                val checkedAt = diagnosisAt.longValue
                                val report = Diagnosis(3, true, true, Snapshot(true, true, true, wifiVoice = true),
                                    true, false, checkedAt, settingsAt = settingsAt.longValue)
                                val result = when (name) {
                                    "diagnosisAccess" -> report.copy(allowed = null, volte = null, vowifi = null,
                                        voice = null, issue = DiagnosticIssue.ACCESS)
                                    "diagnosisMobile" -> report.copy(network = NetworkFindings(
                                        lteSupported = true, failures = listOf(
                                            if (expiredRetry.value) ImsFailure(checkedAt - 30_000, SetupRoute.LTE,
                                                SetupCause.SERVICE_OPTION_NOT_SUBSCRIBED, 5000L)
                                            else ImsFailure(checkedAt - 30_000, SetupRoute.LTE, SetupCause.ERROR_UNSPECIFIED, 7200000L),
                                            ImsFailure(checkedAt - 140_000, SetupRoute.LEGACY, SetupCause.MISSING_UNKNOWN_APN))))
                                    "diagnosisServices" -> report.copy(
                                        modes = win.tshm.signalims.control.CallingModes(2, 1),
                                        services = win.tshm.signalims.control.ImsServices(false, false, true))
                                    "diagnosis" -> if (report.settingsAt == 0L)
                                        report.copy(allowed = null, volte = null, vowifi = null,
                                            voice = Snapshot(null, null, true, lteVoice = true),
                                            issue = win.tshm.signalims.control.DiagnosticIssue.OFFLINE)
                                        else report
                                    "diagnosisFailure" -> if (yandexRegistered.value) report else report.copy(
                                        voice = Snapshot.parse("SIGNAL2 110000"),
                                        network = historyAt.value?.let {
                                            NetworkFindings(true, true, it, checkedAt - 1_200_000L, historyAt = it)
                                        } ?: NetworkFindings())
                                    else -> report.copy(volte = null, vowifi = null, voice = null)
                                }
                                DiagnosisScreen(if (name == "diagnosisFailure") "Яндекс" else sim.name,
                                    refreshingDiagnosis.value, result, {}, NrPolicy.Both, isYandex = name == "diagnosisFailure", subId = 1,
                                    sim = if (name == "diagnosisFailure") sim.copy(operator = identifyOperator("Яндекс Сим", "250", "ru")) else sim) {
                                    refreshingDiagnosis.value = true
                                }
                            } else if (name.startsWith("directory")) {
                                CarrierPickerContent(directoryDefault(sim.operator), {}) { selectedGuide = it }
                            } else if (name == "operators") {
                                Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.SpaceEvenly) {
                                    operators.values.distinct().filter { it.logo != null }.chunked(5).forEach { group ->
                                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                                            group.forEach { op ->
                                                Column(Modifier.width(112.dp), horizontalAlignment = androidx.compose.ui.Alignment.CenterHorizontally) {
                                                    OperatorMark(op, op.russian)
                                                    Spacer(Modifier.height(8.dp))
                                                    Text(op.russian, style = MaterialTheme.typography.labelMedium)
                                                }
                                            }
                                        }
                                    }
                                }
                            } else if (name.startsWith("update")) {
                                val release = win.tshm.signalims.updates.Release.parse("signal-ims-v1 36 0.11.13 500 " + "a".repeat(64))
                                Column {
                                    UpdateHeader(win.tshm.signalims.updates.UpdateState(ready = release),
                                        name != "updatePermission", { installs++ }, { details++ }, {})
                                    CarrierEditor(sim, shown.value, state, controller, {}, {}, checking = false, journal = history, reconnecting = false)
                                }
                            } else if (name == "day") {
                                val selected = if (alternate.value) yandex else sim
                                androidx.compose.runtime.key(selected.identity) {
                                    val row = if (alternate.value) line.copy(slot = 0, registered = false, wifiVoice = false)
                                        else line
                                    CarrierEditor(selected, row, state.copy(lines = mapOf(selected.subId to row)),
                                        controller, {}, {}, diagnosis = navigation)
                                }
                            } else CarrierEditor(sim, shown.value, state, controller, {}, {}, checking = changing.value, journal = history, reconnecting = reconnecting.value)
                        }
                    }
                }
            }
            val content = activity.findViewById<View>(android.R.id.content)
            val height = if (name == "operators") 648 else 840
            var time = 0L
            fun settle() = repeat(48) {
                androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
                shadowOf(Looper.getMainLooper()).idleFor(16, TimeUnit.MILLISECONDS)
                time += 16_000_000L
                clock.sendFrame(time)
                // Android's view-measure cache can reuse the previous layout after
                // a new action has entered the composition at the same window size.
                content.forceLayout()
                content.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
                content.layout(0,0,width,height)
                root(content)?.measureAndLayoutForTest()
            }
            settle()
            fun nodes() = checkNotNull(root(content)).semanticsOwner.unmergedRootSemanticsNode.descendants()
            fun tag(key: String) = nodes().singleOrNull { it.config.getOrNull(SemanticsProperties.TestTag) == key }
            fun click(node: SemanticsNode) {
                assertTrue(node.config[SemanticsActions.OnClick].action!!.invoke())
                settle()
            }
            if (name == "changingSims") {
                val id = checkNotNull(sim.identity)
                val peer = checkNotNull(yandex.identity)
                val original = histories.getValue(id)
                val beforeClear = original.journal.entries
                val session = checkNotNull(original.session)
                session.sample(id, 1, 100, 100, 2, false)
                session.network(WifiPhase.OFFLINE, 200)
                click(checkNotNull(tag("clearHistory")))
                activeIds.value = listOf(peer, id)
                settle()
                val removed = histories.getValue(peer)
                assertEquals(original, histories.getValue(id))
                assertTrue(removed.journal.entries.isEmpty())
                activeIds.value = listOf(id)
                settle()
                assertEquals(original, histories.getValue(id))
                session.sample(id, 2, 550, 550, 1, false)
                val arrived = Transition(Route.VoWiFi, Route.VoLTE, 550, 350)
                assertEquals(listOf(arrived), original.journal.entries)
                click(checkNotNull(tag("undoHistory")))
                assertEquals(beforeClear.prepend(arrived), VoiceJournal(activity, id).entries)
                activeIds.value = listOf(peer, id)
                since.longValue = 600L
                settle()
                assertNotSame(removed.session, histories.getValue(peer).session)
                assertNotSame(original.session, histories.getValue(id).session)
                assertSame(original.journal, histories.getValue(id).journal)
                return
            }
            if (name == "startup") {
                fun texts() = nodes().flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }.map { it.text }
                assertNotNull(tag("checkTime"))
                assertTrue(activity.getString(R.string.voice_last_confirmation) in texts())
                assertFalse(activity.getString(R.string.voice_working_now) in texts())
                assertTrue(activity.getString(R.string.voice_voice_over_wi_fi) in texts())
                assertNull(displayed.value)
                changing.value = true
                settle()
                assertTrue(activity.getString(R.string.voice_awaiting_registration) in texts())
                assertFalse(activity.getString(R.string.voice_working_now) in texts())
                assertFalse(activity.getString(R.string.voice_voice_over_wi_fi) in texts())
                assertNotNull(tag("checkTime"))
                changing.value = false
                alternate.value = true
                settle()
                assertEquals(sim.identity, displayed.value?.title?.id)
                assertEquals(5L, displayed.value?.order)
                assertTrue(activity.getString(R.string.voice_working_now) in texts())
                assertFalse(activity.getString(R.string.voice_last_confirmation) in texts())
                assertTrue(activity.getString(R.string.voice_voice_over_4g) in texts())
                assertFalse(activity.getString(R.string.voice_voice_over_wi_fi) in texts())
                assertTrue(activity.getString(R.string.checking_sim_settings) in texts())
                assertNotNull(tag("checkTime"))
                assertNull(tag("apply"))
                assertTrue(nodes().none { it.config.contains(SemanticsProperties.ToggleableState) })
            }
            if (name == "readPause") {
                val id = checkNotNull(sim.identity)
                assertNotNull(tag("checkingDiagnosis"))
                owner.pause()
                shadowOf(Looper.getMainLooper()).idleFor(13_000L, TimeUnit.MILLISECONDS)
                owner.resume()
                settle()
                assertNull(tag("checkingDiagnosis"))
                assertNull(navigation.failure(id))
                assertNull(tag("readFailure"))
                shadowOf(Looper.getMainLooper()).idleFor(8_000L, TimeUnit.MILLISECONDS)
                settle()
                assertEquals(listOf(id to true), reads)
                assertNull(tag("diagnosisVoice"))
                assertNull(tag("readFailure"))
                click(checkNotNull(tag("repeatCheck")))
                assertEquals(listOf(id to true, id to false), reads)
            }
            if (name == "readTimeout" || name == "readDeadline") {
                val id = checkNotNull(sim.identity)
                fun label(key: String) = checkNotNull(tag(key)).config[SemanticsProperties.Text].single().text
                assertNotNull(tag("checkingDiagnosis"))
                shadowOf(Looper.getMainLooper()).idleFor(12_100L, TimeUnit.MILLISECONDS)
                settle()
                assertEquals(activity.getString(R.string.diagnosis_timeout), label("readFailure"))
                assertEquals(diagnosisAt.longValue, navigation.failure(id)?.lastAt)
                val stamp = label("checkTime")
                assertTrue(stamp.startsWith(activity.getString(R.string.diagnosis_last_confirmed)))
                assertNull(tag("diagnosisVoice"))
                alternate.value = true
                settle()
                shadowOf(Looper.getMainLooper()).idleFor(9_000L, TimeUnit.MILLISECONDS)
                settle()
                assertNull(tag("readFailure"))
                assertNull(tag("checkTime"))
                assertNull(tag("diagnosisResult"))
                alternate.value = false
                settle()
                assertEquals(listOf(id to true), reads)
                assertEquals(stamp, label("checkTime"))
                click(checkNotNull(tag("retryRead")))
                assertEquals(activity.getString(R.string.diagnosis_no_response), label("readFailure"))
                assertEquals(stamp, label("checkTime"))
                for (key in listOf("copySupport", "networkCodes", "apply", "chooseCallRoute", "diagnosisVoice"))
                    assertNull(tag(key))
                click(checkNotNull(tag("retryRead")))
                assertEquals(listOf(id to true, id to false, id to false), reads)
                assertNull(tag("readFailure"))
                assertEquals(activity.getString(R.string.voice_voice_over_4g), label("diagnosisVoice"))
            }
            if (name.startsWith("update")) {
                val button = checkNotNull(tag("updateReady"))
                assertTrue(button.boundsInRoot.right <= width && button.boundsInRoot.left >= 0)
                val permitted = name != "updatePermission"
                val words = nodes().flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }.map { it.text }
                assertEquals(permitted, "Обновить до 0.11.13" in words)
                assertFalse("Проверить сейчас" in words)
                assertEquals(0, installs)
                click(button)
                assertEquals(if (permitted) 1 else 0, installs)
                assertEquals(if (permitted) 0 else 1, details)
            }
            if (name == "handover") {
                fun firstRow() = nodes().first { it.config.contains(SemanticsProperties.ToggleableState) }.boundsInRoot.top
                val top = firstRow()
                shown.value = line.offline(OfflineReading(checkNotNull(sim.identity),
                    Snapshot.parse("SIGNAL2 111100"), 1736158544000L))
                settle()
                assertNotNull(tag("readOnly"))
                assertEquals(top, firstRow(), 0.1f)
                reconnecting.value = true
                settle()
                assertNotNull(tag("refreshing"))
                assertEquals(top, firstRow(), 0.1f)
                reconnecting.value = false
                shown.value = line.offline(null)
                settle()
                assertNotNull(tag("readOnly"))
                assertEquals(top, firstRow(), 0.1f)
                changing.value = true
                shown.value = line
                settle()
                assertEquals(top, firstRow(), 0.1f)
                changing.value = false
                settle()
                assertNull(tag("readOnly"))
                assertEquals(top, firstRow(), 0.1f)
            }
            if (name == "rejected") {
                val words = nodes().flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }.map { it.text }
                assertTrue(activity.getString(R.string.voice_ims_not_registered) in words)
                assertFalse(activity.getString(R.string.voice_awaiting_registration) in words)
                assertFalse(activity.getString(R.string.voice_working_now) in words)
                assertFalse("Подробнее" in words)
                assertNull(tag("actions"))
                assertNotNull(tag("quickDiagnosis"))
                assertNotNull(tag("checkTime"))
                assertEquals(1, words.count { it == "Самодиагностика" })
                assertFalse("Перезапустить IMS" in words)
                assertTrue(words.any { "Нет свежих данных" in it })
            }
            if (active || external) assertNull(tag("actions"))
            if (active) {
                assertNotNull(tag("networkLabel"))
                assertNotNull(tag("ltePlus"))
                assertNotNull(tag("wifiLabel"))
                val labels = nodes().flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }.map { it.text }
                assertTrue("Нужна вторая активная SIM" in labels)
                val marks = nodes().mapNotNull { it.config.getOrNull(SemanticsProperties.TestTag) }
                    .filter { it.startsWith("voice-") }
                if (line.blocked != NO_WIFI) assertNull(tag("readOnly"))
                if (paused || checking) {
                    val title = if (checking) "Переключаем сеть…" else "Голос не подтверждён"
                    assertTrue(title in labels)
                    assertTrue(labels.any { it.contains("Последняя проверка") })
                    assertFalse(labels.any { it.contains("Доступно сейчас") || it.contains("Голос по Wi-Fi") })
                    assertTrue(marks.isEmpty())
                    val switches = nodes().filter { it.config.contains(SemanticsProperties.ToggleableState) }
                    assertTrue(switches.isNotEmpty())
                    assertTrue(switches.all { it.config.contains(SemanticsProperties.Disabled) })
                } else if (name == "cell" || name == "registered") {
                    assertTrue("Только просмотр" in labels)
                    assertNotNull(tag("readOnly"))
                    assertTrue(nodes().any {
                        "Для изменений нужен Wi-Fi" in it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
                    })
                    assertTrue(nodes().filter { it.config.contains(SemanticsProperties.ToggleableState) }
                        .all { it.config.contains(SemanticsProperties.Disabled) })
                    if (name == "cell") {
                        assertEquals(listOf("voice-VoLTE"), marks)
                        assertTrue("Голос по 4G" in labels)
                    } else {
                        assertTrue(marks.isEmpty())
                        assertTrue("IMS зарегистрирован" in labels)
                        assertTrue(labels.any { it.startsWith("Голос не подтверждён") })
                    }
                } else if (name == "lte") {
                    assertEquals(listOf("voice-VoLTE"), marks)
                    assertTrue("4G · Доступно сейчас" in labels)
                } else if (name == "nr") {
                    assertEquals(listOf("voice-VoNR"), marks)
                    assertTrue("5G SA · Доступно сейчас" in labels)
                } else {
                    assertEquals(listOf("voice-VoWiFi"), marks)
                    assertTrue("Wi-Fi · Доступно сейчас" in labels)
                    assertTrue("Звонки по 5G SA" in labels)
                    assertTrue("Звонки по 4G" in labels)
                    assertFalse(labels.any { "Сейчас неактивно" in it })
                }
            }
            if (name == "networkReadOnly") {
                val list = checkNotNull(tag("options"))
                assertTrue(list.config[SemanticsActions.ScrollBy].action!!.invoke(0f, 850f))
                settle()
                assertNull(tag("nrModes"))
                val words = nodes().flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }.map { it.text }
                assertEquals(1, words.count { it == "5G NSA + SA" })
                assertTrue("Другие значения" in words)
                assertTrue("Как в signal-ims" in words)
                assertFalse("Только 5G NSA" in words || "Только 5G SA" in words)
                assertTrue(nodes().none { it.config.contains(SemanticsProperties.ToggleableState) })
            }
            if (name == "network") {
                val list = checkNotNull(tag("options"))
                assertTrue(list.config[SemanticsActions.ScrollBy].action!!.invoke(0f, 630f))
                settle()
                val choices = listOf("carrier", "NR_BOTH", "NR_NSA", "NR_SA")
                fun selected() = choices.filter { checkNotNull(tag("mode-$it")).config[SemanticsProperties.Selected] }
                assertEquals(listOf("carrier"), selected())
                assertNotNull(tag("ltePlus"))
                assertNotNull(tag("wifiLabel"))
                assertNotNull(tag("presets"))
                assertNotNull(tag("nrEffective"))
                assertNotNull(tag("nrAdvice"))
                for (mode in nrModes) assertNotNull(tag("info-" + mode.title))
                assertNotNull(tag("help-" + Option.NR_SIGNAL.title))
                val optional = listOf(Option.NR_PLUS, Option.NR_SIGNAL, Option.VT)
                fun toggle(option: Option) = nodes().single { node ->
                    node.config.contains(SemanticsProperties.ToggleableState) &&
                        option.title in node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
                }
                for (option in optional) {
                    assertEquals(androidx.compose.ui.state.ToggleableState.Off,
                        toggle(option).config[SemanticsProperties.ToggleableState])
                }
                for (choice in choices.drop(1)) {
                    click(checkNotNull(tag("mode-$choice")))
                    assertEquals(listOf(choice), selected())
                    assertEquals(choice == "NR_NSA", tag("nsaVoiceWarning") != null)
                    assertNotNull(tag("apply"))
                }
                click(checkNotNull(tag("mode-carrier")))
                assertNull(tag("actions"))
                for (option in optional) click(toggle(option))
                assertEquals(listOf("carrier"), selected())
                assertTrue(optional.all { toggle(it).config[SemanticsProperties.ToggleableState] ==
                    androidx.compose.ui.state.ToggleableState.On })
                click(checkNotNull(tag("discard")))
                assertNull(tag("actions"))
                assertTrue(optional.all { toggle(it).config[SemanticsProperties.ToggleableState] ==
                    androidx.compose.ui.state.ToggleableState.Off })
                assertTrue(checkNotNull(tag("nrModes")).boundsInRoot.height >= 200f)
                click(checkNotNull(tag("info-" + Option.NR_SA.title)))
                assertEquals(listOf("carrier"), selected())
                assertNull(tag("actions"))
            }
            if (name == "restore") {
                assertTrue(checkNotNull(tag("options")).config[SemanticsActions.ScrollBy].action!!.invoke(0f,2300f))
                settle()
                val labels = nodes().flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }
                assertTrue(labels.any { it.text.startsWith("Последнее автоприменение") })
            }
            if (name == "edited") {
                val option = nodes().first { it.config.contains(SemanticsProperties.ToggleableState) }
                assertFalse(option.config.contains(SemanticsProperties.Disabled))
                click(option)
                val tags = nodes().mapNotNull { it.config.getOrNull(SemanticsProperties.TestTag) }
                val switches = nodes().mapNotNull { it.config.getOrNull(SemanticsProperties.ToggleableState) }
                assertNotNull("After toggle, tags=$tags, switches=$switches, recompositions=${recomposer.changeCount} state=${recomposer.currentState.value}", tag("discard"))
                val before = checkNotNull(tag("apply")).boundsInRoot
                assertTrue("Action not laid out after selection: $before", before.height >= 48)
                val list = checkNotNull(tag("options"))
                assertTrue(list.config[SemanticsActions.ScrollBy].action!!.invoke(0f, 2300f))
                settle()
                assertTrue("Scroll did not move", checkNotNull(tag("options")).config[SemanticsProperties.VerticalScrollAxisRange].value() > 0f)
                assertEquals(before, checkNotNull(tag("apply")).boundsInRoot)
                // Scroll semantics can report the full unbounded content. Check the actual
                // last row and the footer in the same coordinate system instead.
                val last = checkNotNull(tag("tools")).boundsInRoot
                assertTrue("Last row=$last, action=$before", last.height >= 48 && last.bottom <= before.top)
            }
            if (!external && (!active || name == "edited") && name != "operators" && name != "rejected" && !name.startsWith("diagnosis") && !name.startsWith("history")) {
                val button = checkNotNull(tag("apply")).boundsInRoot
                assertTrue("Button bounds $button", button.top > height / 2f && button.bottom <= height && button.height >= 48)
            }
            if (name.startsWith("history")) {
                click(checkNotNull(tag("openHistory")))
                assertNotNull(tag("detailBack"))
                assertNull(tag("apply"))
                val labels = nodes().flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }
                assertTrue(labels.any { it.text == "Среднее время" })
                assertTrue(labels.any { it.text.startsWith("Мин.") && it.text.contains("Макс.") })
                assertTrue(labels.any { it.text.startsWith("Всего ") })
                assertTrue(labels.any { it.text.startsWith("Wi-Fi ") })
                assertTrue(labels.any { it.text.startsWith("IMS ") })
                assertTrue(labels.any { it.text.contains(Regex("[0-9]{1,2}:[0-9]{2}:[0-9]{2}")) })
            }
            if (name == "tools" || name == "edited") {
                val list = checkNotNull(tag("options"))
                list.config[SemanticsActions.ScrollBy].action!!.invoke(0f, 2300f)
                settle()
                val position = checkNotNull(tag("options")).config[SemanticsProperties.VerticalScrollAxisRange].value()
                click(checkNotNull(tag("tools")))
                click(checkNotNull(tag("toolsHistory")))
                click(checkNotNull(tag("detailBack")))
                assertNotNull(tag("toolsHistory"))
                assertNotNull(tag("diagnose"))
                if (name == "edited") {
                    click(checkNotNull(tag("detailBack")))
                    assertNotNull(tag("discard"))
                    val restored = checkNotNull(tag("options")).config[SemanticsProperties.VerticalScrollAxisRange]
                    assertEquals("Restored range ends at ${restored.maxValue()}", position, restored.value(), .5f)
                }
            }
            if (name == "presets") {
                click(checkNotNull(tag("presets")))
                assertNotNull(tag("presetName"))
                assertNull(tag("apply"))
                assertTrue(checkNotNull(tag("savePreset")).config.contains(SemanticsProperties.Disabled))
            }
            if (name == "displaySettings" || name == "diagnosisServices") {
                val list = checkNotNull(tag(if (name == "displaySettings") "options" else "detailBody"))
                list.config[SemanticsActions.ScrollBy].action!!.invoke(0f, 3500f)
                settle()
            }
            val frame = Bitmap.createBitmap(width,height,Bitmap.Config.ARGB_8888)
            content.draw(Canvas(frame))
            val output = ByteArrayOutputStream()
            assertTrue(frame.compress(Bitmap.CompressFormat.PNG,100,output))
            if (name.startsWith("directory")) {
                val selected = checkNotNull(tag("brand-RU-MegaFon"))
                assertTrue(selected.config[SemanticsProperties.Selected])
                assertTrue(selected.boundsInRoot.height >= 48f)
                fun search(query: String) {
                    val field = checkNotNull(tag("carrierSearch"))
                    assertTrue(field.config[SemanticsActions.SetText].action!!.invoke(
                        androidx.compose.ui.text.AnnotatedString(query)))
                    settle()
                }
                search("Яндекс")
                assertNull(tag("brand-RU-MegaFon"))
                click(checkNotNull(tag("brand-RU-Yandex")))
                assertEquals("Yandex", selectedGuide?.brand)
                assertEquals("MegaFon", sim.operator?.international)
                search("Tele2")
                assertNotNull(tag("brand-KZ-Tele2"))
                assertNotNull(tag("brand-LV-Tele2"))
                search("no-such-provider")
                assertTrue(nodes().any { node -> node.config.getOrNull(SemanticsProperties.Text)
                    .orEmpty().any { it.text == "Операторы не найдены" } })
            }
            if (name.startsWith("history") || name == "diagnosisMobile") {
                fun codeShown() = nodes().any { node ->
                    node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == "ERROR_UNSPECIFIED" }
                }
                val event = checkNotNull(root(content)).semanticsOwner.rootSemanticsNode.descendants().single {
                    it.config.getOrNull(SemanticsProperties.TestTag) == "failureEvent"
                }
                val details = event.config[SemanticsProperties.Text].map { it.text }
                assertTrue(activity.getString(R.string.setup_unknown) in details)
                assertTrue(details.any { it.contains("Ориентировочный повтор") })
                assertFalse(codeShown())
                click(checkNotNull(tag("failureCodes")))
                assertTrue(codeShown())
                click(checkNotNull(tag("failureCodes")))
                assertFalse(codeShown())
            }
            if (name.startsWith("history")) {
                val detail = checkNotNull(tag("detailBody"))
                detail.config[SemanticsActions.ScrollBy].action!!.invoke(0f, 3500f)
                settle()
                val id = checkNotNull(sim.identity)
                assertEquals(history.entries, VoiceJournal(activity, id).entries)
                assertTrue(VoiceJournal(activity, id.copy(subId = 3)).entries.isEmpty())
                val beforeClear = history.entries
                val beforeFailure = history.failures
                assertEquals(1, beforeFailure.size)
                assertEquals(beforeFailure, VoiceJournal(activity, id).failures)
                assertTrue(VoiceJournal(activity, id.copy(subId = 3)).failures.isEmpty())
                click(checkNotNull(tag("clearHistory")))
                assertTrue(VoiceJournal(activity, id).entries.isEmpty())
                assertNull(tag("clearHistory"))
                history.importFailures(beforeFailure.map { it.copy(at = 100L) })
                assertTrue(VoiceJournal(activity, id).failures.isEmpty())
                val arrived = Transition(Route.VoLTE, Route.VoNR, 1736160000000, 100)
                history.append(arrived)
                settle()
                click(checkNotNull(tag("undoHistory")))
                assertEquals(beforeClear.prepend(arrived), VoiceJournal(activity, id).entries)
                assertEquals(beforeFailure, VoiceJournal(activity, id).failures)
                history.clear()
                shadowOf(Looper.getMainLooper()).idleFor(1, TimeUnit.MILLISECONDS)
                history.rememberStatus(System.currentTimeMillis(), Snapshot.parse("SIGNAL2 111010"))
                settle()
                val saved = checkNotNull(history.lastStatus)
                click(checkNotNull(tag("clearHistory")))
                assertNull(VoiceJournal(activity, id).lastStatus)
                click(checkNotNull(tag("undoHistory")))
                assertEquals(saved, VoiceJournal(activity, id).lastStatus)
            }
            if (name == "day" || name == "cell" || name == "rejected") {
                val quick = checkNotNull(tag("quickDiagnosis"))
                assertTrue(quick.boundsInRoot.bottom in 1f..450f)
                click(quick)
                assertNotNull(tag("repeatCheck"))
                assertNull(tag("apply"))
                if (name == "day") {
                    alternate.value = true
                    settle()
                    assertNotNull(tag("repeatCheck"))
                    assertNull(tag("checkingDiagnosis"))
                    assertNull(tag("diagnosisResult"))
                    val text = nodes().flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }
                    assertTrue(text.any { "Яндекс" in it.text })
                    assertFalse(text.any { "МегаФон" in it.text })
                    assertTrue(text.any { it.text == activity.getString(R.string.no_fresh_result) })
                }
                click(checkNotNull(tag("detailBack")))
                if (name == "day") {
                    assertNotNull(tag("homeYandexTerms"))
                    assertNull(tag("voice-VoWiFi"))
                    val text = nodes().flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }
                    assertTrue(text.any { it.text == activity.getString(R.string.voice_switch_help) })
                    assertTrue(text.any { it.text == activity.getString(R.string.yandex_voice_short) })
                    assertTrue(text.any { it.text == activity.getString(R.string.voice_ims_not_registered) })
                }
                assertNotNull(tag("help-VoLTE"))
                assertNull(tag("discard"))
            }
            if (name == "tools") {
                click(checkNotNull(tag("diagnose")))
                assertNotNull(tag("repeatCheck"))
                assertNull(tag("apply"))
                click(checkNotNull(tag("detailBack")))
                assertNotNull(tag("diagnose"))
            }
            if (name.startsWith("diagnosis")) {
                assertNotNull(tag("diagnosisResult"))
                assertNotNull(tag("repeatCheck"))
                assertEquals(name != "diagnosisAccess", tag("chooseCallRoute") != null)
                val labels = nodes().flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }
                val heading = nodes().first { node ->
                    node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == "Самодиагностика" }
                }
                assertTrue("Header must fit one line", heading.boundsInRoot.height <= 44f)
                assertEquals("ru", win.tshm.signalims.appLanguage())
                assertEquals("Страна или оператор", activity.getString(R.string.directory_search))
                val refresh = checkNotNull(tag("repeatCheck"))
                assertTrue(refresh.config[SemanticsProperties.ContentDescription].contains("Проверить заново"))
                assertTrue(refresh.boundsInRoot.height >= 48f)
                assertTrue(refresh.boundsInRoot.bottom <= checkNotNull(tag("detailBody")).boundsInRoot.top)
                assertTrue(labels.any { it.text == "5G NSA + SA" })
                assertTrue(labels.any { "только что" in it.text })
                assertTrue(labels.any { "Слот 2 · eSIM" in it.text })
                assertEquals(name in listOf("diagnosis", "diagnosisServices", "diagnosisMobile"), labels.any { it.text == "IMS зарегистрирован" })
                // IMS capabilities can be unknown even when both call switches are known.
                val unknown = labels.count { it.text == "Нет данных" }
                if (name == "diagnosisAccess") {
                    assertEquals(0, unknown)
                    assertTrue(labels.any { it.text == activity.getString(R.string.device_wireless_debugging_access_unconfirmed) })
                    assertFalse(labels.any { it.text == activity.getString(R.string.voice_unknown_status) })
                } else assertTrue(labels.any { it.text.startsWith("IMS · ") && ":" in it.text })
                if (name == "diagnosisMobile") {
                    assertNotNull(tag("lteSupport"))
                    assertTrue(labels.any { it.text.startsWith(activity.getString(R.string.mobile_evidence) + " · ") })
                    assertEquals("Голос по Wi-Fi", checkNotNull(tag("diagnosisVoice"))
                        .config[SemanticsProperties.Text].single().text)
                    assertFalse(checkNotNull(tag("diagnosisResult")).descendants().any {
                        it.config.getOrNull(SemanticsProperties.TestTag) == "lteSupport"
                    })
                    assertFalse(checkNotNull(tag("diagnosisResult")).descendants().any {
                        it.config.getOrNull(SemanticsProperties.TestTag) == "copySupport"
                    })
                    assertFalse(labels.any { it.text == "MISSING_UNKNOWN_APN" })
                    assertFalse(labels.any { it.text.startsWith("3G · ") })
                    assertTrue(labels.any { it.text.contains("Ориентировочный повтор") })
                    assertTrue(labels.any { it.text.startsWith("Осталось (ч:мин)") })
                    expiredRetry.value = true
                    settle()
                    val past = nodes().flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }
                    assertTrue(past.any { it.text == activity.getString(R.string.setup_subscription) })
                    assertTrue(past.any { it.text.startsWith("Расчётное время повтора прошло") })
                    assertFalse(past.any { it.text.startsWith("Осталось") })
                }
                if (name == "diagnosisLarge") {
                    assertTrue(unknown >= 4)
                    assertTrue(labels.any { it.text == "Статус неизвестен" })
                }
                if (name == "diagnosisServices") {
                    assertTrue(labels.any { "VoLTE / VoWiFi" in it.text && "Заявлено" in it.text })
                    assertEquals(0, unknown)
                    assertTrue(labels.any { "значок обновления" in it.text })
                    assertTrue(labels.any { it.text == "Сначала мобильная сеть" })
                    assertTrue(labels.any { it.text == "Сначала Wi-Fi" })
                }
                assertEquals(name == "diagnosisMobile", tag("copySupport") != null)
                assertEquals(name == "diagnosisFailure", tag("yandexTerms") != null)
                if (name == "diagnosisFailure") {
                    assertTrue(labels.any { it.text == "Нет регистрации IMS" })
                    assertEquals(1, labels.count { it.text == activity.getString(R.string.yandex_note) })
                    assertFalse(labels.any { "Исключено условиями" in it.text })
                    assertTrue(labels.any { "VoNR" in it.text && "Нет подтверждения" in it.text })
                    assertTrue(labels.any { "SMS через IMS / Видеозвонки (VT) · Нет данных" == it.text })
                    assertFalse(labels.any { it.text == activity.getString(R.string.no_voice_reason) })
                    assertFalse(labels.any { it.text == "SMS через IMS" })
                    assertFalse(labels.any { it.text == "Голос не подтверждён" })
                    assertNull(tag("networkCodes"))
                    // The history arrives in a second composition, without changing either initial stamp.
                    shadowOf(Looper.getMainLooper()).idleFor(1500, TimeUnit.MILLISECONDS)
                    historyAt.value = System.currentTimeMillis()
                    settle()
                    fun hasText(id: Int) = nodes().any { node ->
                        node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == activity.getString(id) }
                    }
                    assertFalse(hasText(R.string.no_voice_lte))
                    assertFalse(hasText(R.string.no_voice_wifi))
                    fun visibleCodes() = nodes().flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }
                        .map { it.text }.filter { "IWLAN_USER_UNKNOWN" in it || "VOPS_NOT_SUPPORTED" in it }
                    assertTrue(visibleCodes().isEmpty())
                    click(checkNotNull(tag("networkCodes")))
                    assertTrue(hasText(R.string.no_voice_lte))
                    assertTrue(visibleCodes().any { "IWLAN_USER_UNKNOWN" in it && "Нет свежих данных" in it })
                    assertTrue(visibleCodes().any { "VOPS_NOT_SUPPORTED" in it && "Нет свежих данных" !in it })
                    historyAt.value = requireNotNull(historyAt.value) - 100L
                    settle()
                    assertTrue(visibleCodes().any { "VOPS_NOT_SUPPORTED" in it })
                    click(checkNotNull(tag("networkCodes")))
                    assertTrue(visibleCodes().isEmpty())
                    yandexRegistered.value = true
                    settle()
                    assertTrue(hasText(R.string.voice_ims_registered))
                    assertFalse(hasText(R.string.yandex_note))
                    yandexRegistered.value = false
                } else assertNull(tag("networkCodes"))
                if (name == "diagnosis" || name == "diagnosisFailure") {
                    fun words() = nodes().flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }
                        .map { it.text }
                    settingsAt.longValue = System.currentTimeMillis() - 130_000L
                    diagnosisAt.longValue = settingsAt.longValue
                    settle()
                    assertTrue("Последняя проверка" in words())
                    assertNull(tag("copySupport"))
                    if (name == "diagnosisFailure") {
                        assertNotNull(tag("networkCodes"))
                        assertTrue("Во время этой проверки VoLTE был недоступен." in words())
                        assertFalse("VoLTE недоступен в текущей сети." in words())
                    }
                    settingsAt.longValue = System.currentTimeMillis() - 610_000L
                    diagnosisAt.longValue = settingsAt.longValue
                    settle()
                    assertTrue("Нет свежих данных" in words())
                    assertFalse("IMS зарегистрирован" in words())
                    assertNull(tag("chooseCallRoute"))
                    diagnosisAt.longValue = System.currentTimeMillis() - 3_000L
                    settle()
                    assertNull(tag("chooseCallRoute"))
                    assertNull(tag("copySupport"))
                    assertEquals(name == "diagnosis", "IMS зарегистрирован" in words())
                    if (name == "diagnosis") {
                        settingsAt.longValue = 0L
                        settle()
                        assertTrue("Голос по 4G" in words())
                        assertTrue(activity.getString(R.string.diagnose_partial) in words())
                        assertNull(tag("chooseCallRoute"))
                    }
                    settingsAt.longValue = diagnosisAt.longValue
                    settle()
                    assertFalse(activity.getString(R.string.diagnose_partial) in words())
                    assertNotNull(tag("chooseCallRoute"))
                }
                val stamp = checkNotNull(tag("checkTime")).config[SemanticsProperties.Text]
                click(checkNotNull(tag("repeatCheck")))
                assertNotNull(tag("diagnosisResult"))
                assertEquals(stamp, checkNotNull(tag("checkTime")).config[SemanticsProperties.Text])
                assertNotNull(tag("checkingDiagnosis"))
                val refreshing = nodes().flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }
                assertTrue(refreshing.any { it.text == activity.getString(R.string.voice_checking_registration) })
                assertTrue(refreshing.any { it.text == activity.getString(R.string.update_last_check).trimEnd() })
                assertTrue(checkNotNull(tag("repeatCheck")).config.contains(SemanticsProperties.Disabled))
                assertNull(tag("apply"))
            }
            if (name == "arabic") {
                assertEquals("ar", win.tshm.signalims.appLanguage())
                assertEquals("ملف تعريف SIM", groups.first().first)
                assertEquals("رمز VoWiFi", Option.WIFI_ICON.title)
            } else if (name == "english") {
                assertEquals("SIM profile", groups.first().first)
            } else assertEquals("МегаФон", sim.name)
            println((if (name in listOf("arabic", "english", "operators", "day", "paused", "checking", "offline", "lte", "nr", "cell", "registered", "restore")) "SIGNAL_INTL_" else if (active) "SIGNAL_VIEW_" else "SIGNAL_SCREEN_") + name + "=" + Base64.getEncoder().encodeToString(output.toByteArray()))
            val samples = (0 until height step 4).flatMap { y ->
                (0 until width step 4).map { x -> frame.getPixel(x,y) }
            }
            assertTrue("Empty Compose frame",samples.distinct().size > 50)
            if (name == "edited") {
                click(checkNotNull(tag("discard")))
                assertNull(tag("actions"))
                assertTrue(nodes().first { it.config.contains(SemanticsProperties.ToggleableState) }
                    .config[SemanticsProperties.ToggleableState] == androidx.compose.ui.state.ToggleableState.On)
            }
            assertFalse(controller.state.value.connected)
            assertFalse(controller.state.value.searching)
        } finally {
            owner.pause().stop().destroy()
            recomposer.cancel()
            frames.cancel()
        }
    }
}
