package dev.reelisle.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.TooltipArea
import androidx.compose.foundation.border
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.draganddrop.dragAndDropSource
import androidx.compose.foundation.draganddrop.dragAndDropTarget
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items as gridItems
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.staggeredgrid.LazyVerticalStaggeredGrid
import androidx.compose.foundation.lazy.staggeredgrid.StaggeredGridCells
import androidx.compose.foundation.lazy.staggeredgrid.items as staggeredItems
import androidx.compose.foundation.lazy.staggeredgrid.rememberLazyStaggeredGridState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.People
import androidx.compose.material.icons.filled.Face
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Devices
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.KeyboardDoubleArrowLeft
import androidx.compose.material.icons.filled.KeyboardDoubleArrowRight
import androidx.compose.material.icons.filled.Label
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.CropSquare
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.StarBorder
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.draganddrop.DragAndDropEvent
import androidx.compose.ui.draganddrop.DragAndDropTarget
import androidx.compose.ui.draganddrop.DragAndDropTransferAction
import androidx.compose.ui.draganddrop.DragAndDropTransferData
import androidx.compose.ui.draganddrop.DragAndDropTransferable
import androidx.compose.ui.draganddrop.awtTransferable
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isCtrlPressed
import androidx.compose.ui.input.pointer.isShiftPressed
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import coil3.compose.AsyncImage
import org.openani.mediamp.playUri
import dev.reelisle.data.LibraryRepository
import dev.reelisle.lan.LanController
import dev.reelisle.model.Asset
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.StringSelection
import java.io.File

/** Track text-field focus so global shortcuts never fire while typing. */
fun Modifier.trackTextFocus(state: AppState): Modifier =
    this.onFocusChanged { state.onTextFocusChanged(it.isFocused) }

/** Dialog text field that grabs focus on open and reports it to [state]. */
@Composable
fun AutoFocusTextField(
    state: AppState,
    value: String,
    onValueChange: (String) -> Unit,
    label: String? = null,
    placeholder: String? = null,
    modifier: Modifier = Modifier,
    onSubmit: (() -> Unit)? = null,
) {
    val focusRequester = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        try {
            focusRequester.requestFocus()
        } catch (e: Exception) { /* dialog closing */ }
    }
    val labelContent: @Composable (() -> Unit)? =
        label?.let { text -> { Text(text) } }
    val placeholderContent: @Composable (() -> Unit)? =
        placeholder?.let { text -> { Text(text) } }
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = labelContent,
        placeholder = placeholderContent,
        singleLine = true,
        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
            imeAction = androidx.compose.ui.text.input.ImeAction.Done,
        ),
        keyboardActions = androidx.compose.foundation.text.KeyboardActions(
            onDone = { onSubmit?.invoke() },
        ),
        modifier = modifier.focusRequester(focusRequester).trackTextFocus(state),
    )
}

enum class ResizeEdge { Left, Right, Top, Bottom, TopLeft, TopRight, BottomLeft, BottomRight }

/** Window chrome callbacks supplied by Main (undecorated window). */
class WindowControls(
    val isMaximized: Boolean,
    val onMinimize: () -> Unit,
    val onToggleMaximize: () -> Unit,
    val onClose: () -> Unit,
    /**
     * Official Compose Desktop WindowDraggableArea supplied by Main
     * (it needs the WindowScope receiver). Native/OS-anchored window
     * move: the previous hand-rolled incremental setLocation per drag
     * event fed back on itself — moving the window changed the
     * pointer's component-relative position, so the next delta
     * reversed — which is what made dragging jitter on Windows.
     */
    val dragArea: @Composable (content: @Composable () -> Unit) -> Unit,
    /** Resize is anchored to absolute screen coordinates in Main. */
    val onResizeStart: (edge: ResizeEdge) -> Unit,
    val onResizeDrag: (edge: ResizeEdge) -> Unit,
    val onResizeEnd: (edge: ResizeEdge) -> Unit,
)

@Composable
fun ReelIsleApp(
    repo: LibraryRepository,
    lan: LanController,
    windowVisible: Boolean = true,
    trayNotice: String? = null,
    focusClearNonce: Long = 0L,
    windowControls: WindowControls? = null,
) {
    val scope = rememberCoroutineScope()
    val state = remember { AppState(repo, lan, scope) }
    val version by repo.version.collectAsState()
    val tab = state.tab
    val focusRequester = remember { FocusRequester() }

    LaunchedEffect(Unit) { focusRequester.requestFocus() }
    LaunchedEffect(version) { if (version > 0) state.refresh() }
    // Reopening from the tray refreshes LAN/library status and surfaces
    // any notice (e.g. tray unavailable) instead of showing stale state.
    // The initial composition is not a reopen: the tab-filter effect
    // below already loads the first page, and firing refresh() from
    // three effects at startup tripled the first-launch IO.
    var wasWindowVisible by remember { mutableStateOf(windowVisible) }
    LaunchedEffect(windowVisible, trayNotice) {
        if (windowVisible && (!wasWindowVisible || trayNotice != null)) {
            state.onWindowReopened(trayNotice)
        }
        wasWindowVisible = windowVisible
    }
    // Window lost focus: modifier mirror must not stick.
    LaunchedEffect(focusClearNonce) {
        if (focusClearNonce > 0) {
            state.ctrlDown = false
            state.shiftDown = false
        }
    }
    // Re-query when the active tab's filter changes (debounced for typing).
    LaunchedEffect(tab.id, tab.query, tab.chip, tab.tag, tab.rootId, tab.smartId, tab.page, tab.masonry, tab.aiCategory, tab.personId, tab.albumId, tab.sort, tab.folderPrefix) {
        state.saveSession()
        delay(180)
        state.refresh()
    }
    LaunchedEffect(state.message) {
        val msg = state.message
        if (msg != null) {
            val isError = listOf("失败", "错误", "无法", "不能", "异常").any { msg.contains(it) }
            if (!isError) { delay(4200); if (state.message == msg) state.message = null }
        }
    }

    ReelIsleTheme {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(
                Modifier.fillMaxSize()
                    .focusRequester(focusRequester)
                    .focusable()
                    .onPreviewKeyEvent { event -> handleCtrlKey(state, event) }
                    .onKeyEvent { event -> handleKey(state, event) }
            ) {
                if (windowControls != null) TitleBar(windowControls)
                BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
                val narrow = maxWidth < 1100.dp
                Row(Modifier.fillMaxSize()) {
                    // Narrow windows force the icon rail (preference untouched)
                    // and the detail panel becomes an overlay drawer, so the
                    // main area never gets squeezed below usability.
                    Sidebar(state, forceCollapsed = narrow)
                    Box(Modifier.width(1.dp).fillMaxHeight().background(Line))
                    // External file drop only on the main area, never the sidebar.
                    Column(Modifier.weight(1f).fillMaxHeight().externalFileDropTarget(state)) {
                        TabBar(state)
                        when (tab.page) {
                            Page.Library -> LibraryPage(state, Modifier.weight(1f))
                            Page.Lan -> LanPage(state, Modifier.weight(1f))
                            Page.Duplicates -> DuplicatesPage(state, Modifier.weight(1f))
                            Page.Operations -> OperationsPage(state, Modifier.weight(1f))
                            Page.Settings -> SettingsPage(state, Modifier.weight(1f))
                            Page.AiReview -> AiReviewPage(state, Modifier.weight(1f))
                            Page.People -> PeoplePage(state, Modifier.weight(1f))
                            Page.Space -> SpacePage(state, Modifier.weight(1f))
                        }
                    }
                    if (tab.page == Page.Library && !narrow) {
                        val focused = state.focusedAsset()
                        if (focused != null && tab.selection.size <= 1 &&
                            state.detailDismissedId != focused.id
                        ) {
                            Box(Modifier.width(1.dp).fillMaxHeight().background(Line))
                            DetailPanel(state, focused)
                        }
                    }
                }
                if (narrow && tab.page == Page.Library) {
                    val focused = state.focusedAsset()
                    if (focused != null && tab.selection.size <= 1 &&
                        state.detailDismissedId != focused.id
                    ) {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.CenterEnd) {
                            Surface(shadowElevation = 16.dp, color = Panel) {
                                DetailPanel(state, focused)
                            }
                        }
                    }
                }
                }
                StatusBar(state)
            }
        }
        // 1px window border: an undecorated window has no OS frame, so
        // without this its edge is indistinguishable from a white page
        // behind it (real-device report). Non-consuming overlay; the
        // DWM shadow is added natively in Main. Hidden when maximised.
        if (windowControls != null && !windowControls.isMaximized) {
            Box(
                Modifier.fillMaxSize()
                    .border(1.dp, Color(windowBorderArgb(ThemeState.isDark))),
            )
            ResizeHandles(windowControls)
        }
        Dialogs(state)
        state.miniPlayerAsset?.let { mini ->
            Box(Modifier.fillMaxSize().padding(18.dp), contentAlignment = Alignment.BottomEnd) {
                MiniPlayer(state, mini)
            }
        }
    }
}

/**
 * Preview-phase Ctrl shortcuts. Never fire while a text field has focus
 * (typing must not trigger tab/palette/undo commands) or while any modal
 * (dialog, command palette, viewer, player) is open.
 */
private fun handleCtrlKey(state: AppState, event: androidx.compose.ui.input.key.KeyEvent): Boolean {
    state.ctrlDown = event.isCtrlPressed
    state.shiftDown = event.isShiftPressed
    if (event.type != KeyEventType.KeyDown || !event.isCtrlPressed) return false
    if (state.modalOpen) return false
    if (state.textInputFocused && event.key != Key.F) return false
    return when (event.key) {
        Key.F -> { state.searchFocusNonce++; true }
        Key.K -> { state.showCommandPalette = true; true }
        Key.T -> { if (event.isShiftPressed) state.restoreClosedTab() else state.newTab(); true }
        Key.W -> { state.closeTab(state.tab.id); true }
        Key.Z -> { state.undoLatest(); true }
        else -> false
    }
}

/**
 * Bubble-phase keys. Single-key asset commands only run on the Library
 * page, never while typing or while a modal/viewer/player is open.
 * Ctrl+A additionally requires no dialog and no mini player.
 */
private fun handleKey(state: AppState, event: androidx.compose.ui.input.key.KeyEvent): Boolean {
    if (event.type != KeyEventType.KeyDown) return false
    if (state.textInputFocused || state.modalOpen) return false
    if (event.key == Key.F1 || (event.key == Key.Slash && event.isShiftPressed)) {
        state.showShortcutHelp = true
        return true
    }
    if (state.tab.page != Page.Library) return false
    if (event.isCtrlPressed) {
        if (state.miniPlayerAsset != null) return false
        return if (event.key == Key.A) { state.selectAllInView(); true } else false
    }
    val tab = state.tab
    val focused = state.focusedAsset()
    val ratingKeys = listOf(Key.One, Key.Two, Key.Three, Key.Four, Key.Five)
    val extend = event.isShiftPressed
    return when {
        event.key == Key.Escape && focused != null && state.detailDismissedId != focused.id -> {
            state.detailDismissedId = focused.id; true
        }
        event.key == Key.DirectionLeft -> { state.moveFocus(-1, extend); true }
        event.key == Key.DirectionRight -> { state.moveFocus(1, extend); true }
        event.key == Key.DirectionUp -> { state.moveFocus(-state.gridColumns, extend); true }
        event.key == Key.DirectionDown -> { state.moveFocus(state.gridColumns, extend); true }
        (event.key == Key.Spacebar || event.key == Key.Enter) && focused != null -> {
            state.openAsset(focused); true
        }
        event.key == Key.F && focused != null -> {
            state.setFavorite(listOf(focused.id), !focused.favorite); true
        }
        event.key == Key.Delete -> {
            val ids = if (tab.selection.isNotEmpty()) tab.selection
            else focused?.let { setOf(it.id) } ?: emptySet()
            if (ids.isNotEmpty()) { state.askDelete(ids); true } else false
        }
        focused != null && event.key in ratingKeys -> {
            state.setRating(listOf(focused.id), ratingKeys.indexOf(event.key) + 1); true
        }
        focused != null && event.key == Key.Zero -> { state.setRating(listOf(focused.id), 0); true }
        else -> false
    }
}

private const val DRAG_PREFIX = "reelisle-assets:"

@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
private fun dragPayloadIds(event: DragAndDropEvent): List<Long> {
    return try {
        val text = event.awtTransferable.getTransferData(DataFlavor.stringFlavor) as? String ?: return emptyList()
        if (!text.startsWith(DRAG_PREFIX)) return emptyList()
        text.removePrefix(DRAG_PREFIX).split(",").mapNotNull { it.trim().toLongOrNull() }
    } catch (e: Exception) { emptyList() }
}

@OptIn(ExperimentalFoundationApi::class, androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
private fun Modifier.assetDropTarget(onDropIds: (List<Long>) -> Unit): Modifier {
    var highlighted by remember { mutableStateOf(false) }
    val target = remember(onDropIds) {
        object : DragAndDropTarget {
            override fun onEntered(event: DragAndDropEvent) { highlighted = true }
            override fun onExited(event: DragAndDropEvent) { highlighted = false }
            override fun onEnded(event: DragAndDropEvent) { highlighted = false }
            override fun onDrop(event: DragAndDropEvent): Boolean {
                highlighted = false
                val ids = dragPayloadIds(event)
                if (ids.isEmpty()) return false
                onDropIds(ids)
                return true
            }
        }
    }
    return this
        .background(if (highlighted) Brand.copy(alpha = 0.35f) else Color.Transparent, RoundedCornerShape(8.dp))
        .dragAndDropTarget(shouldStartDragAndDrop = { dragPayloadIds(it).isNotEmpty() }, target = target)
}

@OptIn(ExperimentalFoundationApi::class, androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
private fun Modifier.externalFileDropTarget(state: AppState): Modifier {
    val target = remember(state) {
        object : DragAndDropTarget {
            override fun onDrop(event: DragAndDropEvent): Boolean {
                val files = try {
                    @Suppress("UNCHECKED_CAST")
                    event.awtTransferable.getTransferData(DataFlavor.javaFileListFlavor) as? List<File>
                } catch (e: Exception) { null }
                if (files.isNullOrEmpty()) return false
                state.importDropped(files)
                return true
            }
        }
    }
    return this.dragAndDropTarget(
        shouldStartDragAndDrop = { event ->
            try { event.awtTransferable.isDataFlavorSupported(DataFlavor.javaFileListFlavor) }
            catch (e: Exception) { false }
        },
        target = target,
    )
}


/**
 * Double-click decision for the title bar: two downs within
 * [windowMs] and [slopPx] of each other. Pure logic, unit-tested;
 * the gesture plumbing only observes (never consumes) pointer downs
 * so window dragging keeps working.
 */
internal class DoubleClickTracker(
    private val windowMs: Long = 450,
    private val slopPx: Float = 24f,
) {
    private var lastDownMs: Long = Long.MIN_VALUE / 2
    private var lastX: Float = 0f
    private var lastY: Float = 0f

    /** Returns true when this down completes a double-click. */
    fun onDown(nowMs: Long, x: Float, y: Float): Boolean {
        val isDouble = nowMs - lastDownMs in 1..windowMs &&
            kotlin.math.abs(x - lastX) <= slopPx &&
            kotlin.math.abs(y - lastY) <= slopPx
        // Reset after a double so a third click starts a fresh pair
        // instead of toggling maximise again immediately.
        lastDownMs = if (isDouble) Long.MIN_VALUE / 2 else nowMs
        lastX = x
        lastY = y
        return isDouble
    }
}

/** Window edge border colour (ARGB) per theme; visible on white and dark. */
internal fun windowBorderArgb(dark: Boolean): Long =
    if (dark) 0xFF5A4A4A else 0xFFC9C0BB

// ---------------------------------------------------------------- title bar

/**
 * In-app title bar replacing the OS one: logo + ReelIsle on the left,
 * drag-to-move blank area (double-click toggles maximise), Windows-style
 * minimise / maximise-restore / close buttons at the top-right.
 */
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
private fun TitleBar(controls: WindowControls) {
    Column(Modifier.fillMaxWidth().background(Panel)) {
        Row(
            Modifier.fillMaxWidth().height(42.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // Drag-to-move via the official WindowDraggableArea (native
            // move on Windows); disabled while maximised so the window
            // cannot be dragged out of the work area. Double-click
            // toggles maximise/restore either way.
            val titleContent: @Composable () -> Unit = {
                Row(
                    Modifier.fillMaxSize().padding(start = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    BrandLogo(22)
                    Spacer(Modifier.width(9.dp))
                    Text("ReelIsle", fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                }
            }
            // Double-click toggles maximise. This MUST be a non-consuming
            // observer in the Initial pass: the previous detectTapGestures
            // inside the drag area consumed the down event in the Main
            // pass (children run before parents there), so
            // WindowDraggableArea's awaitFirstDown(requireUnconsumed)
            // never fired and the window could not be moved at all
            // (real-device report after the jitter fix).
            val doubleClick = remember { DoubleClickTracker() }
            Box(
                Modifier.weight(1f).fillMaxHeight()
                    .pointerInput(controls) {
                        awaitPointerEventScope {
                            while (true) {
                                val event = awaitPointerEvent(PointerEventPass.Initial)
                                if (event.type == PointerEventType.Press) {
                                    val change = event.changes.firstOrNull()
                                    if (change != null && doubleClick.onDown(
                                            change.uptimeMillis,
                                            change.position.x,
                                            change.position.y,
                                        )
                                    ) {
                                        controls.onToggleMaximize()
                                    }
                                }
                            }
                        }
                    },
            ) {
                if (controls.isMaximized) titleContent() else controls.dragArea(titleContent)
            }
            WindowButton("最小化", hoverBg = Panel3, onClick = controls.onMinimize) {
                Icon(Icons.Filled.Remove, "最小化", tint = Muted, modifier = Modifier.size(18.dp))
            }
            WindowButton(
                if (controls.isMaximized) "还原" else "最大化",
                hoverBg = Panel3, onClick = controls.onToggleMaximize,
            ) {
                if (controls.isMaximized) {
                    Icon(Icons.Filled.ContentCopy, "还原", tint = Muted, modifier = Modifier.size(14.dp))
                } else {
                    Icon(Icons.Filled.CropSquare, "最大化", tint = Muted, modifier = Modifier.size(15.dp))
                }
            }
            WindowButton("关闭", hoverBg = Color(0xFFE81123), onClick = controls.onClose) { hovered ->
                Icon(
                    Icons.Filled.Close, "关闭",
                    tint = if (hovered) Color.White else Muted,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(Line))
    }
}

@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
private fun WindowButton(
    label: String,
    hoverBg: Color,
    onClick: () -> Unit,
    content: @Composable (hovered: Boolean) -> Unit,
) {
    var hovered by remember { mutableStateOf(false) }
    Box(
        Modifier.width(46.dp).fillMaxHeight()
            .background(if (hovered) hoverBg else Color.Transparent)
            .onPointerEvent(PointerEventType.Enter) { hovered = true }
            .onPointerEvent(PointerEventType.Exit) { hovered = false }
            .clickable { onClick() },
        contentAlignment = Alignment.Center,
    ) { content(hovered) }
}

/** Invisible edge/corner strips so the undecorated window stays resizable. */
@Composable
private fun ResizeHandles(controls: WindowControls) {
    Box(Modifier.fillMaxSize()) {
        val edge = 6.dp
        val corner = 14.dp
        @Composable
        fun handle(
            modifier: Modifier,
            resizeEdge: ResizeEdge,
            cursor: Int,
        ) {
            Box(
                modifier.pointerHoverIcon(PointerIcon(java.awt.Cursor.getPredefinedCursor(cursor)))
                    .pointerInput(controls, resizeEdge) {
                        // No per-event deltas: Main anchors the resize to
                        // the pointer's absolute screen position captured
                        // at drag start, so window movement cannot feed
                        // back into the next delta (the jitter root cause).
                        detectDragGestures(
                            onDragStart = { controls.onResizeStart(resizeEdge) },
                            onDragEnd = { controls.onResizeEnd(resizeEdge) },
                            onDragCancel = { controls.onResizeEnd(resizeEdge) },
                        ) { change, _ ->
                            change.consume()
                            controls.onResizeDrag(resizeEdge)
                        }
                    }
            )
        }
        handle(Modifier.align(Alignment.CenterStart).width(edge).fillMaxHeight(),
            ResizeEdge.Left, java.awt.Cursor.W_RESIZE_CURSOR)
        handle(Modifier.align(Alignment.CenterEnd).width(edge).fillMaxHeight(),
            ResizeEdge.Right, java.awt.Cursor.E_RESIZE_CURSOR)
        handle(Modifier.align(Alignment.TopStart).height(edge).fillMaxWidth()
                .padding(end = 140.dp),
            ResizeEdge.Top, java.awt.Cursor.N_RESIZE_CURSOR)
        handle(Modifier.align(Alignment.BottomCenter).height(edge).fillMaxWidth(),
            ResizeEdge.Bottom, java.awt.Cursor.S_RESIZE_CURSOR)
        handle(Modifier.align(Alignment.TopStart).size(corner),
            ResizeEdge.TopLeft, java.awt.Cursor.NW_RESIZE_CURSOR)
        handle(Modifier.align(Alignment.TopEnd).size(corner),
            ResizeEdge.TopRight, java.awt.Cursor.NE_RESIZE_CURSOR)
        handle(Modifier.align(Alignment.BottomStart).size(corner),
            ResizeEdge.BottomLeft, java.awt.Cursor.SW_RESIZE_CURSOR)
        handle(Modifier.align(Alignment.BottomEnd).size(corner),
            ResizeEdge.BottomRight, java.awt.Cursor.SE_RESIZE_CURSOR)
    }
}

// ---------------------------------------------------------------- sidebar

/** Row overflow menu: keeps sidebar rows single-line with a 32dp target
 *  instead of several 10sp text actions squeezed beside the name. */
@Composable
private fun RowOverflowMenu(items: List<Triple<String, Boolean, () -> Unit>>) {
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { open = true }, modifier = Modifier.size(32.dp)) {
            Icon(Icons.Filled.MoreVert, "更多操作", tint = Faint, modifier = Modifier.size(18.dp))
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            items.forEach { (label, danger, action) ->
                DropdownMenuItem(
                    text = {
                        Text(label, color = if (danger) MaterialTheme.colorScheme.error
                        else MaterialTheme.colorScheme.onSurface)
                    },
                    onClick = { open = false; action() },
                )
            }
        }
    }
}

@Composable
private fun Sidebar(state: AppState, forceCollapsed: Boolean = false) {
    if (state.sidebarCollapsed || forceCollapsed) {
        CollapsedSidebar(state)
        return
    }
    val tab = state.tab
    Column(Modifier.width(232.dp).fillMaxHeight().background(Panel)) {
        // Brand lives in the title bar only; the sidebar top row just
        // carries the collapse toggle at its right edge.
        Row(
            Modifier.fillMaxWidth().padding(start = 16.dp, end = 6.dp, top = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Spacer(Modifier.weight(1f))
            IconButton(onClick = { state.toggleSidebar() }, modifier = Modifier.size(40.dp)) {
                Icon(Icons.Filled.KeyboardDoubleArrowLeft, "收起侧边栏", tint = Muted,
                    modifier = Modifier.size(22.dp))
            }
        }

        LazyColumn(Modifier.weight(1f)) {
            item {
                SectionLabel("库")
                NavRow(Icons.Filled.PhotoLibrary, "全部素材", state.totalCount,
                    tab.page == Page.Library && tab.tag == null && tab.rootId == null && tab.smartId == null && tab.chip == "all") {
                    state.openLibrary("全部素材")
                }
                NavRow(Icons.Filled.PhotoLibrary, "图片", null, tab.page == Page.Library && tab.chip == "image") {
                    state.openLibrary("图片", chip = "image")
                }
                NavRow(Icons.Filled.Movie, "视频", null, tab.page == Page.Library && tab.chip == "video") {
                    state.openLibrary("视频", chip = "video")
                }
                NavRow(Icons.Filled.Favorite, "收藏", null, tab.page == Page.Library && tab.chip == "favorite") {
                    state.openLibrary("收藏", chip = "favorite")
                }
                NavRow(Icons.Filled.ContentCopy, "重复", null, tab.page == Page.Duplicates) {
                    state.openPage(Page.Duplicates, "重复")
                }
                NavRow(Icons.Filled.Devices, "局域网", null, tab.page == Page.Lan) {
                    state.openPage(Page.Lan, "局域网")
                }
            }
            item {
                SectionLabel("本地 AI")
                val anyModel = state.modelInstalled.values.any { it }
                if (!state.aiEnabled || !anyModel) {
                    NavRow(
                        Icons.Filled.AutoAwesome,
                        if (!anyModel) "AI 未启用 · 去下载模型" else "AI 已下载 · 去开启",
                        null, false,
                    ) {
                        state.openPage(Page.Settings, "设置")
                    }
                } else {
                    val pendingTotal = state.pendingByCategory.values.sum()
                    NavRow(Icons.Filled.AutoAwesome, "AI 分类建议", if (pendingTotal > 0) pendingTotal else null,
                        tab.page == Page.AiReview) {
                        state.openPage(Page.AiReview, "AI 分类建议")
                        state.refreshAiState()
                    }
                    NavRow(Icons.Filled.People, "人物", if (state.persons.isNotEmpty()) state.persons.size else null,
                        tab.page == Page.People) {
                        state.openPage(Page.People, "人物")
                        state.refreshAiState()
                    }
                    dev.reelisle.ai.AiCategories.labels.forEach { category ->
                        // Count = assets in the category view (pending+accepted),
                        // matching what clicking actually shows.
                        val count = state.categoryAssetCounts[category] ?: 0
                        NavRow(Icons.Filled.Label, "AI · $category", if (count > 0) count else null,
                            tab.page == Page.Library && tab.aiCategory == category) {
                            state.openLibrary("AI 类目 · $category", aiCategory = category)
                        }
                    }
                    if (state.aiQueue.pending > 0) {
                        Text(
                            "AI 索引中：待处理 ${state.aiQueue.pending}" +
                                if (state.aiPaused) "（已暂停）" else "",
                            color = Faint, fontSize = 11.sp,
                            modifier = Modifier.padding(start = 18.dp, top = 4.dp, bottom = 2.dp),
                        )
                    }
                }
            }
            item {
                Row(
                    Modifier.fillMaxWidth().padding(start = 18.dp, end = 10.dp, top = 14.dp, bottom = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("相册", color = Faint, fontSize = 11.sp, fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.weight(1f))
                    Text("＋新建", color = BrandBright, fontSize = 11.sp,
                        modifier = Modifier.clickable {
                            state.prompt = PromptReq("新建相册", "相册名", hint = "相册是真集合，不复制原文件；手机端可见。") { name ->
                                if (name.isNotBlank()) state.createAlbum(name)
                            }
                        }.padding(4.dp))
                }
                if (state.albums.isEmpty()) {
                    Text("暂无相册，点「＋新建」创建", color = Faint, fontSize = 11.sp,
                        modifier = Modifier.padding(start = 18.dp, bottom = 4.dp))
                }
            }
            items(state.albums, key = { "album-${it.id}" }) { album ->
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 8.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(if (tab.albumId == album.id && tab.page == Page.Library) Panel3 else Color.Transparent)
                        .assetDropTarget { ids -> state.dropOnAlbum(ids, album) }
                        .clickable { state.openLibrary("相册 · ${album.name}", albumId = album.id) }
                        .padding(horizontal = 10.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("▦", color = BrandBright, fontSize = 12.sp)
                    Spacer(Modifier.width(8.dp))
                    Text(album.name, fontSize = 13.sp, modifier = Modifier.weight(1f),
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text("${album.count}", color = Faint, fontSize = 11.sp)
                    RowOverflowMenu(listOf(
                        Triple("重命名", false) {
                            state.prompt = PromptReq("重命名相册", "相册名", album.name) { name ->
                                if (name.isNotBlank()) state.renameAlbum(album, name)
                            }
                        },
                        Triple("删除相册", true) { state.deleteAlbum(album) },
                    ))
                }
            }
            if (state.smartFolders.isNotEmpty()) {
                item { SectionLabel("智能文件夹 / 保存视图") }
                items(state.smartFolders, key = { "smart-${it.id}" }) { folder ->
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 8.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(if (tab.smartId == folder.id && tab.page == Page.Library) Panel3 else Color.Transparent)
                            .assetDropTarget { ids -> state.dropOnSmartFolder(ids, folder) }
                            .clickable { state.openLibrary(folder.name, smartId = folder.id, sort = folder.sort, layout = folder.layout) }
                            .padding(horizontal = 10.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("◆", color = BrandBright, fontSize = 11.sp)
                        Spacer(Modifier.width(8.dp))
                        Text(folder.name, fontSize = 13.sp, modifier = Modifier.weight(1f),
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                        RowOverflowMenu(listOf(
                            Triple("重命名", false) {
                                state.prompt = PromptReq("重命名保存视图", "名称", folder.name) { name ->
                                    if (name.isNotBlank()) state.renameSmartFolder(folder, name)
                                }
                            },
                            Triple("复制", false) { state.duplicateSmartFolder(folder) },
                            Triple("删除", true) { state.deleteSmartFolder(folder) },
                        ))
                    }
                }
            }
            item {
                Row(
                    Modifier.fillMaxWidth().padding(start = 18.dp, end = 10.dp, top = 14.dp, bottom = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("标签分组", color = Faint, fontSize = 11.sp, fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.weight(1f))
                    Text("＋新建", color = BrandBright, fontSize = 11.sp,
                        modifier = Modifier.clickable {
                            state.prompt = PromptReq(
                                "新建标签分组", "分组名",
                                hint = "先建分组，再点分组旁「成员」填写标签（逗号分隔）。",
                            ) { name -> if (name.isNotBlank()) state.createTagGroup(name, emptyList()) }
                        }.padding(4.dp))
                }
            }
            items(state.tagGroups, key = { "group-${it.id}" }) { group ->
                Column(Modifier.fillMaxWidth().padding(horizontal = 8.dp)) {
                    Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp))
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("▤ ${group.name}", fontSize = 13.sp, modifier = Modifier.weight(1f),
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text("${group.count}", color = Faint, fontSize = 11.sp)
                        RowOverflowMenu(listOf(
                            Triple("编辑成员", false) {
                                state.prompt = PromptReq(
                                    "编辑分组「${group.name}」成员", "标签（逗号分隔）",
                                    group.tags.joinToString(","),
                                    hint = "不存在的标签会自动创建；清空则分组无成员。", allowEmpty = true,
                                ) { value ->
                                    state.setTagGroupMembers(
                                        group,
                                        value.split(',', '，').map { it.trim() }.filter { it.isNotEmpty() },
                                    )
                                }
                            },
                            Triple("删除分组", true) { state.deleteTagGroup(group) },
                        ))
                    }
                    group.tags.forEach { tagName ->
                        Box(Modifier.padding(start = 16.dp).assetDropTarget { ids -> state.dropOnTag(ids, tagName) }) {
                            NavRow(Icons.Filled.Label, tagName, null,
                                tab.page == Page.Library && tab.tag == tagName) {
                                state.openLibrary("标签 · $tagName", tag = tagName)
                            }
                        }
                    }
                }
            }
            if (state.tags.isNotEmpty()) {
                item { SectionLabel("标签") }
                items(state.tags, key = { "tag-${it.id}" }) { tag ->
                    Box(Modifier.assetDropTarget { ids -> state.dropOnTag(ids, tag.name) }) {
                        NavRow(Icons.Filled.Label, tag.name, tag.count, tab.page == Page.Library && tab.tag == tag.name) {
                            state.openLibrary("标签 · ${tag.name}", tag = tag.name)
                        }
                    }
                }
            }
            item { SectionLabel("根目录") }
            items(state.roots.sortedWith(compareByDescending<dev.reelisle.model.RootFolder> { it.pinned }.thenBy { it.displayName }),
                key = { "root-${it.id}" }) { root ->
                Column(
                    Modifier.fillMaxWidth().padding(horizontal = 8.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(if (tab.rootId == root.id && tab.page == Page.Library) Panel3 else Color.Transparent)
                        .clickable { state.openLibrary(root.displayName, rootId = root.id) }
                        .padding(horizontal = 10.dp, vertical = 7.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Filled.Folder, null, tint = if (root.status == "offline") Faint else BrandBright,
                            modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(root.displayName, fontSize = 13.sp, modifier = Modifier.weight(1f),
                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                            color = if (root.status == "offline") Muted else MaterialTheme.colorScheme.onSurface)
                        if (root.pinned) Text("📌", fontSize = 10.sp)
                        Text("${root.assetCount}", color = Faint, fontSize = 11.sp)
                        RowOverflowMenu(listOf(
                            Triple(if (root.pinned) "取消固定" else "固定到顶部", false) { state.togglePinned(root) },
                            Triple("重新扫描", false) { state.scanRoot(root) },
                            Triple("重新定位…", false) { state.relocateRoot(root) },
                            Triple("移除根目录", true) { state.removeRoot(root) },
                        ))
                    }
                    Text(
                        when (root.status) {
                            "offline" -> "离线 · 文件夹不可达，可在 ⋯ 菜单重新定位"
                            "scanning" -> "扫描中…"
                            "error" -> "异常"
                            else -> "在线"
                        },
                        color = if (root.status == "offline") Warning else Faint, fontSize = 11.sp,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(start = 24.dp, top = 2.dp),
                    )
                }
            }
            item {
                SectionLabel("管理")
                NavRow(Icons.Filled.Folder, "空间分布", null, tab.page == Page.Space) {
                    state.openPage(Page.Space, "空间分布")
                    state.loadStorage()
                }
                NavRow(Icons.Filled.History, "操作记录", null, tab.page == Page.Operations) {
                    state.openPage(Page.Operations, "操作记录")
                }
                NavRow(Icons.Filled.Settings, "设置", null, tab.page == Page.Settings) {
                    state.openPage(Page.Settings, "设置")
                }
                Spacer(Modifier.height(12.dp))
            }
        }

        Button(
            onClick = { state.addFolder() },
            modifier = Modifier.fillMaxWidth().padding(12.dp),
            shape = RoundedCornerShape(10.dp),
            colors = androidx.compose.material3.ButtonDefaults.buttonColors(
                containerColor = BrandSoft, contentColor = BrandBright,
            ),
        ) {
            Icon(Icons.Filled.Add, null, Modifier.size(16.dp))
            Spacer(Modifier.width(6.dp))
            Text("添加文件夹")
        }
    }
}


/**
 * Collapsed sidebar: a pure icon rail (60dp). No text labels at all —
 * names live in tooltips; albums / saved views show a first-letter
 * badge. (Previously the full text sidebar was squeezed into 64dp,
 * wrapping every label vertically.)
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun RailTooltip(text: String, content: @Composable () -> Unit) {
    TooltipArea(
        tooltip = {
            Surface(shape = RoundedCornerShape(6.dp), color = Panel3, shadowElevation = 4.dp) {
                Text(text, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp))
            }
        },
        delayMillis = 350,
        content = content,
    )
}

@Composable
private fun RailIcon(icon: ImageVector, label: String, selected: Boolean, onClick: () -> Unit) {
    RailTooltip(label) {
        Box(
            Modifier.size(44.dp).clip(RoundedCornerShape(10.dp))
                .background(if (selected) BrandSoft else Color.Transparent)
                .clickable { onClick() },
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, label, tint = if (selected) BrandBright else Muted,
                modifier = Modifier.size(21.dp))
        }
    }
}

@Composable
private fun RailBadge(text: String, label: String, selected: Boolean, onClick: () -> Unit) {
    RailTooltip(label) {
        Box(
            Modifier.size(44.dp).clip(RoundedCornerShape(10.dp))
                .background(if (selected) BrandSoft else Color.Transparent)
                .clickable { onClick() },
            contentAlignment = Alignment.Center,
        ) {
            Box(
                Modifier.size(28.dp).clip(CircleShape).background(Panel2),
                contentAlignment = Alignment.Center,
            ) {
                Text(text.take(1), fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
                    color = if (selected) BrandBright else Muted, maxLines = 1)
            }
        }
    }
}

@Composable
private fun CollapsedSidebar(state: AppState) {
    val tab = state.tab
    Column(
        Modifier.width(60.dp).fillMaxHeight().background(Panel),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Spacer(Modifier.height(6.dp))
        RailTooltip("展开侧边栏") {
            IconButton(onClick = { state.toggleSidebar() }, modifier = Modifier.size(40.dp)) {
                Icon(Icons.Filled.KeyboardDoubleArrowRight, "展开侧边栏", tint = Muted,
                    modifier = Modifier.size(22.dp))
            }
        }
        LazyColumn(
            Modifier.weight(1f).fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            item {
                RailIcon(Icons.Filled.PhotoLibrary, "全部素材",
                    tab.page == Page.Library && tab.tag == null && tab.rootId == null && tab.smartId == null && tab.chip == "all") {
                    state.openLibrary("全部素材")
                }
                RailIcon(Icons.Filled.PhotoLibrary, "图片", tab.page == Page.Library && tab.chip == "image") {
                    state.openLibrary("图片", chip = "image")
                }
                RailIcon(Icons.Filled.Movie, "视频", tab.page == Page.Library && tab.chip == "video") {
                    state.openLibrary("视频", chip = "video")
                }
                RailIcon(Icons.Filled.Favorite, "收藏", tab.page == Page.Library && tab.chip == "favorite") {
                    state.openLibrary("收藏", chip = "favorite")
                }
                RailIcon(Icons.Filled.ContentCopy, "重复", tab.page == Page.Duplicates) {
                    state.openPage(Page.Duplicates, "重复")
                }
                RailIcon(Icons.Filled.Devices, "局域网", tab.page == Page.Lan) {
                    state.openPage(Page.Lan, "局域网")
                }
                RailIcon(Icons.Filled.AutoAwesome, "AI 分类建议", tab.page == Page.AiReview) {
                    if (!state.aiEnabled || state.modelInstalled.values.none { it }) {
                        state.openPage(Page.Settings, "设置")
                    } else {
                        state.openPage(Page.AiReview, "AI 分类建议")
                        state.refreshAiState()
                    }
                }
                RailIcon(Icons.Filled.People, "人物", tab.page == Page.People) {
                    state.openPage(Page.People, "人物")
                    state.refreshAiState()
                }
            }
            items(state.albums, key = { "rail-album-${it.id}" }) { album ->
                Box(Modifier.assetDropTarget { ids -> state.dropOnAlbum(ids, album) }) {
                    RailBadge(album.name, "相册 · ${album.name}（${album.count}）",
                        tab.albumId == album.id && tab.page == Page.Library) {
                        state.openLibrary("相册 · ${album.name}", albumId = album.id)
                    }
                }
            }
            items(state.smartFolders, key = { "rail-smart-${it.id}" }) { folder ->
                Box(Modifier.assetDropTarget { ids -> state.dropOnSmartFolder(ids, folder) }) {
                    RailBadge(folder.name, "保存视图 · ${folder.name}",
                        tab.smartId == folder.id && tab.page == Page.Library) {
                        state.openLibrary(folder.name, smartId = folder.id, sort = folder.sort, layout = folder.layout)
                    }
                }
            }
            items(state.tags, key = { "rail-tag-${it.id}" }) { tag ->
                Box(Modifier.assetDropTarget { ids -> state.dropOnTag(ids, tag.name) }) {
                    RailBadge(tag.name, "标签 · ${tag.name}（${tag.count}）",
                        tab.page == Page.Library && tab.tag == tag.name) {
                        state.openLibrary("标签 · ${tag.name}", tag = tag.name)
                    }
                }
            }
            items(state.roots, key = { "rail-root-${it.id}" }) { root ->
                RailIcon(Icons.Filled.Folder, root.displayName,
                    tab.rootId == root.id && tab.page == Page.Library) {
                    state.openLibrary(root.displayName, rootId = root.id)
                }
            }
            item {
                RailIcon(Icons.Filled.Folder, "空间分布", tab.page == Page.Space) {
                    state.openPage(Page.Space, "空间分布")
                    state.loadStorage()
                }
                RailIcon(Icons.Filled.History, "操作记录", tab.page == Page.Operations) {
                    state.openPage(Page.Operations, "操作记录")
                }
                RailIcon(Icons.Filled.Settings, "设置", tab.page == Page.Settings) {
                    state.openPage(Page.Settings, "设置")
                }
                Spacer(Modifier.height(8.dp))
            }
        }
        RailTooltip("添加文件夹") {
            Box(
                Modifier.padding(bottom = 12.dp).size(44.dp).clip(RoundedCornerShape(10.dp))
                    .background(BrandSoft).clickable { state.addFolder() },
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Filled.Add, "添加文件夹", tint = BrandBright, modifier = Modifier.size(21.dp))
            }
        }
    }
}

@Composable
private fun NavRow(icon: ImageVector, label: String, count: Int?, selected: Boolean, collapsed: Boolean = false, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 8.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(if (selected) Panel3 else Color.Transparent)
            .clickable { onClick() }
            .padding(horizontal = 10.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, label, tint = if (selected) BrandBright else Muted, modifier = Modifier.size(17.dp))
        if (!collapsed) {
            Spacer(Modifier.width(9.dp))
            Text(label, fontSize = 13.sp, modifier = Modifier.weight(1f),
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (count != null) Text("$count", color = Faint, fontSize = 11.sp)
        }
    }
}

// ---------------------------------------------------------------- tabs / toolbar

@Composable
private fun TabBar(state: AppState) {
    Row(
        Modifier.fillMaxWidth().background(Panel).padding(start = 10.dp, end = 10.dp, top = 8.dp, bottom = 0.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        state.tabs.forEach { t ->
            val active = t.id == state.activeTabId
            Row(
                Modifier.clip(RoundedCornerShape(topStart = 9.dp, topEnd = 9.dp))
                    .background(if (active) MaterialTheme.colorScheme.background else Color.Transparent)
                    .clickable { state.switchTab(t.id) }
                    .padding(start = 14.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(t.title, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 160.dp),
                    color = if (active) MaterialTheme.colorScheme.onSurface else Muted,
                    fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal)
                Text(
                    if (t.pinned) "📌" else "◇",
                    fontSize = 10.sp,
                    color = if (t.pinned) BrandBright else Faint,
                    modifier = Modifier.clip(RoundedCornerShape(4.dp))
                        .clickable { state.togglePinTab(t) }
                        .padding(horizontal = 3.dp, vertical = 2.dp),
                )
                if (state.tabs.size > 1 && !t.pinned) {
                    Icon(Icons.Filled.Close, "关闭标签页", tint = Faint,
                        modifier = Modifier.size(15.dp).clickable { state.closeTab(t.id) })
                }
            }
            Spacer(Modifier.width(2.dp))
        }
        IconButton(onClick = { state.newTab() }, modifier = Modifier.size(30.dp)) {
            Icon(Icons.Filled.Add, "新建标签页", tint = Muted, modifier = Modifier.size(17.dp))
        }
        Spacer(Modifier.weight(1f))
        Text("Ctrl+K 命令面板", color = Faint, fontSize = 11.sp,
            modifier = Modifier.clip(RoundedCornerShape(6.dp)).background(Panel2)
                .clickable { state.showCommandPalette = true }
                .padding(horizontal = 9.dp, vertical = 5.dp))
    }
}

/**
 * Single-line search box, 40dp tall. The Material OutlinedTextField
 * wrapped the long placeholder onto two lines and grew to ~64dp;
 * this fixed-height field keeps placeholder and input on one line
 * (ellipsis-truncated) and moves the syntax hint into a tooltip.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SearchField(state: AppState, query: String, modifier: Modifier = Modifier, onQueryChange: (String) -> Unit) {
    var focused by remember { mutableStateOf(false) }
    val searchFocus = remember { FocusRequester() }
    LaunchedEffect(state.searchFocusNonce) {
        if (state.searchFocusNonce > 0) searchFocus.requestFocus()
    }
    RailTooltip("搜索语法：tag:旅行 -tag:旧 rating:>=4 type:video album:名 date:2026") {
        Row(
            modifier.widthIn(min = 180.dp, max = 320.dp).height(40.dp)
                .clip(RoundedCornerShape(50))
                .background(Panel2)
                .border(1.dp, if (focused) BrandBright else Line, RoundedCornerShape(50))
                .padding(horizontal = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Filled.Search, null, tint = Muted, modifier = Modifier.size(17.dp))
            Spacer(Modifier.width(8.dp))
            Box(Modifier.weight(1f)) {
                if (query.isEmpty()) {
                    Text(
                        "搜索文件名 / 说明 / 标签",
                        color = Faint, fontSize = 13.sp,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                }
                BasicTextField(
                    value = query,
                    onValueChange = { onQueryChange(it.replace("\n", "").replace("\r", "")) },
                    singleLine = true,
                    textStyle = TextStyle(color = MaterialTheme.colorScheme.onSurface, fontSize = 13.sp),
                    cursorBrush = SolidColor(BrandBright),
                    modifier = Modifier.fillMaxWidth()
                        .focusRequester(searchFocus)
                        .onFocusChanged { focused = it.isFocused }
                        .trackTextFocus(state),
                )
            }
            if (query.isNotEmpty()) {
                Icon(
                    Icons.Filled.Close, "清除搜索", tint = Muted,
                    modifier = Modifier.size(16.dp).clickable { onQueryChange("") },
                )
            }
        }
    }
}

@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
private fun LibraryPage(state: AppState, modifier: Modifier) {
    val tab = state.tab
    val density = LocalDensity.current
    var containerWidthPx by remember { mutableStateOf(0) }
    var containerOrigin by remember { mutableStateOf(androidx.compose.ui.geometry.Offset.Zero) }
    val gridState = rememberLazyGridState()
    val staggeredState = rememberLazyStaggeredGridState()

    // Column count for arrow-key navigation, derived exactly like the
    // Adaptive grids below: width is in px, cell size in dp, so convert
    // through the current density; recompute when density/mode changes.
    LaunchedEffect(containerWidthPx, UiPrefs.densityDp, tab.masonry, density.density) {
        if (containerWidthPx > 0) {
            val widthDp = containerWidthPx / density.density
            val availableDp = (widthDp - 36f).coerceAtLeast(1f) // horizontal padding
            val cellDp = if (tab.masonry) UiPrefs.densityDp else UiPrefs.densityDp * 0.9f
            val spacingDp = 12f
            state.gridColumns = maxOf(
                1,
                ((availableDp + spacingDp) / (cellDp + spacingDp)).toInt(),
            )
        }
    }
    // Keyboard focus moves scroll the focused card into view.
    LaunchedEffect(state.gridScrollRequest, tab.masonry) {
        val request = state.gridScrollRequest ?: return@LaunchedEffect
        val index = request.first.coerceIn(0, maxOf(0, state.assets.size - 1))
        try {
            if (tab.masonry) staggeredState.animateScrollToItem(index)
            else gridState.animateScrollToItem(index)
        } catch (e: Exception) { /* list changed under us */ }
    }

    Box(
        modifier.onGloballyPositioned { containerOrigin = it.positionInRoot() },
    ) {
    Column(
        Modifier.fillMaxSize()
            .onSizeChanged { size -> containerWidthPx = size.width }
            .onPointerEvent(PointerEventType.Scroll) { event ->
                if (event.keyboardModifiers.isCtrlPressed) {
                    val delta = event.changes.firstOrNull()?.scrollDelta?.y ?: 0f
                    if (delta != 0f) {
                        UiPrefs.updateDensity(UiPrefs.densityDp + if (delta < 0) 14f else -14f)
                        event.changes.forEach { it.consume() }
                    }
                }
            }
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(tab.title, style = MaterialTheme.typography.headlineSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    if (state.assetsBelongToActiveTab) {
                        "${state.assets.size} 个素材" +
                            (state.aiSearchNote?.let { " · $it" } ?: "")
                    } else {
                        "加载中…"
                    },
                    color = Muted, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            }
            SearchField(state, tab.query, Modifier.weight(1f)) { tab.query = it }
            Spacer(Modifier.width(10.dp))
            Pill("瀑布流", tab.masonry) { tab.masonry = true }
            Spacer(Modifier.width(6.dp))
            Pill("网格", !tab.masonry) { tab.masonry = false }
        }
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 18.dp),
            horizontalArrangement = Arrangement.spacedBy(7.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Pill("全部", tab.chip == "all") { tab.chip = "all" }
            Pill("图片", tab.chip == "image") { tab.chip = "image" }
            Pill("视频", tab.chip == "video") { tab.chip = "video" }
            Pill("收藏", tab.chip == "favorite") { tab.chip = "favorite" }
            Pill("4 星以上", tab.chip == "rating4") { tab.chip = "rating4" }
            Spacer(Modifier.weight(1f))
            SortMenu(state)
            TextButton(onClick = { state.showSaveSmart = true }) { Text("保存为视图", fontSize = 12.sp) }
            TextButton(onClick = { state.showShortcutHelp = true }) { Text("快捷键 ?", fontSize = 12.sp) }
        }
        val parsedSearch = dev.reelisle.model.SearchSyntax.parse(tab.query)
        if (parsedSearch.conditions.isNotEmpty() || parsedSearch.errors.isNotEmpty()) {
            FlowRow(
                Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                parsedSearch.conditions.forEach { condition ->
                    Text(condition, color = BrandBright, fontSize = 11.sp,
                        modifier = Modifier.clip(RoundedCornerShape(50)).background(Panel2)
                            .padding(horizontal = 8.dp, vertical = 3.dp))
                }
                parsedSearch.errors.forEach { error ->
                    Text("⚠ ${error.token}：${error.message}", color = Warning, fontSize = 11.sp,
                        modifier = Modifier.clip(RoundedCornerShape(50)).background(Panel2)
                            .padding(horizontal = 8.dp, vertical = 3.dp))
                }
            }
        }
        Spacer(Modifier.height(10.dp))

        if (!state.assetsBelongToActiveTab && state.loadError != null) {
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(Icons.Filled.Warning, null, tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(32.dp))
                    Spacer(Modifier.height(10.dp))
                    Text("加载失败", fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.height(6.dp))
                    Text(state.loadError ?: "", color = Muted, fontSize = 13.sp)
                    Spacer(Modifier.height(14.dp))
                    Button(onClick = { state.refresh() }, shape = RoundedCornerShape(10.dp)) {
                        Text("重试")
                    }
                }
            }
        } else if (!state.assetsBelongToActiveTab) {
            // Tab switched / scope changed: never show the previous list.
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    CircularProgressIndicator(Modifier.size(28.dp))
                    Spacer(Modifier.height(10.dp))
                    Text("加载中…", color = Muted, fontSize = 13.sp)
                }
            }
        } else if (state.roots.isEmpty()) {
            EmptyLibrary(state, Modifier.weight(1f))
        } else if (state.assets.isEmpty()) {
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("这里还没有素材", fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.height(6.dp))
                    Text("换个筛选条件、清除搜索，或重新扫描根目录。", color = Muted, fontSize = 13.sp)
                    Spacer(Modifier.height(14.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { tab.query = ""; tab.chip = "all" }) {
                            Text("清除筛选")
                        }
                        OutlinedButton(onClick = { state.rescanAll() }) {
                            Icon(Icons.Filled.Refresh, null, Modifier.size(15.dp)); Spacer(Modifier.width(6.dp)); Text("重新扫描")
                        }
                    }
                }
            }
        } else if (tab.masonry) {
            LazyVerticalStaggeredGrid(
                columns = StaggeredGridCells.Adaptive(UiPrefs.densityDp.dp),
                state = staggeredState,
                contentPadding = PaddingValues(horizontal = 18.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalItemSpacing = 12.dp,
                modifier = Modifier.weight(1f),
            ) {
                staggeredItems(state.assets, key = { it.id }) { asset ->
                    AssetCard(state, asset, masonry = true, containerOrigin = containerOrigin)
                }
            }
        } else {
            LazyVerticalGrid(
                columns = GridCells.Adaptive((UiPrefs.densityDp * 0.9f).dp),
                state = gridState,
                contentPadding = PaddingValues(horizontal = 18.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.weight(1f),
            ) {
                gridItems(state.assets, key = { it.id }) { asset ->
                    AssetCard(state, asset, masonry = false, containerOrigin = containerOrigin)
                }
            }
        }

        if (state.assetsBelongToActiveTab && tab.selection.size >= 2) BatchBar(state)
    }
    HoverPreview(state)
    AssetContextMenu(state)
    }
}

@Composable
private fun HoverPreview(state: AppState) {
    val asset = state.hoverAsset ?: return
    if (asset.mediaType == "video") return // video previews play inside the card
    var preview by remember(asset.id, asset.mtimeMs) { mutableStateOf<File?>(null) }
    LaunchedEffect(asset.id, asset.mtimeMs) {
        preview = withContext(Dispatchers.IO) {
            try { (state.repo.previewPath(asset) ?: state.repo.thumbnailPath(asset, 512))?.toFile() }
            catch (e: Exception) { null }
        }
    }
    Box(Modifier.fillMaxSize().padding(18.dp), contentAlignment = Alignment.BottomEnd) {
        Surface(
            shape = RoundedCornerShape(14.dp), color = Panel2, shadowElevation = 14.dp,
            modifier = Modifier.width(340.dp).border(1.dp, Line, RoundedCornerShape(14.dp)),
        ) {
            Column {
                val file = preview ?: File(asset.absolutePath)
                AsyncImage(file, asset.fileName,
                    Modifier.fillMaxWidth().aspectRatio(asset.aspect().coerceIn(0.7f, 1.9f))
                        .clip(RoundedCornerShape(topStart = 14.dp, topEnd = 14.dp)),
                    contentScale = ContentScale.Crop)
                Row(Modifier.padding(horizontal = 14.dp, vertical = 9.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(asset.fileName, fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
                        maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                    Text(
                        listOfNotNull(
                            if (asset.width != null && asset.height != null) "${asset.width}×${asset.height}" else null,
                            fmtBytes(asset.sizeBytes),
                        ).joinToString(" · "),
                        color = Muted, fontSize = 11.sp,
                    )
                }
            }
        }
    }
}

@Composable
private fun AssetContextMenu(state: AppState) {
    val asset = state.contextAsset ?: return
    val ids = state.contextIds(asset)
    val multi = ids.size > 1
    Box(Modifier.fillMaxSize()) {
        Box(Modifier.offset { state.contextOffset }) {
        DropdownMenu(expanded = true, onDismissRequest = { state.contextAsset = null }) {
            DropdownMenuItem(
                text = { Text(if (asset.mediaType == "video") "播放" else "打开") },
                onClick = { state.contextAsset = null; state.openAsset(asset) },
                enabled = !multi,
            )
            DropdownMenuItem(
                text = { Text(if (asset.favorite) "取消收藏" else "收藏") },
                onClick = { state.contextAsset = null; state.setFavorite(ids, !asset.favorite) },
            )
            DropdownMenuItem(
                text = { Text("加标签…") },
                onClick = {
                    state.contextAsset = null
                    state.tab.selection = ids.toSet()
                    state.showBatchTag = true
                },
            )
            DropdownMenuItem(
                text = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("评分  ", fontSize = 14.sp)
                        for (star in 1..5) {
                            Icon(
                                if (star <= asset.rating) Icons.Filled.Star else Icons.Filled.StarBorder,
                                "评分 $star",
                                tint = if (star <= asset.rating) Warning else Faint,
                                modifier = Modifier.size(20.dp).clickable {
                                    state.contextAsset = null
                                    state.setRating(ids, star)
                                },
                            )
                        }
                    }
                },
                onClick = {},
            )
            state.albums.forEach { album ->
                DropdownMenuItem(
                    text = { Text("加入相册「${album.name}」") },
                    onClick = { state.contextAsset = null; state.addToAlbum(album.id, ids) },
                )
            }
            if (state.tab.albumId != null) {
                DropdownMenuItem(
                    text = { Text("从当前相册移除") },
                    onClick = {
                        val albumId = state.tab.albumId!!
                        state.contextAsset = null
                        state.removeFromAlbum(albumId, ids)
                    },
                )
            }
            DropdownMenuItem(
                text = { Text("移动到…") },
                onClick = { state.contextAsset = null; state.batchMove(ids) },
            )
            DropdownMenuItem(
                text = { Text("重命名…") },
                onClick = {
                    state.contextAsset = null
                    state.tab.selection = ids.toSet()
                    state.showBatchRename = true
                },
            )
            DropdownMenuItem(
                text = { Text("在资源管理器中显示") },
                onClick = { state.contextAsset = null; state.revealInExplorer(asset) },
                enabled = !multi,
            )
            DropdownMenuItem(
                text = { Text("删除", color = MaterialTheme.colorScheme.error) },
                onClick = { state.contextAsset = null; state.askDelete(ids) },
            )
        }
        }
    }
}

@Composable
private fun EmptyLibrary(state: AppState, modifier: Modifier) {
    Box(modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.width(430.dp)) {
            BrandLogo(72)
            Spacer(Modifier.height(18.dp))
            Text("把素材收进你的岛", fontSize = 22.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(8.dp))
            Text(
                "添加一个或多个文件夹，ReelIsle 只建立索引、不复制原文件。之后就能浏览、打标、查重，手机也能在局域网里看。",
                color = Muted, fontSize = 13.sp,
            )
            Spacer(Modifier.height(20.dp))
            Button(onClick = { state.addFolder() }, shape = RoundedCornerShape(10.dp)) {
                Icon(Icons.Filled.Add, null, Modifier.size(16.dp)); Spacer(Modifier.width(6.dp)); Text("添加文件夹")
            }
        }
    }
}

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun BatchBar(state: AppState) {
    val tab = state.tab
    val ids = tab.selection.toList()
    FlowRow(
        Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 10.dp)
            .clip(RoundedCornerShape(12.dp)).background(Panel2)
            .border(1.dp, Line, RoundedCornerShape(12.dp))
            .padding(horizontal = 14.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.Center,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text("已选 ${ids.size} 个（当前视图「${tab.title}」共 ${state.assets.size} 个）", fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
        TextButton(onClick = { state.setFavorite(ids, true) }) { Text("收藏") }
        TextButton(onClick = { state.showBatchTag = true }) { Text("加标签") }
        var albumMenu by remember { mutableStateOf(false) }
        Box {
            TextButton(onClick = { albumMenu = true }) { Text("加入相册") }
            DropdownMenu(expanded = albumMenu, onDismissRequest = { albumMenu = false }) {
                if (state.albums.isEmpty()) {
                    DropdownMenuItem(text = { Text("暂无相册，先在侧栏新建") }, onClick = { albumMenu = false })
                }
                state.albums.forEach { album ->
                    DropdownMenuItem(
                        text = { Text(album.name) },
                        onClick = { albumMenu = false; state.addToAlbum(album.id, ids) },
                    )
                }
            }
        }
        if (tab.albumId != null) {
            TextButton(onClick = { state.removeFromAlbum(tab.albumId!!, ids) }) { Text("移出相册") }
        }
        TextButton(onClick = { state.batchMove(ids) }) { Text("移动") }
        TextButton(onClick = { state.showBatchRename = true }) { Text("重命名") }
        TextButton(onClick = { state.askDelete(ids) }) { Text("删除", color = MaterialTheme.colorScheme.error) }
        TextButton(onClick = { tab.selection = emptySet() }) { Text("取消选择") }
    }
}

// ---------------------------------------------------------------- cards

@OptIn(ExperimentalFoundationApi::class, androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
private fun AssetCard(
    state: AppState,
    asset: Asset,
    masonry: Boolean,
    containerOrigin: androidx.compose.ui.geometry.Offset =
        androidx.compose.ui.geometry.Offset.Zero,
) {
    val tab = state.tab
    val selected = asset.id in tab.selection
    val focused = tab.focusedId == asset.id
    var thumb by remember(asset.id, asset.mtimeMs) { mutableStateOf<File?>(null) }
    LaunchedEffect(asset.id, asset.mtimeMs) {
        thumb = withContext(Dispatchers.IO) {
            try { state.repo.thumbnailPath(asset, 512)?.toFile() } catch (e: Exception) { null }
        }
    }
    val imageFile = thumb ?: if (asset.mediaType != "video") File(asset.absolutePath) else null

    var hovering by remember(asset.id) { mutableStateOf(false) }
    var hoverReady by remember(asset.id) { mutableStateOf(false) }
    var cardPos by remember(asset.id) { mutableStateOf(androidx.compose.ui.geometry.Offset.Zero) }
    // Modifiers captured from the pointer event itself at press time —
    // never from a possibly-stale key-event mirror.
    var pressCtrl by remember(asset.id) { mutableStateOf(false) }
    var pressShift by remember(asset.id) { mutableStateOf(false) }
    LaunchedEffect(hovering) {
        if (hovering) {
            delay(500)
            hoverReady = true
            if (asset.mediaType != "video") state.hoverAsset = asset
        } else {
            hoverReady = false
            state.clearHover(asset.id)
        }
    }
    // Card leaving composition (filter/tab change, scroll recycle) must
    // not leave a stale hover preview behind.
    DisposableEffect(asset.id) {
        onDispose { state.clearHover(asset.id) }
    }
    Column(
        Modifier.clip(RoundedCornerShape(12.dp))
            .background(Panel)
            .border(
                width = if (selected || focused) 2.dp else 1.dp,
                color = if (selected || focused) BrandBright else Line,
                shape = RoundedCornerShape(12.dp),
            )
            .onGloballyPositioned { cardPos = it.positionInRoot() }
            .onPointerEvent(PointerEventType.Enter) { hovering = true }
            .onPointerEvent(PointerEventType.Exit) { hovering = false }
            .onPointerEvent(PointerEventType.Press) { event ->
                pressCtrl = event.keyboardModifiers.isCtrlPressed
                pressShift = event.keyboardModifiers.isShiftPressed
                state.ctrlDown = pressCtrl
                state.shiftDown = pressShift
                if (event.button == PointerButton.Secondary) {
                    if (asset.id !in tab.selection) {
                        tab.selection = setOf(asset.id)
                        tab.focusedId = asset.id
                        tab.anchorId = asset.id
                    }
                    val p = event.changes.firstOrNull()?.position
                    if (p != null) {
                        // Relative to the LibraryPage container that hosts
                        // the context menu, not the window root.
                        state.contextOffset = androidx.compose.ui.unit.IntOffset(
                            (cardPos.x + p.x - containerOrigin.x).toInt(),
                            (cardPos.y + p.y - containerOrigin.y).toInt(),
                        )
                    }
                    state.contextAsset = asset
                }
            }
            .dragAndDropSource { _ ->
                val ids = if (asset.id in tab.selection && tab.selection.size > 1) tab.selection else setOf(asset.id)
                DragAndDropTransferData(
                    transferable = DragAndDropTransferable(
                        StringSelection(DRAG_PREFIX + ids.joinToString(","))
                    ),
                    supportedActions = listOf(DragAndDropTransferAction.Copy),
                )
            }
            .combinedClickable(
                onClick = { onCardClick(state, asset, pressCtrl, pressShift) },
                onDoubleClick = { state.openAsset(asset) },
            )
    ) {
        Box(
            Modifier.fillMaxWidth()
                .then(if (masonry) Modifier.aspectRatio(asset.aspect()) else Modifier.aspectRatio(1.25f))
                .background(Panel3)
        ) {
            if (asset.mediaType == "video" && hoverReady) {
                HoverVideoPreview(asset)
            } else if (imageFile != null) {
                AsyncImage(
                    model = imageFile,
                    contentDescription = asset.fileName,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Icon(Icons.Filled.Movie, null, tint = Faint, modifier = Modifier.size(34.dp))
                }
            }
            // select checkbox
            Box(
                Modifier.align(Alignment.TopStart).padding(8.dp).size(22.dp)
                    .clip(CircleShape)
                    .background(if (selected) Brand else Color.Black.copy(alpha = 0.45f))
                    .border(1.dp, Color.White.copy(alpha = 0.65f), CircleShape)
                    .clickable { toggleSelect(state, asset) },
                contentAlignment = Alignment.Center,
            ) {
                if (selected) Icon(Icons.Filled.Check, null, tint = Color.White, modifier = Modifier.size(14.dp))
            }
            if (asset.mediaType == "video") {
                Text(
                    "▶ ${fmtDuration(asset.durationMs)}",
                    color = Color.White, fontSize = 11.sp,
                    modifier = Modifier.align(Alignment.BottomEnd).padding(8.dp)
                        .clip(RoundedCornerShape(5.dp)).background(Color.Black.copy(alpha = 0.62f))
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                )
            }
            val labelColor = colorLabelColor(asset.colorLabel)
            if (labelColor != null) {
                Box(
                    Modifier.align(Alignment.TopEnd).padding(8.dp).size(11.dp)
                        .clip(CircleShape).background(labelColor)
                        .border(1.dp, Color.White.copy(alpha = 0.7f), CircleShape)
                )
            }
        }
        Column(Modifier.padding(horizontal = 10.dp, vertical = 8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(asset.fileName, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f))
                Icon(
                    if (asset.favorite) Icons.Filled.Favorite else Icons.Filled.FavoriteBorder,
                    "收藏",
                    tint = if (asset.favorite) Color(0xFFFF6B81) else Faint,
                    modifier = Modifier.size(16.dp).clickable { state.setFavorite(listOf(asset.id), !asset.favorite) },
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (asset.rating > 0) {
                    Icon(Icons.Filled.Star, null, tint = Warning, modifier = Modifier.size(12.dp))
                    Text("${asset.rating}", color = Muted, fontSize = 11.sp)
                    Spacer(Modifier.width(7.dp))
                }
                Text(
                    if (asset.tags.isNotEmpty()) asset.tags.take(3).joinToString(" · ") { "#$it" } else asset.folderName(),
                    color = Faint, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun HoverVideoPreview(asset: Asset) {
    val player = rememberSafeMediampPlayer() ?: return
    LaunchedEffect(asset.id) {
        try {
            player.features[org.openani.mediamp.features.AudioLevelController]?.setMute(true)
            player.playUri(File(asset.absolutePath).toURI().toString())
        } catch (e: Exception) { /* preview is best-effort */ }
    }
    org.openani.mediamp.compose.MediampPlayerSurface(player, Modifier.fillMaxSize())
}

private fun toggleSelect(state: AppState, asset: Asset) {
    val tab = state.tab
    tab.selection = if (asset.id in tab.selection) tab.selection - asset.id else tab.selection + asset.id
    tab.focusedId = asset.id
    tab.anchorId = asset.id
}

private fun onCardClick(state: AppState, asset: Asset, ctrl: Boolean, shift: Boolean) {
    val tab = state.tab
    when {
        shift && tab.anchorId != null -> {
            val ids = state.assets.map { it.id }
            val a = ids.indexOf(tab.anchorId)
            val b = ids.indexOf(asset.id)
            if (a >= 0 && b >= 0) {
                tab.selection = ids.subList(minOf(a, b), maxOf(a, b) + 1).toSet()
            }
            tab.focusedId = asset.id
        }
        ctrl -> toggleSelect(state, asset)
        else -> {
            // Plain click always single-selects, even from a multi-selection.
            tab.focusedId = asset.id
            tab.anchorId = asset.id
            tab.selection = setOf(asset.id)
        }
    }
}

// ---------------------------------------------------------------- status bar

@Composable
private fun StatusBar(state: AppState) {
    Column(Modifier.fillMaxWidth().background(Panel)) {
        val fraction = state.progressFraction
        if (state.progressLabel != null) {
            if (fraction != null) LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth().height(3.dp))
            else LinearProgressIndicator(Modifier.fillMaxWidth().height(3.dp))
        }
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("素材 ${state.totalCount}", color = Muted, fontSize = 12.sp)
            if (state.tab.selection.isNotEmpty()) {
                Spacer(Modifier.width(14.dp))
                Text("已选 ${state.tab.selection.size}", color = BrandBright, fontSize = 12.sp)
            }
            if (state.aiEnabled && (state.aiQueue.pending > 0 || state.aiPaused)) {
                Spacer(Modifier.width(14.dp))
                Text(
                    "AI 索引 待处理 ${state.aiQueue.pending}" + if (state.aiPaused) "（已暂停）" else "",
                    color = BrandBright, fontSize = 12.sp,
                    modifier = Modifier.clickable { state.openPage(Page.Settings, "设置") },
                )
            }
            Spacer(Modifier.width(14.dp))
            val msgIsError = state.message?.let { m ->
                listOf("失败", "错误", "无法", "不能", "异常").any { m.contains(it) }
            } == true
            Text(
                state.progressLabel ?: state.aiCurrentLabel ?: state.message ?: "就绪",
                color = when {
                    state.progressLabel != null -> BrandBright
                    msgIsError && state.aiCurrentLabel == null -> MaterialTheme.colorScheme.error
                    else -> Muted
                },
                fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (state.message != null && state.progressLabel == null &&
                (state.message!!.contains("回收站") || state.message!!.contains("已移动") ||
                    state.message!!.contains("移出相册"))
            ) {
                Text("撤销", color = BrandBright, fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.clip(RoundedCornerShape(6.dp))
                        .clickable { state.undoLatest() }
                        .padding(horizontal = 8.dp, vertical = 4.dp))
                Spacer(Modifier.width(6.dp))
            }
            if (msgIsError && state.progressLabel == null) {
                Icon(Icons.Filled.Close, "关闭提示", tint = Muted,
                    modifier = Modifier.size(15.dp).clickable { state.message = null })
                Spacer(Modifier.width(10.dp))
            }
            if (state.longTaskLabel != null || state.progressLabel != null) {
                Text("取消任务", color = Warning, fontSize = 12.sp,
                    modifier = Modifier.clip(RoundedCornerShape(6.dp))
                        .clickable { state.cancelLongTask() }
                        .padding(horizontal = 8.dp, vertical = 4.dp))
                Spacer(Modifier.width(10.dp))
            }
            Box(
                Modifier.size(8.dp).clip(CircleShape)
                    .background(if (state.lanRunning) Color(0xFF4CAF7D) else Faint)
            )
            Spacer(Modifier.width(6.dp))
            Text(
                if (state.lanRunning) "局域网已开启 · 端口 ${state.lanPort}" else "局域网未开启",
                color = Muted, fontSize = 12.sp,
                modifier = Modifier.clickable { state.openPage(Page.Lan, "局域网") },
            )
        }
    }
}

// ---------------------------------------------------------------- dialogs

@Composable
private fun Dialogs(state: AppState) {
    state.confirm?.let { req ->
        val danger = listOf("删除", "移除", "撤销", "清空", "恢复备份", "合并重复", "重新生成证书", "关闭并删除")
            .any { req.title.contains(it) }
        AlertDialog(
            onDismissRequest = { state.confirm = null },
            icon = if (danger) {
                { Icon(Icons.Filled.Warning, null, tint = MaterialTheme.colorScheme.error) }
            } else null,
            title = { Text(req.title) },
            text = { Text(req.body) },
            confirmButton = {
                Button(
                    onClick = { state.confirm = null; req.action() },
                    colors = if (danger) {
                        androidx.compose.material3.ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.error,
                            contentColor = MaterialTheme.colorScheme.onError,
                        )
                    } else androidx.compose.material3.ButtonDefaults.buttonColors(),
                ) { Text(req.confirmLabel) }
            },
            dismissButton = { TextButton(onClick = { state.confirm = null }) { Text("取消") } },
        )
    }
    if (state.showBatchTag) {
        var tag by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { state.showBatchTag = false },
            title = { Text("为 ${state.tab.selection.size} 个素材加标签") },
            text = {
                AutoFocusTextField(state, tag, { tag = it }, label = "标签名",
                    modifier = Modifier.fillMaxWidth(),
                    onSubmit = {
                        if (tag.isNotBlank()) {
                            state.addTag(state.tab.selection.toList(), tag)
                            state.showBatchTag = false
                        }
                    })
            },
            confirmButton = {
                Button(
                    onClick = {
                        state.addTag(state.tab.selection.toList(), tag)
                        state.showBatchTag = false
                    },
                    enabled = tag.isNotBlank(),
                ) { Text("添加") }
            },
            dismissButton = { TextButton(onClick = { state.showBatchTag = false }) { Text("取消") } },
        )
    }
    if (state.showBatchRename) {
        var template by remember { mutableStateOf("ReelIsle-{n}") }
        AlertDialog(
            onDismissRequest = { state.showBatchRename = false },
            title = { Text("批量重命名 ${state.tab.selection.size} 个素材") },
            text = {
                Column {
                    AutoFocusTextField(state, template, { template = it }, label = "命名模板",
                        modifier = Modifier.fillMaxWidth())
                    Spacer(Modifier.height(8.dp))
                    Text("{n} 为序号（001 起），{name} 为原文件名；扩展名自动保留。", color = Muted, fontSize = 12.sp)
                    // Same order + numbering as execution (shared helper).
                    val ordered = state.selectedAssets()
                    batchRenameNames(ordered, template).take(3).forEach { (a, newName) ->
                        Text("${a.fileName} → $newName",
                            color = Faint, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    if (ordered.size > 3) {
                        Text("…共 ${ordered.size} 个，按当前视图顺序编号",
                            color = Faint, fontSize = 12.sp)
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        state.batchRename(state.selectedAssets(), template)
                        state.showBatchRename = false
                    },
                    enabled = template.isNotBlank(),
                ) { Text("重命名") }
            },
            dismissButton = { TextButton(onClick = { state.showBatchRename = false }) { Text("取消") } },
        )
    }
    if (state.showSaveSmart) {
        var name by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { state.showSaveSmart = false },
            title = { Text("保存为视图（智能文件夹）") },
            text = {
                Column {
                    AutoFocusTextField(state, name, { name = it }, label = "名称",
                        modifier = Modifier.fillMaxWidth())
                    Spacer(Modifier.height(8.dp))
                    Text("将保存当前搜索语法、筛选、根目录/相册范围、排序与布局，打开时实时查询，不复制文件。", color = Muted, fontSize = 12.sp)
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        if (state.saveSmartFolder(name)) state.showSaveSmart = false
                    },
                    enabled = name.isNotBlank(),
                ) { Text("保存") }
            },
            dismissButton = { TextButton(onClick = { state.showSaveSmart = false }) { Text("取消") } },
        )
    }
    state.prompt?.let { req ->
        var value by remember(req) { mutableStateOf(req.initial) }
        AlertDialog(
            onDismissRequest = { state.prompt = null },
            title = { Text(req.title) },
            text = {
                Column {
                    AutoFocusTextField(state, value, { value = it }, label = req.label,
                        modifier = Modifier.fillMaxWidth(),
                        onSubmit = {
                            if (req.allowEmpty || value.isNotBlank()) {
                                state.prompt = null; req.action(value.trim())
                            }
                        })
                    if (req.hint.isNotEmpty()) {
                        Spacer(Modifier.height(8.dp))
                        Text(req.hint, color = Muted, fontSize = 12.sp)
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = { state.prompt = null; req.action(value.trim()) },
                    enabled = req.allowEmpty || value.isNotBlank(),
                ) { Text(req.confirmLabel) }
            },
            dismissButton = { TextButton(onClick = { state.prompt = null }) { Text("取消") } },
        )
    }
    if (state.showShortcutHelp) ShortcutHelpDialog(state)
    if (state.showCommandPalette) CommandPalette(state)
    state.viewerAsset?.let { ImageViewer(state, it) }
    state.playerAsset?.let { VideoPlayer(state, it) }
}

private data class Command(val title: String, val hint: String, val run: (AppState) -> Unit)

@Composable
private fun CommandPalette(state: AppState) {
    var query by remember { mutableStateOf("") }
    val commands = remember(state.tags, state.smartFolders, state.albums) {
        buildList {
            add(Command("切换到瀑布流", "视图") { it.tab.masonry = true; it.tab.page = Page.Library })
            add(Command("切换到网格", "视图") { it.tab.masonry = false; it.tab.page = Page.Library })
            add(Command("打开全部素材", "库") { it.openLibrary("全部素材") })
            add(Command("打开收藏", "库") { it.openLibrary("收藏", chip = "favorite") })
            add(Command("打开视频", "库") { it.openLibrary("视频", chip = "video") })
            add(Command("打开重复", "查重") { it.openPage(Page.Duplicates, "重复") })
            add(Command("开始查重（计算哈希）", "查重") { it.openPage(Page.Duplicates, "重复"); it.computeHashesAndLoad() })
            add(Command("打开局域网配对", "设备") { it.openPage(Page.Lan, "局域网") })
            add(Command("添加文件夹", "库") { it.addFolder() })
            add(Command("重新扫描全部", "库") { it.rescanAll() })
            add(Command("打开操作记录", "管理") { it.openPage(Page.Operations, "操作记录") })
            add(Command("撤销最近操作", "管理") { it.undoLatest() })
            add(Command("导出元数据 JSON", "备份") { it.exportMetadata() })
            add(Command("导入元数据 JSON", "备份") { it.importMetadata() })
            add(Command("打开设置", "管理") { it.openPage(Page.Settings, "设置") })
            add(Command("打开空间分布", "管理") { it.openPage(Page.Space, "空间分布"); it.loadStorage() })
            add(Command("快捷键帮助", "帮助") { it.showShortcutHelp = true })
            add(Command("新建相册", "相册") {
                it.prompt = PromptReq("新建相册", "相册名") { name ->
                    if (name.isNotBlank()) it.createAlbum(name)
                }
            })
            add(Command("新建标签页", "标签页") { it.newTab() })
            add(Command("恢复最近关闭的标签页", "标签页") { it.restoreClosedTab() })
            state.tags.forEach { tag -> add(Command("标签 · ${tag.name}", "标签") { it.openLibrary("标签 · ${tag.name}", tag = tag.name) }) }
            state.smartFolders.forEach { f -> add(Command("保存视图 · ${f.name}", "智能文件夹") { it.openLibrary(f.name, smartId = f.id, sort = f.sort, layout = f.layout) }) }
            state.albums.forEach { a -> add(Command("相册 · ${a.name}", "相册") { it.openLibrary("相册 · ${a.name}", albumId = a.id) }) }
        }
    }
    val filtered = if (query.isBlank()) commands
        else commands.filter { it.title.contains(query, ignoreCase = true) || it.hint.contains(query, ignoreCase = true) }

    var selectedIndex by remember { mutableStateOf(0) }
    LaunchedEffect(query) { selectedIndex = 0 }
    val listState = androidx.compose.foundation.lazy.rememberLazyListState()
    LaunchedEffect(selectedIndex) {
        if (filtered.isNotEmpty()) {
            try {
                listState.animateScrollToItem(selectedIndex.coerceIn(0, filtered.size - 1))
            } catch (e: Exception) { /* list changed */ }
        }
    }
    val focusRequester = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        try {
            focusRequester.requestFocus()
        } catch (e: Exception) { /* dialog closing */ }
    }

    Dialog(onDismissRequest = { state.showCommandPalette = false }) {
        Surface(shape = RoundedCornerShape(16.dp), color = Panel2, modifier = Modifier.width(560.dp)) {
            Column(Modifier.padding(14.dp)) {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    placeholder = { Text("输入命令…（↑↓ 选择，Enter 执行）") },
                    leadingIcon = { Icon(Icons.Filled.Search, null, Modifier.size(17.dp)) },
                    singleLine = true,
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.fillMaxWidth()
                        .focusRequester(focusRequester)
                        .trackTextFocus(state)
                        .onPreviewKeyEvent { event ->
                            if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                            when (event.key) {
                                Key.DirectionDown -> {
                                    if (filtered.isNotEmpty()) {
                                        selectedIndex = (selectedIndex + 1)
                                            .coerceAtMost(filtered.size - 1)
                                    }
                                    true
                                }
                                Key.DirectionUp -> {
                                    selectedIndex = (selectedIndex - 1).coerceAtLeast(0)
                                    true
                                }
                                Key.Enter -> {
                                    val cmd = filtered.getOrNull(selectedIndex)
                                    if (cmd != null) {
                                        state.showCommandPalette = false
                                        cmd.run(state)
                                    }
                                    true
                                }
                                Key.Escape -> {
                                    state.showCommandPalette = false
                                    true
                                }
                                else -> false
                            }
                        },
                )
                Spacer(Modifier.height(8.dp))
                LazyColumn(state = listState, modifier = Modifier.height(380.dp)) {
                    items(filtered.size, key = { filtered[it].title }) { index ->
                        val cmd = filtered[index]
                        Row(
                            Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp))
                                .background(
                                    if (index == selectedIndex) Panel3 else Color.Transparent,
                                )
                                .clickable { state.showCommandPalette = false; cmd.run(state) }
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(cmd.title, fontSize = 14.sp, modifier = Modifier.weight(1f))
                            Text(cmd.hint, color = Faint, fontSize = 11.sp)
                        }
                    }
                    if (filtered.isEmpty()) {
                        item { Text("没有匹配的命令", color = Muted, modifier = Modifier.padding(12.dp)) }
                    }
                }
            }
        }
    }
}

@Composable
private fun SortMenu(state: AppState) {
    val options = listOf(
        "added_desc" to "最新添加", "added_asc" to "最早添加",
        "taken_desc" to "拍摄最新", "taken_asc" to "拍摄最早",
        "name" to "文件名", "size_desc" to "大小从大到小",
        "size_asc" to "大小从小到大", "rating_desc" to "评分最高",
        "mtime_desc" to "修改最新",
    )
    var expanded by remember { mutableStateOf(false) }
    Box {
        TextButton(onClick = { expanded = true }) {
            Text("排序：${options.firstOrNull { it.first == state.tab.sort }?.second ?: "最新添加"} ▾", fontSize = 12.sp)
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            options.forEach { (value, label) ->
                DropdownMenuItem(
                    text = { Text(label) },
                    leadingIcon = {
                        if (state.tab.sort == value) {
                            Icon(Icons.Filled.Check, "当前排序", modifier = Modifier.size(18.dp))
                        } else {
                            Spacer(Modifier.size(18.dp))
                        }
                    },
                    onClick = {
                        expanded = false
                        state.tab.sort = value
                        state.saveSession()
                        state.refresh()
                    },
                )
            }
        }
    }
}

@Composable
private fun ShortcutHelpDialog(state: AppState) {
    val rows = listOf(
        "?" to "打开本帮助（或 F1）",
        "Ctrl+K" to "命令面板",
        "Ctrl+T / Ctrl+Shift+T" to "新建 / 恢复标签页",
        "Ctrl+W" to "关闭标签页",
        "Ctrl+Z" to "撤销最近操作",
        "Ctrl+A" to "全选当前视图",
        "← → ↑ ↓" to "移动焦点（Shift 扩展选择）",
        "Space / Enter" to "打开或播放焦点素材",
        "F" to "收藏 / 取消收藏",
        "1–5 / 0" to "评分 / 清除评分",
        "Delete" to "移入回收站（需确认）",
        "Ctrl+滚轮" to "调整网格密度",
        "Esc" to "关闭查看器 / 对话框",
    )
    AlertDialog(
        onDismissRequest = { state.showShortcutHelp = false },
        title = { Text("快捷键") },
        text = {
            Column {
                rows.forEach { (key, desc) ->
                    Row(Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
                        Text(key, fontWeight = FontWeight.SemiBold, fontSize = 13.sp,
                            modifier = Modifier.width(150.dp))
                        Text(desc, color = Muted, fontSize = 13.sp)
                    }
                }
                Spacer(Modifier.height(10.dp))
                Text(
                    "搜索语法：tag:旅行 · -tag:截图 · rating:>=4 · type:video · " +
                        "color:red · date:2026-05 · album:假期 · size:>10MB · folder:旅行/日本",
                    color = Muted, fontSize = 12.sp,
                )
            }
        },
        confirmButton = {
            Button(onClick = { state.showShortcutHelp = false }) { Text("知道了") }
        },
    )
}
