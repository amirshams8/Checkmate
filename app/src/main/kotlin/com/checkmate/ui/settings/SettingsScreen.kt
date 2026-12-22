package com.checkmate.ui.settings

import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.runtime.LaunchedEffect
import com.checkmate.admin.CheckmateDeviceAdminReceiver
import com.checkmate.core.AttentionCycleManager
import com.checkmate.core.CheckmatePrefs
import com.checkmate.core.llm.LlmGateway
import com.checkmate.service.FloatingAttentionService
import com.checkmate.service.GapTaskManager
import com.checkmate.service.GuardianNotifier
import com.checkmate.service.OutcomeLedgerSyncManager
import com.checkmate.service.ProfileSyncManager
import com.checkmate.service.QbankDailyTaskManager
import com.checkmate.service.VoiceCallEnforcer
import com.checkmate.service.VoicePersona
import com.checkmate.testmate.TestmateApi
import com.checkmate.ui.theme.*
import com.checkmate.workmode.HolidaySchedule
import com.checkmate.workmode.UninstallGuard
import com.checkmate.workmode.WorkModeManager
import com.checkmate.workmode.WorkModeSchedule
import java.util.Calendar
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

// ── Guardian lock gate for Work Mode settings ─────────────────────────────────
//
// Wraps any Work Mode-related settings (Blocked Apps, Blocked Websites, the
// Focus Cycle toggles) that must not be editable by the student while
// blocking is enforced — either because a focus session is running or
// because the hardcoded 18:00-07:00 window (WorkModeSchedule) is live.
// Shows a PIN-unlock prompt instead of [content] until a correct guardian
// PIN is entered, reusing UninstallGuard's existing PIN/hash/lockout flow
// so there's still exactly one PIN, and the student never sees it either
// way.
@Composable
fun WorkModeLockGate(content: @Composable () -> Unit) {
    val context = LocalContext.current

    // Poll every second - settingsLocked() depends on wall-clock time (the
    // schedule) and on UninstallGuard's unlock-window expiry, neither of
    // which trigger recomposition on their own.
    var tick by remember { mutableStateOf(0L) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(1000)
            tick = System.currentTimeMillis()
        }
    }
    val locked = remember(tick) { WorkModeManager.settingsLocked() }

    // NOTE: previously this was `if (!locked) { content(); return }` — a bare early
    // `return` placed before any UI in a @Composable body. Google's own compose-runtime
    // tracker (b/203576696) flags exactly this shape — an early return that leaves one
    // branch of the function emitting nothing and the other branch emitting a full UI
    // subtree — as a trigger for composer group-stack corruption ("Index -1 out of
    // bounds" / IndexOutOfBoundsException in Stack.pop / ComposerImpl.exitGroup) once a
    // recomposition flips `locked` across that branch. Restructured as a plain if/else so
    // both branches are ordinary sibling groups instead of an early function exit.
    if (!locked) {
        content()
    } else {
        var pin by remember { mutableStateOf("") }
        var status by remember { mutableStateOf<String?>(null) }
        var statusColor by remember { mutableStateOf(AccentRed) }

        Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.Lock, null, tint = AccentAmber, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Locked by guardian", fontSize = 13.sp, color = White90, fontWeight = FontWeight.Medium)
            }
            Text(
                "Blocked Apps, Blocked Websites, Focus Cycle, and the Guardian Telegram Chat ID " +
                    "are locked once a guardian PIN is set — not just during a focus session or the " +
                    "daily ${WorkModeSchedule.LABEL} window. Enter the PIN to make changes.",
                fontSize = 11.sp, color = White60,
                modifier = Modifier.padding(top = 4.dp, bottom = 10.dp)
            )
            OutlinedTextField(
                value         = pin,
                onValueChange = { if (it.length <= 6) { pin = it; status = null } },
                label         = { Text("Guardian PIN", color = White30) },
                singleLine    = true,
                modifier      = Modifier.fillMaxWidth(),
                visualTransformation = PasswordVisualTransformation(),
                leadingIcon   = { Icon(Icons.Default.LockOpen, null, tint = White60) },
                trailingIcon  = {
                    IconButton(onClick = {
                        when (val result = UninstallGuard.unlockWithPin(pin)) {
                            is UninstallGuard.UnlockResult.Success -> {
                                status = "Unlocked for 2 minutes"
                                statusColor = AccentGreen
                                pin = ""
                                tick = System.currentTimeMillis()
                            }
                            is UninstallGuard.UnlockResult.WrongPin -> {
                                status = "Incorrect PIN"
                                statusColor = AccentRed
                            }
                            is UninstallGuard.UnlockResult.NoPinConfigured -> {
                                status = "No PIN generated yet - see Security settings"
                                statusColor = AccentAmber
                            }
                            is UninstallGuard.UnlockResult.LockedOut -> {
                                status = "Too many wrong attempts - locked for ${result.secondsLeft / 60}m"
                                statusColor = AccentRed
                                if (result.justTriggered) GuardianNotifier.notifyPinBruteForce(context)
                            }
                        }
                    }) {
                        Icon(Icons.Default.LockOpen, null, tint = AccentGreen)
                    }
                },
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor   = AccentGreen,
                    unfocusedBorderColor = White30,
                    cursorColor          = AccentGreen,
                    focusedTextColor     = White90,
                    unfocusedTextColor   = White90
                )
            )
            status?.let {
                Text(it, fontSize = 11.sp, color = statusColor, modifier = Modifier.padding(top = 6.dp))
            }
        }
    }
}

// ── Holidays: the one guardian-approved exception to the hardcoded lock window ────────────
//
// Lives behind WorkModeLockGate (same guardian-PIN gate as Blocked Apps/Websites/Focus Cycle)
// — see HolidaySchedule's doc for why marking a holiday can't be a self-service action.
@Composable
private fun HolidaySettings() {
    var holidays by remember { mutableStateOf(HolidaySchedule.getSortedHolidays()) }
    var dateInput by remember { mutableStateOf("") }
    var status by remember { mutableStateOf<String?>(null) }

    Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
        Text("Holidays", fontSize = 12.sp, color = White60, modifier = Modifier.padding(bottom = 4.dp))
        Text(
            "On a marked holiday, the ${WorkModeSchedule.LABEL} window is replaced by a " +
                "single reduced lock from 1:00 AM \u2013 4:30 PM for that day only \u2014 not " +
                "removed entirely. Every other day is unaffected.",
            fontSize = 11.sp, color = White30, modifier = Modifier.padding(bottom = 8.dp)
        )

        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value         = dateInput,
                onValueChange = { if (it.length <= 10) dateInput = it; status = null },
                modifier      = Modifier.weight(1f),
                singleLine    = true,
                placeholder   = { Text("DD/MM/YYYY", color = White30, fontSize = 13.sp) },
                leadingIcon   = { Icon(Icons.Default.Event, null, tint = White60) },
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor   = AccentGreen,
                    unfocusedBorderColor = White30,
                    cursorColor          = AccentGreen,
                    focusedTextColor     = White90,
                    unfocusedTextColor   = White90
                )
            )
            Spacer(Modifier.width(8.dp))
            IconButton(onClick = {
                val parts = dateInput.split("/")
                val cal = Calendar.getInstance()
                val parsed = parts.size == 3 &&
                    parts[0].toIntOrNull() != null && parts[1].toIntOrNull() != null && parts[2].toIntOrNull() != null
                if (parsed) {
                    cal.set(Calendar.DAY_OF_MONTH, 1) // avoid overflow when swapping month/day below
                    cal.set(parts[2].toInt(), parts[1].toInt() - 1, parts[0].toInt())
                    HolidaySchedule.addHoliday(cal)
                    holidays = HolidaySchedule.getSortedHolidays()
                    dateInput = ""
                    status = "Holiday added"
                } else {
                    status = "Enter a valid DD/MM/YYYY date"
                }
            }) {
                Icon(Icons.Default.Add, null, tint = AccentGreen)
            }
        }
        status?.let { Text(it, fontSize = 11.sp, color = White60, modifier = Modifier.padding(top = 6.dp)) }

        if (holidays.isEmpty()) {
            Text("No holidays marked.", fontSize = 11.sp, color = White30, modifier = Modifier.padding(top = 10.dp))
        } else {
            Spacer(Modifier.height(10.dp))
            holidays.forEach { (key, label) ->
                Row(
                    modifier          = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(label, fontSize = 13.sp, color = White90)
                    IconButton(onClick = {
                        HolidaySchedule.removeHoliday(key)
                        holidays = HolidaySchedule.getSortedHolidays()
                    }) {
                        Icon(Icons.Default.Close, null, tint = AccentRed, modifier = Modifier.size(18.dp))
                    }
                }
            }
        }
    }
}

@Composable
fun SettingsScreen() {
    val context = LocalContext.current
    var showAppSelector     by remember { mutableStateOf(false) }
    var showWebsiteBlocker  by remember { mutableStateOf(false) }

    // NOTE: previously two `if (...) { Screen(...); return }` guards in a row — each a
    // bare early return out of a @Composable body before the main content below. Same
    // composer group-stack risk as WorkModeLockGate above (see its comment / b/203576696):
    // an early return skips a whole sibling subtree's worth of groups on some
    // recompositions but not others. Converted to a single exhaustive `when` so exactly
    // one branch — never an early exit — is ever taken per composition.
    when {
        showAppSelector    -> AppSelectorScreen(onBack = { showAppSelector = false })
        showWebsiteBlocker -> WebsiteBlockerScreen(onBack = { showWebsiteBlocker = false })
        else -> Column(
            modifier        = Modifier.fillMaxSize().background(BgDark)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
        Spacer(Modifier.height(20.dp))
        Column(modifier = Modifier.padding(horizontal = 16.dp)) {
            Text("Settings", fontSize = 28.sp, fontWeight = FontWeight.Bold, color = White90)
        }
        Spacer(Modifier.height(8.dp))

        // ── LLM API Keys ──
        SettingSection("AI PROVIDERS") {
            LlmProviderSettings(context)
        }

        // ── Voice / TTS ──
        SettingSection("VOICE") {
            VoiceSettings(context)
        }

        // ── Work Mode ──
        SettingSection("WORK MODE") {
            Text(
                "Hardcoded daily block window: ${WorkModeSchedule.LABEL}. " +
                    "This window isn't editable from the app — see your guardian to change it. " +
                    "The one exception is a guardian-approved holiday, below.",
                fontSize = 11.sp, color = White60,
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)
            )
            HorizontalDivider(color = White10)
            // Holidays (the only way the hardcoded schedule ever changes for a specific day),
            // Blocked Apps, Blocked Websites, and the Focus Cycle toggles below are all
            // read-only for the student while Work Mode is enforcing (an active session OR
            // the hardcoded window) — closes the loophole where blocked apps get removed from
            // the list, or a holiday gets self-approved, mid-session. Only a guardian PIN
            // unlock (same PIN used for uninstall protection) lifts the lock. One shared gate
            // for all of it, so unlocking once covers the whole section instead of prompting
            // for the PIN twice.
            WorkModeLockGate {
                HolidaySettings()
                HorizontalDivider(color = White10)
                FocusCycleSettings(context)
                HorizontalDivider(color = White10)
                SettingTile(
                    title    = "Blocked Apps",
                    subtitle = "Block distraction apps incl. Google & system apps",
                    icon     = Icons.Default.Block
                ) { showAppSelector = true }
                HorizontalDivider(color = White10)
                SettingTile(
                    title    = "Blocked Websites",
                    subtitle = "Block distracting domains in any browser",
                    icon     = Icons.Default.Language
                ) { showWebsiteBlocker = true }
            }
            HorizontalDivider(color = White10)
            SettingTile(
                title    = "Accessibility Service",
                subtitle = "Required for app/site blocking and WhatsApp automation",
                icon     = Icons.Default.Accessibility
            ) {
                context.startActivity(
                    Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }
        }

        // ── Task Sync (two-device) ──
        SettingSection("TASK SYNC") {
            TaskSyncSettings()
        }

        // ── Test Platform (Testmate) ──
        SettingSection("TEST PLATFORM") {
            TestmateSettings()
        }

        // ── Security / Uninstall Protection ──
        SettingSection("SECURITY") {
            UninstallProtectionSettings(context)
        }

        // ── Permissions ──
        SettingSection("PERMISSIONS") {
            SettingTile(
                title    = "Notification Listener",
                subtitle = "Required for WhatsApp message detection",
                icon     = Icons.Default.Notifications
            ) {
                context.startActivity(
                    Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }
            HorizontalDivider(color = White10)
            SettingTile(
                title    = "Overlay Permission",
                subtitle = "Required for floating attention timer",
                icon     = Icons.Default.Layers
            ) {
                context.startActivity(
                    Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:${context.packageName}"))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }
            HorizontalDivider(color = White10)
            SettingTile(
                title    = "Usage Access",
                subtitle = "Required for app usage history (Digital Wellbeing-style stats)",
                icon     = Icons.Default.History
            ) {
                context.startActivity(
                    Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }
        }

        Spacer(Modifier.height(32.dp))
        }
    }
}

// ── Security: Device Admin activation + Guardian PIN (uninstall protection) ──

@Composable
private fun UninstallProtectionSettings(context: Context) {
    val dpm = remember { context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager }
    val adminComponent = remember { CheckmateDeviceAdminReceiver.componentName(context) }
    var isAdminActive by remember { mutableStateOf(dpm.isAdminActive(adminComponent)) }

    // Device Admin activation tile
    Row(
        modifier          = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            if (isAdminActive) Icons.Default.GppGood else Icons.Default.GppMaybe,
            null,
            tint = if (isAdminActive) AccentGreen else AccentAmber,
            modifier = Modifier.size(20.dp)
        )
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text("Device Admin Protection", fontSize = 14.sp, color = White90)
            Text(
                if (isAdminActive)
                    "Active — plain Uninstall is hidden on the App Info screen"
                else
                    "Not active — Checkmate can be uninstalled like any normal app",
                fontSize = 11.sp, color = White60
            )
        }
        if (!isAdminActive) {
            TextButton(onClick = {
                val intent = Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN).apply {
                    putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, adminComponent)
                    putExtra(
                        DevicePolicyManager.EXTRA_ADD_EXPLANATION,
                        "Required so Checkmate can't be casually uninstalled mid-session."
                    )
                }
                context.startActivity(intent)
            }) { Text("Activate", color = AccentGreen, fontSize = 13.sp) }
        }
    }

    HorizontalDivider(color = White10)

    SettingTile(
        title    = "Refresh Protection Status",
        subtitle = "Tap after activating device admin in the system dialog",
        icon     = Icons.Default.Refresh
    ) {
        isAdminActive = dpm.isAdminActive(adminComponent)
    }

    HorizontalDivider(color = White10)

    // Guardian PIN — generated device-side, hashed on-device, plaintext sent
    // ONLY to the guardian's Telegram. Whoever taps "Generate" never sees it,
    // so tapping it from the student's side can't self-authorize anything.
    val pinConfigured by remember { mutableStateOf(UninstallGuard.hasPinConfigured()) }
    var genStatus by remember { mutableStateOf<String?>(null) }
    var genInFlight by remember { mutableStateOf(false) }

    Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
        Text("Guardian PIN", fontSize = 12.sp, color = White60, modifier = Modifier.padding(bottom = 6.dp))
        Text(
            if (pinConfigured)
                "A PIN is set. It was sent only to the guardian's Telegram — nobody on this screen can see it."
            else
                "No PIN yet — the watchdog will block every uninstall/disable attempt until one is generated.",
            fontSize = 11.sp, color = White30, modifier = Modifier.padding(bottom = 8.dp)
        )
        Button(
            onClick = {
                genInFlight = true
                GuardianNotifier.generateAndSendGuardianPin(context) { success, message ->
                    genStatus = message
                    genInFlight = false
                }
            },
            enabled  = !genInFlight,
            modifier = Modifier.fillMaxWidth(),
            colors   = ButtonDefaults.buttonColors(containerColor = AccentGreen)
        ) {
            Icon(Icons.Default.Send, null, modifier = Modifier.size(18.dp), tint = androidx.compose.ui.graphics.Color.Black)
            Spacer(Modifier.width(8.dp))
            Text(
                if (pinConfigured) "Generate New PIN → Guardian's Telegram" else "Generate PIN → Guardian's Telegram",
                color = androidx.compose.ui.graphics.Color.Black, fontSize = 13.sp
            )
        }
        genStatus?.let {
            Text(it, fontSize = 11.sp, color = White60, modifier = Modifier.padding(top = 6.dp))
        }
    }

    HorizontalDivider(color = White10)

    // Unlock — only the person who has the PIN from Telegram (the guardian)
    // can pass this. Wrong-PIN attempts are counted; 5 failures locks the
    // unlock field for 10 minutes and alerts the guardian.
    var unlockPin by remember { mutableStateOf("") }
    var unlockStatus by remember { mutableStateOf<String?>(null) }
    var unlockStatusColor by remember { mutableStateOf(White60) }

    Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
        Text("Unlock Protection", fontSize = 12.sp, color = White60, modifier = Modifier.padding(bottom = 6.dp))
        Text(
            "Guardian enters the PIN they received on Telegram to pass the watchdog for 2 minutes.",
            fontSize = 11.sp, color = White30, modifier = Modifier.padding(bottom = 6.dp)
        )
        OutlinedTextField(
            value         = unlockPin,
            onValueChange = { if (it.length <= 6) unlockPin = it },
            modifier      = Modifier.fillMaxWidth(),
            singleLine    = true,
            placeholder   = { Text("6-digit guardian PIN", color = White30, fontSize = 13.sp) },
            leadingIcon   = { Icon(Icons.Default.LockOpen, null, tint = White60) },
            trailingIcon  = {
                IconButton(onClick = {
                    when (val result = UninstallGuard.unlockWithPin(unlockPin)) {
                        is UninstallGuard.UnlockResult.Success -> {
                            unlockStatus = "Unlocked for 2 minutes"
                            unlockStatusColor = AccentGreen
                            unlockPin = ""
                        }
                        is UninstallGuard.UnlockResult.WrongPin -> {
                            unlockStatus = "Incorrect PIN"
                            unlockStatusColor = AccentRed
                        }
                        is UninstallGuard.UnlockResult.NoPinConfigured -> {
                            unlockStatus = "No PIN generated yet"
                            unlockStatusColor = AccentAmber
                        }
                        is UninstallGuard.UnlockResult.LockedOut -> {
                            unlockStatus = "Too many wrong attempts — locked for ${result.secondsLeft / 60}m"
                            unlockStatusColor = AccentRed
                            if (result.justTriggered) GuardianNotifier.notifyPinBruteForce(context)
                        }
                    }
                }) {
                    Icon(Icons.Default.LockOpen, null, tint = AccentGreen)
                }
            },
            colors = OutlinedTextFieldDefaults.colors(
                focusedBorderColor   = AccentGreen,
                unfocusedBorderColor = White30,
                cursorColor          = AccentGreen,
                focusedTextColor     = White90,
                unfocusedTextColor   = White90
            )
        )
        unlockStatus?.let {
            Text(it, fontSize = 11.sp, color = unlockStatusColor, modifier = Modifier.padding(top = 4.dp))
        }
    }
}

// ── Focus Cycle Settings (Floating bar + Pomodoro breaks toggles) ────────────

@Composable
private fun FocusCycleSettings(context: Context) {
    var barEnabled by remember {
        mutableStateOf(CheckmatePrefs.getBoolean(FloatingAttentionService.PREF_FOCUS_BAR_ENABLED, true))
    }
    var pomodoroEnabled by remember {
        mutableStateOf(CheckmatePrefs.getBoolean(AttentionCycleManager.PREF_POMODORO_ENABLED, true))
    }

    Column {
        // Floating Focus Bar toggle
        Row(
            modifier          = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                if (barEnabled) Icons.Default.Visibility else Icons.Default.VisibilityOff,
                null, tint = AccentGreen, modifier = Modifier.size(20.dp)
            )
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text("Floating Focus Bar", fontSize = 14.sp, color = White90)
                Text(
                    if (barEnabled)
                        "Shows the on-screen timer bar over other apps during focus sessions"
                    else
                        "Bar hidden — use the notification to mark done / take a break / confirm checks",
                    fontSize = 11.sp, color = White60
                )
            }
            Switch(
                checked         = barEnabled,
                onCheckedChange = {
                    barEnabled = it
                    CheckmatePrefs.putBoolean(FloatingAttentionService.PREF_FOCUS_BAR_ENABLED, it)
                },
                colors = SwitchDefaults.colors(
                    checkedThumbColor   = BgDark,
                    checkedTrackColor   = AccentGreen,
                    uncheckedThumbColor = White60,
                    uncheckedTrackColor = White10
                )
            )
        }

        HorizontalDivider(color = White10)

        // Pomodoro Breaks toggle
        Row(
            modifier          = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(Icons.Default.Timer, null, tint = AccentAmber, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text("Pomodoro Breaks", fontSize = 14.sp, color = White90)
                Text(
                    if (pomodoroEnabled)
                        "30 min focus / 5–10 min break cycles, with attention check-ins"
                    else
                        "Off — one continuous focus timer for the full task, no forced breaks or checks",
                    fontSize = 11.sp, color = White60
                )
            }
            Switch(
                checked         = pomodoroEnabled,
                onCheckedChange = {
                    pomodoroEnabled = it
                    CheckmatePrefs.putBoolean(AttentionCycleManager.PREF_POMODORO_ENABLED, it)
                },
                colors = SwitchDefaults.colors(
                    checkedThumbColor   = BgDark,
                    checkedTrackColor   = AccentGreen,
                    uncheckedThumbColor = White60,
                    uncheckedTrackColor = White10
                )
            )
        }
        Text(
            "Takes effect on your next focus session — won't change one already running.",
            fontSize = 10.sp, color = White30,
            modifier = Modifier.padding(start = 46.dp, end = 14.dp, bottom = 8.dp)
        )
    }
}

// ── LLM Provider Settings ─────────────────────────────────────────────────────
//
// VibeBuild (added): a single top-level chip fronting VibeBuild's gateway
// (base URL stored in prefs, see LlmGateway's doc comment on why it's not
// hardcoded) with a model sub-picker underneath — gpt-5.5-pro (routed through
// VibeBuild's OpenAI-compatible path) or claude-fable-5 (routed through its
// Anthropic-compatible path). One API key covers both, since it's a single
// VibeBuild token, not separate OpenAI/Anthropic keys. Claude and OpenRouter's
// existing direct-API code paths in LlmGateway are untouched — VibeBuild is
// additive, not a replacement of that architecture.

private val LLM_PROVIDERS = listOf("Groq", "VibeBuild", "Gemini", "OpenRouter")

private data class VibeBuildModelOption(val id: String, val label: String)

private val VIBEBUILD_MODEL_OPTIONS = listOf(
    VibeBuildModelOption(LlmGateway.VibeBuildModels.GPT_5_5_PRO, "GPT-5.5 Pro"),
    VibeBuildModelOption(LlmGateway.VibeBuildModels.CLAUDE_FABLE_5, "Claude Fable 5")
)

@Composable
private fun LlmProviderSettings(context: Context) {
    val providers = LLM_PROVIDERS

    var selectedProvider by remember {
        mutableStateOf(CheckmatePrefs.getString("llm_provider", "Groq") ?: "Groq")
    }

    // One key state per provider
    val keys = providers.associateWith { provider ->
        remember(provider) {
            mutableStateOf(
                CheckmatePrefs.getString("llm_key_${provider.lowercase()}", "") ?: ""
            )
        }
    }

    // Provider selector chips
    Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
        Text("Active Provider", fontSize = 12.sp, color = White60,
            modifier = Modifier.padding(bottom = 6.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            providers.forEach { provider ->
                val selected = provider == selectedProvider
                FilterChip(
                    selected = selected,
                    onClick  = {
                        selectedProvider = provider
                        CheckmatePrefs.putString("llm_provider", provider)
                    },
                    label    = { Text(provider, fontSize = 12.sp) },
                    colors   = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = AccentGreen,
                        selectedLabelColor     = BgDark
                    )
                )
            }
        }
    }

    // VibeBuild model sub-picker — only shown when VibeBuild is the active provider
    if (selectedProvider == "VibeBuild") {
        HorizontalDivider(color = White10)
        var selectedModel by remember {
            mutableStateOf(
                CheckmatePrefs.getString("llm_vibebuild_model", LlmGateway.VibeBuildModels.GPT_5_5_PRO)
                    ?: LlmGateway.VibeBuildModels.GPT_5_5_PRO
            )
        }
        Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
            Text("VibeBuild Model", fontSize = 12.sp, color = White60,
                modifier = Modifier.padding(bottom = 6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                VIBEBUILD_MODEL_OPTIONS.forEach { option ->
                    val selected = option.id == selectedModel
                    FilterChip(
                        selected = selected,
                        onClick  = {
                            selectedModel = option.id
                            CheckmatePrefs.putString("llm_vibebuild_model", option.id)
                        },
                        label    = { Text(option.label, fontSize = 12.sp) },
                        colors   = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = AccentGreen,
                            selectedLabelColor     = BgDark
                        )
                    )
                }
            }
            Text(
                if (selectedModel == LlmGateway.VibeBuildModels.CLAUDE_FABLE_5)
                    "Routed through VibeBuild's Anthropic-compatible path — verify against a real response before relying on it."
                else
                    "Routed through VibeBuild's OpenAI-compatible path.",
                fontSize = 10.sp, color = White30,
                modifier = Modifier.padding(top = 6.dp)
            )
        }

        HorizontalDivider(color = White10)

        // Base URL override — vibebuild.pro is not an independently verified partner
        // domain, so this is editable rather than hardcoded (see LlmGateway doc).
        var vibeBaseUrl by remember {
            mutableStateOf(CheckmatePrefs.getString("llm_vibebuild_base_url", "") ?: "")
        }
        var vibeBaseUrlSaved by remember { mutableStateOf(false) }
        Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
            Text("VibeBuild Base URL (optional)", fontSize = 12.sp, color = White60,
                modifier = Modifier.padding(bottom = 6.dp))
            Text(
                "Leave blank to use https://vibebuild.pro. Override here if it moves or you're pointing at a different gateway.",
                fontSize = 11.sp, color = White30, modifier = Modifier.padding(bottom = 6.dp)
            )
            OutlinedTextField(
                value         = vibeBaseUrl,
                onValueChange = { vibeBaseUrl = it; vibeBaseUrlSaved = false },
                modifier      = Modifier.fillMaxWidth(),
                singleLine    = true,
                placeholder   = { Text("https://vibebuild.pro", color = White30, fontSize = 13.sp) },
                leadingIcon   = { Icon(Icons.Default.Link, null, tint = White60) },
                trailingIcon  = {
                    IconButton(onClick = {
                        CheckmatePrefs.putString("llm_vibebuild_base_url", vibeBaseUrl.trim())
                        vibeBaseUrlSaved = true
                    }) {
                        Icon(
                            if (vibeBaseUrlSaved) Icons.Default.Check else Icons.Default.Save,
                            null,
                            tint = if (vibeBaseUrlSaved) AccentGreen else White60
                        )
                    }
                },
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor   = AccentGreen,
                    unfocusedBorderColor = White30,
                    cursorColor          = AccentGreen,
                    focusedTextColor     = White90,
                    unfocusedTextColor   = White90
                )
            )
            if (vibeBaseUrlSaved) {
                Text("Saved ✓", fontSize = 11.sp, color = AccentGreen, modifier = Modifier.padding(top = 4.dp))
            }
        }
    }

    HorizontalDivider(color = White10)

    // API key field for the currently selected provider
    val currentKey = keys[selectedProvider]
    if (currentKey != null) {
        var showKey by remember { mutableStateOf(false) }
        var saved   by remember { mutableStateOf(false) }

        Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
            Text(
                if (selectedProvider == "VibeBuild") "VibeBuild Token" else "$selectedProvider API Key",
                fontSize = 12.sp, color = White60,
                modifier = Modifier.padding(bottom = 6.dp)
            )
            OutlinedTextField(
                value         = currentKey.value,
                onValueChange = { currentKey.value = it; saved = false },
                modifier      = Modifier.fillMaxWidth(),
                singleLine    = true,
                placeholder   = { Text("Paste API key here", color = White30, fontSize = 13.sp) },
                visualTransformation = if (showKey) VisualTransformation.None
                                       else PasswordVisualTransformation(),
                trailingIcon  = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconButton(onClick = { showKey = !showKey }) {
                            Icon(
                                if (showKey) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                                null, tint = White60
                            )
                        }
                        IconButton(onClick = {
                            CheckmatePrefs.putString(
                                "llm_key_${selectedProvider.lowercase()}",
                                currentKey.value.trim()
                            )
                            saved = true
                        }) {
                            Icon(
                                if (saved) Icons.Default.Check else Icons.Default.Save,
                                null,
                                tint = if (saved) AccentGreen else White60
                            )
                        }
                    }
                },
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor   = AccentGreen,
                    unfocusedBorderColor = White30,
                    cursorColor          = AccentGreen,
                    focusedTextColor     = White90,
                    unfocusedTextColor   = White90
                )
            )
            if (saved) {
                Text("Saved ✓", fontSize = 11.sp, color = AccentGreen,
                    modifier = Modifier.padding(top = 4.dp))
            }
        }
    }

    HorizontalDivider(color = White10)

    // ── Guardian WhatsApp number ──────────────────────────────────────────────
    var guardianNumber by remember {
        mutableStateOf(CheckmatePrefs.getString("guardian_number", "") ?: "")
    }
    var guardianSaved by remember { mutableStateOf(false) }

    Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
        Text("Guardian WhatsApp Number", fontSize = 12.sp, color = White60,
            modifier = Modifier.padding(bottom = 6.dp))
        OutlinedTextField(
            value         = guardianNumber,
            onValueChange = { guardianNumber = it; guardianSaved = false },
            modifier      = Modifier.fillMaxWidth(),
            singleLine    = true,
            placeholder   = { Text("+91XXXXXXXXXX", color = White30, fontSize = 13.sp) },
            leadingIcon   = { Icon(Icons.Default.Phone, null, tint = White60) },
            trailingIcon  = {
                IconButton(onClick = {
                    CheckmatePrefs.putString("guardian_number", guardianNumber.trim())
                    guardianSaved = true
                }) {
                    Icon(
                        if (guardianSaved) Icons.Default.Check else Icons.Default.Save,
                        null,
                        tint = if (guardianSaved) AccentGreen else White60
                    )
                }
            },
            colors = OutlinedTextFieldDefaults.colors(
                focusedBorderColor   = AccentGreen,
                unfocusedBorderColor = White30,
                cursorColor          = AccentGreen,
                focusedTextColor     = White90,
                unfocusedTextColor   = White90
            )
        )
        if (guardianSaved) {
            Text("Saved ✓", fontSize = 11.sp, color = AccentGreen,
                modifier = Modifier.padding(top = 4.dp))
        }
    }

    HorizontalDivider(color = White10)

    // ── Guardian Telegram Chat ID ─────────────────────────────────────────────
    // Locked the same way as Blocked Apps / Blocked Websites / Focus Cycle —
    // reuses WorkModeLockGate (same PIN/unlock flow, defined above in this
    // file). Open on first launch (no PIN configured yet) so the guardian
    // can do initial setup, then locked permanently — independent of
    // session/schedule state — until the guardian PIN is entered. Without
    // this, a student could just repoint alerts to their own Telegram chat.
    WorkModeLockGate {
        var telegramChatId by remember {
            mutableStateOf(CheckmatePrefs.getString("telegram_chat_id", "") ?: "")
        }
        var telegramSaved by remember { mutableStateOf(false) }

        Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
            Text("Guardian Telegram Chat ID", fontSize = 12.sp, color = White60,
                modifier = Modifier.padding(bottom = 6.dp))
            Text(
                "Guardian: open Telegram → message @userinfobot → copy the id: number here",
                fontSize = 11.sp,
                color    = White30,
                modifier = Modifier.padding(bottom = 6.dp)
            )
            OutlinedTextField(
                value         = telegramChatId,
                onValueChange = { telegramChatId = it; telegramSaved = false },
                modifier      = Modifier.fillMaxWidth(),
                singleLine    = true,
                placeholder   = { Text("e.g. 123456789", color = White30, fontSize = 13.sp) },
                leadingIcon   = { Icon(Icons.Default.Send, null, tint = White60) },
                trailingIcon  = {
                    IconButton(onClick = {
                        CheckmatePrefs.putString("telegram_chat_id", telegramChatId.trim())
                        telegramSaved = true
                    }) {
                        Icon(
                            if (telegramSaved) Icons.Default.Check else Icons.Default.Save,
                            null,
                            tint = if (telegramSaved) AccentGreen else White60
                        )
                    }
                },
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor   = AccentGreen,
                    unfocusedBorderColor = White30,
                    cursorColor          = AccentGreen,
                    focusedTextColor     = White90,
                    unfocusedTextColor   = White90
                )
            )
            if (telegramSaved) {
                Text("Saved ✓", fontSize = 11.sp, color = AccentGreen,
                    modifier = Modifier.padding(top = 4.dp))
            }
        }
    }
}

// ── Task Sync (two-device) ─────────────────────────────────────────────────────
//
// Deliberately not gated behind WorkModeLockGate — unlike the guardian-facing
// fields above, a sync code isn't a safety control the student could abuse by
// changing it, it's just how they tell two of their own devices to share today's
// task list. Only today's PlanStore list is synced (see TaskSyncManager); every
// other setting/stat on this screen stays exactly as device-local as before.
@Composable
private fun TaskSyncSettings() {
    val context = LocalContext.current
    var syncCode by remember {
        mutableStateOf(CheckmatePrefs.getString("sync_code", "") ?: "")
    }
    var saved by remember { mutableStateOf(false) }

    Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
        Text("Sync Code", fontSize = 12.sp, color = White60,
            modifier = Modifier.padding(bottom = 6.dp))
        Text(
            "Enter the exact same code on both devices to sync today's task list " +
                "between them. Everything else (stats, streak, settings) stays separate.",
            fontSize = 11.sp,
            color    = White30,
            modifier = Modifier.padding(bottom = 6.dp)
        )
        OutlinedTextField(
            value         = syncCode,
            onValueChange = { syncCode = it; saved = false },
            modifier      = Modifier.fillMaxWidth(),
            singleLine    = true,
            placeholder   = { Text("e.g. priya-neet-2027", color = White30, fontSize = 13.sp) },
            leadingIcon   = { Icon(Icons.Default.Sync, null, tint = White60) },
            trailingIcon  = {
                IconButton(onClick = {
                    val trimmed = syncCode.trim()
                    if (trimmed.isBlank()) CheckmatePrefs.remove("sync_code")
                    else CheckmatePrefs.putString("sync_code", trimmed)
                    syncCode = trimmed
                    saved = true
                    // Pairing this device to an existing code should restore setup
                    // immediately rather than waiting for the next Planner screen
                    // open. No-op (won't clobber) if this device already has a
                    // real local setup — see pullProfileIfLocalEmpty().
                    if (trimmed.isNotBlank()) {
                        Thread { ProfileSyncManager.pullProfileIfLocalEmpty() }.start()
                        // Same non-destructive "restore only if this device has nothing
                        // yet" pairing behavior as the profile pull just above — see
                        // OutcomeLedgerSyncManager's own doc for why this is a plain
                        // fire-and-forget call rather than another Thread{}.
                        OutcomeLedgerSyncManager.pullLedgerIfLocalEmpty(context)
                    }
                }) {
                    Icon(
                        if (saved) Icons.Default.Check else Icons.Default.Save,
                        null,
                        tint = if (saved) AccentGreen else White60
                    )
                }
            },
            colors = OutlinedTextFieldDefaults.colors(
                focusedBorderColor   = AccentGreen,
                unfocusedBorderColor = White30,
                cursorColor          = AccentGreen,
                focusedTextColor     = White90,
                unfocusedTextColor   = White90
            )
        )
        if (saved) {
            Text(
                if (syncCode.isBlank()) "Sync turned off ✓" else "Saved ✓",
                fontSize = 11.sp, color = AccentGreen,
                modifier = Modifier.padding(top = 4.dp)
            )
        }
    }
}

// ── Voice / TTS Settings ──────────────────────────────────────────────────────

@Composable
private fun VoiceSettings(context: Context) {
    val scope = rememberCoroutineScope()
    var ttsEnabled by remember {
        mutableStateOf(CheckmatePrefs.getBoolean("tts_enabled", true))
    }
    var voiceCallsEnabled by remember {
        mutableStateOf(VoiceCallEnforcer.isEnabled())
    }
    var selectedPersona by remember {
        mutableStateOf(VoiceCallEnforcer.getPersona())
    }
    var muteMinutesLeft by remember {
        mutableStateOf(VoiceCallEnforcer.remainingMuteMinutes())
    }
    var fullScreenAllowed by remember {
        mutableStateOf(VoiceCallEnforcer.canUseFullScreenIntent(context))
    }
    var testCallInFlight by remember { mutableStateOf(false) }

    Column {
        Row(
            modifier          = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(Icons.Default.RecordVoiceOver, null, tint = AccentGreen,
                modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text("Voice Feedback", fontSize = 14.sp, color = White90)
                Text(
                    if (ttsEnabled) "Mentor speaks task summaries aloud" else "Voice feedback is off",
                    fontSize = 11.sp, color = White60
                )
            }
            Switch(
                checked         = ttsEnabled,
                onCheckedChange = {
                    ttsEnabled = it
                    CheckmatePrefs.putBoolean("tts_enabled", it)
                },
                colors = SwitchDefaults.colors(
                    checkedThumbColor   = BgDark,
                    checkedTrackColor   = AccentGreen,
                    uncheckedThumbColor = White60,
                    uncheckedTrackColor = White10
                )
            )
        }

        HorizontalDivider(color = White10)

        // ── Master Voice Enforcement Calls toggle (intentionally outside WorkModeLockGate) ──
        Row(
            modifier          = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(Icons.Default.PhoneInTalk, null, tint = AccentGreen,
                modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text("AI Voice Enforcement Calls", fontSize = 14.sp, color = White90)
                Text(
                    if (voiceCallsEnabled)
                        "Full-screen incoming calls for overdue tasks (auto-silences in DND/Silent)"
                    else
                        "Off — overdue tasks fall back to standard silent notifications",
                    fontSize = 11.sp, color = White60
                )
            }
            Switch(
                checked         = voiceCallsEnabled,
                onCheckedChange = {
                    voiceCallsEnabled = it
                    VoiceCallEnforcer.setEnabled(context, it)
                },
                colors = SwitchDefaults.colors(
                    checkedThumbColor   = BgDark,
                    checkedTrackColor   = AccentGreen,
                    uncheckedThumbColor = White60,
                    uncheckedTrackColor = White10
                )
            )
        }

        if (voiceCallsEnabled) {
            HorizontalDivider(color = White10)

            // ── Persona selector ──
            Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
                Text("Caller Persona", fontSize = 12.sp, color = White60,
                    modifier = Modifier.padding(bottom = 8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    VoicePersona.entries.forEach { persona ->
                        FilterChip(
                            selected = selectedPersona == persona,
                            onClick  = {
                                selectedPersona = persona
                                VoiceCallEnforcer.setPersona(persona)
                            },
                            label    = { Text(persona.displayName, fontSize = 12.sp) }
                        )
                    }
                }
            }

            HorizontalDivider(color = White10)

            // ── Quick Timed Mute (class / family) ──
            Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
                Text(
                    if (muteMinutesLeft > 0L) "Calls muted (${muteMinutesLeft}m remaining)"
                    else "Temporary Mute (Class / Family)",
                    fontSize = 12.sp,
                    color    = if (muteMinutesLeft > 0L) AccentAmber else White60,
                    modifier = Modifier.padding(bottom = 8.dp)
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = {
                            VoiceCallEnforcer.muteFor(context, 60 * 60_000L)
                            muteMinutesLeft = VoiceCallEnforcer.remainingMuteMinutes()
                        },
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                    ) { Text("Mute 1h", fontSize = 12.sp, color = White90) }
                    OutlinedButton(
                        onClick = {
                            VoiceCallEnforcer.muteFor(context, 2 * 60 * 60_000L)
                            muteMinutesLeft = VoiceCallEnforcer.remainingMuteMinutes()
                        },
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                    ) { Text("Mute 2h", fontSize = 12.sp, color = White90) }
                    if (muteMinutesLeft > 0L) {
                        TextButton(
                            onClick = {
                                VoiceCallEnforcer.clearMute()
                                muteMinutesLeft = 0L
                            },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                        ) { Text("Clear", fontSize = 12.sp, color = AccentGreen) }
                    }
                }
            }

            // ── Android 14+ Full-Screen Intent permission check ──
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && !fullScreenAllowed) {
                HorizontalDivider(color = White10)
                SettingTile(
                    title    = "Allow Full-Screen Calls",
                    subtitle = "Required on Android 14+ so calls pop up over the lock screen",
                    icon     = Icons.Default.Warning
                ) {
                    val intent = Intent(
                        Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT,
                        Uri.parse("package:${context.packageName}")
                    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    runCatching { context.startActivity(intent) }
                    fullScreenAllowed = VoiceCallEnforcer.canUseFullScreenIntent(context)
                }
            }

            HorizontalDivider(color = White10)

            // ── Direct Voice Call trigger ──
            Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
                Button(
                    onClick = {
                        testCallInFlight = true
                        scope.launch {
                            try {
                                VoiceCallEnforcer.triggerDirectCall(context)
                            } finally {
                                testCallInFlight = false
                            }
                        }
                    },
                    enabled  = !testCallInFlight,
                    modifier = Modifier.fillMaxWidth(),
                    colors   = ButtonDefaults.buttonColors(containerColor = AccentGreen)
                ) {
                    Icon(Icons.Default.Call, null, modifier = Modifier.size(18.dp),
                        tint = androidx.compose.ui.graphics.Color.Black)
                    Spacer(Modifier.width(8.dp))
                    Text(
                        if (testCallInFlight) "Connecting…" else "Call ${selectedPersona.displayName.substringBefore(' ')}",
                        color = androidx.compose.ui.graphics.Color.Black,
                        fontSize = 13.sp
                    )
                }
            }
        }
    }
}

// ── Testmate (test platform) settings ─────────────────────────────────────────

/** "3h ago" / "2d ago" style label for [GapTaskManager.PREF_TESTMATE_LAST_ERROR_AT]. */
private fun relativeTimeAgo(epochMillis: Long): String {
    val deltaMin = (System.currentTimeMillis() - epochMillis) / 60_000L
    return when {
        deltaMin < 1L  -> "just now"
        deltaMin < 60L -> "${deltaMin}m ago"
        deltaMin < 1440L -> "${deltaMin / 60L}h ago"
        else -> "${deltaMin / 1440L}d ago"
    }
}

@Composable
private fun TestmateSettings() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var baseUrl by remember {
        mutableStateOf(CheckmatePrefs.getString(TestmateApi.PREF_BASE_URL, "") ?: "")
    }
    var baseUrlSaved by remember { mutableStateOf(false) }
    var baseUrlError by remember { mutableStateOf<String?>(null) }

    var token by remember {
        mutableStateOf(CheckmatePrefs.getString(TestmateApi.PREF_TOKEN, "") ?: "")
    }
    var showToken by remember { mutableStateOf(false) }
    var tokenSaved by remember { mutableStateOf(false) }

    // Last create-targeted-test failure, if any — persisted by GapTaskManager so it's visible
    // here without adb logcat (which rotates the warning out within hours). Most common cause
    // is simply an empty token/base URL, which this same screen fixes.
    var lastError by remember {
        mutableStateOf(CheckmatePrefs.getString(GapTaskManager.PREF_TESTMATE_LAST_ERROR, null))
    }
    var lastErrorAt by remember {
        mutableStateOf(CheckmatePrefs.getLong(GapTaskManager.PREF_TESTMATE_LAST_ERROR_AT, 0L))
    }
    // Per-device gateway switch: off = this device doesn't push plan snapshots or answer AI
    // planning requests (task sync and Testmate access are unaffected). See GatewaySync.PREF_ENABLED.
    var gatewayEnabled by remember {
        mutableStateOf(CheckmatePrefs.getBoolean(com.checkmate.service.GatewaySync.PREF_ENABLED, true))
    }
    Row(
        modifier          = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text("Gateway sync (AI planning)", fontSize = 14.sp, color = White90)
            Text(
                if (gatewayEnabled)
                    "This device pushes its plan and answers AI scheduling requests"
                else
                    "Off — this device only mirrors tasks via the sync code; another device does the AI planning",
                fontSize = 11.sp, color = White60
            )
        }
        Switch(
            checked         = gatewayEnabled,
            onCheckedChange = {
                gatewayEnabled = it
                CheckmatePrefs.putBoolean(com.checkmate.service.GatewaySync.PREF_ENABLED, it)
            },
            colors = SwitchDefaults.colors(
                checkedThumbColor   = BgDark,
                checkedTrackColor   = AccentGreen,
                uncheckedThumbColor = White60,
                uncheckedTrackColor = White10
            )
        )
    }
    HorizontalDivider(color = White10)

    if (lastError != null) {
        Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
            Row(verticalAlignment = Alignment.Top) {
                Icon(Icons.Default.Warning, null, tint = AccentRed,
                    modifier = Modifier.padding(top = 2.dp, end = 8.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text("Last targeted-test attempt failed", fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold, color = AccentRed)
                    Text(lastError ?: "", fontSize = 12.sp, color = White90,
                        modifier = Modifier.padding(top = 2.dp))
                    if (lastErrorAt > 0L) {
                        Text(relativeTimeAgo(lastErrorAt), fontSize = 11.sp, color = White30,
                            modifier = Modifier.padding(top = 2.dp))
                    }
                    TextButton(
                        onClick = {
                            CheckmatePrefs.remove(GapTaskManager.PREF_TESTMATE_LAST_ERROR)
                            CheckmatePrefs.remove(GapTaskManager.PREF_TESTMATE_LAST_ERROR_AT)
                            lastError = null
                            lastErrorAt = 0L
                        },
                        contentPadding = PaddingValues(0.dp),
                        modifier = Modifier.padding(top = 2.dp)
                    ) { Text("Dismiss", fontSize = 11.sp, color = White60) }
                }
            }
        }
        HorizontalDivider(color = White10)
    }

    // Last Q-bank daily-target attempt failure, if any — same visibility-without-logcat
    // rationale as GapTaskManager's banner above, for the separate P0c coverage-practice
    // pipeline ([QbankDailyTaskManager]). Without this, a broken fetchDailyTarget/
    // startQbankPractice call fails silently forever — StatsScreen's "Today's Q-bank
    // Targets" card just shows nothing, indistinguishable from "no target today."
    var qbankLastError by remember {
        mutableStateOf(CheckmatePrefs.getString(QbankDailyTaskManager.PREF_LAST_ERROR, null))
    }
    var qbankLastErrorAt by remember {
        mutableStateOf(CheckmatePrefs.getLong(QbankDailyTaskManager.PREF_LAST_ERROR_AT, 0L))
    }
    if (qbankLastError != null) {
        Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
            Row(verticalAlignment = Alignment.Top) {
                Icon(Icons.Default.Warning, null, tint = AccentRed,
                    modifier = Modifier.padding(top = 2.dp, end = 8.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text("Q-bank Daily Target error", fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold, color = AccentRed)
                    Text(qbankLastError ?: "", fontSize = 12.sp, color = White90,
                        modifier = Modifier.padding(top = 2.dp))
                    if (qbankLastErrorAt > 0L) {
                        Text(relativeTimeAgo(qbankLastErrorAt), fontSize = 11.sp, color = White30,
                            modifier = Modifier.padding(top = 2.dp))
                    }
                    TextButton(
                        onClick = {
                            CheckmatePrefs.remove(QbankDailyTaskManager.PREF_LAST_ERROR)
                            CheckmatePrefs.remove(QbankDailyTaskManager.PREF_LAST_ERROR_AT)
                            qbankLastError = null
                            qbankLastErrorAt = 0L
                        },
                        contentPadding = PaddingValues(0.dp),
                        modifier = Modifier.padding(top = 2.dp)
                    ) { Text("Dismiss", fontSize = 11.sp, color = White60) }
                }
            }
        }
        HorizontalDivider(color = White10)
    }

    // Manual trigger for QbankDailyTaskManager.forceGenerateNow — added for debugging
    // "only Chemistry ever gets a Q-bank task" style reports without waiting for
    // tomorrow's day-rollover or the hourly retry throttle. Bypasses both of
    // generateIfNeeded's gates (see that function's own doc) but still runs every
    // correctness check downstream — a subject that already has a session today is
    // still skipped, exactly like the automatic path. Tap this, then pull
    // debug_trail (DebugTrail.d/e lines tagged "QbankDailyTaskManager") to see which
    // subjects were skipped and why — "no seeded coverage_gaps chapter for $subject
    // yet" vs. a real startQbankPractice error vs. subjectCoverage null/<=0.
    var qbankForceRunning by remember { mutableStateOf(false) }
    var qbankForceResult by remember { mutableStateOf<String?>(null) }
    Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
        Button(
            onClick = {
                qbankForceRunning = true
                qbankForceResult = null
                scope.launch {
                    QbankDailyTaskManager.forceGenerateNow(context)
                    val sessions = QbankDailyTaskManager.todaysSessions()
                    qbankForceResult = if (sessions.isEmpty()) {
                        "No subject got a session — check debug_trail for the skip reason per subject."
                    } else {
                        "Today's sessions: " + sessions.joinToString(", ") { "${it.subject} (${it.chapter})" }
                    }
                    qbankLastError = CheckmatePrefs.getString(QbankDailyTaskManager.PREF_LAST_ERROR, null)
                    qbankLastErrorAt = CheckmatePrefs.getLong(QbankDailyTaskManager.PREF_LAST_ERROR_AT, 0L)
                    qbankForceRunning = false
                }
            },
            enabled = !qbankForceRunning
        ) {
            Text(if (qbankForceRunning) "Refreshing…" else "Force refresh Q-bank targets")
        }
        qbankForceResult?.let {
            Text(it, fontSize = 11.sp, color = White60, modifier = Modifier.padding(top = 6.dp))
        }
    }
    HorizontalDivider(color = White10)

    Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
        Text("Testmate Base URL", fontSize = 12.sp, color = White60,
            modifier = Modifier.padding(bottom = 4.dp))
        Text(
            "Only testmate2.com (or a subdomain), testmate2.vercel.app, or the Testmate " +
                "Supabase auth link are accepted — anything else is rejected before it's saved.",
            fontSize = 11.sp, color = White30, modifier = Modifier.padding(bottom = 6.dp)
        )
        OutlinedTextField(
            value         = baseUrl,
            onValueChange = { baseUrl = it; baseUrlSaved = false; baseUrlError = null },
            modifier      = Modifier.fillMaxWidth(),
            singleLine    = true,
            placeholder   = { Text("https://testmate2.vercel.app", color = White30, fontSize = 13.sp) },
            leadingIcon   = { Icon(Icons.Default.Link, null, tint = White60) },
            trailingIcon  = {
                IconButton(onClick = {
                    val candidate = baseUrl.trim()
                    // Allow-list gate (TestmateApi.isAllowedBaseUrl) — only testmate2.com (or
                    // a subdomain), testmate2.vercel.app, or this project's Supabase auth-verify
                    // URL get saved. Any other host, including a plausible-looking lookalike, is
                    // rejected here rather than silently persisted and only failing later at
                    // request time.
                    if (TestmateApi.isAllowedBaseUrl(candidate)) {
                        CheckmatePrefs.putString(TestmateApi.PREF_BASE_URL, candidate)
                        baseUrlSaved = true
                        baseUrlError = null
                    } else {
                        baseUrlSaved = false
                        baseUrlError = "Only testmate2.com, testmate2.vercel.app, or the Testmate Supabase auth link are accepted"
                    }
                }) {
                    Icon(
                        if (baseUrlSaved) Icons.Default.Check else Icons.Default.Save,
                        null,
                        tint = if (baseUrlSaved) AccentGreen else White60
                    )
                }
            },
            isError = baseUrlError != null,
            colors = OutlinedTextFieldDefaults.colors(
                focusedBorderColor   = AccentGreen,
                unfocusedBorderColor = White30,
                cursorColor          = AccentGreen,
                focusedTextColor     = White90,
                unfocusedTextColor   = White90,
                errorBorderColor     = AccentRed
            )
        )
        if (baseUrlSaved) {
            Text("Saved ✓", fontSize = 11.sp, color = AccentGreen, modifier = Modifier.padding(top = 4.dp))
        }
        baseUrlError?.let {
            Text(it, fontSize = 11.sp, color = AccentRed, modifier = Modifier.padding(top = 4.dp))
        }
    }

    HorizontalDivider(color = White10)

    Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
        Text("Access Token", fontSize = 12.sp, color = White60,
            modifier = Modifier.padding(bottom = 6.dp))
        Text(
            "Token-authed per test-platform-blueprint.md §3/§5 — issued by Testmate for this device.",
            fontSize = 11.sp, color = White30, modifier = Modifier.padding(bottom = 6.dp)
        )
        OutlinedTextField(
            value         = token,
            onValueChange = { token = it; tokenSaved = false },
            modifier      = Modifier.fillMaxWidth(),
            singleLine    = true,
            placeholder   = { Text("Paste access token here", color = White30, fontSize = 13.sp) },
            visualTransformation = if (showToken) VisualTransformation.None
                                   else PasswordVisualTransformation(),
            trailingIcon  = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = { showToken = !showToken }) {
                        Icon(
                            if (showToken) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                            null, tint = White60
                        )
                    }
                    IconButton(onClick = {
                        CheckmatePrefs.putString(TestmateApi.PREF_TOKEN, token.trim())
                        tokenSaved = true
                        // Saving a token is the fix action for the most common failure
                        // (missing token) — clear the stale banner rather than leaving it
                        // until the next 15-min cycle happens to succeed and clear it itself.
                        CheckmatePrefs.remove(GapTaskManager.PREF_TESTMATE_LAST_ERROR)
                        CheckmatePrefs.remove(GapTaskManager.PREF_TESTMATE_LAST_ERROR_AT)
                        lastError = null
                        lastErrorAt = 0L
                        // Same fix action clears QbankDailyTaskManager's banner too — both
                        // pipelines hit Testmate through this same base URL/token pair.
                        CheckmatePrefs.remove(QbankDailyTaskManager.PREF_LAST_ERROR)
                        CheckmatePrefs.remove(QbankDailyTaskManager.PREF_LAST_ERROR_AT)
                        qbankLastError = null
                        qbankLastErrorAt = 0L
                    }) {
                        Icon(
                            if (tokenSaved) Icons.Default.Check else Icons.Default.Save,
                            null,
                            tint = if (tokenSaved) AccentGreen else White60
                        )
                    }
                }
            },
            colors = OutlinedTextFieldDefaults.colors(
                focusedBorderColor   = AccentGreen,
                unfocusedBorderColor = White30,
                cursorColor          = AccentGreen,
                focusedTextColor     = White90,
                unfocusedTextColor   = White90
            )
        )
        if (tokenSaved) {
            Text("Saved ✓", fontSize = 11.sp, color = AccentGreen, modifier = Modifier.padding(top = 4.dp))
        }
    }
}

// ── Shared layout helpers ─────────────────────────────────────────────────────

@Composable
private fun SettingSection(title: String, content: @Composable ColumnScope.() -> Unit) {
    Column(modifier = Modifier.padding(horizontal = 16.dp)) {
        Text(
            title,
            fontSize      = 11.sp,
            fontWeight    = FontWeight.Bold,
            letterSpacing = androidx.compose.ui.unit.TextUnit(2f, androidx.compose.ui.unit.TextUnitType.Sp),
            color         = White60,
            modifier      = Modifier.padding(top = 16.dp, bottom = 8.dp)
        )
        Surface(
            shape  = RoundedCornerShape(12.dp),
            color  = BgCard,
            border = BorderStroke(0.5.dp, White10)
        ) {
            Column(content = content)
        }
    }
}

@Composable
private fun SettingTile(title: String, subtitle: String, icon: ImageVector, onClick: () -> Unit) {
    Surface(onClick = onClick, color = androidx.compose.ui.graphics.Color.Transparent) {
        Row(
            modifier          = Modifier.fillMaxWidth().padding(14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(icon, null, tint = AccentGreen, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(title, fontSize = 14.sp, color = White90)
                Text(subtitle, fontSize = 11.sp, color = White60)
            }
            Icon(Icons.Default.ChevronRight, null, tint = White30, modifier = Modifier.size(16.dp))
        }
    }
}
