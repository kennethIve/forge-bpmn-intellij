package com.forge.bpmn

import com.intellij.analysis.problemsView.toolWindow.ProblemNode
import com.intellij.analysis.problemsView.toolWindow.ProblemsView
import com.intellij.analysis.problemsView.toolWindow.ProblemsViewPanel
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.WriteIntentReadAction
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.util.Computable
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.editor.markup.RangeHighlighter
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Key
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ex.ToolWindowManagerListener
import com.intellij.ui.content.ContentManagerEvent
import com.intellij.ui.content.ContentManagerListener
import java.awt.AWTEvent
import java.awt.KeyboardFocusManager
import java.awt.Toolkit
import java.awt.event.AWTEventListener
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.JTree
import javax.swing.SwingUtilities
import javax.swing.event.TreeSelectionListener
import javax.swing.tree.TreePath

/**
 * Problems File-tab rows only navigate on double-click / F4 unless Autoscroll to Source
 * is on. UX wants a single click to select the canvas element: listen to the Problems
 * tree selection (public [ProblemsViewPanel.getTree]) and, when the change is
 * user-driven (mouse press on the tree, or keyboard focus already in the tree),
 * resolve the highlight's `id` attribute and call [BpmnDiagramNavigator].
 *
 * Do **not** require focus to already be inside the Problems tree: after a navigate
 * that moves focus to XML, the next row click must still move the caret. An
 * [AWTEventListener] marks mouse-presses over the tree *before* focus transfers,
 * so the selection listener is not gated on current focus owner.
 *
 * Avoids internal [com.intellij.analysis.problemsView.toolWindow.HighlightingProblem] —
 * uses public [ProblemNode] line/column instead.
 */
object BpmnProblemsSelectionHook {
    private val INSTALLED = Key.create<Boolean>("forge.bpmn.problems.hook.installed")
    private const val TREE_LISTENER_PROP = "forge.bpmn.problems.tree.listener"
    private const val TREE_AWT_PROP = "forge.bpmn.problems.tree.awt"
    /** How long after a mouse-press on the tree we treat selection changes as user-driven. */
    private const val USER_GESTURE_MS = 750L
    private val LOG = Logger.getInstance(BpmnProblemsSelectionHook::class.java)
    private val UNAVAILABLE = Key.create<Boolean>("forge.bpmn.problems.hook.unavailable")

    /**
     * On 2026.3, Problems View lives in the bundled plugin `com.intellij.problemsView`.
     * If that plugin is missing or not a classloader parent, [ProblemsView] resolution
     * throws [NoClassDefFoundError] — catch it so a tool-window state change cannot
     * take down the EDT. After the first failure, skip further attempts.
     */
    private fun runProblemsHook(project: Project, action: () -> Unit) {
        if (project.isDisposed) return
        if (project.getUserData(UNAVAILABLE) == true) return
        try {
            action()
        } catch (t: LinkageError) {
            project.putUserData(UNAVAILABLE, true)
            LOG.warn("Problems View API is not visible; skipping click-to-select hook", t)
        } catch (t: ClassNotFoundException) {
            project.putUserData(UNAVAILABLE, true)
            LOG.warn("Problems View API is not visible; skipping click-to-select hook", t)
        }
    }

    fun install(project: Project) {
        if (project.isDisposed) return
        if (project.getUserData(INSTALLED) == true) return
        project.putUserData(INSTALLED, true)

        val connection = project.messageBus.connect(project)
        connection.subscribe(ToolWindowManagerListener.TOPIC, object : ToolWindowManagerListener {
            override fun toolWindowShown(toolWindow: ToolWindow) {
                runProblemsHook(project) {
                    if (toolWindow.id == ProblemsView.ID) {
                        attachAll(project)
                    }
                }
            }

            override fun stateChanged(toolWindowManager: com.intellij.openapi.wm.ToolWindowManager) {
                runProblemsHook(project) { attachAll(project) }
            }
        })

        runProblemsHook(project) {
            ProblemsView.getToolWindow(project)?.contentManager?.addContentManagerListener(
                object : ContentManagerListener {
                    override fun contentAdded(event: ContentManagerEvent) {
                        runProblemsHook(project) { attachAll(project) }
                    }

                    override fun selectionChanged(event: ContentManagerEvent) {
                        runProblemsHook(project) { attachAll(project) }
                    }
                },
            )
        }

        ApplicationManager.getApplication().invokeLater(
            { runProblemsHook(project) { attachAll(project) } },
            ModalityState.any(),
            project.disposed,
        )
    }

    private fun attachAll(project: Project) {
        if (project.isDisposed) return
        val tw = ProblemsView.getToolWindow(project) ?: return
        for (content in tw.contentManager.contents) {
            val panel = content.component as? ProblemsViewPanel ?: continue
            attachToTree(project, panel)
        }
        ProblemsView.getSelectedPanel(project)?.let { attachToTree(project, it) }
    }

    private fun attachToTree(project: Project, panel: ProblemsViewPanel) {
        val tree = panel.tree
        if (tree.getClientProperty(TREE_LISTENER_PROP) != null) return

        // Mark user clicks before focus moves to the tree (selection often fires while
        // focus is still on the XML editor after a prior navigate).
        var gestureSeq = 0L
        var handledGestureSeq = 0L
        var gestureUntilMs = 0L
        var lastHandledKey: String? = null

        fun selectNode(node: ProblemNode, force: Boolean) {
            val file = node.file
            if (!"bpmn".equals(file.extension, ignoreCase = true)) return
            val elementId = resolveElementId(project, node) ?: return
            val key = "${file.path}#$elementId"
            // Same lead re-fired by refresh while focus stays in the tree: skip.
            // Explicit click or different id (A→B) always navigates; openXmlAtElementId forces caret.
            if (!force && key == lastHandledKey) return
            lastHandledKey = key
            BpmnDiagramNavigator.select(project, file, elementId)
        }

        val awtListener = AWTEventListener { event ->
            if (event !is MouseEvent || event.id != MouseEvent.MOUSE_PRESSED) return@AWTEventListener
            if (!SwingUtilities.isLeftMouseButton(event) || event.isPopupTrigger) return@AWTEventListener
            if (event.clickCount != 1) return@AWTEventListener
            if (event.isControlDown || event.isMetaDown || event.isShiftDown || event.isAltDown) return@AWTEventListener
            val src = event.component ?: return@AWTEventListener
            if (SwingUtilities.isDescendingFrom(src, tree)) {
                gestureSeq++
                gestureUntilMs = System.currentTimeMillis() + USER_GESTURE_MS
            }
        }
        Toolkit.getDefaultToolkit().addAWTEventListener(awtListener, AWTEvent.MOUSE_EVENT_MASK)
        tree.putClientProperty(TREE_AWT_PROP, awtListener)

        val listener = TreeSelectionListener { ev ->
            if (project.isDisposed) return@TreeSelectionListener

            val focus = KeyboardFocusManager.getCurrentKeyboardFocusManager().focusOwner
            val focusInTree = focus != null && SwingUtilities.isDescendingFrom(focus, tree)
            val userGesture = System.currentTimeMillis() <= gestureUntilMs && handledGestureSeq != gestureSeq
            // User click (even with focus still on XML) or keyboard nav while tree focused.
            // Daemon tree rebuilds that reselect a node are ignored.
            if (!userGesture && !focusInTree) return@TreeSelectionListener
            if (userGesture) {
                handledGestureSeq = gestureSeq
            }

            val path = ev?.newLeadSelectionPath ?: tree.selectionPath ?: return@TreeSelectionListener
            val node = path.lastPathComponent as? ProblemNode ?: return@TreeSelectionListener
            selectNode(node, force = userGesture)
        }
        val mouseListener = object : MouseAdapter() {
            override fun mousePressed(e: MouseEvent) {
                if (project.isDisposed) return
                if (!SwingUtilities.isLeftMouseButton(e) || e.isPopupTrigger) return
                if (e.clickCount != 1) return
                if (e.isControlDown || e.isMetaDown || e.isShiftDown || e.isAltDown) return
                if (handledGestureSeq == gestureSeq) return
                val path = pathAtRow(tree, e.x, e.y) ?: return
                if (!tree.isPathSelected(path)) return
                val node = path.lastPathComponent as? ProblemNode ?: return
                handledGestureSeq = gestureSeq
                selectNode(node, force = true)
            }
        }
        tree.putClientProperty(TREE_LISTENER_PROP, listener)
        tree.addTreeSelectionListener(listener)
        tree.addMouseListener(mouseListener)
    }

    private fun pathAtRow(tree: JTree, x: Int, y: Int): TreePath? {
        tree.getPathForLocation(x, y)?.let { return it }
        val row = tree.getClosestRowForLocation(x, y)
        if (row < 0) return null
        val bounds = tree.getRowBounds(row) ?: return null
        if (y < bounds.y || y >= bounds.y + bounds.height) return null
        return tree.getPathForRow(row)
    }

    private fun resolveElementId(project: Project, node: ProblemNode): String? {
        val file = node.file
        // Tree selection runs from mousePressed on the EDT, which is not a read action.
        // 2026.3 rejects getDocument and commitDocument outside a read / write-safe context.
        // Read the document under WriteIntentReadAction and resolve `id` from the text,
        // so an uncommitted buffer is current and we never call commitDocument here.
        return WriteIntentReadAction.compute(Computable {
            if (project.isDisposed) return@Computable null
            val document = FileDocumentManager.getInstance().getDocument(file) ?: return@Computable null
            // ProblemNode stores the line from when the row was built. After an
            // unsaved edit that inserts lines above the problem, that stored line
            // stays put (Forge row still shows :33 while XML inspections move to :34).
            // The highlight range itself is a document marker and moves with the text.
            val live = liveHighlightOffset(node)
            val offset = if (live != null && live >= 0 && live <= document.textLength) {
                live.coerceAtMost((document.textLength - 1).coerceAtLeast(0))
            } else {
                val descriptor = node.descriptor
                val line = descriptor.line
                val column = descriptor.column
                if (line < 0 || line >= document.lineCount) return@Computable null
                val lineStart = document.getLineStartOffset(line)
                val lineEnd = document.getLineEndOffset(line)
                (lineStart + column.coerceAtLeast(0)).coerceIn(lineStart, lineEnd)
            }
            findIdAtOffset(document.charsSequence, offset)
        })
    }


    /**
     * Current document offset of the problem highlight, or null if this row is not
     * backed by a range marker. Read through reflection because
     * HighlightingProblem is an internal Problems View class, and the plugin is optional.
     */
    private fun liveHighlightOffset(node: ProblemNode): Int? {
        val problem = node.problem ?: return null
        val highlighter = invokeNoArg(problem, "getHighlighter") as? RangeHighlighter
        if (highlighter != null && highlighter.isValid) {
            val start = highlighter.startOffset
            if (start >= 0) return start
        }
        val info = invokeNoArg(problem, "getInfo") ?: return null
        val actual = invokeNoArg(info, "getActualStartOffset") as? Int
        return actual?.takeIf { it >= 0 }
    }

    private fun invokeNoArg(target: Any, method: String): Any? {
        return try {
            target.javaClass.getMethod(method).invoke(target)
        } catch (_: ReflectiveOperationException) {
            null
        } catch (_: RuntimeException) {
            null
        }
    }

    private data class XmlElem(val start: Int, var end: Int, val id: String?, val parent: Int)

    /** Innermost element covering [offset], or its nearest ancestor that has an `id`. */
    private fun findIdAtOffset(text: CharSequence, offset: Int): String? {
        val elems = ArrayList<XmlElem>()
        val stack = ArrayDeque<Int>()
        var i = 0
        val n = text.length
        while (i < n) {
            if (text[i] != '<') {
                i++
                continue
            }
            when {
                startsWith(text, i, "<!--") -> {
                    i = skipPast(text, i + 4, "-->")
                    continue
                }
                startsWith(text, i, "<![CDATA[") -> {
                    i = skipPast(text, i + 9, "]]>")
                    continue
                }
                startsWith(text, i, "<?") -> {
                    i = skipPast(text, i + 2, "?>")
                    continue
                }
                startsWith(text, i, "<!") -> {
                    i = skipPast(text, i + 2, ">")
                    continue
                }
            }
            if (i + 1 < n && text[i + 1] == '/') {
                val end = findTagEnd(text, i)
                if (stack.isNotEmpty()) {
                    elems[stack.removeLast()].end = if (end < 0) n else end + 1
                }
                i = if (end < 0) n else end + 1
                continue
            }
            val tagStart = i
            val end = findTagEnd(text, i)
            if (end < 0) break
            val selfClosing = end > tagStart && text[end - 1] == '/'
            val id = readIdAttribute(text, tagStart, end)
            val parent = stack.lastOrNull() ?: -1
            val idx = elems.size
            elems.add(XmlElem(tagStart, if (selfClosing) end + 1 else n, id, parent))
            if (!selfClosing) stack.addLast(idx)
            i = end + 1
        }
        var best: XmlElem? = null
        for (e in elems) {
            if (offset >= e.start && offset < e.end) {
                if (best == null || e.start >= best.start) best = e
            }
        }
        var cur = best
        while (cur != null) {
            val id = cur.id
            if (!id.isNullOrBlank()) return id
            cur = if (cur.parent >= 0) elems[cur.parent] else null
        }
        return null
    }

    private fun startsWith(text: CharSequence, at: Int, token: String): Boolean {
        if (at + token.length > text.length) return false
        for (k in token.indices) if (text[at + k] != token[k]) return false
        return true
    }

    private fun skipPast(text: CharSequence, from: Int, token: String): Int {
        var i = from
        while (i < text.length) {
            if (startsWith(text, i, token)) return i + token.length
            i++
        }
        return text.length
    }

    /** Index of the tag's closing `>`, ignoring `>` inside quotes. */
    private fun findTagEnd(text: CharSequence, start: Int): Int {
        var i = start + 1
        var quote = 0.toChar()
        while (i < text.length) {
            val c = text[i]
            if (quote != 0.toChar()) {
                if (c == quote) quote = 0.toChar()
            } else if (c == '"' || c == '\'') {
                quote = c
            } else if (c == '>') {
                return i
            }
            i++
        }
        return -1
    }

    private fun readIdAttribute(text: CharSequence, tagStart: Int, tagEnd: Int): String? {
        var i = tagStart + 1
        while (i < tagEnd && !text[i].isWhitespace() && text[i] != '/' && text[i] != '>') i++
        while (i < tagEnd) {
            while (i < tagEnd && (text[i].isWhitespace() || text[i] == '/')) i++
            if (i >= tagEnd || text[i] == '>') break
            val nameStart = i
            while (i < tagEnd && text[i] != '=' && !text[i].isWhitespace() && text[i] != '/' && text[i] != '>') i++
            val name = text.subSequence(nameStart, i).toString()
            while (i < tagEnd && text[i].isWhitespace()) i++
            if (i >= tagEnd || text[i] != '=') continue
            i++
            while (i < tagEnd && text[i].isWhitespace()) i++
            if (i >= tagEnd) break
            val quote = text[i]
            val value: String
            if (quote == '"' || quote == '\'') {
                i++
                val vs = i
                while (i < tagEnd && text[i] != quote) i++
                value = text.subSequence(vs, i).toString()
                if (i < tagEnd) i++
            } else {
                val vs = i
                while (i < tagEnd && !text[i].isWhitespace() && text[i] != '/' && text[i] != '>') i++
                value = text.subSequence(vs, i).toString()
            }
            val local = name.substringAfter(':')
            if (local == "id") return value
        }
        return null
    }
}
