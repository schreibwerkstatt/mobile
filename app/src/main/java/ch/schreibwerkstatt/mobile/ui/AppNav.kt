package ch.schreibwerkstatt.mobile.ui

import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.toRoute
import ch.schreibwerkstatt.mobile.BuildConfig
import ch.schreibwerkstatt.mobile.R
import ch.schreibwerkstatt.mobile.ServiceLocator
import ch.schreibwerkstatt.mobile.data.repo.UnsecuredSave
import ch.schreibwerkstatt.mobile.ideen.IdeaLaunch
import ch.schreibwerkstatt.mobile.ui.books.BooksScreen
import ch.schreibwerkstatt.mobile.ui.components.ConfirmDialog
import ch.schreibwerkstatt.mobile.ui.components.UpdateDialog
import ch.schreibwerkstatt.mobile.ui.editor.EditorScreen
import ch.schreibwerkstatt.mobile.ui.history.HistoryScreen
import ch.schreibwerkstatt.mobile.ui.ideen.IdeeCaptureScreen
import ch.schreibwerkstatt.mobile.ui.ideen.IdeePlace
import ch.schreibwerkstatt.mobile.ui.ideen.IdeenListScreen
import ch.schreibwerkstatt.mobile.ui.pairing.PairingScreen
import ch.schreibwerkstatt.mobile.ui.research.ResearchCaptureScreen
import ch.schreibwerkstatt.mobile.ui.research.ResearchListScreen
import ch.schreibwerkstatt.mobile.ui.research.SharedResearch
import ch.schreibwerkstatt.mobile.ui.settings.SettingsScreen
import ch.schreibwerkstatt.mobile.ui.tree.TreeScreen


@Composable
fun AppNav(
    locator: ServiceLocator,
    sharedResearch: SharedResearch? = null,
    onSharedConsumed: (shareId: String) -> Unit = {},
    ideaLaunch: IdeaLaunch? = null,
    onIdeaLaunchConsumed: (launchId: String) -> Unit = {},
) {
    val navController = rememberNavController()
    val isPaired by locator.tokenStore.isPaired.collectAsStateWithLifecycle()

    // Start-Ziel nur einmal festlegen: ein Wechsel von isPaired darf den NavHost-Graphen
    // nicht neu aufbauen (Backstack/ViewModels gingen verloren). Pairing → Bücher läuft
    // über die onPaired-Navigation, Token-Verlust über den Effekt unten.
    val start: Any = remember { if (isPaired) BooksRoute else PairingRoute }

    // Token-Verlust (401 / Abmelden) → zurück zum Pairing, Backstack leeren.
    LaunchedEffect(isPaired) {
        if (!isPaired) {
            if (navController.currentDestination?.hasRoute<PairingRoute>() == true) return@LaunchedEffect
            navController.navigate(PairingRoute) {
                popUpTo(0) { inclusive = true }
                launchSingleTop = true
            }
        } else if (BuildConfig.SELF_UPDATE) {
            // Beim Start einmal still nach einem neuen Release prüfen (nur github-Flavor).
            locator.updateManager.checkOnLaunch()
        }
    }

    // Geteilter Inhalt (ACTION_SEND) → Capture-Screen. Nur wenn gekoppelt; kommt der
    // Share vor dem Pairing an, bleibt er im State und wird nachgeholt, sobald
    // isPaired true wird (Effekt läuft dann erneut).
    //
    // Jeder Share bekommt ein eigenes Formular (Route mit Share-Id) — auch wenn schon eines
    // offen ist; ein offenes «+»-Formular mit Eingaben bleibt darunter erhalten. Die zuletzt
    // geöffnete Share-Id überlebt Konfigurationswechsel, damit derselbe Share nicht doppelt
    // aufgeht.
    var openedShareId by rememberSaveable { mutableStateOf<String?>(null) }
    LaunchedEffect(sharedResearch, isPaired) {
        val share = sharedResearch ?: return@LaunchedEffect
        if (isPaired && share.id != openedShareId) {
            openedShareId = share.id
            navController.navigate(ResearchCaptureRoute(share = share.id))
        }
    }

    // Ideen-Einstieg von aussen (Shortcut, Kachel, Teilen) → Schnell-Erfassen. Wie beim
    // Recherche-Share: vor dem Pairing bleibt er liegen und wird danach nachgeholt, und
    // geteilter Text bekommt immer ein eigenes Formular — in ein schon offenes käme er
    // nicht hinein. Ohne Text (Shortcut, Kachel) genügt ein offenes.
    var openedIdeaId by rememberSaveable { mutableStateOf<String?>(null) }
    LaunchedEffect(ideaLaunch, isPaired) {
        if (!isPaired) openedIdeaId = null
        else if (ideaLaunch != null && ideaLaunch.id != openedIdeaId) {
            openedIdeaId = ideaLaunch.id
            navController.navigate(IdeeCaptureRoute(launch = ideaLaunch.id)) {
                launchSingleTop = ideaLaunch.text.isEmpty()
            }
        }
    }

    // Material-„Shared Axis X": Das Fade trägt den Wechsel, ein kleiner horizontaler
    // Versatz (~30dp) gibt nur die Richtung an (vorwärts/zurück). Kein Slide über die
    // volle Bildschirmbreite mehr — der wirkte zusammen mit dem Fade unruhig.
    val slideDuration = 280
    val slidePx = with(LocalDensity.current) { 30.dp.roundToPx() }
    NavHost(
        navController = navController,
        startDestination = start,
        // Eigener Hintergrund, damit während der Übergänge (Fade) kein Window-Grund durchscheint.
        modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background),
        enterTransition = {
            slideInHorizontally(tween(slideDuration)) { slidePx } + fadeIn(tween(slideDuration))
        },
        exitTransition = {
            slideOutHorizontally(tween(slideDuration)) { -slidePx } + fadeOut(tween(slideDuration))
        },
        popEnterTransition = {
            slideInHorizontally(tween(slideDuration)) { -slidePx } + fadeIn(tween(slideDuration))
        },
        popExitTransition = {
            slideOutHorizontally(tween(slideDuration)) { slidePx } + fadeOut(tween(slideDuration))
        },
    ) {
        composable<PairingRoute> {
            PairingScreen(onPaired = {
                navController.navigate(BooksRoute) {
                    popUpTo(0) { inclusive = true }
                    launchSingleTop = true
                }
            })
        }

        composable<BooksRoute> { entry ->
            BooksScreen(
                onOpenBook = { book -> entry.ifResumed { navController.navigate(TreeRoute(book.id, book.name)) } },
                onOpenSettings = { entry.ifResumed { navController.navigate(SettingsRoute) } },
            )
        }

        composable<TreeRoute> { entry ->
            val (bookId, title) = entry.toRoute<TreeRoute>()
            TreeScreen(
                bookId = bookId,
                bookTitle = title,
                onBack = { entry.ifResumed { navController.navigateUp() } },
                onOpenPage = { pageId, pageName ->
                    entry.ifResumed { navController.navigate(EditorRoute(bookId, pageId, pageName)) }
                },
                onOpenHistory = { pageId, pageName ->
                    entry.ifResumed { navController.navigate(HistoryRoute(bookId, pageId, pageName)) }
                },
                onOpenResearch = { entry.ifResumed { navController.navigate(ResearchRoute(bookId, title)) } },
                onOpenIdeen = { entry.ifResumed { navController.navigate(IdeenRoute(bookId, title)) } },
            )
        }

        composable<EditorRoute> { entry ->
            val (bookId, pageId, title) = entry.toRoute<EditorRoute>()
            EditorScreen(
                bookId = bookId,
                pageId = pageId,
                pageTitle = title.ifBlank { stringResource(R.string.editor_page_fallback_title) },
                onBack = { entry.ifResumed { navController.navigateUp() } },
                onOpenHistory = { historyPageId, pageName ->
                    entry.ifResumed { navController.navigate(HistoryRoute(bookId, historyPageId, pageName)) }
                },
                onOpenIdeen = { ideenPageId, pageName ->
                    entry.ifResumed { navController.navigate(IdeenRoute(bookId, "", ideenPageId, pageName)) }
                },
                // Wisch zum Nachbar-Abschnitt ersetzt den aktuellen Editor statt ihn zu
                // stapeln — sonst führt Zurück durch jeden durchgeblätterten Abschnitt.
                // Der Schliess-Save des alten Editors läuft wie bei Zurück im onDispose
                // (applicationScope).
                onNavigateToPage = { targetPageId, pageName ->
                    entry.ifResumed {
                        navController.navigate(EditorRoute(bookId, targetPageId, pageName)) {
                            popUpTo<EditorRoute> { inclusive = true }
                        }
                    }
                },
            )
        }

        composable<HistoryRoute> { entry ->
            val (bookId, pageId, title) = entry.toRoute<HistoryRoute>()
            HistoryScreen(
                pageId = pageId,
                pageTitle = title,
                onBack = { entry.ifResumed { navController.navigateUp() } },
                // Ergebnis eines Netzwerk-Aufrufs, kein Klick: nur prüfen, dass der Verlauf
                // noch oben liegt (RESUMED wäre zu streng, wenn die App kurz im Hintergrund war).
                onRestored = { restoredPageId -> if (navController.currentBackStackEntry == entry) {
                    navController.popBackStack()
                    // Kam der Verlauf aus dem Editor derselben Seite, diesen alten Eintrag
                    // ebenfalls entfernen — sonst liegt die Seite doppelt im Backstack und
                    // Zurück führt auf den veralteten Stand statt in den Baum. Er wird dabei
                    // nicht neu komponiert, löst also keinen Schliess-Save aus.
                    val below = navController.currentBackStackEntry
                    if (below?.destination?.hasRoute<EditorRoute>() == true &&
                        below.toRoute<EditorRoute>().pageId == restoredPageId
                    ) {
                        navController.popBackStack()
                    }
                    navController.navigate(EditorRoute(bookId, restoredPageId, title))
                } },
            )
        }

        composable<SettingsRoute> { entry ->
            SettingsScreen(
                onBack = { entry.ifResumed { navController.navigateUp() } },
                onSignedOut = { /* isPaired-LaunchedEffect navigiert automatisch */ },
            )
        }

        composable<ResearchRoute> { entry ->
            val (bookId, title) = entry.toRoute<ResearchRoute>()
            ResearchListScreen(
                bookId = bookId,
                bookTitle = title,
                onBack = { entry.ifResumed { navController.navigateUp() } },
                onAdd = { addBookId -> entry.ifResumed { navController.navigate(ResearchCaptureRoute(addBookId)) } },
            )
        }

        composable<ResearchCaptureRoute> { entry ->
            val route = entry.toRoute<ResearchCaptureRoute>()
            val shareId = route.share
            // Nur das Formular dieses Shares bekommt dessen Vorbelegung.
            val payload = sharedResearch?.takeIf { shareId.isNotEmpty() && it.id == shareId }
            ResearchCaptureScreen(
                shared = payload,
                preselectBookId = route.bookId.orNullId(),
                // Auch nach dem (asynchronen) Speichern: nur den eigenen Eintrag schliessen.
                onDone = { if (navController.currentBackStackEntry == entry) {
                    if (shareId.isNotEmpty()) onSharedConsumed(shareId)
                    if (navController.previousBackStackEntry != null) {
                        navController.popBackStack()
                    } else {
                        // Share-Kaltstart: kein Backstack → auf die Bücher-Liste.
                        navController.navigate(BooksRoute) {
                            popUpTo(0) { inclusive = true }
                        }
                    }
                } },
            )
        }

        composable<IdeenRoute> { entry ->
            val route = entry.toRoute<IdeenRoute>()
            IdeenListScreen(
                bookId = route.bookId,
                bookTitle = route.title,
                sectionId = route.pageId.orNullId(),
                sectionName = route.pageName,
                onBack = { entry.ifResumed { navController.navigateUp() } },
                onAdd = { addBookId, section ->
                    entry.ifResumed {
                        navController.navigate(
                            IdeeCaptureRoute(addBookId, section?.id ?: NO_ID, section?.name.orEmpty())
                        )
                    }
                },
            )
        }

        composable<IdeeCaptureRoute> { entry ->
            val route = entry.toRoute<IdeeCaptureRoute>()
            IdeeCaptureScreen(
                preselectBookId = route.bookId.orNullId(),
                // Nur das Formular dieses Einstiegs bekommt dessen Text.
                initialText = ideaLaunch?.takeIf { it.id == route.launch }?.text.orEmpty(),
                initialPlace = route.pageId.orNullId()?.let { IdeePlace.Page(it, route.pageName) } ?: IdeePlace.Book,
                onDone = {
                    if (navController.currentBackStackEntry == entry) {
                        if (route.launch.isNotEmpty()) onIdeaLaunchConsumed(route.launch)
                        if (!navController.popBackStack()) {
                            navController.navigate(BooksRoute) { popUpTo(0) { inclusive = true } }
                        }
                    }
                },
            )
        }
    }

    UnsecuredSaveHost(locator)

    // Update-Dialog über allen Screens (Auto-Check beim Start + manueller Check in Settings).
    // Nur im github-Flavor; im Play-Build ist SELF_UPDATE eine Compile-Zeit-Konstante `false`,
    // sodass R8 den gesamten Update-Pfad aus dem Artefakt wirft.
    if (BuildConfig.SELF_UPDATE) {
        UpdateHost(locator)
    }
}

/**
 * Führt [block] nur aus, solange dieser Eintrag RESUMED ist. Fängt Doppel-Taps und
 * Klicks während einer laufenden Übergangs-Animation ab, die sonst doppelt
 * navigieren bzw. mehr als einen Eintrag poppen (bis hin zum leeren Backstack).
 */
private inline fun NavBackStackEntry.ifResumed(block: () -> Unit) {
    if (lifecycle.currentState == Lifecycle.State.RESUMED) block()
}

/**
 * Ein Text liess sich beim Verlassen des Editors nirgends ablegen. App-weit, weil der Editor
 * dann schon geschlossen ist. Weggetippt kommt der Hinweis erst beim nächsten Text wieder.
 */
@Composable
private fun UnsecuredSaveHost(locator: ServiceLocator) {
    val saves by locator.repository.unsecuredSaves.collectAsStateWithLifecycle(emptyList())
    var dismissed by remember { mutableStateOf(emptySet<UnsecuredSave>()) }
    val save = saves.firstOrNull { it !in dismissed } ?: return
    ConfirmDialog(
        title = stringResource(R.string.save_unsecured_title),
        text = stringResource(
            R.string.save_unsecured_text,
            save.name?.takeIf { it.isNotBlank() } ?: stringResource(R.string.editor_page_fallback_title),
        ),
        confirmLabel = stringResource(R.string.action_retry),
        onConfirm = { locator.syncCoordinator.retryUnsecured() },
        onDismiss = { dismissed = dismissed + save },
        dismissOnClickOutside = false,
    )
}

/** Sammelt den Update-State und zeigt den Dialog. Nur aus dem github-Flavor erreichbar. */
@Composable
private fun UpdateHost(locator: ServiceLocator) {
    val updateState by locator.updateManager.state.collectAsStateWithLifecycle()
    UpdateDialog(
        state = updateState,
        onDownload = {
            (updateState as? ch.schreibwerkstatt.mobile.update.UpdateState.Available)?.let {
                locator.updateManager.download(it.release)
            }
        },
        onRetryInstall = { locator.updateManager.retryInstall() },
        onOpenPermissionSettings = { locator.updateManager.openInstallPermissionSettings() },
        onDismiss = { locator.updateManager.dismiss() },
    )
}
