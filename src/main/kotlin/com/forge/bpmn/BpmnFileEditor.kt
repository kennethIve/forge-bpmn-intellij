package com.forge.bpmn

import com.intellij.ide.ui.LafManager
import com.intellij.ide.ui.LafManagerListener
import com.intellij.codeHighlighting.BackgroundEditorHighlighter
import com.intellij.codeInsight.daemon.DaemonCodeAnalyzer
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CustomShortcutSet
import com.intellij.openapi.actionSystem.IdeActions
import com.intellij.openapi.actionSystem.KeyboardShortcut
import com.intellij.openapi.actionSystem.Shortcut
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.WriteAction
import com.intellij.openapi.command.CommandProcessor
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.editor.event.DocumentListener
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorState
import com.intellij.openapi.fileEditor.FileEditorManagerEvent
import com.intellij.openapi.fileEditor.FileEditorManagerListener
import com.intellij.openapi.fileEditor.FileEditorWithTextEditors
import com.intellij.openapi.fileEditor.TextEditor
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Computable
import com.intellij.psi.PsiManager
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.SystemInfo
import com.intellij.openapi.util.UserDataHolderBase
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.ui.JBColor
import com.intellij.ui.components.Magnificator
import com.intellij.ui.jcef.JBCefApp
import com.intellij.ui.jcef.JBCefBrowser
import com.intellij.ui.jcef.JBCefBrowserBase
import com.intellij.ui.jcef.JBCefJSQuery
import org.cef.browser.CefBrowser
import org.cef.browser.CefFrame
import org.cef.handler.CefKeyboardHandler
import org.cef.handler.CefKeyboardHandlerAdapter
import org.cef.handler.CefLoadHandlerAdapter
import org.cef.misc.BoolRef
import org.cef.misc.EventFlags
import java.awt.BorderLayout
import java.util.Base64
import java.awt.Toolkit
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.StringSelection
import java.awt.Color
import java.awt.Component
import java.awt.KeyboardFocusManager
import java.awt.MouseInfo
import java.awt.Point
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import java.beans.PropertyChangeListener
import java.lang.reflect.Proxy
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.KeyStroke
import javax.swing.SwingConstants
import javax.swing.SwingUtilities
import kotlin.math.abs
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import com.intellij.openapi.vfs.newvfs.events.VFileContentChangeEvent
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.ui.Messages
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.fileChooser.FileChooserFactory
import com.intellij.openapi.fileChooser.FileSaverDescriptor

class BpmnFileEditor(
    private val project: Project,
    private val file: VirtualFile,
) : UserDataHolderBase(), FileEditor, FileEditorWithTextEditors {
    private val panel = JPanel(BorderLayout())
    private var browser: JBCefBrowser? = null
    private var applyingFromJs = false
    private var loaded = false
    private var pendingSelectId: String? = null
    private var pendingSelectFallback = false
    private var diagramActive = true
    private var askingReload = false
    private var expectExternalChange = false
    private var ignoreExternalUntilMs = 0L
    private val undoShortcutTargets = LinkedHashSet<JComponent>()
    private val themeConnection = project.messageBus.connect()
    private val documentListener = object : DocumentListener {
        override fun documentChanged(event: DocumentEvent) {
            if (applyingFromJs || !loaded || !diagramActive) return
            if (expectExternalChange) {
                expectExternalChange = false
                if (System.currentTimeMillis() < ignoreExternalUntilMs) return
                ApplicationManager.getApplication().invokeLater(
                    { askReloadFromDisk() },
                    ModalityState.nonModal(),
                    project.disposed,
                )
                return
            }
            SwingUtilities.invokeLater { pushXml() }
        }
    }

    init {
        BpmnProblemsSelectionHook.install(project)
        panel.background = JBColor.PanelBackground
        if (!JBCefApp.isSupported()) {
            panel.add(JLabel("JCEF is required for the BPMN diagram editor.", SwingConstants.CENTER), BorderLayout.CENTER)
        } else {
            val b = JBCefBrowser()
            browser = b
            b.component.background = JBColor.PanelBackground
            val query = JBCefJSQuery.create(b as JBCefBrowserBase)
            Disposer.register(b, query)
            query.addHandler { payload ->
                val xml = decodeXmlPayload(payload)
                onEdt {
                    writeXmlFromJs(xml)
                }
                null
            }
            val missingQuery = JBCefJSQuery.create(b as JBCefBrowserBase)
            Disposer.register(b, missingQuery)
            missingQuery.addHandler { payload ->
                val id = decodeXmlPayload(payload).trim().trim('"')
                onEdt {
                    BpmnDiagramNavigator.openXmlAtElementId(project, file, id)
                }
                null
            }
            val selectionQuery = JBCefJSQuery.create(b as JBCefBrowserBase)
            Disposer.register(b, selectionQuery)
            selectionQuery.addHandler { payload ->
                val id = decodeXmlPayload(payload).trim().trim('"')
                onEdt {
                    if (id.isBlank()) {
                        BpmnDiagramNavigator.clearXmlSelectionHighlight(project, file)
                    } else {
                        BpmnDiagramNavigator.syncXmlFromCanvas(project, file, id)
                    }
                }
                null
            }
            // Cross-file shape clipboard: JS writes bpmn-js clip payload → AWT system clipboard.
            val clipQuery = JBCefJSQuery.create(b as JBCefBrowserBase)
            Disposer.register(b, clipQuery)
            clipQuery.addHandler { payload ->
                val text = decodeXmlPayload(payload)
                if (text.startsWith(BPMN_CLIP_PREFIX)) {
                    lastDiagramClip = text
                }
                onEdt { writeSystemClipboardText(text) }
                null
            }
            // Secondary path: JS asks Kotlin for clip when mem is empty (page keydown).
            // Primary path is Cef KEYDOWN → pasteDiagramClipboard (cache/AWT → base64 JS).
            val pasteRequestQuery = JBCefJSQuery.create(b as JBCefBrowserBase)
            Disposer.register(b, pasteRequestQuery)
            pasteRequestQuery.addHandler { _ ->
                val text = resolveDiagramClipText()
                if (text != null) {
                    JBCefJSQuery.Response(text)
                } else {
                    JBCefJSQuery.Response("")
                }
            }
            val exportQuery = JBCefJSQuery.create(b as JBCefBrowserBase)
            Disposer.register(b, exportQuery)
            exportQuery.addHandler { payload ->
                val text = decodeXmlPayload(payload)
                onEdt { handleExportPayload(text) }
                null
            }
            val exportErrorQuery = JBCefJSQuery.create(b as JBCefBrowserBase)
            Disposer.register(b, exportErrorQuery)
            exportErrorQuery.addHandler { payload ->
                val msg = decodeXmlPayload(payload)
                onEdt { notifyExport("Could not export the diagram" + if (msg.isBlank()) "." else ": $msg", error = true) }
                null
            }
            b.jbCefClient.addLoadHandler(object : CefLoadHandlerAdapter() {
                override fun onLoadEnd(br: CefBrowser?, frame: CefFrame?, status: Int) {
                    if (frame == null || !frame.isMain) return
                    loaded = true
                    val inject = "window.__onXmlChange = function(xml) { " +
                        query.inject("JSON.stringify(xml)") +
                        " };" +
                        "window.__onElementMissing = function(id) { " +
                        missingQuery.inject("JSON.stringify(id)") +
                        " };" +
                        "window.__onSelectionChanged = function(id) { " +
                        selectionQuery.inject("JSON.stringify(id || '')") +
                        " };" +
                        "window.__onDiagramClip = function(text) { " +
                        clipQuery.inject("JSON.stringify(text)") +
                        " };" +
                        "window.__requestSystemClipPaste = function() { " +
                        pasteRequestQuery.inject(
                            "'1'",
                            "function(response){if(response){window.__diagramPasteFromSystemClip&&window.__diagramPasteFromSystemClip(response);}}",
                            "function(c,m){}",
                        ) +
                        " };" +
                        "window.__onExport = function(payload) { " +
                        exportQuery.inject("JSON.stringify(payload)") +
                        " };" +
                        "window.__onExportError = function(msg) { " +
                        exportErrorQuery.inject("JSON.stringify(msg)") +
                        " };"
                    br?.executeJavaScript(inject, br.url, 0)
                    SwingUtilities.invokeLater {
                        applyTheme()
                        pushXml()
                        attachCanvasZoom(b)
                        registerUndoRedoShortcuts(b)
                        flushPendingSelect()
                    }
                }
            }, b.cefBrowser)
            b.jbCefClient.addKeyboardHandler(object : CefKeyboardHandlerAdapter() {
                override fun onPreKeyEvent(
                    browser: CefBrowser?,
                    event: CefKeyboardHandler.CefKeyEvent?,
                    isKeyboardShortcut: BoolRef?,
                ): Boolean {
                    if (browser == null || event == null) return false
                    val isRawKeyDown = event.type == CefKeyboardHandler.CefKeyEvent.EventType.KEYEVENT_RAWKEYDOWN
                    val isKeyDown = event.type == CefKeyboardHandler.CefKeyEvent.EventType.KEYEVENT_KEYDOWN
                    if (!isRawKeyDown && !isKeyDown) return false
                    val control = (event.modifiers and EventFlags.EVENTFLAG_CONTROL_DOWN) != 0
                    val meta = (event.modifiers and EventFlags.EVENTFLAG_COMMAND_DOWN) != 0
                    val shift = (event.modifiers and EventFlags.EVENTFLAG_SHIFT_DOWN) != 0
                    val alt = (event.modifiers and EventFlags.EVENTFLAG_ALT_DOWN) != 0
                    if (alt || !(control || meta)) return false
                    val code = event.windows_key_code
                    val isZ = matchesCefKey(event, 'Z')
                    val isY = matchesCefKey(event, 'Y')
                    val isC = isKeyDown && (code == 'C'.code || code == 'c'.code)
                    val isV = isKeyDown && (code == 'V'.code || code == 'v'.code)
                    val isX = isKeyDown && (code == 'X'.code || code == 'x'.code)
                    if (!isZ && !isY && !isC && !isV && !isX) return false
                    // Let CEF/browser handle text undo/copy/paste/cut in FEEL, Name, etc.
                    if (event.focus_on_editable_field) return false
                    when {
                        // Cross-file: Kotlin reads companion cache / AWT and injects via base64.
                        // Same-file with empty cache falls through to __diagramPaste (mem-first).
                        isV -> pasteDiagramClipboard(browser)
                        else -> {
                            val call = when {
                                isC -> "window.__diagramCopy && window.__diagramCopy();"
                                isX -> "window.__diagramCut && window.__diagramCut();"
                                else -> {
                                    val redo = isY || (isZ && shift)
                                    "window.__handleDiagramUndoKey && window.__handleDiagramUndoKey($redo);"
                                }
                            }
                            browser.executeJavaScript(call, browser.url, 0)
                        }
                    }
                    isKeyboardShortcut?.set(true)
                    return true
                }

                override fun onKeyEvent(
                    browser: CefBrowser?,
                    event: CefKeyboardHandler.CefKeyEvent?,
                ): Boolean {
                    if (!SystemInfo.isMac || browser == null || event == null) return false
                    if (event.type != CefKeyboardHandler.CefKeyEvent.EventType.KEYEVENT_RAWKEYDOWN &&
                        event.type != CefKeyboardHandler.CefKeyEvent.EventType.KEYEVENT_KEYDOWN) return false
                    if (!event.focus_on_editable_field) return false
                    val meta = (event.modifiers and EventFlags.EVENTFLAG_COMMAND_DOWN) != 0
                    val alt = (event.modifiers and EventFlags.EVENTFLAG_ALT_DOWN) != 0
                    val ctrl = (event.modifiers and EventFlags.EVENTFLAG_CONTROL_DOWN) != 0
                    if (!meta || alt || ctrl || !matchesCefKey(event, 'Z')) return false
                    val shift = (event.modifiers and EventFlags.EVENTFLAG_SHIFT_DOWN) != 0
                    val frame = browser.focusedFrame ?: return false
                    if (shift) frame.redo() else frame.undo()
                    return true
                }
            }, b.cefBrowser)
            FileDocumentManager.getInstance().getDocument(file)?.addDocumentListener(documentListener, this)
            b.loadURL(BpmnAssets.root.resolve("index.html").toUri().toString())
            panel.add(b.component, BorderLayout.CENTER)
            registerUndoRedoShortcuts(b)
            panel.addComponentListener(object : ComponentAdapter() {
                override fun componentResized(e: ComponentEvent) {
                    if (loaded) SwingUtilities.invokeLater { notifyResized() }
                }
            })
            themeConnection.subscribe(LafManagerListener.TOPIC, LafManagerListener {
                SwingUtilities.invokeLater { applyTheme() }
            })
            themeConnection.subscribe(VirtualFileManager.VFS_CHANGES, object : BulkFileListener {
                override fun after(events: List<VFileEvent>) {
                    for (event in events) {
                        if (event is VFileContentChangeEvent && event.file == file &&
                            !applyingFromJs &&
                            System.currentTimeMillis() >= ignoreExternalUntilMs
                        ) {
                            expectExternalChange = true
                        }
                    }
                }
            })
            // Flush canvas edits before leaving the BPMN tab; avoid pushXml while XML-focused
            // so a round-trip select does not reimport and wipe commandStack.
            themeConnection.subscribe(
                FileEditorManagerListener.FILE_EDITOR_MANAGER,
                object : FileEditorManagerListener {
                    override fun selectionChanged(event: FileEditorManagerEvent) {
                        if (event.oldEditor === this@BpmnFileEditor) {
                            flushPersistFromJs()
                            setDiagramActive(false)
                        }
                        if (event.newEditor === this@BpmnFileEditor) {
                            setDiagramActive(true)
                            requestProblemsHighlight()
                        }
                    }
                },
            )
        }
    }


    companion object {
        private const val BPMN_CLIP_PREFIX = "bpmn-js-clip----"

        /** Shared across editors so file A copy is visible to file B paste without relying on AWT alone. */
        @Volatile
        var lastDiagramClip: String? = null
    }

    private fun resolveDiagramClipText(): String? {
        val cached = lastDiagramClip
        if (cached != null && cached.startsWith(BPMN_CLIP_PREFIX)) return cached
        val awt = readSystemClipboardText()
        return if (awt != null && awt.startsWith(BPMN_CLIP_PREFIX)) awt else null
    }

    /** Prefer companion cache (cross-file), then AWT; fall back to in-modeler clipboard. */
    private fun pasteDiagramClipboard(browser: CefBrowser) {
        val text = resolveDiagramClipText()
        if (text != null) {
            val b64 = Base64.getEncoder().encodeToString(text.toByteArray(Charsets.UTF_8))
            browser.executeJavaScript(
                "window.__diagramPasteFromSystemClipB64 && window.__diagramPasteFromSystemClipB64(" +
                    jsString(b64) +
                    ");",
                browser.url,
                0,
            )
        } else {
            browser.executeJavaScript(
                "window.__diagramPaste && window.__diagramPaste();",
                browser.url,
                0,
            )
        }
    }

    private fun writeSystemClipboardText(text: String) {
        if (text.isEmpty()) return
        try {
            Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(text), null)
        } catch (_: Exception) {
        }
    }

    private fun readSystemClipboardText(): String? {
        return try {
            val clip = Toolkit.getDefaultToolkit().systemClipboard
            if (!clip.isDataFlavorAvailable(DataFlavor.stringFlavor)) return null
            clip.getData(DataFlavor.stringFlavor) as? String
        } catch (_: Exception) {
            null
        }
    }

    private fun onEdt(block: () -> Unit) {
        val app = ApplicationManager.getApplication()
        if (app.isDispatchThread) block() else app.invokeAndWait(block)
    }

    private fun decodeXmlPayload(payload: String): String {
        val trimmed = payload.trim()
        if (trimmed.length >= 2 && trimmed.startsWith("\"") && trimmed.endsWith("\"")) {
            return trimmed.substring(1, trimmed.length - 1)
                .replace("\\\\", "\\")
                .replace("\\n", "\n")
                .replace("\\r", "\r")
                .replace("\\t", "\t")
                .replace("\\\"", "\"")
        }
        return payload
    }

    private fun writeXmlFromJs(xml: String) {
        if (!file.isValid) return
        applyingFromJs = true
        ignoreExternalUntilMs = System.currentTimeMillis() + 1000
        try {
            val manager = FileDocumentManager.getInstance()
            val doc = manager.getDocument(file)
            if (doc != null) {
                if (doc.text != xml) {
                    CommandProcessor.getInstance().runUndoTransparentAction {
                        WriteAction.run<RuntimeException> { doc.setText(xml) }
                    }
                }
                if (manager.isFileModified(file)) {
                    manager.saveDocument(doc)
                }
            } else {
                val bytes = xml.toByteArray(Charsets.UTF_8)
                if (!file.contentsToByteArray().contentEquals(bytes)) {
                    WriteAction.run<RuntimeException> { file.setBinaryContent(bytes) }
                }
            }
        } finally {
            applyingFromJs = false
        }
    }

    private fun handleExportPayload(payload: String) {
        val nl = payload.indexOf('\n')
        if (nl <= 0) return
        val format = payload.substring(0, nl).trim().lowercase()
        val data = payload.substring(nl + 1)
        if (format != "svg" && format != "png") return
        val bytes = if (format == "png") {
            try {
                Base64.getDecoder().decode(data.filter { !it.isWhitespace() })
            } catch (_: IllegalArgumentException) {
                notifyExport("Could not export PNG.", error = true)
                return
            }
        } else {
            data.toByteArray(Charsets.UTF_8)
        }
        val descriptor = FileSaverDescriptor(
            if (format == "png") "Export PNG" else "Export SVG",
            if (format == "png") "PNG for chat and slides (light canvas)" else "SVG for documents and print (light canvas)",
            format,
        )
        val dialog = FileChooserFactory.getInstance().createSaveFileDialog(descriptor, project)
        val suggested = file.nameWithoutExtension + "." + format
        val wrapper = file.parent?.let { dialog.save(it, suggested) } ?: dialog.save(suggested)
        if (wrapper == null) return
        try {
            val io = wrapper.file
            io.parentFile?.mkdirs()
            io.writeBytes(bytes)
            wrapper.getVirtualFile(true)
            notifyExport("Exported ${io.name}")
        } catch (_: Exception) {
            notifyExport("Could not write ${wrapper.file.name}.", error = true)
        }
    }

    private fun notifyExport(message: String, error: Boolean = false) {
        NotificationGroupManager.getInstance()
            .getNotificationGroup("Forge BPMN")
            .createNotification(
                message,
                if (error) NotificationType.ERROR else NotificationType.INFORMATION,
            )
            .notify(project)
    }

    private fun jsString(value: String): String {
        val sb = StringBuilder(value.length + 2)
        sb.append('"')
        for (ch in value) {
            when (ch) {
                '\\' -> sb.append("\\\\")
                '"' -> sb.append("\\\"")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> {
                    val code = ch.code
                    if (code < 0x20) sb.append("\\u%04x".format(code)) else sb.append(ch)
                }
            }
        }
        sb.append('"')
        return sb.toString()
    }


    private fun notifyResized() {
        val b = browser ?: return
        if (!loaded) return
        b.cefBrowser.executeJavaScript(
            "window.__resized && window.__resized();",
            b.cefBrowser.url,
            0,
        )
    }

    private fun fitViewport() {
        val b = browser ?: return
        if (!loaded) return
        b.cefBrowser.executeJavaScript(
            "window.__fit && window.__fit();",
            b.cefBrowser.url,
            0,
        )
    }

    private fun hex(c: Color): String {
        return String.format("#%02x%02x%02x", c.red, c.green, c.blue)
    }

    private fun isHighContrastTheme(): Boolean {
        val lookAndFeel = LafManager.getInstance().currentUIThemeLookAndFeel ?: return false
        val id = lookAndFeel.id
        val name = lookAndFeel.name
        return id.contains("HighContrast", ignoreCase = true) ||
            id.contains("High_Contrast", ignoreCase = true) ||
            name.contains("High contrast", ignoreCase = true) ||
            name.contains("HighContrast", ignoreCase = true)
    }

    private fun applyTheme() {
        val b = browser ?: return
        if (!loaded) return
        val dark = !JBColor.isBright()
        val hc = isHighContrastTheme()
        val scheme = EditorColorsManager.getInstance().globalScheme
        // Fixed BPMN tokens so Light IDE never keeps a charcoal canvas/shapes.
        val canvas = if (dark) "#1E1F22" else "#F7F8FA"
        val panelBg = if (dark) "#2B2D30" else "#FFFFFF"
        val fg = if (dark) "#DFE1E5" else "#1E1F22"
        val accent = "#3574F0"
        val border = hex(JBColor.namedColor("Borders.color", JBColor.border()))
        val muted = hex(JBColor.namedColor("Label.infoForeground", JBColor.GRAY))
        val input = hex(JBColor.namedColor("TextField.background", scheme.defaultBackground))
        val hover = hex(JBColor.namedColor("ActionButton.hoverBackground", JBColor.GRAY))
        panel.background = JBColor.PanelBackground
        b.component.background = JBColor.PanelBackground
        b.cefBrowser.executeJavaScript(
            "window.__applyTheme && window.__applyTheme({dark:" + dark +
                ",hc:" + hc +
                ",bg:" + jsString(panelBg) +
                ",canvas:" + jsString(canvas) +
                ",panel:" + jsString(panelBg) +
                ",fg:" + jsString(fg) +
                ",muted:" + jsString(muted) +
                ",border:" + jsString(border) +
                ",input:" + jsString(input) +
                ",hover:" + jsString(hover) +
                ",accent:" + jsString(accent) +
                "});",
            b.cefBrowser.url,
            0,
        )
    }

    fun selectElement(elementId: String, fallbackToXml: Boolean = false) {
        val b = browser ?: return
        if (elementId.isBlank()) return
        if (!loaded) {
            pendingSelectId = elementId
            pendingSelectFallback = fallbackToXml
            return
        }
        val opts = if (fallbackToXml) "{fallback:true}" else "{fallback:false}"
        b.cefBrowser.executeJavaScript(
            "window.__selectElement && window.__selectElement(" + jsString(elementId) + "," + opts + ");",
            b.cefBrowser.url,
            0,
        )
    }

    private fun flushPendingSelect() {
        val id = pendingSelectId ?: return
        pendingSelectId = null
        val fallback = pendingSelectFallback
        // __loadXml is async in JS; give import a moment before select/fallback.
        SwingUtilities.invokeLater {
            javax.swing.Timer(350) {
                selectElement(id, fallback)
            }.apply {
                isRepeats = false
                start()
            }
        }
    }

    private fun askReloadFromDisk() {
        if (project.isDisposed || !loaded || askingReload || !file.isValid) return
        askingReload = true
        try {
            val choice = Messages.showDialog(
                project,
                "This BPMN file was changed outside the editor. Reload the diagram from disk, or keep your version?",
                "File changed on disk",
                arrayOf("Reload", "Keep mine"),
                0,
                Messages.getQuestionIcon(),
            )
            when (choice) {
                0 -> reloadFromFile()
                1 -> {
                    // Keep canvas XML: re-export from JS onto the document.
                    val b = browser ?: return
                    b.cefBrowser.executeJavaScript(
                        "(async function(){ try { var r = await window.modeler.saveXML({format:true}); if (window.__onXmlChange) window.__onXmlChange(r.xml); } catch(e) {} })();",
                        b.cefBrowser.url,
                        0,
                    )
                }
            }
        } finally {
            askingReload = false
            SwingUtilities.invokeLater {
                val b = browser ?: return@invokeLater
                b.component.requestFocusInWindow()
            }
        }
    }

    fun setDiagramActive(value: Boolean) {
        if (diagramActive == value) {
            if (value) SwingUtilities.invokeLater { pushXml() }
            return
        }
        diagramActive = value
        if (value) SwingUtilities.invokeLater { pushXml() }
    }

    /** Push pending canvas XML to the document before the XML tab (or another file) takes focus. */
    private fun flushPersistFromJs() {
        val b = browser ?: return
        if (!loaded) return
        b.cefBrowser.executeJavaScript(
            "window.__flushPersistNow && window.__flushPersistNow();",
            b.cefBrowser.url,
            0,
        )
    }

    fun reloadFromFile() {
        // Force JS re-import so disk changes apply even when XML text matches a stale cache.
        pushXml(force = true)
    }

    private fun pushXml(force: Boolean = false) {
        val b = browser ?: return
        if (!loaded || !file.isValid) return
        val xml = if (force) {
            String(file.contentsToByteArray(), Charsets.UTF_8)
        } else {
            ApplicationManager.getApplication().runReadAction(Computable {
                FileDocumentManager.getInstance().getDocument(file)?.text
            }) ?: String(file.contentsToByteArray(), Charsets.UTF_8)
        }
        val call = if (force) {
            "window.__loadXml && window.__loadXml(" + jsString(xml) + ", true);"
        } else {
            "window.__loadXml && window.__loadXml(" + jsString(xml) + ");"
        }
        b.cefBrowser.executeJavaScript(call, b.cefBrowser.url, 0)
    }

    /**
     * The BPMN tab is not a [TextEditor], so the daemon skips it unless we expose the
     * companion XML editor. Without this, Problems → File stays empty until the XML tab
     * is selected.
     */
    private fun xmlTextEditor(): TextEditor? {
        if (project.isDisposed || !file.isValid) return null
        return FileEditorManager.getInstance(project).getEditors(file)
            .filterIsInstance<TextEditor>()
            .firstOrNull { !it.editor.isDisposed }
    }

    override fun getEmbeddedEditors(): List<Editor> {
        val editor = xmlTextEditor()?.editor ?: return emptyList()
        return listOf(editor)
    }

    override fun getBackgroundHighlighter(): BackgroundEditorHighlighter? {
        return xmlTextEditor()?.backgroundHighlighter
    }

    override fun selectNotify() {
        requestProblemsHighlight()
    }

    private fun requestProblemsHighlight(retryIfXmlMissing: Boolean = true) {
        if (project.isDisposed || !file.isValid) return
        if (xmlTextEditor() == null) {
            if (retryIfXmlMissing) {
                SwingUtilities.invokeLater { requestProblemsHighlight(retryIfXmlMissing = false) }
            }
            return
        }
        val psi = ApplicationManager.getApplication().runReadAction(Computable {
            if (project.isDisposed || !file.isValid) null
            else PsiManager.getInstance(project).findFile(file)
        }) ?: return
        DaemonCodeAnalyzer.getInstance(project).restart(psi, "BpmnFileEditor.open")
    }

    override fun getComponent(): JComponent = panel
    override fun getPreferredFocusedComponent(): JComponent = panel
    override fun getName(): String = "BPMN"
    override fun setState(state: FileEditorState) {}
    override fun isModified(): Boolean = FileDocumentManager.getInstance().isFileModified(file)
    override fun isValid(): Boolean = file.isValid
    override fun addPropertyChangeListener(listener: PropertyChangeListener) {}
    override fun removePropertyChangeListener(listener: PropertyChangeListener) {}
    override fun getFile(): VirtualFile = file
    override fun dispose() {
        themeConnection.disconnect()
        browser?.let { Disposer.dispose(it) }
    }

    private fun attachCanvasZoom(b: JBCefBrowser) {
        val mag = Magnificator { scale, at ->
            jsZoomBy(b, scale, at.x.toDouble(), at.y.toDouble())
            at
        }
        panel.putClientProperty(Magnificator.CLIENT_PROPERTY_KEY, mag)
        b.component.putClientProperty(Magnificator.CLIENT_PROPERTY_KEY, mag)
        val ui = browserUi(b)
        if (ui is JComponent) {
            ui.putClientProperty(Magnificator.CLIENT_PROPERTY_KEY, mag)
            installAppleMagnify(ui, b)
        }
        installAppleMagnify(panel, b)
    }

    private fun browserUi(b: JBCefBrowser): Component {
        try {
            val method = b.javaClass.methods.find { it.name == "getBrowserComponent" && it.parameterCount == 0 }
            val component = method?.invoke(b)
            if (component is Component) return component
        } catch (_: Throwable) {
        }
        try {
            val ui = b.cefBrowser.uiComponent
            if (ui is Component) return ui
        } catch (_: Throwable) {
        }
        return b.component
    }

    private fun jsZoomBy(b: JBCefBrowser, factor: Double, x: Double, y: Double) {
        if (!loaded || !factor.isFinite() || abs(factor - 1.0) < 0.0001) return
        val sx = if (x.isFinite()) x.toString() else "undefined"
        val sy = if (y.isFinite()) y.toString() else "undefined"
        b.cefBrowser.executeJavaScript(
            "window.__zoomBy && window.__zoomBy(" + factor + "," + sx + "," + sy + ");",
            b.cefBrowser.url,
            0,
        )
    }

    private fun installAppleMagnify(target: JComponent, b: JBCefBrowser) {
        try {
            val gestureUtilities = Class.forName("com.apple.eawt.event.GestureUtilities")
            val listenerClass = Class.forName("com.apple.eawt.event.MagnificationListener")
            val eventClass = Class.forName("com.apple.eawt.event.MagnificationEvent")
            val getMagnification = eventClass.getMethod("getMagnification")
            val listener = Proxy.newProxyInstance(listenerClass.classLoader, arrayOf(listenerClass)) { _, method, args ->
                if (method.name == "magnify" && !args.isNullOrEmpty()) {
                    val mag = (getMagnification.invoke(args[0]) as Number).toDouble()
                    val factor = 1.0 + mag
                    val at = pointerIn(target)
                    jsZoomBy(b, factor, at.x.toDouble(), at.y.toDouble())
                }
                null
            }
            val gestureListener = Class.forName("com.apple.eawt.event.GestureListener")
            gestureUtilities.getMethod("addGestureListenerTo", JComponent::class.java, gestureListener)
                .invoke(null, target, listener)
        } catch (_: Throwable) {
        }
    }

    private fun pointerIn(target: Component): Point {
        return try {
            val loc = MouseInfo.getPointerInfo()?.location ?: return Point(target.width / 2, target.height / 2)
            SwingUtilities.convertPointFromScreen(loc, target)
            loc
        } catch (_: Throwable) {
            Point(target.width / 2, target.height / 2)
        }
    }

    private fun registerUndoRedoShortcuts(b: JBCefBrowser) {
        val targets = mutableListOf<JComponent>()
        val ui = browserUi(b)
        if (ui is JComponent && undoShortcutTargets.add(ui)) targets.add(ui)
        if (undoShortcutTargets.add(panel)) targets.add(panel)
        if (targets.isEmpty()) return

        val undoShortcuts = buildUndoShortcutSet()
        val redoShortcuts = buildRedoShortcutSet()
        val undoAction = object : DumbAwareAction() {
            override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT
            override fun update(e: AnActionEvent) {
                e.presentation.isEnabled = loaded && browser != null
            }
            override fun actionPerformed(e: AnActionEvent) {
                dispatchDiagramUndoRedo(b, redo = false, inputEvent = e.inputEvent)
            }
        }
        val redoAction = object : DumbAwareAction() {
            override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT
            override fun update(e: AnActionEvent) {
                e.presentation.isEnabled = loaded && browser != null
            }
            override fun actionPerformed(e: AnActionEvent) {
                dispatchDiagramUndoRedo(b, redo = true, inputEvent = e.inputEvent)
            }
        }
        for (target in targets) {
            undoAction.registerCustomShortcutSet(undoShortcuts, target, this)
            redoAction.registerCustomShortcutSet(redoShortcuts, target, this)
        }
    }

    private fun buildUndoShortcutSet(): CustomShortcutSet {
        val shortcuts = LinkedHashSet<Shortcut>()
        ActionManager.getInstance()?.getAction(IdeActions.ACTION_UNDO)?.shortcutSet?.shortcuts?.forEach {
            shortcuts.add(it)
        }
        shortcuts.add(KeyboardShortcut(KeyStroke.getKeyStroke(KeyEvent.VK_Z, InputEvent.CTRL_DOWN_MASK), null))
        shortcuts.add(KeyboardShortcut(KeyStroke.getKeyStroke(KeyEvent.VK_Z, InputEvent.META_DOWN_MASK), null))
        return CustomShortcutSet(*shortcuts.toTypedArray())
    }

    private fun buildRedoShortcutSet(): CustomShortcutSet {
        val shortcuts = LinkedHashSet<Shortcut>()
        ActionManager.getInstance()?.getAction(IdeActions.ACTION_REDO)?.shortcutSet?.shortcuts?.forEach {
            shortcuts.add(it)
        }
        shortcuts.add(KeyboardShortcut(KeyStroke.getKeyStroke(KeyEvent.VK_Y, InputEvent.CTRL_DOWN_MASK), null))
        shortcuts.add(KeyboardShortcut(KeyStroke.getKeyStroke(KeyEvent.VK_Z, InputEvent.CTRL_DOWN_MASK or InputEvent.SHIFT_DOWN_MASK), null))
        shortcuts.add(KeyboardShortcut(KeyStroke.getKeyStroke(KeyEvent.VK_Z, InputEvent.META_DOWN_MASK or InputEvent.SHIFT_DOWN_MASK), null))
        return CustomShortcutSet(*shortcuts.toTypedArray())
    }

    private fun isBrowserUndoRedoKeyEvent(e: KeyEvent): Boolean {
        val ctrlOrMeta = e.isControlDown || e.isMetaDown
        if (!ctrlOrMeta || e.isAltDown) return false
        return e.keyCode == KeyEvent.VK_Z || e.keyCode == KeyEvent.VK_Y
    }

    private fun dispatchDiagramUndoRedo(b: JBCefBrowser, redo: Boolean, inputEvent: InputEvent?) {
        if (!loaded) return
        val ui = browserUi(b)
        val focusOwner = KeyboardFocusManager.getCurrentKeyboardFocusManager().focusOwner
        // In OSR mode, forward the original KeyEvent (preserving Windows rawCode/scancode) to CEF
        // so Chromium's live focus_on_editable_field routes FEEL/Name/direct-edit to native/CM undo
        // and canvas focus to onPreKeyEvent -> __handleDiagramUndoKey.
        if (b.isOffScreenRendering && inputEvent is KeyEvent && isBrowserUndoRedoKeyEvent(inputEvent) && focusOwner === ui) {
            b.cefBrowser.sendKeyEvent(inputEvent)
            return
        }
        b.cefBrowser.executeJavaScript(
            "window.__handleDiagramUndoKey && window.__handleDiagramUndoKey($redo);",
            b.cefBrowser.url,
            0,
        )
    }

    private fun matchesCefKey(event: CefKeyboardHandler.CefKeyEvent, upper: Char): Boolean {
        val lower = upper.lowercaseChar()
        val code = event.windows_key_code
        if (code == upper.code || code == lower.code) return true
        return code == 0 && event.unmodified_character.lowercaseChar() == lower
    }
}
