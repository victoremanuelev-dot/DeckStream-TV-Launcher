package tv.own.owntv

import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import androidx.room.useWriterConnection
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.koin.android.ext.android.get
import org.koin.android.ext.android.inject
import org.koin.androidx.compose.koinViewModel
import org.koin.androidx.viewmodel.ext.android.viewModel
import tv.own.owntv.core.database.DatabaseUpgrade
import tv.own.owntv.core.util.Perf
import tv.own.owntv.core.launcher.LauncherDeepLink
import tv.own.owntv.features.profiles.ProfileGate
import tv.own.owntv.features.profiles.ProfileGateSessionViewModel
import tv.own.owntv.features.profiles.ProfilesViewModel
import tv.own.owntv.features.setup.Onboarding
import tv.own.owntv.features.shell.OwnTVShell
import tv.own.owntv.features.shell.ShellViewModel
import tv.own.owntv.ui.theme.BlurredBackdrop
import tv.own.owntv.ui.theme.LocalBackground
import tv.own.owntv.ui.theme.LocalBlurredBackdrop
import tv.own.owntv.ui.theme.LocalGlass
import tv.own.owntv.ui.theme.LocalUiFontScaleFactor
import tv.own.owntv.ui.theme.OwnTVTheme
import tv.own.owntv.core.theme.UiFontScale
import tv.own.owntv.core.theme.UiZoom

open class MainActivity : ComponentActivity() {
    companion object {
        private const val TAG = "OwnTVHome"
        private const val DB_PROBE_TIMEOUT_MS = 5_000L
        private const val SPLASH_TIMEOUT_MS = 2_000L
        private const val STARTUP_SETTLE_TIMEOUT_MS = 3_000L
    }

    @Volatile
    private var contentReady = false

    @Volatile
    private var startupSettled = false
    private var shellStarted = false

    private val player: tv.own.owntv.player.OwnTVPlayer by inject()
    private val engines: tv.own.owntv.player.PlaybackEngines by inject()
    private val visibility: tv.own.owntv.core.player.PlaybackVisibilityWatch by inject()
    private val handOff: tv.own.owntv.features.pip.AppHandOff by inject()
    private val shellViewModel: ShellViewModel by viewModel()
    private val localeStore: tv.own.owntv.core.i18n.LocaleStore by inject()
    private var pendingDeepLink by mutableStateOf<LauncherDeepLink?>(null)

    override fun attachBaseContext(newBase: android.content.Context) {
        val tag = tv.own.owntv.core.i18n.LocaleStore.from(newBase).readBlocking()
        super.attachBaseContext(tv.own.owntv.core.i18n.AppLocale.wrap(newBase, tag))
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        pendingDeepLink = LauncherDeepLink.parse(intent.data)
        Log.d(TAG, "onNewIntent deepLinkHost=${intent.data?.host} deepLinkType=${pendingDeepLink?.javaClass?.simpleName ?: "none"}")
    }

    private val onVisibility: (Boolean) -> Unit = { visible ->
        if (visible) shellViewModel.afterSealCheck { engines.onAppForegrounded() }
        else { shellViewModel.relockCategories(); engines.onAppBackgrounded() }
    }

    override fun onStop() {
        super.onStop()
        if (!shellStarted) return
        if (!isChangingConfigurations) visibility.activityStopped()
        handOff.onActivityStopped()
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    override fun onDestroy() {
        if (shellStarted) visibility.removeListener(onVisibility)
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        if (!shellStarted) return
        handOff.onActivityResumed()
    }

    override fun startActivity(intent: Intent, options: Bundle?) {
        tv.own.owntv.features.pip.startAsHandOff(intent) { super.startActivity(it, options) }
    }

    override fun onStart() {
        super.onStart()
        if (!shellStarted) return
        visibility.activityStarted()
        shellViewModel.checkAutoRefresh(includeStartup = false)
    }

    private fun probeDatabase(): String? {
        var error: String? = null
        val worker = Thread {
            runCatching {
                kotlinx.coroutines.runBlocking {
                    get<tv.own.owntv.core.database.OwnTVDatabase>().useWriterConnection { }
                }
            }.onFailure { error = it.message ?: it.javaClass.simpleName }
        }
        worker.start()
        worker.join(DB_PROBE_TIMEOUT_MS)
        if (error != null) Log.e(TAG, "database probe failed: $error")
        return error
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        val splash = installSplashScreen()
        super.onCreate(savedInstanceState)
        val splashDeadline = SystemClock.uptimeMillis() + SPLASH_TIMEOUT_MS
        var readyAt = 0L
        splash.setKeepOnScreenCondition {
            val now = SystemClock.uptimeMillis()
            if (DatabaseUpgrade.running.value) return@setKeepOnScreenCondition false
            if (!contentReady) return@setKeepOnScreenCondition now < splashDeadline
            if (readyAt == 0L) readyAt = now
            !startupSettled && now < readyAt + STARTUP_SETTLE_TIMEOUT_MS
        }
        pendingDeepLink = LauncherDeepLink.parse(intent.data)
        Log.d(TAG, "onCreate deepLinkHost=${intent.data?.host} deepLinkType=${pendingDeepLink?.javaClass?.simpleName ?: "none"}")
        val dbError = probeDatabase()
        if (dbError != null) {
            contentReady = true
            startupSettled = true
            setContent {
                tv.own.owntv.features.recovery.DatabaseRecoveryScreen(
                    message = dbError,
                    onRetry = { recreate() },
                    onGoBack = null,
                    onResetData = {
                        runCatching { deleteDatabase(tv.own.owntv.core.database.OwnTVDatabase.NAME) }
                        finishAffinity()
                    },
                )
            }
            return
        }
        tv.own.owntv.features.pip.PictureInPictureWindow.attach(this, get())
        addOnPictureInPictureModeChangedListener { if (it.isInPictureInPictureMode) shellViewModel.relockCategories() }
        visibility.addListener(onVisibility)
        shellStarted = true
        Perf.stamp("db-probed")
        setContent {
            @Suppress("RememberReturnType")
            remember { Perf.stamp("first-composition"); Unit }

            val migrating by DatabaseUpgrade.running.collectAsState()
            val showMigration by produceState(false, migrating) { value = false; if (migrating) { kotlinx.coroutines.delay(1_000); value = true } }
            if (migrating && showMigration) {
                tv.own.owntv.features.recovery.DatabaseMigrationScreen()
                return@setContent
            }

            val playing by player.isPlaying.collectAsStateWithLifecycle()
            val buffering by player.buffering.collectAsStateWithLifecycle()
            val failed by player.error.collectAsStateWithLifecycle()
            val keepAwake = (playing || buffering) && failed == null
            LaunchedEffect(keepAwake) {
                if (keepAwake) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }

            val viewModel: ShellViewModel = koinViewModel()
            val themeMode by viewModel.themeMode.collectAsStateWithLifecycle()
            val accent by viewModel.accent.collectAsStateWithLifecycle()
            val customAccent by viewModel.customAccent.collectAsStateWithLifecycle()
            val focusHighlight by viewModel.focusHighlight.collectAsStateWithLifecycle()
            val focusHighlightWidth by viewModel.focusHighlightWidth.collectAsStateWithLifecycle()
            val uiZoomPercent by viewModel.uiZoomPercent.collectAsStateWithLifecycle()
            val fontCustomization by viewModel.fontCustomization.collectAsStateWithLifecycle()
            val animationLevel by viewModel.animationLevel.collectAsStateWithLifecycle()
            LaunchedEffect(animationLevel) {
                if (android.os.Build.VERSION.SDK_INT >= 33) {
                    val still = animationLevel == tv.own.owntv.core.theme.AnimationLevel.OFF
                    splashScreen.setSplashScreenTheme(
                        if (still) stillLaunchTheme(tv.own.owntv.core.brand.AppIconSwitcher.applied(this@MainActivity)) else 0,
                    )
                }
            }
            val bgImagePath by viewModel.bgImagePath.collectAsStateWithLifecycle()
            val glassConfig by viewModel.glassConfig.collectAsStateWithLifecycle()
            val background by viewModel.backgroundConfig.collectAsStateWithLifecycle()
            val avatarId by viewModel.avatarId.collectAsStateWithLifecycle()
            val avatarPath by viewModel.avatarPath.collectAsStateWithLifecycle()
            val profileName by viewModel.profileName.collectAsStateWithLifecycle()
            val sourceSummary by viewModel.sourceSummary.collectAsStateWithLifecycle()
            val playlists by viewModel.playlists.collectAsStateWithLifecycle()
            val activePlaylistId by viewModel.activePlaylistId.collectAsStateWithLifecycle()
            val weather by viewModel.weather.collectAsStateWithLifecycle()
            val weatherFahrenheit by viewModel.weatherFahrenheit.collectAsStateWithLifecycle()
            val selectedSection by viewModel.selectedSection.collectAsStateWithLifecycle()
            val visibleSections by viewModel.visibleSections.collectAsStateWithLifecycle()
            val activeProfileId by viewModel.activeProfileId.collectAsStateWithLifecycle()
            val isOnline by viewModel.isOnline.collectAsStateWithLifecycle()

            val profilesVm: ProfilesViewModel = koinViewModel()
            val profileState by profilesVm.profileState.collectAsStateWithLifecycle()
            val profiles = (profileState as? tv.own.owntv.features.profiles.ProfileLoadState.Loaded)?.profiles.orEmpty()
            val profilesLoaded = profileState is tv.own.owntv.features.profiles.ProfileLoadState.Loaded
            val gateSession: ProfileGateSessionViewModel = koinViewModel()
            val authenticatedProfileId = gateSession.authenticatedProfileId
            val addingProfile = gateSession.addingProfile
            val switchProfileRequested = gateSession.switchProfileRequested
            val loadedProfileId = activeProfileId
            val activeProfileKnown = loadedProfileId != null &&
                (loadedProfileId < 0L || profiles.any { it.id == loadedProfileId })
            LaunchedEffect(loadedProfileId) {
                gateSession.invalidateIfNotProfile(loadedProfileId)
            }
            LaunchedEffect(loadedProfileId != null) {
                if (loadedProfileId != null) Perf.stamp("profile-id-loaded")
            }
            val shouldShowProfileGate = profilesLoaded && tv.own.owntv.features.profiles.profileGateRequired(profiles)
            val gateRequired = shouldShowProfileGate || switchProfileRequested
            val authenticatedForActiveProfile = loadedProfileId != null &&
                authenticatedProfileId == loadedProfileId
            val shellReady = tv.own.owntv.features.profiles.shellMayCompose(
                profileState = profileState,
                activeProfileId = loadedProfileId,
                authenticatedProfileId = authenticatedProfileId,
                gateRequired = gateRequired,
            )
            BackHandler(enabled = switchProfileRequested && !addingProfile) {
                gateSession.cancelSwitchProfileRequest(loadedProfileId)
            }
            LaunchedEffect(profilesLoaded) {
                if (profilesLoaded) Perf.stamp("profiles-loaded")
            }
            val destinationReady = loadedProfileId != null && profilesLoaded
            LaunchedEffect(destinationReady, shellReady) {
                if (destinationReady && !shellReady) startupSettled = true
            }
            LaunchedEffect(destinationReady) {
                if (destinationReady && !contentReady) {
                    contentReady = true
                    Perf.stamp("destination-ready")
                }
            }

            LaunchedEffect(activeProfileId) {
                if ((activeProfileId ?: -1L) >= 0L) viewModel.checkAutoRefresh(includeStartup = true)
            }

            OwnTVTheme(
                themeMode = themeMode,
                accent = accent,
                systemInDarkTheme = isSystemInDarkTheme(),
                customAccent = customAccent,
                focusHighlight = focusHighlight,
                focusBorderWidthDp = focusHighlightWidth,
                animationLevel = animationLevel,
                mainFontFamily = fontCustomization.mainFamily,
                popupFontFamily = fontCustomization.popupFamily,
                popupFontSizePercent = fontCustomization.popupFontSizePercent,
                popupSizePercent = fontCustomization.popupSizePercent,
            ) {
                val base = LocalDensity.current
                var rootSizePx by remember { mutableStateOf(Size.Zero) }
                val needsBackdropAssets = background.showsPicture
                val supportsFrostPyramid = true
                val blurred by produceState<BlurredBackdrop?>(
                    initialValue = null,
                    bgImagePath,
                    needsBackdropAssets,
                    supportsFrostPyramid,
                    rootSizePx,
                ) {
                    if (!needsBackdropAssets || rootSizePx.width <= 0f || rootSizePx.height <= 0f) {
                        value = null
                        return@produceState
                    }
                    val path = bgImagePath
                    value = produceBlurredBackdrop(path, rootSizePx, supportsFrostPyramid)
                }
                CompositionLocalProvider(
                    LocalDensity provides Density(
                        base.density * UiZoom.factor(uiZoomPercent),
                        base.fontScale * UiFontScale.factor(fontCustomization.sizePercent),
                    ),
                    LocalUiFontScaleFactor provides UiFontScale.factor(fontCustomization.sizePercent),
                    LocalGlass provides glassConfig,
                    LocalBlurredBackdrop provides blurred,
                    LocalBackground provides background,
                ) {
                    tv.own.owntv.core.i18n.LocalizedContent(localeStore) {
                        Box(
                            modifier = Modifier.fillMaxSize()
                                .background(tv.own.owntv.ui.theme.LocalStagePalette.current.page)
                                .onGloballyPositioned {
                                    rootSizePx = Size(it.size.width.toFloat(), it.size.height.toFloat())
                                },
                        ) {
                            if (background.showsPicture) BackgroundLayer(background, blurred)

                            Box(modifier = Modifier.fillMaxSize()) {
                                val profile = activeProfileId
                                when {
                                    profile == null || !profilesLoaded -> Unit
                                    addingProfile -> Onboarding(
                                        firstRun = false,
                                        onDone = { profileId -> gateSession.completeAddingProfile(profileId) },
                                        onCancel = { gateSession.cancelAddingProfile() },
                                        modifier = Modifier.fillMaxSize(),
                                    )
                                    profile < 0L -> Onboarding(
                                        firstRun = true,
                                        onDone = { profileId -> gateSession.authenticateProfile(profileId) },
                                        onCancel = {},
                                        modifier = Modifier.fillMaxSize(),
                                    )
                                    !activeProfileKnown -> Onboarding(
                                        firstRun = false,
                                        onDone = { profileId -> gateSession.authenticateProfile(profileId) },
                                        onCancel = {},
                                        modifier = Modifier.fillMaxSize(),
                                    )
                                    gateRequired && !authenticatedForActiveProfile -> ProfileGate(
                                        onEnter = { profileId -> gateSession.authenticateProfile(profileId) },
                                        onAddProfile = { gateSession.startAddingProfile() },
                                        modifier = Modifier.fillMaxSize(),
                                    )
                                    shellReady -> OwnTVShell(
                                        selectedSection = selectedSection,
                                        visibleSections = visibleSections,
                                        onSelectSection = viewModel::selectSection,
                                        themeMode = themeMode,
                                        uiZoomPercent = uiZoomPercent,
                                        onSetZoom = viewModel::setUiZoom,
                                        fontCustomization = fontCustomization,
                                        onSetFontCustomization = viewModel::setFontCustomization,
                                        avatarId = avatarId,
                                        onSetAvatar = viewModel::setAvatar,
                                        avatarPath = avatarPath,
                                        onSetCustomAvatar = { file -> viewModel.setCustomAvatar(file) },
                                        onClearCustomAvatar = viewModel::clearCustomAvatar,
                                        profileName = profileName,
                                        sourceSummary = sourceSummary,
                                        playlists = playlists,
                                        activePlaylistId = activePlaylistId,
                                        onSelectPlaylist = viewModel::setActivePlaylist,
                                        weatherInfo = weather,
                                        weatherFahrenheit = weatherFahrenheit,
                                        activeProfileId = activeProfileId,
                                        pendingDeepLink = pendingDeepLink,
                                        onDeepLinkConsumed = { pendingDeepLink = null },
                                        isOffline = !isOnline,
                                        onExitApp = { finish() },
                                        onStartupSettled = { startupSettled = true },
                                        onSwitchProfile = {
                                            tv.own.owntv.features.profiles.stopPlaybackForProfileGate(shellViewModel, engines)
                                            gateSession.requestSwitchProfile()
                                        },
                                        modifier = Modifier.fillMaxSize(),
                                    )
                                    else -> Unit
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@androidx.compose.runtime.Composable
private fun BackgroundLayer(background: tv.own.owntv.core.theme.BackgroundConfig, blurred: BlurredBackdrop?) {
    tv.own.owntv.ui.components.BackgroundPicture(background, blurred, Modifier.fillMaxSize())
}
