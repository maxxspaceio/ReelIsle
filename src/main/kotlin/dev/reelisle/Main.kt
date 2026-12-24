package dev.reelisle

import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.Path as UiPath
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.res.loadImageBitmap
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.isTraySupported
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import androidx.compose.ui.window.WindowPosition
import dev.reelisle.data.createRepository
import dev.reelisle.lan.createLanController
import dev.reelisle.ui.ReelIsleApp
import dev.reelisle.ui.ResizeEdge
import dev.reelisle.ui.WindowControls
import androidx.compose.foundation.window.WindowDraggableArea
import androidx.compose.ui.window.WindowPlacement
import dev.reelisle.ui.UiPrefs
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import kotlin.concurrent.thread

/**
 * ReelIsle desktop entry point.
 *
 * Args:
 *   --data-dir=<path>    index/cache directory (default ~/.reelisle)
 *   --add-root=<path>    add + scan a folder on startup (repeatable)
 *   --seed-demo[=<path>] same as --add-root; bare flag falls back to ~/Pictures
 */
fun main(args: Array<String>) {
    StartupTiming.mark("main")
    val options = parseArgs(args)
    val dataDir = options.dataDir
    Files.createDirectories(dataDir)

    // Single instance per data dir: a second copy would fight over the
    // database, LAN ports and tray icon.
    if (!acquireInstanceLock(dataDir)) {
        System.err.println("ReelIsle 已在运行（数据目录 $dataDir），本次启动退出")
        runCatching {
            javax.swing.JOptionPane.showMessageDialog(
                null, "ReelIsle 已在运行，请从系统托盘或任务栏打开。",
                "ReelIsle", javax.swing.JOptionPane.INFORMATION_MESSAGE,
            )
        }
        return
    }

    val repo = createRepository(dataDir)
    StartupTiming.mark("repository")
    val lan = createLanController(repo)

    if (options.seedRoots.isNotEmpty()) {
        thread(name = "reelisle-seed", isDaemon = true) {
            try {
                val existing = repo.roots().map { File(it.absPath).canonicalPath }.toSet()
                for (path in options.seedRoots) {
                    val dir = path.toFile()
                    if (!dir.isDirectory) continue
                    val root = if (dir.canonicalPath in existing) {
                        repo.roots().first { File(it.absPath).canonicalPath == dir.canonicalPath }
                    } else {
                        repo.addRoot(path)
                    }
                    repo.scanRoot(root.id)
                }
            } catch (e: Exception) {
                System.err.println("ReelIsle seed scan failed: ${e.message}")
            }
        }
    }
    // Daily automatic index backup (background; failure never blocks start).
    thread(name = "reelisle-auto-backup", isDaemon = true) {
        try { repo.maybeAutoBackup() } catch (e: Exception) {
            System.err.println("ReelIsle auto backup failed: ${e.message}")
        }
    }
    // Watching registers every subdirectory of every root
    // (Files.walk over the whole tree) — synchronous on the main
    // thread this delayed first window by seconds on large libraries
    // and was a first-launch stall contributor. Register in the
    // background; events missed during registration are caught by
    // the watcher's overflow/retry rescan.
    thread(name = "reelisle-watcher-start", isDaemon = true) {
        try {
            repo.startWatching()
            StartupTiming.mark("watcher-registered")
        } catch (e: Exception) {
            System.err.println("ReelIsle file watching unavailable: ${e.message}")
        }
    }

    UiPrefs.load(dataDir)
    // Probe the tray before promising close-to-tray: Compose support flag,
    // AWT SystemTray support, and a successfully created/validated icon.
    val trayProbe = probeTray()
    UiPrefs.trayAvailable = trayProbe.available
    UiPrefs.trayUnavailableReason = trayProbe.reason
    val initialNotice = if (!trayProbe.available && UiPrefs.closeToTray) {
        "系统托盘不可用（${trayProbe.reason ?: "未知原因"}），关闭窗口将直接退出应用；" +
            "设置中的「关闭到托盘」已禁用"
    } else {
        null
    }
    application {
        // Restore last window bounds, clamped into the current screen
        // work area (screen minus taskbar) so the window bottom is
        // never hidden behind the Windows taskbar: the 1440x900
        // default alone overflows a 1080p display at 125%/150%
        // scaling. No saved bounds => default size clamped into the
        // primary work area and centred there.
        val savedBounds = remember { UiPrefs.windowBounds() }
        val initialBounds = remember { initialWindowBounds(savedBounds) }
        val windowState = rememberWindowState(
            width = (initialBounds?.width
                ?: (savedBounds?.get(2) ?: 1440).coerceIn(960, 3840)).dp,
            height = (initialBounds?.height
                ?: (savedBounds?.get(3) ?: 900).coerceIn(620, 2160)).dp,
            position = if (initialBounds != null) {
                WindowPosition(initialBounds.x.dp, initialBounds.y.dp)
            } else if (savedBounds != null) {
                // AWT unavailable (headless): fixed-range fallback only.
                WindowPosition(
                    savedBounds[0].coerceIn(-200, 3840).dp,
                    savedBounds[1].coerceIn(0, 2160).dp,
                )
            } else WindowPosition.PlatformDefault,
        )
        var windowVisible by remember { mutableStateOf(true) }
        var trayNotice by remember { mutableStateOf(initialNotice) }
        var focusClearNonce by remember { mutableLongStateOf(0L) }

        fun exitApp() {
            try { UiPrefs.flush() } catch (e: Exception) { /* shutting down */ }
            try { lan.stop() } catch (e: Exception) { /* shutting down */ }
            try { repo.stopWatching() } catch (e: Exception) { /* shutting down */ }
            try { repo.close() } catch (e: Exception) { /* shutting down */ }
            exitApplication()
        }

        // System tray: closing the window only hides it. The LAN service
        // keeps whatever state the user left it in — closing to tray
        // never starts it implicitly.
        //
        // Hand-rolled AWT TrayIcon with a Swing JPopupMenu: both the
        // Compose Tray DSL menu and a hand-rolled AWT PopupMenu (even
        // with an explicit YaHei font) rendered Chinese as tofu boxes
        // on the real Windows device. Swing paints text itself with
        // CJK fallback, so the menu is Swing; see createTrayPopupMenu.
        if (trayProbe.available) AwtTray(
            onOpen = {
                windowVisible = true
                windowState.isMinimized = false
            },
            onExit = { exitApp() },
            onFailure = { reason ->
                UiPrefs.trayAvailable = false
                UiPrefs.trayUnavailableReason = reason
                trayNotice = "系统托盘不可用（$reason），关闭窗口将直接退出应用"
                windowVisible = true
            },
        )

        fun closeWindow() {
            if (UiPrefs.effectiveCloseToTray) {
                trayNotice = if (lan.running) {
                    "已最小化到托盘，局域网服务继续运行"
                } else {
                    "已最小化到托盘（局域网服务未启动，未自动开启）"
                }
                windowVisible = false
            } else {
                exitApp()
            }
        }

        val resizeAnchor = remember { ResizeAnchor() }

        Window(
            onCloseRequest = { closeWindow() },
            // No OS title bar: the app draws its own (logo + ReelIsle +
            // minimise / maximise / close at the top-right).
            undecorated = true,
            resizable = true,
            title = "ReelIsle",
            icon = remember { loadBrandIcon("icons/icon-256.png")?.let { BitmapPainter(it) } },
            state = windowState,
            visible = windowVisible,
        ) {
            androidx.compose.runtime.LaunchedEffect(Unit) {
                StartupTiming.mark("first-frame")
                StartupTiming.flush(dataDir)
            }
            // Clear stuck modifier state when the window loses focus.
            DisposableEffect(window) {
                window.minimumSize = java.awt.Dimension(960, 620)
                val listener = object : java.awt.event.WindowFocusListener {
                    override fun windowGainedFocus(e: java.awt.event.WindowEvent?) {}
                    override fun windowLostFocus(e: java.awt.event.WindowEvent?) {
                        focusClearNonce++
                        val b = window.bounds
                        UiPrefs.saveWindowBounds(b.x, b.y, b.width, b.height)
                        UiPrefs.flush()
                    }
                }
                window.addWindowFocusListener(listener)
                // DWM drop shadow for the undecorated window (the usual
                // borderless-window recipe: extend the DWM frame 1px
                // into the client area). Needs a realised HWND, so run
                // on shown and once immediately if already showing.
                val shadowListener = object : java.awt.event.ComponentAdapter() {
                    override fun componentShown(e: java.awt.event.ComponentEvent?) {
                        applyDwmShadow(window)
                    }
                }
                window.addComponentListener(shadowListener)
                if (window.isShowing) applyDwmShadow(window)
                onDispose {
                    window.removeWindowFocusListener(listener)
                    window.removeComponentListener(shadowListener)
                }
            }
            // Manual maximise into the screen work area. An undecorated
            // AWT frame maximised via WindowPlacement covers the whole
            // screen including the Windows taskbar; setting bounds to
            // the work area (screen minus taskbar insets) does not.
            var maximized by remember { mutableStateOf(false) }
            var restoreBounds by remember { mutableStateOf<java.awt.Rectangle?>(null) }
            fun toggleMaximize() {
                if (maximized) {
                    restoreBounds?.let { window.bounds = it }
                    maximized = false
                } else {
                    restoreBounds = window.bounds
                    val work = workAreaForWindow(window)
                    // Also cap OS-initiated maximisation (Win+Up / snap).
                    try { window.maximizedBounds = work } catch (e: Throwable) { /* hint only */ }
                    window.bounds = work
                    maximized = true
                }
            }
            ReelIsleApp(
                repo, lan,
                windowVisible = windowVisible,
                trayNotice = trayNotice,
                focusClearNonce = focusClearNonce,
                windowControls = WindowControls(
                    isMaximized = maximized ||
                        windowState.placement == WindowPlacement.Maximized,
                    onMinimize = { windowState.isMinimized = true },
                    onToggleMaximize = {
                        if (windowState.placement == WindowPlacement.Maximized) {
                            windowState.placement = WindowPlacement.Floating
                            maximized = false
                        } else {
                            toggleMaximize()
                        }
                    },
                    onClose = { closeWindow() },
                    // Official native window move (JBR/standard handler),
                    // anchored by the OS — no incremental setLocation.
                    dragArea = { content -> WindowDraggableArea { content() } },
                    onResizeStart = { resizeAnchor.start(window) },
                    onResizeDrag = { edge -> resizeAnchor.apply(window, edge) },
                    onResizeEnd = { edge -> resizeAnchor.finish(window, edge) },
                ),
            )
        }
    }
}

private data class TrayProbe(
    val available: Boolean,
    val reason: String?,
    val iconBitmap: ImageBitmap?,
)

/**
 * Verify the tray can actually be used: Compose flag + AWT support +
 * icon creation with sane dimensions. Any failure disables close-to-tray
 * (with a visible reason) instead of hiding the window irretrievably.
 */
private fun probeTray(): TrayProbe {
    // Compose's isTraySupported itself can throw UnsatisfiedLinkError on
    // systems missing AWT native libs (found in Xvfb audit run) — the
    // probe must never crash startup.
    val composeSupported = try {
        isTraySupported
    } catch (e: Throwable) {
        return TrayProbe(false, "系统托盘不可用：${e.javaClass.simpleName}", null)
    }
    if (!composeSupported) return TrayProbe(false, "当前平台不支持系统托盘", null)
    val awtSupported = try {
        java.awt.SystemTray.isSupported()
    } catch (e: Throwable) {
        false
    }
    if (!awtSupported) return TrayProbe(false, "系统托盘服务不可用", null)
    val bitmap = try {
        makeTrayIconBitmap()
    } catch (e: Throwable) {
        return TrayProbe(false, "托盘图标创建失败：${e.message ?: e.javaClass.simpleName}", null)
    }
    if (bitmap.width <= 0 || bitmap.height <= 0) {
        return TrayProbe(false, "托盘图标尺寸无效", null)
    }
    return TrayProbe(true, null, bitmap)
}

private data class Options(val dataDir: Path, val seedRoots: List<Path>)

private fun parseArgs(args: Array<String>): Options {
    var dataDir: Path? = null
    val roots = mutableListOf<Path>()
    var bareSeedDemo = false
    for (arg in args) {
        when {
            arg.startsWith("--data-dir=") -> dataDir = Path.of(arg.removePrefix("--data-dir="))
            arg.startsWith("--add-root=") -> roots.add(Path.of(arg.removePrefix("--add-root=")))
            arg.startsWith("--seed-demo=") -> roots.add(Path.of(arg.removePrefix("--seed-demo=")))
            arg == "--seed-demo" -> bareSeedDemo = true
        }
    }
    if (bareSeedDemo && roots.isEmpty()) {
        val pictures = File(System.getProperty("user.home"), "Pictures")
        if (pictures.isDirectory) roots.add(pictures.toPath())
    }
    val dir = dataDir ?: Path.of(System.getProperty("user.home"), ".reelisle")
    return Options(dir.toAbsolutePath().normalize(), roots)
}


/** Brand icon from bundled resources (双帧映屿 logo); null if missing. */
private fun loadBrandIcon(resource: String): ImageBitmap? = try {
    Thread.currentThread().contextClassLoader.getResourceAsStream(resource)
        ?.buffered()?.use { loadImageBitmap(it) }
} catch (e: Throwable) {
    null
}

private fun makeTrayIconBitmap(): ImageBitmap {
    loadBrandIcon("icons/tray-64.png")?.let { return it }
    // Fallback: coral rounded square with a white island peak.
    val size = 64
    val bitmap = ImageBitmap(size, size)
    val canvas = Canvas(bitmap)
    val bg = Paint().apply { color = Color(0xFFF4513C); isAntiAlias = true }
    canvas.drawRoundRect(0f, 0f, size.toFloat(), size.toFloat(), 14f, 14f, bg)
    val fg = Paint().apply { color = Color.White; isAntiAlias = true }
    val peak = UiPath().apply {
        moveTo(14f, 46f)
        lineTo(28f, 22f)
        lineTo(38f, 36f)
        lineTo(44f, 28f)
        lineTo(52f, 46f)
        close()
    }
    canvas.drawPath(peak, fg)
    canvas.drawCircle(Offset(45f, 18f), 5f, fg)
    return bitmap
}

/**
 * Edge-resize anchored to absolute screen coordinates.
 *
 * The old implementation applied each Compose drag event's
 * component-relative delta incrementally via setBounds. Moving or
 * resizing the window changes the pointer's component-relative
 * position, so the next delta partly reversed the previous one —
 * a feedback loop that made the window jitter while dragging
 * (worse under Windows DPI scaling, where Compose pointer px and
 * AWT user-space units also differ). Anchoring to the pointer's
 * screen position and the bounds captured at drag start makes the
 * result a pure function of where the pointer is now.
 */
private class ResizeAnchor {
    private var startBounds: java.awt.Rectangle? = null
    private var startMouse: java.awt.Point? = null

    fun start(window: java.awt.Window) {
        startBounds = window.bounds
        startMouse = mouseLocation()
    }

    fun apply(window: java.awt.Window, edge: ResizeEdge) {
        val b = startBounds ?: return
        val from = startMouse ?: return
        val now = mouseLocation() ?: return
        val dx = now.x - from.x
        val dy = now.y - from.y
        var x = b.x; var y = b.y; var w = b.width; var h = b.height
        when (edge) {
            ResizeEdge.Left -> { x += dx; w -= dx }
            ResizeEdge.Right -> w += dx
            ResizeEdge.Top -> { y += dy; h -= dy }
            ResizeEdge.Bottom -> h += dy
            ResizeEdge.TopLeft -> { x += dx; w -= dx; y += dy; h -= dy }
            ResizeEdge.TopRight -> { w += dx; y += dy; h -= dy }
            ResizeEdge.BottomLeft -> { x += dx; w -= dx; h += dy }
            ResizeEdge.BottomRight -> { w += dx; h += dy }
        }
        val minW = 960; val minH = 620
        if (w < minW) { if (edge.name.contains("Left")) x -= (minW - w); w = minW }
        if (h < minH) { if (edge.name.contains("Top")) y -= (minH - h); h = minH }
        if (window.bounds != java.awt.Rectangle(x, y, w, h)) {
            window.setBounds(x, y, w, h)
        }
    }

    fun finish(window: java.awt.Window, edge: ResizeEdge) {
        apply(window, edge)
        startBounds = null
        startMouse = null
    }

    private fun mouseLocation(): java.awt.Point? = try {
        java.awt.MouseInfo.getPointerInfo()?.location
    } catch (e: Throwable) {
        null
    }
}

/** Screen rectangle minus OS insets (taskbar/dock) = usable work area. */
internal fun workArea(screen: java.awt.Rectangle, insets: java.awt.Insets): java.awt.Rectangle =
    java.awt.Rectangle(
        screen.x + insets.left,
        screen.y + insets.top,
        (screen.width - insets.left - insets.right).coerceAtLeast(1),
        (screen.height - insets.top - insets.bottom).coerceAtLeast(1),
    )

/**
 * Index of the screen the window mostly sits on (largest intersection
 * area), or -1 when it intersects none (caller falls back to primary).
 */
internal fun pickScreenIndex(window: java.awt.Rectangle, screens: List<java.awt.Rectangle>): Int {
    var best = -1
    var bestArea = 0L
    screens.forEachIndexed { index, screen ->
        val overlap = window.intersection(screen)
        val area = if (overlap.isEmpty) 0L else overlap.width.toLong() * overlap.height
        if (area > bestArea) {
            bestArea = area
            best = index
        }
    }
    return best
}

/**
 * Pure clamp of the initial window rectangle into a screen work area.
 *
 * Units: saved bounds come from AWT `window.bounds` and are fed back
 * as Compose dp; on Windows both are the same user-space pixels
 * (Compose density = the AWT graphics configuration's transform
 * scale), and `GraphicsConfiguration.bounds` minus
 * `Toolkit.getScreenInsets` is in that same user space, so the clamp
 * needs no scaling conversion at any display scale factor.
 *
 * [desired] null (first launch) => default size clamped into the
 * work area and centred. Otherwise size is clamped into the work
 * area and position pulled fully inside it. Minimum size yields to
 * a work area smaller than the minimum (never overflow the taskbar).
 */
internal fun clampWindowBounds(
    desired: java.awt.Rectangle?,
    work: java.awt.Rectangle,
    defaultWidth: Int = 1440,
    defaultHeight: Int = 900,
    minWidth: Int = 960,
    minHeight: Int = 620,
): java.awt.Rectangle {
    val width = (desired?.width ?: defaultWidth)
        .coerceAtLeast(minWidth).coerceAtMost(work.width)
    val height = (desired?.height ?: defaultHeight)
        .coerceAtLeast(minHeight).coerceAtMost(work.height)
    val x = if (desired == null) {
        work.x + (work.width - width) / 2
    } else {
        desired.x.coerceIn(work.x, work.x + work.width - width)
    }
    val y = if (desired == null) {
        work.y + (work.height - height) / 2
    } else {
        desired.y.coerceIn(work.y, work.y + work.height - height)
    }
    return java.awt.Rectangle(x, y, width, height)
}

/**
 * Initial window bounds clamped into a real work area, or null when
 * AWT screen info is unavailable (headless) so the caller falls back
 * to fixed ranges. Saved bounds clamp into the display they mostly
 * sit on (primary when they intersect none, e.g. monitor unplugged);
 * first launch centres on the primary display.
 */
private fun initialWindowBounds(savedBounds: IntArray?): java.awt.Rectangle? = try {
    val env = java.awt.GraphicsEnvironment.getLocalGraphicsEnvironment()
    val devices = env.screenDevices.toList()
    if (devices.isEmpty()) {
        null
    } else {
        val desired = savedBounds?.let {
            java.awt.Rectangle(it[0], it[1], it[2], it[3])
        }
        val index = if (desired != null) {
            pickScreenIndex(desired, devices.map { it.defaultConfiguration.bounds })
        } else {
            devices.indexOf(env.defaultScreenDevice)
        }
        val device = if (index >= 0) devices[index] else env.defaultScreenDevice
        val config = device.defaultConfiguration
        val insets = try {
            java.awt.Toolkit.getDefaultToolkit().getScreenInsets(config)
        } catch (e: Throwable) {
            java.awt.Insets(0, 0, 0, 0)
        }
        clampWindowBounds(desired, workArea(config.bounds, insets))
    }
} catch (e: Throwable) {
    null
}

/** Work area of the display the window is on (multi-monitor aware). */
private fun workAreaForWindow(window: java.awt.Window): java.awt.Rectangle {
    val env = java.awt.GraphicsEnvironment.getLocalGraphicsEnvironment()
    val devices = env.screenDevices.toList()
    val index = pickScreenIndex(window.bounds, devices.map { it.defaultConfiguration.bounds })
    val device = if (index >= 0) devices[index] else env.defaultScreenDevice
    val config = device.defaultConfiguration
    val insets = try {
        java.awt.Toolkit.getDefaultToolkit().getScreenInsets(config)
    } catch (e: Throwable) {
        java.awt.Insets(0, 0, 0, 0)
    }
    return workArea(config.bounds, insets)
}

/**
 * Chinese-capable font for the tray menu. Prefer the Windows UI CJK
 * fonts by name when installed.
 */
internal fun trayMenuFontFamily(availableFamilies: Set<String>): String =
    listOf("Microsoft YaHei UI", "Microsoft YaHei", "SimSun")
        .firstOrNull { it in availableFamilies }
        ?: java.awt.Font.SANS_SERIF

internal fun trayMenuFont(availableFamilies: Set<String>): java.awt.Font =
    java.awt.Font(trayMenuFontFamily(availableFamilies), java.awt.Font.PLAIN, 13)

/**
 * Tray context menu as a Swing [javax.swing.JPopupMenu].
 *
 * The AWT PopupMenu route failed on the real device twice: first with
 * the default font, then with an explicit Microsoft YaHei font set on
 * the PopupMenu and every MenuItem — the native Windows menu still
 * rendered 打开主窗口/退出 as tofu boxes (the packaged JRE's AWT peer
 * does not honour the font for native menus). Swing paints text
 * itself through Java2D with composite-font CJK fallback, so Chinese
 * renders reliably. Colours follow the app theme at show time.
 */
internal fun createTrayPopupMenu(
    dark: Boolean,
    font: java.awt.Font,
    onOpen: () -> Unit,
    onExit: () -> Unit,
): javax.swing.JPopupMenu {
    val bg = if (dark) java.awt.Color(0x2A, 0x22, 0x22) else java.awt.Color.WHITE
    val fg = if (dark) java.awt.Color(0xF2, 0xE9, 0xE6) else java.awt.Color(0x2B, 0x24, 0x22)
    val borderColor = if (dark) java.awt.Color(0x5A, 0x4A, 0x4A) else java.awt.Color(0xC9, 0xC0, 0xBB)
    val popup = javax.swing.JPopupMenu().apply {
        background = bg
        border = javax.swing.BorderFactory.createLineBorder(borderColor)
    }
    fun item(label: String, action: () -> Unit) =
        javax.swing.JMenuItem(label).apply {
            this.font = font
            background = bg
            foreground = fg
            border = javax.swing.BorderFactory.createEmptyBorder(6, 18, 6, 28)
            isOpaque = true
            addActionListener { action() }
        }
    popup.add(item("打开主窗口", onOpen))
    popup.add(item("退出", onExit))
    return popup
}

@androidx.compose.runtime.Composable
private fun AwtTray(onOpen: () -> Unit, onExit: () -> Unit, onFailure: (String) -> Unit) {
    val open by rememberUpdatedState(onOpen)
    val exit by rememberUpdatedState(onExit)
    val failure by rememberUpdatedState(onFailure)
    DisposableEffect(Unit) {
        var trayIcon: java.awt.TrayIcon? = null
        var owner: javax.swing.JFrame? = null
        var popup: javax.swing.JPopupMenu? = null
        try {
            // No availableFontFamilyNames enumeration: it scans every
            // installed font and stalls first composition. Naming the
            // Windows CJK UI font directly is enough — Swing/Java2D
            // composite fallback covers systems without it.
            val font = java.awt.Font("Microsoft YaHei UI", java.awt.Font.PLAIN, 13)
            // Hidden owner window: JPopupMenu needs a visible invoker
            // to take focus (so clicking elsewhere dismisses it) and
            // to position against. 1x1, undecorated, always on top,
            // parked at the click point; hidden again when the popup
            // closes. It never shows in the taskbar (utility type).
            owner = javax.swing.JFrame().apply {
                isUndecorated = true
                type = java.awt.Window.Type.UTILITY
                isAlwaysOnTop = true
                setSize(1, 1)
            }
            fun showMenu(screenX: Int, screenY: Int) {
                javax.swing.SwingUtilities.invokeLater {
                    val frame = owner ?: return@invokeLater
                    popup?.isVisible = false
                    val menu = createTrayPopupMenu(
                        dark = dev.reelisle.ui.ThemeState.isDark,
                        font = font,
                        onOpen = { open() },
                        onExit = { exit() },
                    )
                    popup = menu
                    menu.addPopupMenuListener(object :
                        javax.swing.event.PopupMenuListener {
                        override fun popupMenuWillBecomeVisible(
                            e: javax.swing.event.PopupMenuEvent?,
                        ) = Unit

                        override fun popupMenuWillBecomeInvisible(
                            e: javax.swing.event.PopupMenuEvent?,
                        ) {
                            frame.isVisible = false
                        }

                        override fun popupMenuCanceled(
                            e: javax.swing.event.PopupMenuEvent?,
                        ) {
                            frame.isVisible = false
                        }
                    })
                    // Anchor the owner at the click, then pop the menu
                    // up-left of it (tray sits at the screen corner;
                    // Swing flips automatically if it would overflow).
                    frame.setLocation(screenX, screenY)
                    frame.isVisible = true
                    frame.toFront()
                    frame.requestFocus()
                    val size = menu.preferredSize
                    menu.show(frame, -size.width, -size.height)
                }
            }
            // No AWT PopupMenu (tofu on Windows); right-click shows the
            // Swing menu, double-click / action opens the window.
            // Tooltip stays plain ASCII "ReelIsle" — no glyph risk.
            trayIcon = java.awt.TrayIcon(loadTrayAwtImage(), "ReelIsle", null).apply {
                isImageAutoSize = true
                addActionListener { open() }
                addMouseListener(object : java.awt.event.MouseAdapter() {
                    override fun mousePressed(e: java.awt.event.MouseEvent) {
                        if (e.isPopupTrigger) showMenu(e.xOnScreen, e.yOnScreen)
                    }

                    override fun mouseReleased(e: java.awt.event.MouseEvent) {
                        if (e.isPopupTrigger) showMenu(e.xOnScreen, e.yOnScreen)
                    }

                    override fun mouseClicked(e: java.awt.event.MouseEvent) {
                        if (e.button == java.awt.event.MouseEvent.BUTTON1 &&
                            e.clickCount == 2
                        ) {
                            open()
                        }
                    }
                })
            }
            java.awt.SystemTray.getSystemTray().add(trayIcon)
        } catch (e: Throwable) {
            trayIcon?.let {
                try { java.awt.SystemTray.getSystemTray().remove(it) } catch (_: Throwable) {}
            }
            owner?.dispose()
            failure(e.message ?: e.javaClass.simpleName)
        }
        onDispose {
            popup?.isVisible = false
            trayIcon?.let {
                try { java.awt.SystemTray.getSystemTray().remove(it) } catch (_: Throwable) {}
            }
            owner?.dispose()
        }
    }
}

/** Tray image from bundled resources; generated coral square fallback. */
private fun loadTrayAwtImage(): java.awt.Image {
    try {
        Thread.currentThread().contextClassLoader
            .getResourceAsStream("icons/tray-64.png")?.use { stream ->
                javax.imageio.ImageIO.read(stream)?.let { return it }
            }
    } catch (e: Throwable) { /* fall through to generated icon */ }
    val image = java.awt.image.BufferedImage(64, 64, java.awt.image.BufferedImage.TYPE_INT_ARGB)
    val g = image.createGraphics()
    g.color = java.awt.Color(0xF4, 0x51, 0x3C)
    g.fillRoundRect(0, 0, 64, 64, 14, 14)
    g.color = java.awt.Color.WHITE
    g.fillPolygon(intArrayOf(14, 28, 38, 44, 52), intArrayOf(46, 22, 36, 28, 46), 5)
    g.dispose()
    return image
}


/**
 * Native DWM shadow for the undecorated window.
 *
 * An undecorated AWT frame gets no OS shadow, so on a white desktop
 * background the window edge is invisible (real-device report). The
 * standard borderless-window approach (Electron/Tauri/Wry) is to ask
 * DWM to extend its frame 1px into the client area via
 * DwmExtendFrameIntoClientArea, which makes DWM draw the normal
 * window shadow around the client area, plus an in-app 1px border
 * (ReelIsleApp) for edge definition. Margins are {left,right,top,
 * bottom} = {0,0,1,0}: extending the whole sheet (-1) would turn
 * the client area into glass and break Compose rendering.
 *
 * Windows-only and fully guarded: any failure (non-Windows, DWM off,
 * JNA native missing) silently leaves the 1px border as the edge.
 */
private fun applyDwmShadow(window: java.awt.Window) {
    if (!System.getProperty("os.name", "").lowercase().contains("win")) return
    try {
        val hwnd = com.sun.jna.Native.getWindowPointer(window) ?: return
        val margins = DwmMargins().apply {
            cxLeftWidth = 0
            cxRightWidth = 0
            cyTopHeight = 1
            cyBottomHeight = 0
            write()
        }
        DwmApi.INSTANCE.DwmExtendFrameIntoClientArea(hwnd, margins)
        // SWP_FRAMECHANGED forces DWM to recompute the frame/shadow.
        User32Api.INSTANCE.SetWindowPos(
            hwnd, null, 0, 0, 0, 0,
            0x0001 or 0x0002 or 0x0004 or 0x0020, // NOSIZE|NOMOVE|NOZORDER|FRAMECHANGED
        )
    } catch (e: Throwable) {
        // Border-only fallback; never crash startup for a shadow.
    }
}

@com.sun.jna.Structure.FieldOrder("cxLeftWidth", "cxRightWidth", "cyTopHeight", "cyBottomHeight")
private class DwmMargins : com.sun.jna.Structure() {
    @JvmField var cxLeftWidth: Int = 0
    @JvmField var cxRightWidth: Int = 0
    @JvmField var cyTopHeight: Int = 0
    @JvmField var cyBottomHeight: Int = 0
}

private interface DwmApi : com.sun.jna.Library {
    fun DwmExtendFrameIntoClientArea(
        hwnd: com.sun.jna.Pointer,
        margins: DwmMargins,
    ): Int

    companion object {
        val INSTANCE: DwmApi =
            com.sun.jna.Native.load("dwmapi", DwmApi::class.java)
    }
}

private interface User32Api : com.sun.jna.Library {
    fun SetWindowPos(
        hwnd: com.sun.jna.Pointer,
        hwndInsertAfter: com.sun.jna.Pointer?,
        x: Int, y: Int, cx: Int, cy: Int,
        flags: Int,
    ): Boolean

    companion object {
        val INSTANCE: User32Api =
            com.sun.jna.Native.load("user32", User32Api::class.java)
    }
}

/**
 * Startup phase timings, appended to `<dataDir>/startup.log` and
 * stderr. First-launch stalls are otherwise guesswork: this splits
 * repository open (SQLite native load + schema), tray probe and
 * first frame so a slow start can be attributed from the log.
 */
internal object StartupTiming {
    private val startMs = System.currentTimeMillis()
    private val marks = mutableListOf<Pair<String, Long>>()

    @Synchronized
    fun mark(phase: String) {
        marks.add(phase to (System.currentTimeMillis() - startMs))
    }

    @Synchronized
    fun summary(): String =
        marks.joinToString(" ") { (phase, ms) -> "$phase=${ms}ms" }

    fun flush(dataDir: Path) {
        val line = "startup ${java.time.Instant.now()} ${summary()}"
        System.err.println(line)
        try {
            Files.writeString(
                dataDir.resolve("startup.log"),
                line + "\n",
                java.nio.file.StandardOpenOption.CREATE,
                java.nio.file.StandardOpenOption.APPEND,
            )
        } catch (e: Exception) { /* diagnostics only */ }
    }
}

private var instanceLockChannel: java.nio.channels.FileChannel? = null

private fun acquireInstanceLock(dataDir: Path): Boolean = try {
    val channel = java.nio.channels.FileChannel.open(
        dataDir.resolve(".instance.lock"),
        java.nio.file.StandardOpenOption.CREATE,
        java.nio.file.StandardOpenOption.WRITE,
    )
    val lock = channel.tryLock()
    if (lock == null) {
        channel.close()
        false
    } else {
        instanceLockChannel = channel // held for process lifetime
        true
    }
} catch (e: Exception) {
    true // never block startup on lock infrastructure failure
}
