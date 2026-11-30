package com.gios.brightmarket

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import androidx.core.content.ContextCompat
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.lifecycle.lifecycleScope
import com.gios.brightmarket.data.AdbSetup
import com.gios.brightmarket.data.App
import com.gios.brightmarket.data.Focus
import com.gios.brightmarket.data.Followed
import com.gios.brightmarket.data.Index
import com.gios.brightmarket.data.Installed
import com.gios.brightmarket.data.InstalledVersions
import com.gios.brightmarket.data.Nightly
import com.gios.brightmarket.data.Obtainium
import com.gios.brightmarket.data.Pulse
import com.gios.brightmarket.data.Signer
import com.gios.brightmarket.data.Sort
import com.gios.brightmarket.data.Tracked
import com.gios.brightmarket.data.Version
import com.gios.brightmarket.data.target
import com.gios.brightmarket.install.Installer
import com.gios.brightmarket.update.AutoUpdate
import com.gios.brightmarket.ui.*
import com.gios.light.common.report.LightReport
import com.gios.light.common.report.ReportOverlay
import com.gios.light.common.report.Trouble
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {

    private var apps by mutableStateOf<List<App>>(emptyList())
    private var loading by mutableStateOf(true)
    /** The one tracked repo being re-checked right now, if any. */
    private var refreshingRepo by mutableStateOf<String?>(null)
    private var error by mutableStateOf<String?>(null)
    private var sort by mutableStateOf(Sort.UPDATED)
    private var selected by mutableStateOf<App?>(null)
    private var tabIndex by mutableStateOf(0)
    private var query by mutableStateOf("")
    private var category by mutableStateOf(Index.ALL)
    private var installed by mutableStateOf<Map<String, Long>>(emptyMap())

    private var onboarded by mutableStateOf(false)
    private var focusMode by mutableStateOf(false)

    /**
     * The channel an app falls back to when nobody has chosen one for it.
     *
     * Kept as a default rather than removed: it is what the Settings switch has
     * always meant, and turning it off must not silently discard a per-app
     * opt-in. The per-app choices live in [Nightly].
     */
    private var nightly by mutableStateOf(false)

    /** Whether this phone is counted in the catalogue's install figures. */
    private var pulse by mutableStateOf(true)

    /** Whether updates install by themselves. See [AutoUpdate]. */
    private var autoUpdate by mutableStateOf(false)
    private var autoUpdateLast by mutableStateOf<String?>(null)
    /** The one-time "turn on automatic updates?" screen, until it is answered. */
    private var askAutoUpdate by mutableStateOf(false)

    /**
     * Explicit per-app channel choices, held in state so the pages recompose.
     *
     * Read once into memory: the browse list draws the whole catalogue, and a
     * SharedPreferences lookup inside a row would run on every recomposition of
     * every row.
     */
    private var nightlyChoices by mutableStateOf<Map<String, Boolean>>(emptyMap())

    private var progress by mutableStateOf<Installer.Progress?>(null)

    /**
     * Progress keyed by package. "Update all" runs several installs and one
     * shared field would make every row show whichever reported last.
     */
    private var progressFor by mutableStateOf<Map<String, Installer.Progress>>(emptyMap())

    /**
     * Fires when a package is added or replaced anywhere on the phone.
     *
     * onResume alone was not enough. Returning from the system installer dialog
     * resumes this activity, but the install itself finishes a moment later, so
     * the package manager still reported the app as absent and it never moved
     * into the installed section. This is the authoritative signal, and it also
     * catches installs that complete while the app is in the foreground.
     */
    private val packageWatcher = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            refreshInstalled()
            refreshTracked()
        }
    }

    /** A package named by a QR link, opened once the index has loaded. */
    private var pendingPkg: String? = null

    private var scanning by mutableStateOf(false)
    /** The plus menu. Distinct from [scanning]: the camera is one route off it. */
    private var adding by mutableStateOf(false)
    private var addText by mutableStateOf("")
    private var addPrerelease by mutableStateOf(false)
    private var trackedRows by mutableStateOf<List<TrackedRow>>(emptyList())
    private var followed by mutableStateOf<Set<String>>(emptySet())

    /**
     * True only for a refresh the user asked for.
     *
     * A refresh that finds nothing new changes nothing on screen, which is
     * indistinguishable from the button not working. The startup fetch must
     * stay silent though -- announcing it would be noise on every launch.
     */
    private var manualRefresh = false

    /**
     * Set when the refresh came from one app's page rather than the top bar, so
     * the toast can speak about that app instead of counting the catalogue.
     */
    private var refreshOnlyPkg: String? = null

    private val pickExport = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        lifecycleScope.launch {
            val text = withContext(Dispatchers.IO) {
                contentResolver.openInputStream(uri)?.bufferedReader()?.readText()
            }
            if (text == null) {
                toast("Couldn't read that file.")
                return@launch
            }
            val entries = runCatching { Obtainium.parse(text) }.getOrElse {
                toast("That doesn't look like an Obtainium export.")
                return@launch
            }
            if (entries.isEmpty()) {
                toast("No apps found in that file.")
                return@launch
            }
            val result = Obtainium.match(entries, apps)

            // Actually keep the ones BrightMarket doesn't index. Reporting a
            // count and dropping them made this a migration that only looked
            // finished: someone replacing Obtainium would have quietly stopped
            // getting updates for everything it was watching.
            // Follow the ones BrightMarket DOES index. Matching them was
            // previously invisible: the Updates tab only listed what
            // PackageManager reported, so anything not already on the phone
            // went nowhere and the import looked like it had skipped them.
            val nowFollowed = Followed.add(this@MainActivity, result.matched.map { it.pkg })
            followed = Followed.all(this@MainActivity)

            val toTrack = Obtainium.trackable(result.unmatched)
            val existing = Tracked.all(this@MainActivity)
            val merged = (existing + toTrack).distinctBy { it.repo.lowercase() }
            val added = merged.size - existing.size
            if (added > 0) Tracked.save(this@MainActivity, merged)

            // An entry with no GitHub repo has no update source, so it cannot be
            // tracked at all. Say so rather than letting it vanish into the gap
            // between the two numbers.
            val unusable = result.unmatched.size - toTrack.size

            toast(
                buildString {
                    append("Imported ${entries.size}: ")
                    append("${result.matched.size} in BrightMarket")
                    if (nowFollowed > 0) append(" ($nowFollowed new)")
                    if (added > 0) append(", $added now tracked")
                    if (unusable > 0) append(", $unusable with no GitHub repo skipped")
                }
            )
            refreshTracked()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Shake to report, from light-common: the same gesture and the same
        // light-reports repo every other app in the portfolio uses.
        LightReport.install(
            context = this,
            appName = "BrightMarket",
            label = "market",
            // No key on the phone: reports queue until light-common 1.11.0, which posts them to the report relay.
            token = "",
        )

        // Registered for the activity's whole life, not just while resumed.
        // The system installer is a full activity, so BrightMarket is STOPPED
        // for the entire install -- a receiver tied to the resumed state gets
        // unregistered at precisely the moment the package broadcast fires,
        // which is why the installed list still wasn't updating.
        ContextCompat.registerReceiver(
            this,
            packageWatcher,
            IntentFilter().apply {
                addAction(Intent.ACTION_PACKAGE_ADDED)
                addAction(Intent.ACTION_PACKAGE_REPLACED)
                addAction(Intent.ACTION_PACKAGE_REMOVED)
                // Without the data scheme these are never delivered at all:
                // package broadcasts carry a package: URI, and a filter with no
                // scheme matches none of them.
                addDataScheme("package")
            },
            // targetSdk 35 requires an explicit export flag on runtime
            // receivers. These are protected system broadcasts -- nothing
            // outside the system can send them -- so NOT_EXPORTED is right.
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )

        followed = Followed.all(this)
        onboarded = Focus.onboarded(this)
        focusMode = Focus.enabled(this)
        nightly = Focus.nightly(this)
        pulse = Pulse.enabled(this)
        autoUpdate = AutoUpdate.enabled(this)
        askAutoUpdate = !autoUpdate && !AutoUpdate.asked(this)
        autoUpdateLast = AutoUpdate.summary(this)?.line()
        // Puts the schedule back if anything dropped it. Cheap: the work is unique.
        AutoUpdate.sync(this)
        nightlyChoices = Nightly.all(this)
        handleLink(intent)

        setContent {
            BrightMarketTheme {
                ReportOverlay()
                if (!onboarded) {
                    OnboardingScreen { focus ->
                        Focus.choose(this, focus)
                        focusMode = focus
                        onboarded = true
                    }
                    return@BrightMarketTheme
                }
                if (askAutoUpdate) {
                    AutoUpdatePromptScreen { on ->
                        if (on) AutoUpdate.setEnabled(this, true) else AutoUpdate.markAsked(this)
                        autoUpdate = on
                        askAutoUpdate = false
                        if (on) toast("Updates will install by themselves")
                    }
                    return@BrightMarketTheme
                }

                if (adding && !scanning) {
                    // Same reasoning as the scanner, minus the urgency: a top
                    // bar is the only way off, and the gesture should work.
                    BackHandler { adding = false }
                    Column(Modifier.fillMaxSize().background(Light.Background)) {
                        TopBar("ADD AN APP", onBack = { adding = false })
                        AddScreen(
                            text = addText,
                            onTextChange = { addText = it },
                            prerelease = addPrerelease,
                            onTogglePrerelease = { addPrerelease = !addPrerelease },
                            onSubmit = { text ->
                                adding = false
                                onScanned(text, addPrerelease)
                            },
                            onScan = { scanning = true },
                        )
                    }
                    return@BrightMarketTheme
                }

                if (scanning) {
                    // The system gesture has to work here. Without it the only
                    // exits were a small arrow at the top of a screen filled by
                    // a camera and, on this device, one the camera surface was
                    // drawing over -- so there was no way off at all.
                    BackHandler { scanning = false }
                    Column(
                        Modifier.fillMaxSize().background(Light.Background)
                    ) {
                        TopBar("SCAN", onBack = { scanning = false })
                        ScanScreen(
                            onScanned = { text ->
                                val prerelease = adding && addPrerelease
                                scanning = false
                                adding = false
                                onScanned(text, prerelease)
                            },
                            onCancel = { scanning = false },
                        )
                    }
                    return@BrightMarketTheme
                }

                val app = selected
                if (app != null) {
                    DetailScreen(
                        app = app,
                        installedVersionCode = installed[app.pkg],
                        target = targetOf(app),
                        // Built through Installed(...).updatable rather than
                        // compared by hand, so this page and the row that opened
                        // it can never disagree about the same app.
                        updatable = updatable(app),
                        progress = progress,
                        isSelf = app.pkg == packageName,
                        onInstall = { install(app) },
                        onUninstall = { uninstall(app.pkg) },
                        onBack = { selected = null },
                        // The left-hand side of "v1.22.40 -> v1.23.02" on the
                        // action bar. Named the same way the Updates tab names
                        // it, from the same two sources in the same order, so
                        // one page cannot call the installed build something
                        // the other one doesn't.
                        installedLabel = installed[app.pkg]?.let { code ->
                            Version.installedLabel(
                                InstalledVersions.get(this@MainActivity, app.pkg),
                                Installer.installedVersionName(this@MainActivity, app.pkg),
                                code,
                            )
                        },
                        // One app, not the whole catalog. For an indexed app the
                        // catalog is a single static file, so re-reading it is
                        // one request either way — what this saves is the walk
                        // through every tracked repo, which is a request each.
                        onRefresh = {
                            if (!loading) {
                                manualRefresh = true
                                refreshOnlyPkg = app.pkg
                                refresh()
                            }
                        },
                        refreshing = loading,
                        controlInstalled = AdbSetup.controlInstalled(this@MainActivity),
                        onActivateAdb = {
                            if (!AdbSetup.open(this@MainActivity, app)) {
                                toast("Couldn't open BrightControl.")
                            }
                        },
                        nightlyOn = nightlyOn(app.pkg),
                        // Null when there is no prerelease to switch to, so the
                        // row is absent rather than present and inert.
                        onToggleNightly = if (app.preview != null) {
                            { toggleNightly(app) }
                        } else null,
                        onOpenControl = {
                            // BrightControl is in the catalog, so the honest answer to "you
                            // need it" is its own page rather than a link somewhere else.
                            val control = apps.firstOrNull { it.pkg == AdbSetup.CONTROL_PKG }
                            if (control != null) selected = control
                            else toast("BrightControl isn't in the catalog right now.")
                        },
                        // Lite and full builds point at each other's pages, not at an
                        // install: each page has its own button and its own hash.
                        fullApp = Index.linked(apps, app.fullVersion),
                        fullInstalled = app.fullVersion.isNotBlank() &&
                            installed.containsKey(app.fullVersion),
                        onOpenFull = {
                            Index.linked(apps, app.fullVersion)?.let { selected = it; progress = null }
                        },
                        liteApp = Index.linked(apps, app.liteVersion),
                        onOpenLite = {
                            Index.linked(apps, app.liteVersion)?.let { selected = it; progress = null }
                        },
                    )
                    return@BrightMarketTheme
                }

                val (updates, upToDate, notInstalled) =
                    Index.partitionInstalled(
                        apps, installed, packageName, followed, ::nightlyOn,
                        versionNameOf = { Installer.installedVersionName(this@MainActivity, it) },
                        marketVersionOf = { InstalledVersions.get(this@MainActivity, it) },
                        signerOf = { Signer.of(this@MainActivity, it) },
                    )

                // Three destinations, which is the SDK's hard ceiling for a
                // bottom bar containing any text item.
                val tabs = if (focusMode) {
                    // No "Installed" tab: it rendered the same screen as Updates,
                    // so it was a duplicate of itself sitting in a bar that only
                    // allows three items.
                    listOf("Updates", "Settings")
                } else {
                    listOf("Browse", "Updates", "Settings")
                }
                val index = tabIndex.coerceIn(0, tabs.lastIndex)

                Column(Modifier.fillMaxSize().background(Light.Background)) {
                    TopBar(
                        "BRIGHTMARKET",
                        onAdd = {
                            addText = ""
                            addPrerelease = false
                            adding = true
                        },
                        onRefresh = {
                            if (!loading) {
                                manualRefresh = true
                                refresh()
                                refreshTracked()
                            }
                        },
                        refreshing = loading,
                    )

                    // BrightMarket's own update, on the first tab. Settings and the
                    // Updates tab (which already lists it) are left alone, except in
                    // Focus mode, where Updates *is* the first tab.
                    val selfUpdate = updates.firstOrNull { it.isSelf }
                    val firstTab = tabs[index] == "Browse" || (focusMode && tabs[index] == "Updates")
                    if (selfUpdate != null && firstTab) {
                        SelfUpdateBar(selfUpdate, progress) { install(selfUpdate.app) }
                    }

                    Column(Modifier.weight(1f)) {
                        when (tabs[index]) {
                        "Browse" -> BrowseScreen(
                            apps = Index.sort(Index.filter(apps, query, category), sort),
                            sort = sort,
                            query = query,
                            category = category,
                            categories = Index.categories(apps),
                            installed = installed,
                            installedVersionOf = {
                                InstalledVersions.get(this@MainActivity, it)
                                    ?: Installer.installedVersionName(this@MainActivity, it)
                            },
                            targetOf = ::targetOf,
                            updatableOf = ::updatable,
                            loading = loading,
                            error = error,
                            onQuery = { query = it },
                            onCategory = { category = it },
                            onSort = { sort = it },
                            onOpen = { selected = it; progress = null },
                        )

                        "Updates" -> UpdatesScreen(
                            updates = updates,
                            upToDate = upToDate,
                            notInstalled = notInstalled,
                            tracked = trackedRows,
                            progressFor = progressFor,
                            loading = loading,
                            focusMode = focusMode,
                            onUpdateAll = { updateAll(updates.map { it.app }) },
                            onOpen = { selected = it; progress = null },
                            onInstallTracked = ::installTracked,
                            onForgetTracked = ::forgetTracked,
                            onRefreshTracked = { row ->
                                refreshingRepo = row.repo
                                refreshTracked(only = row.repo, force = true)
                            },
                            onTogglePrerelease = ::togglePrerelease,
                            refreshingRepo = refreshingRepo,
                            onRemoveFollowed = { app ->
                                Followed.remove(this@MainActivity, app.pkg)
                                followed = Followed.all(this@MainActivity)
                            },
                        )

                        else -> SettingsScreen(
                            focusEnabled = focusMode,
                            nightly = nightly,
                            nightlyOverrides = nightlyChoices.size,
                            pulseEnabled = pulse,
                            pulseSample = { Pulse.preview(this@MainActivity, apps.associate { a -> a.pkg to a.signingPin }) },
                            onTogglePulse = {
                                val next = !pulse
                                Pulse.setEnabled(this@MainActivity, next)
                                pulse = next
                                toast(
                                    if (next) "Counting installs again"
                                    else "This phone is no longer counted"
                                )
                            },
                            autoUpdate = autoUpdate,
                            autoUpdateLast = autoUpdateLast,
                            onToggleAutoUpdate = {
                                val next = !autoUpdate
                                AutoUpdate.setEnabled(this@MainActivity, next)
                                autoUpdate = next
                                toast(
                                    if (next) "Updates will install by themselves"
                                    else "Updates will wait for you"
                                )
                            },
                            onToggleNightly = {
                                val next = !nightly
                                Focus.setNightly(this@MainActivity, next)
                                nightly = next
                                toast(
                                    if (next) "New apps default to nightly"
                                    else "New apps default to official releases"
                                )
                            },
                            onToggleFocus = {
                                // Only ON is reachable from here. Off is the QR.
                                Focus.setEnabled(this@MainActivity, true)
                                focusMode = true
                                tabIndex = 0
                            },
                            onScan = { scanning = true },
                            onImport = {
                                pickExport.launch(
                                    arrayOf("application/json", "text/plain", "*/*")
                                )
                            },
                        )
                    }
                }

                    BottomBar(tabs, index) { tabIndex = it }
                }
            }
        }
        refresh()
        refreshTracked()
    }

    /** QR links arrive while the app is already open far more often than not. */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleLink(intent)
    }

    override fun onResume() {
        super.onResume()
        // Belt and braces alongside the broadcast: cheap, and covers a return
        // from anywhere the receiver couldn't observe.
        refreshInstalled()
    }

    override fun onDestroy() {
        super.onDestroy()
        runCatching { unregisterReceiver(packageWatcher) }
    }

    /**
     * Act on a scanned `brightmarket://` link.
     *
     * BrightMarket never opens the camera. The phone already has a QR scanner
     * (Roll), and bundling CameraX plus a decoder here would duplicate it for
     * one screen — and require a camera permission this app has no other reason
     * to hold. Scanning with Roll fires this intent instead.
     */
    private fun handleLink(intent: Intent?) {
        val data = intent?.data?.toString() ?: return
        Focus.parseLink(data)?.let { handleLinkValue(it) }
    }

    private fun handleLinkValue(link: Focus.Link) {
        when (link) {
            is Focus.Link.OpenApp -> {
                // The index may not have loaded yet; remember it and open once
                // it has, rather than silently dropping the scan.
                val match = apps.firstOrNull { it.pkg == link.pkg }
                if (match != null) selected = match else pendingPkg = link.pkg
            }
            is Focus.Link.SetFocus -> {
                Focus.setEnabled(this, link.on)
                focusMode = link.on
                onboarded = true
                tabIndex = 0
                toast(if (link.on) "Focus mode on." else "Focus mode off.")
            }
        }
    }

    /**
     * Something to add, from the scanner or from the paste field beside it.
     *
     * Three shapes: a brightmarket:// link from the desktop catalog, a GitHub
     * repo URL — which is what makes this useful for apps nobody has submitted
     * — and a direct link to an .apk.
     */
    private fun onScanned(text: String, prerelease: Boolean) {
        val link = Focus.parseLink(text)
        if (link != null) {
            handleLinkValue(link)
            return
        }

        // A bare .apk URL installs once and is not tracked afterwards. Nothing
        // to track: a file on a web server has no releases to watch and no way
        // to say what it will be called next. Saying so at install time is
        // better than adding a row that would never update and look broken.
        if (looksLikeApkUrl(text)) {
            installFromUrl(text.trim())
            return
        }

        val entry = Tracked.entryFromInput(text, prerelease)
        if (entry == null) {
            toast("Not a BrightMarket link, a GitHub repo, or an .apk URL.")
            return
        }
        val repo = entry.repo
        if (apps.any { it.repo.equals(repo, ignoreCase = true) }) {
            // Already indexed: open it properly rather than tracking a duplicate
            // that would then update itself alongside the indexed copy.
            selected = apps.first { it.repo.equals(repo, ignoreCase = true) }
            return
        }
        val added = Tracked.add(this, entry)
        toast(if (added) "Tracking $repo" else "Already tracking $repo")
        refreshTracked()
    }

    /**
     * Hand the package to the system uninstaller.
     *
     * ACTION_DELETE rather than a PackageInstaller session: uninstalling needs
     * DELETE_PACKAGES, which is a system permission no sideloaded app can hold,
     * so the dialog is not a fallback here — it is the only route that exists.
     *
     * Nothing is done with the result. The package-removed broadcast registered
     * in onCreate is what refreshes the list, so the same code path handles an
     * uninstall from here and one done from LightOS settings.
     */
    @Suppress("DEPRECATION")
    private fun uninstall(pkg: String) {
        if (pkg == packageName) return

        // ACTION_DELETE first, then ACTION_UNINSTALL_PACKAGE. The second is
        // deprecated but is still what some builds route to, and trying both is
        // cheaper than being wrong on a device I can't test.
        val attempts = listOf(
            Intent(Intent.ACTION_DELETE, Uri.parse("package:$pkg")),
            Intent(Intent.ACTION_UNINSTALL_PACKAGE, Uri.parse("package:$pkg")),
        )
        for (intent in attempts) {
            if (runCatching { startActivity(intent); true }.getOrDefault(false)) return
        }
        // Said out loud rather than swallowed. A tap that does nothing and says
        // nothing is indistinguishable from a broken button, which is exactly
        // how this got reported the first time.
        toast("Couldn't open the uninstaller — remove $pkg from Settings")
    }

    /**
     * https and ending in .apk, ignoring any query string.
     *
     * http is refused rather than upgraded: an APK fetched over a connection
     * anyone on the network can rewrite is the one download where that matters
     * most, and there is no hash here to catch it — an unlisted APK has nothing
     * to check against. Silently upgrading to https would also lie about what
     * was asked for.
     */
    private fun looksLikeApkUrl(text: String): Boolean {
        val t = text.trim()
        if (!t.startsWith("https://", ignoreCase = true)) return false
        return t.substringBefore('?').substringBefore('#').endsWith(".apk", ignoreCase = true)
    }

    private fun installFromUrl(url: String) {
        val key = url
        guarded("install the APK at that address") {
            Installer.install(
                ctx = this@MainActivity,
                apkUrl = url,
                // No hash: nothing generated one. Same footing as a tracked
                // repo, and marked the same way in the list it lands in.
                expectedSha256 = null,
                // Only used to name the file in cacheDir. Empty would make it
                // ".apk" -- a hidden file, and the same one for every download.
                pkg = "direct-" + url.hashCode().toUInt().toString(16),
                onProgress = { p -> progressFor = progressFor + (key to p) },
                // Nothing to record. Tracked.setPkg keys on a repo, and there
                // isn't one here -- a file on a web server has no releases to
                // watch. The install still happens; it just isn't followed
                // afterwards, which is what the caller's comment says.
            )
            progressFor = progressFor - key
            refreshInstalled()
        }
    }

    private fun installTracked(row: TrackedRow) {
        val url = row.apkUrl ?: return
        guarded("install ${row.repo}") {
            val key = row.pkg ?: row.repo
            Installer.install(
                ctx = this@MainActivity,
                apkUrl = url,
                // No hash exists for an unlisted app; see Installer.install.
                expectedSha256 = null,
                pkg = row.pkg ?: "",
                // Recorded so the next check compares two release strings from
                // the same repo rather than a tag against a versionName.
                releaseVersion = row.version,
                onProgress = { p -> progressFor = progressFor + (key to p) },
                onIdentified = { id, _ ->
                    // A GitHub release doesn't say which package it installs, so
                    // this is the only moment we can find out -- and without it
                    // a tracked app can never be compared against what's on the
                    // phone, so it would never show an update.
                    if (row.pkg == null) Tracked.setPkg(this@MainActivity, row.repo, id)
                },
            )
            progressFor = progressFor - key
            refreshInstalled()
            refreshTracked()
        }
    }

    private fun togglePrerelease(row: TrackedRow) {
        val next = !row.prereleaseOn
        Tracked.setPrerelease(this, row.repo, next)
        // Flipped on screen straight away; the re-check fills in which build
        // that now means.
        trackedRows = trackedRows.map {
            if (it.repo.equals(row.repo, true)) it.copy(prereleaseOn = next) else it
        }
        refreshingRepo = row.repo
        refreshTracked(only = row.repo, force = true)
        toast(
            if (next) "${row.name} takes pre-releases"
            else "${row.name} takes official releases only"
        )
    }

    private fun forgetTracked(row: TrackedRow) {
        Tracked.remove(this, row.repo)
        refreshTracked()
        toast("Stopped tracking ${row.repo}")
    }

    /**
     * @param only re-check just this repo, leaving the other rows as they are.
     *   Each tracked repo costs its own GitHub request, so refreshing all of
     *   them to see whether one moved is the expensive way to ask a small
     *   question — and on a shared carrier IP it is how the hourly allowance
     *   gets spent.
     * @param force ignore the freshness window. Set when a person asked, never
     *   for an automatic check.
     */
    private fun refreshTracked(only: String? = null, force: Boolean = false) {
        guarded("check the tracked repositories for updates") {
            val all = Tracked.all(this@MainActivity)
            val entries = if (only == null) all else all.filter { it.repo.equals(only, true) }
            val rows = withContext(Dispatchers.IO) {
                entries.map { e ->
                    val outcome = Tracked.resolve(this@MainActivity, e, force = force)
                    val resolved = (outcome as? Tracked.Outcome.Ok)?.resolved
                    val pkg = e.pkg ?: resolved?.entry?.pkg
                    TrackedRow(
                        repo = e.repo,
                        name = e.name,
                        pkg = pkg,
                        version = resolved?.version,
                        apkUrl = resolved?.apkUrl,
                        installedVersionCode = pkg?.let {
                            Installer.installedVersionCode(this@MainActivity, it)
                        },
                        versionCode = resolved?.versionCode,
                        installedVersionName = pkg?.let {
                            Installer.installedVersionName(this@MainActivity, it)
                        },
                        installedByMarket = pkg?.let {
                            InstalledVersions.get(this@MainActivity, it)
                        },
                        prereleaseOn = e.prerelease,
                        isPrerelease = resolved?.prerelease == true,
                        status = when (outcome) {
                            is Tracked.Outcome.Ok -> null
                            is Tracked.Outcome.NoRelease -> "no APK in its releases"
                            is Tracked.Outcome.RateLimited -> {
                                val mins = ((outcome.resetEpochSeconds * 1000 -
                                    System.currentTimeMillis()) / 60000).coerceAtLeast(1)
                                // Both routes to GitHub are gone. Offer to report
                                // it: the person who can fix it is not holding
                                // this phone, and by the time they hear about it
                                // the exact codes are the whole story.
                                Trouble.record(
                                    "check ${e.repo} for updates",
                                    outcome.detail,
                                )
                                "GitHub rate limit — retry in ${mins}m"
                            }
                            is Tracked.Outcome.Unreachable -> {
                                Trouble.record(
                                    "check ${e.repo} for updates",
                                    outcome.detail,
                                )
                                "couldn't reach GitHub"
                            }
                        },
                    )
                }
            }
            // A scoped refresh replaces only the row it re-checked. Assigning
            // the whole list would drop every other tracked app off the screen.
            trackedRows = if (only == null) {
                rows
            } else {
                val fresh = rows.associateBy { it.repo.lowercase() }
                trackedRows.map { fresh[it.repo.lowercase()] ?: it }
            }
            refreshingRepo = null
        }
    }

    /**
     * Run something in the activity's scope so that a throw becomes a reported fault instead of a
     * dead app.
     *
     * ### Why every launch needed this
     *
     * "Sometimes fails and crashes when checking for an update." Every function this file reaches
     * into is careful — `Index.fetch` returns through `runCatching`, `Tracked.resolve` catches
     * `Exception` and falls back to its cache, `Installer.install` returns a `Result`,
     * `installedVersionCode` swallows `NameNotFoundException`, `shortDate` bounds its own
     * substrings. The gap was never in the callees. It was that seven bare `lifecycleScope.launch`
     * blocks sat on top of them, and an uncaught throw in a coroutine launched from a scope with no
     * handler goes straight to the default handler and takes the process with it. So the whole
     * update check was one missed guard away from a crash, anywhere, and the crash arrived with
     * nothing attached — which is why this could be described but not diagnosed.
     *
     * Wrapping the launches is the fix that does not depend on having found the one bad line. The
     * next occurrence names the exception class and its message in a report instead of killing the
     * app, and if there is a real bug underneath, that report is what finds it.
     *
     * `CancellationException` is rethrown. Swallowing it is how a coroutine that has been told to
     * stop carries on running against a destroyed activity, which trades a crash for something
     * harder to see.
     */
    private fun guarded(what: String, block: suspend () -> Unit) {
        lifecycleScope.launch {
            try {
                block()
            } catch (c: kotlinx.coroutines.CancellationException) {
                throw c
            } catch (t: Throwable) {
                Trouble.record(what, "${t::class.java.simpleName}: ${t.message}")
                // Every transient the launches own. A throw skips whatever line
                // would have cleared these, and a progress bar with nothing
                // behind it is worse than an error: it says work is happening.
                progress = null
                progressFor = emptyMap()
                loading = false
                manualRefresh = false
                refreshOnlyPkg = null
                refreshingRepo = null
                toast("Something went wrong. The report chip has the details.")
            }
        }
    }

    private fun refresh() {
        guarded("check for updates") {
            loading = true
            error = null
            runCatching { withContext(Dispatchers.IO) { Index.fetch(BuildConfig.INDEX_URL) } }
                .onSuccess {
                    apps = it
                    // The detail screen holds an App *instance*, not a package
                    // name, and re-fetching the index builds new ones. Without
                    // this the page you pressed refresh on kept rendering the
                    // version it was already showing -- so the one screen where
                    // the button had to change something was the one screen
                    // where it never did.
                    selected = selected?.let { open ->
                        it.firstOrNull { a -> a.pkg == open.pkg } ?: open
                    }
                    refreshInstalled()
                    // Anonymous install counting, scoped to the catalogue that
                    // just arrived. Sends nothing at all on the runs where
                    // nothing changed, which is nearly all of them.
                    Pulse.sync(this@MainActivity, it.associate { a -> a.pkg to a.signingPin })
                    pendingPkg?.let { pkg ->
                        selected = apps.firstOrNull { a -> a.pkg == pkg }
                        if (selected == null) toast("That app isn't in the index.")
                        pendingPkg = null
                    }
                    val only = refreshOnlyPkg
                    if (manualRefresh && only != null) {
                        // Asked about one app, so answer about one app. Counting
                        // the whole catalogue here told you a number you didn't
                        // ask for and left the actual question -- is THIS one
                        // out of date -- unanswered.
                        val app = it.firstOrNull { a -> a.pkg == only }
                        val onPhone = Installer.installedVersionCode(this@MainActivity, only)
                        // Built through Installed rather than calling
                        // Version.updateAvailable here, so the toast and the row
                        // can never disagree about the same app.
                        val state = if (app != null && onPhone != null) {
                            Installed(
                                app = app,
                                installedVersionCode = onPhone,
                                isSelf = app.pkg == packageName,
                                target = targetOf(app),
                                installedVersionName =
                                    Installer.installedVersionName(this@MainActivity, only),
                                installedByMarket =
                                    InstalledVersions.get(this@MainActivity, only),
                            )
                        } else {
                            null
                        }
                        toast(
                            when {
                                app == null -> "That app isn't in the index any more."
                                state == null ->
                                    "${Version.display(targetOf(app).version)} · not installed"
                                state.updatable ->
                                    "Update available · ${state.installedLabel} → " +
                                        Version.display(state.target.version)
                                else -> "Up to date · ${Version.display(state.target.version)}"
                            }
                        )
                    } else if (manualRefresh) {
                        // Say what the refresh FOUND, not merely that it ran.
                        // "Refreshed" alone leaves you no better informed than
                        // before you pressed it.
                        val (updates, _, _) =
                            Index.partitionInstalled(
                        apps, installed, packageName, followed, ::nightlyOn,
                        versionNameOf = { Installer.installedVersionName(this@MainActivity, it) },
                        marketVersionOf = { InstalledVersions.get(this@MainActivity, it) },
                        signerOf = { Signer.of(this@MainActivity, it) },
                    )
                        toast(
                            when (updates.size) {
                                0 -> "Up to date · ${apps.size} apps"
                                1 -> "1 update available"
                                else -> "${updates.size} updates available"
                            }
                        )
                    }
                }
                .onFailure {
                    error = "Couldn't reach the index. Check your connection."
                    if (manualRefresh) toast("Couldn't reach the index.")
                }
            manualRefresh = false
            refreshOnlyPkg = null
            loading = false
        }
    }

    /**
     * Which channel one app is on. The single answer every route asks.
     *
     * The bug this exists to stop: the detail page worked this out for itself
     * from the stable fields while `install()` resolved a target from the
     * channel, so on nightlies the page said INSTALLED about an app that had an
     * update, and the only working route was update-all -- which never asked the
     * page.
     */
    private fun nightlyOn(pkg: String): Boolean = nightlyChoices[pkg] ?: nightly

    /** The build [app]'s page will show and its button will install. */
    private fun targetOf(app: App) = app.target(nightlyOn(app.pkg))

    /** Whether [app] has an update on its own channel. One verdict, one place. */
    private fun updatable(app: App): Boolean {
        val code = installed[app.pkg] ?: return false
        return Installed(
            app = app,
            installedVersionCode = code,
            isSelf = app.pkg == packageName,
            target = targetOf(app),
            installedVersionName = Installer.installedVersionName(this, app.pkg),
            installedByMarket = InstalledVersions.get(this, app.pkg),
        ).updatable
    }

    private fun toggleNightly(app: App) {
        val next = !nightlyOn(app.pkg)
        // Written even when it matches the Settings default, on purpose: an app
        // somebody has decided about must not change channel later because the
        // default moved under it.
        Nightly.set(this, app.pkg, next)
        nightlyChoices = Nightly.all(this)
        toast(
            if (next) "${app.name} is on nightly builds"
            else "${app.name} is on official releases"
        )
    }

    private fun refreshInstalled() {
        installed = apps.mapNotNull { app ->
            Installer.installedVersionCode(this, app.pkg)?.let { app.pkg to it }
        }.toMap()
    }

    private fun install(app: App) {
        // Resolved here rather than passed in, so every route to an install --
        // the detail page, a row, update-all -- lands on the same build. Two
        // places deciding this independently is how a UI ends up promising a
        // nightly and installing stable.
        val t = targetOf(app)
        guarded("install ${app.pkg}") {
            Installer.install(
                ctx = this@MainActivity,
                apkUrl = t.apkUrl,
                expectedSha256 = t.sha256,
                pkg = app.pkg,
                signingPin = app.signingPin,
                releaseVersion = t.version,
                onProgress = { progress = it },
            ).onSuccess {
                progress = null
                // The broadcast is the reliable signal, but the session can also
                // complete without one on some builds; re-reading here costs a
                // package-manager query and closes that gap.
                refreshInstalled()
            }.onFailure {
                // There was no onFailure here at all, so a download that failed
                // left the progress bar on screen at whatever fraction it had
                // reached, with nothing moving and no way to dismiss it. A
                // failure is exactly when the bar has to come down.
                progress = null
                Trouble.record("install ${app.pkg}", "${it::class.java.simpleName}: ${it.message}")
                toast("Couldn't install ${app.name}.")
            }
        }
    }

    /**
     * Update several apps one at a time.
     *
     * Sequential on purpose: each install ends at the system confirmation
     * dialog, and parallel installs would stack those prompts with no
     * indication which app each belongs to.
     */
    private fun updateAll(targets: List<App>) {
        guarded("update every app that had one") {
            // Not named `installed`: that is the property refreshInstalled()
            // writes, and shadowing it here is how a counter and a map of
            // package versions end up looking like the same thing.
            var landed = 0
            var missed = 0
            // Self last: installing BrightMarket kills this process, so anything
            // queued behind it would never run. See Index.selfLast.
            val queue = Index.selfLast(targets, packageName)
            for (app in queue) {
                val t = targetOf(app)
                val ok = Installer.install(
                    ctx = this@MainActivity,
                    apkUrl = t.apkUrl,
                    expectedSha256 = t.sha256,
                    pkg = app.pkg,
                    signingPin = app.signingPin,
                    // Was omitted, so a batch update installed the new release
                    // and recorded nothing -- and the row it had just updated
                    // went on offering the same update, because the record of
                    // what we installed is the only exact input the comparison
                    // has. See InstalledVersions.
                    releaseVersion = t.version,
                    onProgress = { p -> progressFor = progressFor + (app.pkg to p) },
                    // The one line that makes this a queue rather than a burst.
                    // Without it every session was committed within the same
                    // few hundred milliseconds, each confirmation dialog
                    // launching over the last, and only the final one was ever
                    // answerable -- so "update all" updated one app.
                    awaitResult = true,
                ).isSuccess
                if (ok) landed++ else missed++
                progressFor = progressFor - app.pkg
                // Per app, not once at the end. A batch is exactly where the
                // process can die halfway through (self-update, low memory), and
                // the rows already done should read as done.
                refreshInstalled()
            }
            refreshInstalled()
            refreshTracked()
            toast(
                when {
                    missed == 0 && landed == 1 -> "Updated 1 app"
                    missed == 0 -> "Updated $landed apps"
                    landed == 0 -> "Nothing was updated"
                    else -> "Updated $landed of ${queue.size} — $missed didn't finish"
                }
            )
        }
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
}
