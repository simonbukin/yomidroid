package com.yomidroid

import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import android.provider.Settings
import android.view.MotionEvent
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.GridView
import androidx.compose.material.icons.filled.MenuBook
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Translate
import androidx.compose.material.icons.outlined.GridView
import androidx.compose.material.icons.outlined.MenuBook
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Translate
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.yomidroid.config.ColorConfigManager
import com.yomidroid.intake.IntakeRepository
import com.yomidroid.intake.TextIntake
import com.yomidroid.ui.received.ReceivedTextScreen
import com.yomidroid.service.YomidroidAccessibilityService
import com.yomidroid.ui.AnkiSettingsScreen
import com.yomidroid.ui.ColorSettingsScreen
import com.yomidroid.ui.InputSettingsScreen
import com.yomidroid.ui.OcrSettingsScreen
import com.yomidroid.ui.history.HistoryDetailScreen
import com.yomidroid.ui.history.HistoryScreen
import com.yomidroid.ui.history.HistoryScreenState
import com.yomidroid.ui.history.rememberHistoryScreenState
import com.yomidroid.ui.kanji.KanjiDetailScreen
import com.yomidroid.ui.kanji.KanjiGridScreen
import com.yomidroid.ui.library.LibraryScreen
import com.yomidroid.ui.now.NowScreen
import com.yomidroid.ui.search.SearchScreen
import com.yomidroid.ui.settings.DictionarySettingsScreen
import com.yomidroid.ui.settings.HistorySettingsScreen
import com.yomidroid.ui.settings.OcrCropPickerScreen
import com.yomidroid.ui.settings.SettingsScreen
import com.yomidroid.ui.settings.TranslationSettingsScreen
import com.yomidroid.ui.theme.YomidroidTheme

sealed class Screen(val route: String) {
    object Now : Screen("now")
    object Search : Screen("search")
    object Library : Screen("library")
    object Kanji : Screen("kanji")
    data class KanjiDetail(val character: String) : Screen("kanji_detail")
    object History : Screen("history")
    data class HistoryDetail(val id: Long) : Screen("history_detail")
    object Settings : Screen("settings")
    object AnkiSettings : Screen("anki_settings")
    object ColorSettings : Screen("color_settings")
    object OcrSettings : Screen("ocr_settings")
    object TranslationSettings : Screen("translation_settings")
    object InputSettings : Screen("input_settings")
    object DictionarySettings : Screen("dictionary_settings")
    object HistorySettings : Screen("history_settings")
    object OcrCropPicker : Screen("ocr_crop_picker")
    object ReceivedLog : Screen("received_log")
}

class MainActivity : ComponentActivity() {

    private var pendingKanji by mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        pendingKanji = intent?.getStringExtra(EXTRA_OPEN_KANJI)
        // Only on a fresh launch: a recreate (rotation, process restore) or a
        // relaunch from Recents must not re-log / re-open the original text.
        val fromHistory = (intent?.flags ?: 0) and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0
        if (savedInstanceState == null && !fromHistory) {
            handleTextIntent(intent)
            if (intent?.getBooleanExtra(EXTRA_PASSIVE, false) == true) enterPassiveFocus()
        }
        setContent {
            val context = LocalContext.current
            val colorConfigManager = remember { ColorConfigManager(context) }
            var colorConfig by remember { mutableStateOf(colorConfigManager.getConfig()) }

            val lifecycleOwner = LocalLifecycleOwner.current
            DisposableEffect(lifecycleOwner) {
                val observer = LifecycleEventObserver { _, event ->
                    if (event == Lifecycle.Event.ON_RESUME) {
                        colorConfig = colorConfigManager.getConfig()
                        YomidroidAccessibilityService.instance?.loadColors()
                    }
                }
                lifecycleOwner.lifecycle.addObserver(observer)
                onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
            }

            YomidroidTheme(accentColor = Color(colorConfig.accentColor)) {
                var currentScreen by remember {
                    mutableStateOf<Screen>(
                        pendingKanji?.let { Screen.KanjiDetail(it) } ?: Screen.Now
                    )
                }
                val historyState = rememberHistoryScreenState()

                // Text sent from another app (Hookerino, share sheet, PROCESS_TEXT):
                // jump to Now, which switches to Parse and analyzes it.
                val pendingAnalyze by IntakeRepository.pending.collectAsState()
                LaunchedEffect(pendingAnalyze?.seq) {
                    if (pendingAnalyze != null) currentScreen = Screen.Now
                }

                LaunchedEffect(pendingKanji) {
                    pendingKanji?.let {
                        currentScreen = Screen.KanjiDetail(it)
                        pendingKanji = null
                    }
                }

                when (currentScreen) {
                    Screen.AnkiSettings -> AnkiSettingsScreen(onBack = { currentScreen = Screen.Settings })
                    Screen.ColorSettings -> ColorSettingsScreen(onBack = { currentScreen = Screen.Settings })
                    Screen.OcrSettings -> OcrSettingsScreen(
                        onBack = { currentScreen = Screen.Settings },
                        onOpenCropPicker = { currentScreen = Screen.OcrCropPicker }
                    )
                    Screen.OcrCropPicker -> OcrCropPickerScreen(onBack = { currentScreen = Screen.OcrSettings })
                    Screen.TranslationSettings -> TranslationSettingsScreen(onNavigateBack = { currentScreen = Screen.Settings })
                    Screen.InputSettings -> InputSettingsScreen(onBack = { currentScreen = Screen.Settings })
                    Screen.DictionarySettings -> DictionarySettingsScreen(onBack = { currentScreen = Screen.Settings })
                    Screen.HistorySettings -> HistorySettingsScreen(onBack = { currentScreen = Screen.Settings })
                    Screen.ReceivedLog -> ReceivedTextScreen(
                        onBack = { currentScreen = Screen.Now },
                        onOpen = { text ->
                            IntakeRepository.requestAnalyze(text)
                            currentScreen = Screen.Now
                        }
                    )
                    is Screen.HistoryDetail -> {
                        val detailScreen = currentScreen as Screen.HistoryDetail
                        HistoryDetailScreen(
                            historyId = detailScreen.id,
                            onBack = { currentScreen = Screen.History },
                            onOpenKanji = { ch -> currentScreen = Screen.KanjiDetail(ch) }
                        )
                    }
                    is Screen.KanjiDetail -> {
                        val detail = currentScreen as Screen.KanjiDetail
                        KanjiDetailScreen(
                            character = detail.character,
                            onBack = { currentScreen = Screen.Kanji },
                            onOpenKanji = { ch -> currentScreen = Screen.KanjiDetail(ch) }
                        )
                    }
                    else -> {
                        MainAppContent(
                            currentScreen = currentScreen,
                            onNavigate = { currentScreen = it },
                            onOpenAccessibilitySettings = { openAccessibilitySettings() },
                            historyState = historyState
                        )
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        intent.getStringExtra(EXTRA_OPEN_KANJI)?.let {
            pendingKanji = it
        }
        handleTextIntent(intent)
        if (intent.getBooleanExtra(EXTRA_PASSIVE, false)) enterPassiveFocus()
    }

    /**
     * Shown on the second screen by a game-text sender (Hookerino): don't take input focus, so the
     * game on the other screen keeps the gamepad/keyboard. The first touch on Yomidroid makes it
     * focusable again (that's the reader choosing to use it).
     */
    private var passiveFocus = false

    private fun enterPassiveFocus() {
        if (passiveFocus || hasWindowFocus()) return
        passiveFocus = true
        window.addFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (passiveFocus && ev.actionMasked == MotionEvent.ACTION_DOWN) {
            passiveFocus = false
            window.clearFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
        }
        return super.dispatchTouchEvent(ev)
    }

    /** Accepts ANALYZE / SEND / PROCESS_TEXT text from other apps. No-op for any other intent. */
    private fun handleTextIntent(intent: Intent?) {
        intent ?: return
        val action = intent.action
        if (TextIntake.viaForAction(action) == null) return
        val text: CharSequence? = when (action) {
            Intent.ACTION_PROCESS_TEXT -> intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)
            else -> intent.getCharSequenceExtra(Intent.EXTRA_TEXT)
        }
        val sender = intent.getStringExtra(TextIntake.EXTRA_SENDER_PACKAGE)
            ?: callingPackage ?: referrer?.takeIf { it.scheme == "android-app" }?.host
        if (action == TextIntake.ACTION_ANALYZE) enterPassiveFocus()
        val incoming = TextIntake.parse(
            action = action,
            text = text,
            source = intent.getStringExtra(TextIntake.EXTRA_SOURCE)
                ?: intent.getStringExtra(Intent.EXTRA_SUBJECT),
            speaker = intent.getStringExtra(TextIntake.EXTRA_SPEAKER),
            sourcePackage = sender,
        ) ?: return
        IntakeRepository.receive(applicationContext, incoming)
    }

    override fun onStart() {
        super.onStart()
        visibleCount++
    }

    override fun onStop() {
        visibleCount--
        super.onStop()
    }

    private fun openAccessibilitySettings() {
        startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
    }

    companion object {
        const val EXTRA_OPEN_KANJI = "open_kanji"
        /** Set by IntakeReceiver: came up for a sender on another screen, don't steal input focus. */
        const val EXTRA_PASSIVE = "com.yomidroid.extra.PASSIVE"

        @Volatile private var visibleCount = 0
        /** True while any MainActivity instance is started (on screen). Used by IntakeReceiver. */
        val isVisible: Boolean get() = visibleCount > 0
    }
}

private data class TopDest(
    val screen: Screen,
    val label: String,
    val iconSelected: ImageVector? = null,
    val iconUnselected: ImageVector? = null,
    val iconDrawable: Int? = null
)

private val TOP_DESTINATIONS = listOf(
    TopDest(Screen.Now, "Now",
        iconSelected = Icons.Filled.Translate, iconUnselected = Icons.Outlined.Translate),
    TopDest(Screen.Search, "Search",
        iconSelected = Icons.Filled.Search, iconUnselected = Icons.Outlined.Search),
    TopDest(Screen.Library, "Library",
        iconSelected = Icons.Filled.MenuBook, iconUnselected = Icons.Outlined.MenuBook),
    TopDest(Screen.Kanji, "Kanji",
        iconSelected = Icons.Filled.GridView, iconUnselected = Icons.Outlined.GridView),
    TopDest(Screen.History, "History", iconDrawable = R.drawable.ic_history),
    TopDest(Screen.Settings, "Settings",
        iconSelected = Icons.Filled.Settings, iconUnselected = Icons.Outlined.Settings),
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainAppContent(
    currentScreen: Screen,
    onNavigate: (Screen) -> Unit,
    onOpenAccessibilitySettings: () -> Unit,
    historyState: HistoryScreenState
) {
    val isLandscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE

    Scaffold(
        bottomBar = {
            if (!isLandscape) {
                NavigationBar {
                    TOP_DESTINATIONS.forEach { dest ->
                        NavigationBarItem(
                            selected = currentScreen == dest.screen,
                            onClick = { onNavigate(dest.screen) },
                            icon = { DestIcon(dest, currentScreen == dest.screen) },
                            label = { Text(dest.label) }
                        )
                    }
                }
            }
        }
    ) { padding ->
        Box(modifier = Modifier.padding(padding)) {
            when (currentScreen) {
                Screen.Now -> NowScreen(
                    onOpenKanji = { ch -> onNavigate(Screen.KanjiDetail(ch)) },
                    onOpenReceivedLog = { onNavigate(Screen.ReceivedLog) }
                )
                Screen.Search -> SearchScreen(
                    onOpenKanji = { ch -> onNavigate(Screen.KanjiDetail(ch)) }
                )
                Screen.Library -> LibraryScreen()
                Screen.Kanji -> KanjiGridScreen(
                    onOpenKanji = { ch -> onNavigate(Screen.KanjiDetail(ch)) }
                )
                Screen.History -> HistoryScreen(
                    historyState = historyState,
                    onNavigateToDetail = { id -> onNavigate(Screen.HistoryDetail(id)) }
                )
                Screen.Settings -> SettingsScreen(
                    onOpenAnkiSettings = { onNavigate(Screen.AnkiSettings) },
                    onOpenColorSettings = { onNavigate(Screen.ColorSettings) },
                    onOpenOcrSettings = { onNavigate(Screen.OcrSettings) },
                    onOpenTranslationSettings = { onNavigate(Screen.TranslationSettings) },
                    onOpenInputSettings = { onNavigate(Screen.InputSettings) },
                    onOpenDictionarySettings = { onNavigate(Screen.DictionarySettings) },
                    onOpenHistorySettings = { onNavigate(Screen.HistorySettings) },
                    onOpenAccessibilitySettings = onOpenAccessibilitySettings
                )
                else -> NowScreen()
            }

            if (isLandscape) {
                FloatingNavPill(
                    currentScreen = currentScreen,
                    onNavigate = onNavigate,
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(16.dp)
                )
            }
        }
    }
}

@Composable
private fun DestIcon(dest: TopDest, selected: Boolean) {
    when {
        dest.iconDrawable != null ->
            Icon(
                painter = painterResource(id = dest.iconDrawable),
                contentDescription = dest.label
            )
        else -> {
            val icon = if (selected) dest.iconSelected else dest.iconUnselected
            icon?.let { Icon(it, contentDescription = dest.label) }
        }
    }
}

@Composable
private fun FloatingNavPill(
    currentScreen: Screen,
    onNavigate: (Screen) -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(50),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        tonalElevation = 6.dp,
        shadowElevation = 6.dp
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            TOP_DESTINATIONS.forEach { dest ->
                PillNavItem(
                    selected = currentScreen == dest.screen,
                    onClick = { onNavigate(dest.screen) }
                ) { tint ->
                    when {
                        dest.iconDrawable != null -> Icon(
                            painter = painterResource(id = dest.iconDrawable),
                            contentDescription = dest.label,
                            tint = tint
                        )
                        else -> {
                            val icon = if (currentScreen == dest.screen) dest.iconSelected else dest.iconUnselected
                            icon?.let { Icon(it, contentDescription = dest.label, tint = tint) }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PillNavItem(
    selected: Boolean,
    onClick: () -> Unit,
    icon: @Composable (tint: Color) -> Unit
) {
    val bg = if (selected) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent
    val fg = if (selected) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurfaceVariant
    Box(
        modifier = Modifier
            .size(44.dp)
            .clip(CircleShape)
            .background(bg),
        contentAlignment = Alignment.Center
    ) {
        IconButton(onClick = onClick, modifier = Modifier.size(44.dp)) {
            icon(fg)
        }
    }
}
