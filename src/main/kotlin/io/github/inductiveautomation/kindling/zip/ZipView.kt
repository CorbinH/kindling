package io.github.inductiveautomation.kindling.zip

import com.formdev.flatlaf.FlatClientProperties.TABBED_PANE_TAB_CLOSABLE
import com.formdev.flatlaf.extras.FlatSVGIcon
import com.formdev.flatlaf.extras.components.FlatPopupMenu
import com.formdev.flatlaf.extras.components.FlatTabbedPane
import io.github.inductiveautomation.kindling.core.Tool
import io.github.inductiveautomation.kindling.core.ToolOpeningException
import io.github.inductiveautomation.kindling.core.ToolPanel
import io.github.inductiveautomation.kindling.tagconfig.TagConfigView
import io.github.inductiveautomation.kindling.utils.Action
import io.github.inductiveautomation.kindling.utils.FlatScrollPane
import io.github.inductiveautomation.kindling.utils.HorizontalSplitPane
import io.github.inductiveautomation.kindling.utils.PathNode
import io.github.inductiveautomation.kindling.utils.TabStrip
import io.github.inductiveautomation.kindling.utils.ZipFileTree
import io.github.inductiveautomation.kindling.utils.attachPopupMenu
import io.github.inductiveautomation.kindling.utils.getLogger
import io.github.inductiveautomation.kindling.utils.transferTo
import io.github.inductiveautomation.kindling.zip.ZipViewer.createView
import io.github.inductiveautomation.kindling.zip.views.FileView
import io.github.inductiveautomation.kindling.zip.views.ImageView
import io.github.inductiveautomation.kindling.zip.views.MultiToolView
import io.github.inductiveautomation.kindling.zip.views.PathView
import io.github.inductiveautomation.kindling.zip.views.ProjectView
import io.github.inductiveautomation.kindling.zip.views.ToolView
import io.github.inductiveautomation.kindling.zip.views.gwbk.GwbkStatsView
import java.awt.Component
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.io.File
import java.io.IOException
import java.nio.file.FileSystem
import java.nio.file.FileSystems
import java.nio.file.Path
import java.nio.file.spi.FileSystemProvider
import javax.swing.Icon
import javax.swing.JFileChooser
import javax.swing.JOptionPane
import javax.swing.tree.TreeSelectionModel.CONTIGUOUS_TREE_SELECTION
import kotlin.io.path.div
import kotlin.io.path.exists
import kotlin.io.path.extension
import kotlin.io.path.isRegularFile
import kotlin.io.path.name

class ZipView(path: Path) : ToolPanel("ins 6, flowy") {
    private val zipFile: FileSystem = FileSystems.newFileSystem(path)
    private val provider: FileSystemProvider = zipFile.provider()

    private val fileTree = ZipFileTree(zipFile).apply {
        selectionModel.selectionMode = CONTIGUOUS_TREE_SELECTION
    }

    private val tabStrip = TabStrip()

    init {
        name = path.name
        toolTipText = path.toString()

        fileTree.installOpenActions(tabStrip) { provider }

        add(
            HorizontalSplitPane(
                FlatScrollPane((fileTree)),
                tabStrip,
                0.1,
            ),
            "push, grow, span",
        )

        if (path.extension.lowercase() == "gwbk") {
            maybeAddNewTab(path)

            val configPath = zipFile.rootDirectories.first() / "config"
            if (configPath.exists()) {
                maybeAddNewTab(configPath, select = false)
            }
        }
    }

    override val icon: Icon = ZipViewer.icon

    private fun maybeAddNewTab(vararg paths: Path, select: Boolean = true) {
        tabStrip.maybeAddNewTab(provider, *paths, select = select)
    }

    companion object {
        private val FlatTabbedPane.tabs: Sequence<PathView>
            get() = sequence {
                repeat(tabCount) { i ->
                    yield(getComponentAt(i) as PathView)
                }
            }

        /**
         * Opens [paths] in a new tab, or selects the existing tab if they're already open.
         */
        private fun TabStrip.maybeAddNewTab(
            provider: FileSystemProvider,
            vararg paths: Path,
            select: Boolean = true,
        ) {
            val pathList = paths.toList()
            val existingTab = tabs.find { tab -> tab.paths == pathList }
            if (existingTab == null) {
                val pathView = createView(provider, *paths)
                if (pathView != null) {
                    pathView.putClientProperty(TABBED_PANE_TAB_CLOSABLE, pathView.closable)
                    addTab(component = pathView, select = select)
                }
            } else {
                selectedComponent = existingTab
            }
        }

        /**
         * Lets the user open files from this tree into [tabStrip] by mouse, keyboard, or popup menu.
         *
         * @param chooseSaveFile Prompts for a file to save to, returning null if the user cancels.
         * @param provider Supplies the provider of the currently displayed zip file, or null if there isn't one.
         */
        fun ZipFileTree.installOpenActions(
            tabStrip: TabStrip,
            chooseSaveFile: JFileChooser.(parent: Component) -> File? = { parent ->
                if (showSaveDialog(parent) == JFileChooser.APPROVE_OPTION) selectedFile else null
            },
            provider: () -> FileSystemProvider?,
        ) {
            fun open(vararg paths: Path) {
                tabStrip.maybeAddNewTab(provider() ?: return, *paths)
            }

            addMouseListener(
                object : MouseAdapter() {
                    override fun mousePressed(e: MouseEvent) {
                        if (e.clickCount == 2) {
                            val pathNode = selectionPath?.lastPathComponent as? PathNode ?: return
                            val actualPath = pathNode.userObject
                            open(actualPath)
                        }
                    }
                },
            )

            addKeyListener(
                object : KeyAdapter() {
                    override fun keyPressed(e: KeyEvent) {
                        if (e.keyCode == KeyEvent.VK_ENTER || e.keyCode == KeyEvent.VK_SPACE) {
                            val pathNode = selectionPath?.lastPathComponent as? PathNode ?: return
                            val actualPath = pathNode.userObject
                            open(actualPath)
                        }
                    }
                },
            )

            attachPopupMenu {
                selectionPaths?.let { selectedPaths ->
                    FlatPopupMenu().apply {
                        val openIndividually =
                            Action("Open File") {
                                for (treePath in selectedPaths) {
                                    val actualPath = (treePath.lastPathComponent as PathNode).userObject
                                    open(actualPath)
                                }
                            }
                        if (selectedPaths.size > 1) {
                            add(
                                Action("Open in new aggregate view") {
                                    val actualPaths =
                                        Array(selectedPaths.size) {
                                            (selectedPaths[it].lastPathComponent as PathNode).userObject
                                        }
                                    open(*actualPaths)
                                },
                            )
                            openIndividually.name = "Open ${selectedPaths.size} files individually"
                        }
                        add(openIndividually)

                        val selectedNode = selectedPaths.first().lastPathComponent as PathNode

                        if (selectedPaths.size == 1 && selectedNode.isLeaf) {
                            add(
                                Action("Save As") {
                                    exportFileChooser.apply {
                                        resetChoosableFileFilters()
                                        selectedFile = File(selectedNode.userObject.name)
                                        val currentProvider = provider() ?: return@Action
                                        val saveFile = chooseSaveFile(this@installOpenActions) ?: return@Action
                                        try {
                                            currentProvider.newInputStream(selectedNode.userObject) transferTo saveFile.outputStream()
                                        } catch (e: IOException) {
                                            JOptionPane.showMessageDialog(
                                                this@installOpenActions,
                                                "Could not save ${saveFile.name}: ${e.message}",
                                                "Save As",
                                                JOptionPane.ERROR_MESSAGE,
                                            )
                                        }
                                    }
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}

private typealias PathPredicate = (Path) -> Boolean
private typealias PathViewProvider = (FileSystemProvider, Path) -> PathView?

data object ZipViewer : Tool {
    override val serialKey = "zip-viewer"
    override val title = "ZIP Archive"
    override val description = "ZIP Archive (.gwbk, .zip, .modl)"
    override val icon = FlatSVGIcon("icons/bx-archive.svg")
    override val extensions: Array<String> = arrayOf("gwbk", "zip", "modl", "jar")

    override fun open(path: Path): ToolPanel = ZipView(path)

    private val handlers: Map<PathPredicate, PathViewProvider> = buildMap {
        put(GwbkStatsView::isGatewayBackup, ::GwbkStatsView)
        put(ToolView::maybeToolPath, ToolView::safelyCreate)
        put(ImageView::isImageFile, ::ImageView)
        put(ProjectView::isProjectDirectory, ::ProjectView)
        put(TagConfigView::isConfigDirectory, TagConfigView::fromZip)
        put(Path::isRegularFile, ::FileView)
    }

    fun createView(
        filesystem: FileSystemProvider,
        vararg paths: Path,
    ): PathView? = runCatching {
        if (paths.size > 1) {
            MultiToolView(filesystem, paths.toList())
        } else {
            val path = paths.single()
            handlers.firstNotNullOfOrNull { (predicate, provider) ->
                try {
                    provider.takeIf { predicate(path) }?.invoke(filesystem, path)
                } catch (_: ToolOpeningException) {
                    null
                }
            }
        }
    }.getOrElse { ex ->
        logger.error("Failed to open ${paths.contentToString()}", ex)
        null
    }

    private val logger = getLogger<ZipViewer>()
}
