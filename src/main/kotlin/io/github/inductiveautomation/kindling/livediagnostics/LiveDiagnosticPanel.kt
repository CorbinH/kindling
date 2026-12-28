package io.github.inductiveautomation.kindling.livediagnostics

import com.formdev.flatlaf.extras.FlatSVGIcon
import io.github.inductiveautomation.kindling.core.EditorTool
import io.github.inductiveautomation.kindling.core.ToolOpeningException
import io.github.inductiveautomation.kindling.core.ToolPanel
import io.github.inductiveautomation.kindling.livediagnostics.model.BundleState
import io.github.inductiveautomation.kindling.livediagnostics.model.CurrentPerformanceData
import io.github.inductiveautomation.kindling.livediagnostics.model.CurrentThreadData
import io.github.inductiveautomation.kindling.livediagnostics.model.LiveDiagnosticConfigFile
import io.github.inductiveautomation.kindling.utils.EDT_SCOPE
import io.github.inductiveautomation.kindling.utils.FileFilter
import io.github.inductiveautomation.kindling.utils.FlatScrollPane
import io.github.inductiveautomation.kindling.utils.HorizontalSplitPane
import io.github.inductiveautomation.kindling.utils.TabStrip
import io.github.inductiveautomation.kindling.utils.VerticalSplitPane
import io.github.inductiveautomation.kindling.utils.ZipFileModel
import io.github.inductiveautomation.kindling.utils.ZipFileTree
import io.github.inductiveautomation.kindling.utils.chooseSaveFile
import io.github.inductiveautomation.kindling.utils.getLogger
import io.github.inductiveautomation.kindling.zip.ZipView.Companion.installOpenActions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import net.miginfocom.swing.MigLayout
import java.awt.Font
import java.io.File
import java.io.IOException
import java.nio.file.FileSystems
import java.nio.file.Path
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.spi.FileSystemProvider
import javax.swing.BorderFactory
import javax.swing.Icon
import javax.swing.JButton
import javax.swing.JLabel
import javax.swing.JOptionPane
import javax.swing.JPanel
import javax.swing.JSeparator
import javax.swing.JSpinner
import javax.swing.JTextField
import javax.swing.SpinnerNumberModel
import javax.swing.SwingUtilities
import javax.swing.UIManager
import kotlin.io.path.copyTo
import kotlin.io.path.name
import kotlin.io.path.readText

class LiveDiagnosticPanel(path: Path?) : ToolPanel("ins 0, fill, hidemode 3") {
    override val icon: Icon = LiveDiagnosticTool.icon

    private var provider: FileSystemProvider? = null
    private var bundleFile: Path? = null
    private var downloadJob: Job? = null

    private val tabStrip = TabStrip()
    private val fileTree = ZipFileTree(null)

    private val resourceRateSpinner = JSpinner(SpinnerNumberModel(5000L, 500L, Long.MAX_VALUE, 500L))
    private val threadRateSpinner = JSpinner(SpinnerNumberModel(5000L, 500L, Long.MAX_VALUE, 500L))

    private val resourcePoller = Poller("Get Live Values", resourceRateSpinner) { api ->
        showPerformanceData(api.performanceData())
    }
    private val threadPoller = Poller("Capture Threads", threadRateSpinner) { api ->
        showThreadData(api.threadData())
    }

    private val apiKeyField = JTextField()
    private val urlField = JTextField()

    private val saveConfigButton = JButton("Save Config").apply {
        addActionListener { saveConfig() }
    }
    private val downloadBundleButton = JButton("Download Bundle").apply {
        addActionListener { downloadBundle() }
    }
    private val saveBundleButton = JButton("Save Bundle").apply {
        isEnabled = false
        addActionListener { saveBundle() }
    }

    private val cpuLabel = JLabel("0.00%").apply { font = font.deriveFont(Font.BOLD) }
    private val heapLabel = JLabel("0.00 MB").apply { font = font.deriveFont(Font.BOLD) }
    private val nonHeapLabel = JLabel("0.00 MB").apply { font = font.deriveFont(Font.BOLD) }

    private val runningThreadsLabel = JLabel("0")
    private val waitingThreadsLabel = JLabel("0")
    private val timedWaitingThreadsLabel = JLabel("0")
    private val blockedThreadsLabel = JLabel("0")

    private val leftUpperPanel = JPanel(MigLayout("ins 10, fill, hidemode 3, wrap 1")).apply {
        border = BorderFactory.createLineBorder(UIManager.getColor("Component.borderColor"))

        add(
            JPanel(MigLayout("ins 0, fillx")).apply {
                add(JLabel("URL:"), "gapright 10")
                add(urlField, "pushx, growx, wrap")
                add(JLabel("API Key:"), "gapright 10")
                add(apiKeyField, "pushx, growx")
            },
            "growx, pushx",
        )

        add(
            JPanel(MigLayout("ins 0, fillx, wrap 2")).apply {
                add(downloadBundleButton, "growx")
                add(saveConfigButton, "growx")
            },
            "growx",
        )

        add(JSeparator(), "growx, gapy 10 10")

        add(
            JLabel("Resource Metrics").apply {
                font = font.deriveFont(Font.BOLD, 16F)
            },
            "gapy 10 5",
        )

        add(
            JPanel(MigLayout("ins 10, fillx, wrap 2", "[]20[grow, right]")).apply {
                border = BorderFactory.createTitledBorder("JVM Performance")

                add(JLabel("CPU Usage:"))
                add(cpuLabel)
                add(JLabel("Heap Memory:"))
                add(heapLabel)
                add(JLabel("Non-Heap Memory:"))
                add(nonHeapLabel)

                add(JSeparator(), "span, growx, gapy 5 5")
                add(JLabel("Poll Rate (ms):"))
                add(resourceRateSpinner, "w 80!")
                add(resourcePoller.button, "span, growx, gapy 5 0")
            },
            "growx",
        )

        add(
            JLabel("Thread Metrics").apply {
                font = font.deriveFont(Font.BOLD, 16F)
            },
            "gapy 10 5",
        )

        add(
            JPanel(MigLayout("ins 10, fillx, wrap 4", "[][grow][][grow]")).apply {
                border = BorderFactory.createTitledBorder("Thread States")

                add(JLabel("Running:"))
                add(runningThreadsLabel)

                add(JLabel("Blocked:"))
                add(blockedThreadsLabel, "wrap")

                add(JLabel("Waiting:"))
                add(waitingThreadsLabel)

                add(JLabel("Timed Wait:"))
                add(timedWaitingThreadsLabel)

                add(JSeparator(), "span, growx, gapy 5 5")
                add(JLabel("Poll Rate (ms):"), "span 2")
                add(threadRateSpinner, "span 2, w 80!, wrap")
                add(threadPoller.button, "span, growx")
            },
            "growx",
        )
    }

    private val leftLowerPanel = JPanel(MigLayout("ins 3, fill, hidemode 3")).apply {
        border = BorderFactory.createLineBorder(UIManager.getColor("Component.borderColor"))
        add(FlatScrollPane(fileTree), "grow, push, wrap")
        add(saveBundleButton, "grow")
    }
    private val leftPanel = VerticalSplitPane(leftUpperPanel, leftLowerPanel, resizeWeight = 0.5)
    private val mainPanel = HorizontalSplitPane(leftPanel, tabStrip, resizeWeight = 0.25)

    init {
        name = path?.name ?: "Live Diagnostics"
        toolTipText = path?.toString() ?: "Live Diagnostic Tool"
        add(mainPanel, "push, grow")

        fileTree.installOpenActions(tabStrip, { parent -> chooseSaveFile(parent) }) { provider }

        if (path != null) {
            val config = try {
                JSON.decodeFromString<LiveDiagnosticConfigFile>(path.readText())
            } catch (e: SerializationException) {
                throw ToolOpeningException("${path.name} is not a Live Diagnostics config file", e)
            }
            apiKeyField.text = config.key
            urlField.text = config.url
            // Wait until this panel has been added to a window
            SwingUtilities.invokeLater(::downloadBundle)
        }
    }

    override fun removeNotify() {
        super.removeNotify()
        // Dragging or floating a tab removes it and immediately adds it elsewhere, so check again afterwards
        SwingUtilities.invokeLater {
            if (!isDisplayable) {
                resourcePoller.stop()
                threadPoller.stop()
                downloadJob?.cancel()
            }
        }
    }

    /**
     * @return An API client for the entered gateway, or null (after telling the user) if the URL isn't valid.
     */
    private fun createApi(): GatewayApi? {
        val url = urlField.text.trim()
        if (!URL_REGEX.matches(url)) {
            JOptionPane.showMessageDialog(this, "Please enter a valid URL")
            return null
        }
        return GatewayApi(url, apiKeyField.text.trim())
    }

    private fun downloadBundle() {
        val api = createApi() ?: return
        downloadBundleButton.isEnabled = false

        downloadJob = EDT_SCOPE.launch {
            val dialog = LoadingDialog(SwingUtilities.getWindowAncestor(this@LiveDiagnosticPanel))
            dialog.isVisible = true
            try {
                awaitBundle(api, dialog)
                dialog.status = LoadingDialog.Status.Downloading
                loadBundle(api.downloadBundle())
                dialog.status = LoadingDialog.Status.Complete
            } catch (e: CancellationException) {
                dialog.dispose()
                throw e
            } catch (e: Exception) {
                LOGGER.error("Failed to download diagnostic bundle", e)
                dialog.status = LoadingDialog.Status.Failed(
                    when (e) {
                        is GatewayApiException -> e.message
                        is IOException -> "Could not open the bundle: ${e.message}"
                        else -> e.message ?: e.toString()
                    },
                )
                // The user may have closed the dialog already, but should still hear about the failure
                dialog.isVisible = true
            } finally {
                downloadBundleButton.isEnabled = true
            }
        }
    }

    /**
     * Asks the gateway to generate a bundle, and returns once it's ready to download.
     */
    private suspend fun awaitBundle(api: GatewayApi, dialog: LoadingDialog) {
        when (api.generateBundle().state) {
            BundleState.Generating, BundleState.Valid -> Unit
            BundleState.Invalid, BundleState.Unknown ->
                throw IllegalStateException("The gateway did not start generating a bundle.")
        }

        var consecutiveErrors = 0
        for (attempt in 1..MAX_STATUS_CHECKS) {
            dialog.status = LoadingDialog.Status.Checking(attempt, MAX_STATUS_CHECKS)
            delay(STATUS_CHECK_INTERVAL)
            try {
                when (api.bundleStatus().state) {
                    BundleState.Valid -> return
                    BundleState.Invalid ->
                        throw IllegalStateException("The gateway could not generate a bundle. Check the gateway's logs.")
                    BundleState.Generating, BundleState.Unknown -> consecutiveErrors = 0
                }
            } catch (e: GatewayApiException) {
                // Tolerate brief interruptions, since the gateway is busy generating the bundle
                if (!e.retryable || ++consecutiveErrors == MAX_STATUS_ERRORS) throw e
            }
        }
        throw IllegalStateException("The bundle was not ready after $MAX_STATUS_CHECKS attempts.")
    }

    private suspend fun loadBundle(file: Path) {
        val (zipProvider, model) = withContext(Dispatchers.IO) {
            val zipFile = FileSystems.newFileSystem(file)
            zipFile.provider() to ZipFileModel(zipFile)
        }
        provider = zipProvider
        fileTree.model = model
        bundleFile = file
        saveBundleButton.isEnabled = true
    }

    private fun saveBundle() {
        val source = bundleFile ?: return
        val target = chooseFile(source.name, FileFilter("ZIP Archive", "zip"), "zip") ?: return
        EDT_SCOPE.launch {
            showingWriteErrors(target) {
                withContext(Dispatchers.IO) {
                    source.copyTo(target.toPath(), REPLACE_EXISTING)
                }
            }
        }
    }

    private fun saveConfig() {
        val config = JSON.encodeToString(LiveDiagnosticConfigFile(urlField.text, apiKeyField.text))
        val target = chooseFile("live_diagnostics_config.json", LiveDiagnosticTool.filter, "json") ?: return
        EDT_SCOPE.launch {
            showingWriteErrors(target) {
                target.writeText(config)
            }
        }
    }

    private fun chooseFile(defaultName: String, filter: FileFilter, extension: String): File? = with(exportFileChooser) {
        resetChoosableFileFilters()
        fileFilter = filter
        selectedFile = File(defaultName)
        chooseSaveFile(this@LiveDiagnosticPanel, extension)
    }

    private inline fun showingWriteErrors(target: File, write: () -> Unit) {
        try {
            write()
        } catch (e: IOException) {
            LOGGER.error("Failed to save $target", e)
            showError("Could not save ${target.name}: ${e.message}")
        }
    }

    private fun showPerformanceData(data: CurrentPerformanceData) {
        cpuLabel.text = "%.2f%%".format(data.cpu)
        heapLabel.text = "%.2f MB".format(data.heapMemory / BYTES_PER_MB)
        nonHeapLabel.text = data.nonHeapMemory?.let { "%.2f MB".format(it / BYTES_PER_MB) } ?: "Not reported"
    }

    private fun showThreadData(data: CurrentThreadData) {
        runningThreadsLabel.text = data.running.toString()
        waitingThreadsLabel.text = "%.0f".format(data.waiting)
        timedWaitingThreadsLabel.text = "%.0f".format(data.timedWaiting)
        blockedThreadsLabel.text = "%.0f".format(data.blocked)
    }

    private fun showError(message: String) {
        JOptionPane.showMessageDialog(this, message, "Live Diagnostics", JOptionPane.ERROR_MESSAGE)
    }

    /**
     * Repeats [poll] until stopped by the user or an error, toggled by [button].
     */
    private inner class Poller(
        private val idleText: String,
        private val rateSpinner: JSpinner,
        private val poll: suspend (GatewayApi) -> Unit,
    ) {
        private var job: Job? = null

        val button = JButton(idleText).apply {
            addActionListener {
                if (job == null) start() else stop()
            }
        }

        private fun start() {
            val api = createApi() ?: return
            button.text = "Stop"
            job = EDT_SCOPE.launch {
                try {
                    while (true) {
                        poll(api)
                        delay((rateSpinner.value as Number).toLong())
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    LOGGER.error("Polling failed", e)
                    stop()
                    showError(e.message ?: e.toString())
                }
            }
        }

        fun stop() {
            job?.cancel()
            job = null
            button.text = idleText
        }
    }

    companion object {
        private val LOGGER = getLogger<LiveDiagnosticPanel>()
        private val JSON = Json { prettyPrint = true }

        private val URL_REGEX = Regex("""https?://[\w.-]+(:\d+)?/?""")

        private const val BYTES_PER_MB = 1024.0 * 1024.0
        private const val STATUS_CHECK_INTERVAL = 1000L
        private const val MAX_STATUS_CHECKS = 120
        private const val MAX_STATUS_ERRORS = 5
    }
}

data object LiveDiagnosticTool : EditorTool {
    override val serialKey: String = "livediagnostics"
    override val title: String = "Live Diagnostics"
    override val description: String = "Live Diagnostics Config (.json)"
    override val icon: FlatSVGIcon = FlatSVGIcon("icons/bx-tachometer.svg")
    override val extensions: Array<String> = arrayOf("json")
    override fun open(path: Path): ToolPanel = LiveDiagnosticPanel(path)
    override fun open(): ToolPanel = LiveDiagnosticPanel(null)
}
