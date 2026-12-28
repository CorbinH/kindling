package io.github.inductiveautomation.kindling.livediagnostics

import io.github.inductiveautomation.kindling.utils.escapeHtml
import io.github.inductiveautomation.kindling.utils.tag
import net.miginfocom.swing.MigLayout
import java.awt.Dimension
import java.awt.Window
import javax.swing.JDialog
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JProgressBar
import javax.swing.SwingConstants

/**
 * Shows the progress of a diagnostic bundle download. Must only be used from the event dispatch thread.
 */
class LoadingDialog(owner: Window?) : JDialog(owner, "Downloading Diagnostic Bundle") {
    sealed interface Status {
        data object Generating : Status
        data class Checking(val attempt: Int, val total: Int) : Status
        data object Downloading : Status
        data object Complete : Status
        data class Failed(val reason: String) : Status
    }

    private val statusLabel = JLabel("", SwingConstants.CENTER)
    private val detailsLabel = JLabel("", SwingConstants.CENTER)
    private val progressBar = JProgressBar().apply {
        isIndeterminate = true
    }

    var status: Status = Status.Generating
        set(value) {
            field = value
            updateLabels()
        }

    init {
        defaultCloseOperation = DISPOSE_ON_CLOSE
        contentPane = JPanel(MigLayout("ins 20, fill, hidemode 3")).apply {
            add(statusLabel, "growx, wrap")
            add(detailsLabel, "growx, wrap")
            add(progressBar, "growx")
        }
        minimumSize = Dimension(350, 120)
        updateLabels()
        pack()
        setLocationRelativeTo(owner)
    }

    private fun updateLabels() {
        val current = status
        statusLabel.text = when (current) {
            Status.Generating -> "Generating Bundle"
            is Status.Checking -> "Checking Status${".".repeat(current.attempt % 4)}"
            Status.Downloading -> "Downloading .zip"
            Status.Complete -> "Download Complete!"
            is Status.Failed -> "Download Failed!"
        }
        detailsLabel.text = when (current) {
            is Status.Checking -> "Attempt: ${current.attempt} of ${current.total}"
            is Status.Failed -> buildString {
                // Labels only wrap when given HTML with a fixed width
                tag("html") {
                    tag("div", "style" to "width: 260px; text-align: center", content = current.reason.escapeHtml())
                }
            }
            // Keeps the space for this label, so the dialog doesn't need to change size
            else -> " "
        }
        progressBar.isVisible = current !is Status.Complete && current !is Status.Failed
        if (current is Status.Failed) pack()
    }
}
