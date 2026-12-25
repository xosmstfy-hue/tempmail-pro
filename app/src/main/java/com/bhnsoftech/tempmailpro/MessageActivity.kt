package com.bhnsoftech.tempmailpro

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.method.LinkMovementMethod
import android.view.HapticFeedbackConstants
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.webkit.MimeTypeMap
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.PopupMenu
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import com.bhnsoftech.tempmailpro.provider.Providers
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors

class MessageActivity : AppCompatActivity() {
    private lateinit var prefs: Prefs
    private lateinit var toolbar: MaterialToolbar
    private lateinit var subjectView: TextView
    private lateinit var senderLine: TextView
    private lateinit var toView: TextView
    private lateinit var dateView: TextView
    private lateinit var headerToggle: View
    private lateinit var headerDetails: View
    private lateinit var headerChevron: ImageView
    private lateinit var bodyView: TextView
    private lateinit var codeCard: View
    private lateinit var codeValue: TextView
    private lateinit var codeCountdown: TextView
    private lateinit var translateRow: View
    private lateinit var translateButton: MaterialButton
    private lateinit var languageButton: MaterialButton
    private lateinit var actions: LinearLayout
    private lateinit var copyCodeButton: MaterialButton
    private lateinit var openLinkButton: MaterialButton
    private lateinit var attachmentsTitle: TextView
    private lateinit var attachmentsLayout: LinearLayout
    private lateinit var progress: ProgressBar
    private lateinit var errorView: View
    private lateinit var errorText: TextView
    private lateinit var retryButton: MaterialButton
    private lateinit var content: View

    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val translator = MessageTranslator()
    private var messageId: String = ""
    private var codeToCopy: String = ""
    private var linkToOpen: String = ""
    private var codeExpiryAt: Long = 0
    private var subjectText: String = ""
    private var plainBody: String = ""
    private var originalBody: CharSequence = ""
    private var translatedSubject: String? = null
    private var translatedBodyText: String? = null
    private var showingTranslation = false
    private var targetLanguage = "ar"

    private val modelHint = Runnable { translateButton.text = getString(R.string.preparing_translation) }

    private val restoreCopyLabel = Runnable { copyCodeButton.text = getString(R.string.copy_code) }

    private val countdown =
        object : Runnable {
            override fun run() {
                if (codeExpiryAt <= 0L) return
                val remaining = codeExpiryAt - System.currentTimeMillis()
                codeCountdown.visibility = View.VISIBLE
                codeCountdown.text =
                    if (remaining > 0) {
                        getString(R.string.code_expires_in, MessageInsights.clock(remaining))
                    } else {
                        getString(R.string.code_expired)
                    }
                if (remaining > 0) main.postDelayed(this, 1000)
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (AppLock.isLocked(this)) {
            startActivity(Intent(this, MainActivity::class.java))
            finish()
            return
        }
        setContentView(R.layout.activity_message)
        EdgeToEdge.setup(this)
        prefs = Prefs(this)
        messageId = intent.getStringExtra(EXTRA_ID).orEmpty()

        toolbar = findViewById(R.id.toolbar)
        setSupportActionBar(toolbar)
        toolbar.setNavigationOnClickListener { finish() }

        subjectView = findViewById(R.id.subject)
        senderLine = findViewById(R.id.senderLine)
        toView = findViewById(R.id.to)
        dateView = findViewById(R.id.date)
        headerToggle = findViewById(R.id.headerToggle)
        headerDetails = findViewById(R.id.headerDetails)
        headerChevron = findViewById(R.id.headerChevron)
        bodyView = findViewById(R.id.body)
        codeCard = findViewById(R.id.codeCard)
        codeValue = findViewById(R.id.codeValue)
        codeCountdown = findViewById(R.id.codeCountdown)
        translateRow = findViewById(R.id.translateRow)
        translateButton = findViewById(R.id.translate)
        languageButton = findViewById(R.id.translateLanguage)
        actions = findViewById(R.id.actions)
        copyCodeButton = findViewById(R.id.copyCode)
        openLinkButton = findViewById(R.id.openLink)
        attachmentsTitle = findViewById(R.id.attachmentsTitle)
        attachmentsLayout = findViewById(R.id.attachments)
        progress = findViewById(R.id.progress)
        errorView = findViewById(R.id.errorView)
        errorText = findViewById(R.id.errorText)
        retryButton = findViewById(R.id.retryButton)
        content = findViewById(R.id.content)

        headerToggle.setOnClickListener { toggleHeader() }
        copyCodeButton.setOnClickListener { copyCode() }
        openLinkButton.setOnClickListener { confirmOpenLink() }
        translateButton.setOnClickListener { onTranslateClicked() }
        languageButton.setOnClickListener { pickLanguage() }

        load()
    }

    override fun onResume() {
        super.onResume()
        if (isFinishing) return
        // The same minute the inbox honours: a message left open in the recents list is still mail.
        if (AppLock.isLocked(this)) {
            startActivity(Intent(this, MainActivity::class.java))
            finish()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        main.removeCallbacksAndMessages(null)
        translator.close()
        io.shutdownNow()
    }

    private fun ui(block: () -> Unit) {
        main.post { if (!isFinishing && !isDestroyed) block() }
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.menu_message, menu)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean =
        when (item.itemId) {
            R.id.action_share -> {
                shareMessage()
                true
            }
            R.id.action_copy_text -> {
                copyText()
                true
            }
            R.id.action_delete -> {
                confirmDelete()
                true
            }
            android.R.id.home -> {
                finish()
                true
            }
            else -> super.onOptionsItemSelected(item)
        }

    private fun load() {
        if (messageId.isBlank()) {
            finish()
            return
        }
        io.execute {
            try {
                val detail =
                    withFreshToken(prefs) { token ->
                        val item = Api.message(token, messageId)
                        runCatching { Api.markSeen(token, messageId) }
                        item
                    }
                ui { render(detail) }
            } catch (t: Throwable) {
                ui { showFailure(t) }
            }
        }
    }

    /**
     * A failed read keeps the screen instead of dropping a disappearing snackbar: the reason stays visible and the
     * button either retries or, when the message itself is gone, goes back to the inbox.
     */
    private fun providerName(): String {
        val bound = prefs.provider
        if (bound.isNotBlank()) return Providers.displayName(bound)
        return Providers.forAddress(prefs.address)?.displayName ?: Providers.displayName(null)
    }

    private fun showFailure(t: Throwable) {
        progress.visibility = View.GONE
        val kind = Failures.kind(t)
        if (kind == FailureKind.DEAD) {
            leaveDeadAddress()
            return
        }
        content.visibility = View.GONE
        errorView.visibility = View.VISIBLE
        errorText.text = Failures.message(this, t, providerName())
        retryButton.setText(Failures.actionRes(kind))
        retryButton.setOnClickListener {
            if (kind == FailureKind.GONE) finish() else retry()
        }
    }

    private fun retry() {
        errorView.visibility = View.GONE
        content.visibility = View.VISIBLE
        progress.visibility = View.VISIBLE
        load()
    }

    private fun render(detail: MailDetail) {
        progress.visibility = View.GONE
        subjectText = detail.subject.ifBlank { getString(R.string.no_body) }
        subjectView.text = subjectText
        subjectView.textDirection = directionFor(subjectText)

        val sender =
            if (detail.senderName.isNotBlank()) {
                "${detail.senderName} <${detail.senderAddress}>"
            } else {
                detail.senderAddress
            }
        senderLine.text = MessageInsights.isolate(sender)
        toView.text = getString(R.string.to_format, MessageInsights.isolate(detail.to))
        dateView.text = formatFullDate(detail.createdAt)

        plainBody =
            when {
                detail.text.isNotBlank() -> detail.text
                detail.html.isNotBlank() -> MailHtml.toPlainText(detail.html)
                else -> ""
            }
        originalBody =
            when {
                detail.html.isNotBlank() -> MailHtml.toSpanned(detail.html)
                detail.text.isNotBlank() -> detail.text
                else -> getString(R.string.no_body)
            }
        bodyView.text = originalBody
        bodyView.movementMethod = LinkMovementMethod.getInstance()
        bodyView.textDirection = directionFor(plainBody)

        renderCode(detail)
        renderActions()
        resetTranslation()
        updateTranslateRow()

        if (detail.attachments.isNotEmpty()) {
            attachmentsTitle.visibility = View.VISIBLE
            attachmentsTitle.text =
                resources.getQuantityString(
                    R.plurals.attachment_count,
                    detail.attachments.size,
                    detail.attachments.size,
                )
            attachmentsLayout.removeAllViews()
            detail.attachments.forEach { addAttachmentRow(it) }
        }
    }

    private fun renderCode(detail: MailDetail) {
        main.removeCallbacks(countdown)
        val code = MessageInsights.code(subjectText, plainBody)
        codeToCopy = code.orEmpty()
        if (code.isNullOrBlank()) {
            codeCard.visibility = View.GONE
            codeExpiryAt = 0
            return
        }
        codeCard.visibility = View.VISIBLE
        codeValue.text = code
        val minutes = MessageInsights.validityMinutes(plainBody)
        codeExpiryAt = if (minutes == null) 0L else detail.createdAt + minutes * 60_000L
        if (codeExpiryAt > 0L) countdown.run() else codeCountdown.visibility = View.GONE
        if (prefs.autoCopyCode) copyCode()
    }

    private fun renderActions() {
        linkToOpen = QuickActions.link(plainBody).orEmpty()
        openLinkButton.visibility = if (linkToOpen.isEmpty()) View.GONE else View.VISIBLE
        actions.visibility = if (linkToOpen.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun toggleHeader() {
        val expand = headerDetails.visibility != View.VISIBLE
        headerDetails.visibility = if (expand) View.VISIBLE else View.GONE
        headerChevron
            .animate()
            .rotation(if (expand) 90f else 0f)
            .setDuration(160)
            .start()
        headerChevron.contentDescription =
            getString(if (expand) R.string.hide_details else R.string.show_details)
    }

    private fun copyCode() {
        if (codeToCopy.isEmpty()) return
        val clipboard = getSystemService(ClipboardManager::class.java)
        clipboard.setPrimaryClip(ClipData.newPlainText(getString(R.string.copy_code), codeToCopy))
        copyCodeButton.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        copyCodeButton.text = getString(R.string.copy_code_done)
        main.removeCallbacks(restoreCopyLabel)
        main.postDelayed(restoreCopyLabel, 2000)
        snackbar(getString(R.string.code_copied))
    }

    private fun copyText() {
        val clipboard = getSystemService(ClipboardManager::class.java)
        clipboard.setPrimaryClip(ClipData.newPlainText(getString(R.string.copy_text), currentText()))
        snackbar(getString(R.string.text_copied))
    }

    private fun shareMessage() {
        val intent =
            Intent(Intent.ACTION_SEND)
                .setType("text/plain")
                .putExtra(Intent.EXTRA_SUBJECT, currentSubject())
                .putExtra(Intent.EXTRA_TEXT, "${currentSubject()}\n\n${currentText()}")
        startActivity(Intent.createChooser(intent, getString(R.string.share)))
    }

    private fun currentSubject(): String = if (showingTranslation) translatedSubject ?: subjectText else subjectText

    private fun currentText(): String = if (showingTranslation) translatedBodyText ?: plainBody else plainBody

    private fun confirmOpenLink() {
        if (linkToOpen.isEmpty()) return
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.open_link_title)
            .setMessage(getString(R.string.open_link_message, linkToOpen))
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.open) { _, _ -> openLink() }
            .show()
    }

    private fun openLink() {
        if (linkToOpen.isEmpty()) return
        try {
            startActivity(Intent(Intent.ACTION_VIEW, linkToOpen.toUri()))
        } catch (e: Exception) {
            snackbar(getString(R.string.open_failed))
        }
    }

    private fun resetTranslation() {
        main.removeCallbacks(modelHint)
        showingTranslation = false
        translatedSubject = null
        translatedBodyText = null
        targetLanguage = prefs.translateTarget
        translateButton.isEnabled = true
        translateButton.text = getString(R.string.translate)
        languageButton.text = Locale.forLanguageTag(targetLanguage).getDisplayName(Locale.getDefault())
    }

    private fun updateTranslateRow() {
        val hasText = plainBody.any(Char::isLetter)
        val alreadyTarget =
            MessageInsights.isRtl(targetLanguage) && MessageInsights.arabicRatio(plainBody) > 0.5
        translateRow.visibility = if (hasText) View.VISIBLE else View.GONE
        translateButton.visibility = if (alreadyTarget) View.GONE else View.VISIBLE
        languageButton.visibility = if (hasText) View.VISIBLE else View.GONE
    }

    private fun onTranslateClicked() {
        if (showingTranslation) {
            showOriginal()
            return
        }
        val text = plainBody.trim()
        if (text.isEmpty()) return
        translateButton.isEnabled = false
        translateButton.text = getString(R.string.translating)
        main.postDelayed(modelHint, 400)
        translator.detect(
            text.take(800),
            onResult = { language -> ui { startTranslation(sourceFor(language)) } },
            onError = { ui { startTranslation(sourceFor(null)) } },
        )
    }

    private fun sourceFor(language: String?): String {
        val tag = language?.substringBefore('-')?.lowercase().orEmpty()
        if (tag.length in 2..3 && tag != "und") return tag
        return if (MessageInsights.arabicRatio(plainBody) > 0.3) "ar" else "en"
    }

    private fun startTranslation(source: String) {
        val target = targetLanguage
        if (source == target) {
            main.removeCallbacks(modelHint)
            translateButton.isEnabled = true
            translateButton.text = getString(R.string.translate)
            snackbar(getString(R.string.translate_same_language))
            return
        }
        val maskedSubject = MessageInsights.mask(subjectText, null)
        val maskedBody = MessageInsights.mask(plainBody, codeToCopy.takeIf { it.isNotBlank() })
        translator.translate(
            maskedSubject.text,
            source,
            target,
            onModelReady = { ui { main.removeCallbacks(modelHint) } },
            onResult = { translatedSubjectValue ->
                translator.translate(
                    maskedBody.text,
                    source,
                    target,
                    onModelReady = {},
                    onResult = { translatedBodyValue ->
                        ui {
                            finishTranslation(
                                translatedSubjectValue,
                                maskedSubject.values,
                                translatedBodyValue,
                                maskedBody.values,
                            )
                        }
                    },
                    onError = { ui { failTranslation() } },
                )
            },
            onError = { ui { failTranslation() } },
        )
    }

    private fun finishTranslation(
        subject: String,
        subjectValues: List<String>,
        body: String,
        bodyValues: List<String>,
    ) {
        main.removeCallbacks(modelHint)
        val restoredSubject = MessageInsights.unmask(subject, subjectValues)
        val restoredBody = MessageInsights.unmask(body, bodyValues)
        if (restoredBody == null) {
            failTranslation()
            return
        }
        translatedSubject = restoredSubject?.takeIf { it.isNotBlank() } ?: subjectText
        translatedBodyText = restoredBody
        showingTranslation = true
        translateButton.isEnabled = true
        translateButton.text = getString(R.string.show_original)
        val rtl = MessageInsights.isRtl(targetLanguage)
        subjectView.textDirection = if (rtl) View.TEXT_DIRECTION_RTL else View.TEXT_DIRECTION_LTR
        bodyView.textDirection = if (rtl) View.TEXT_DIRECTION_RTL else View.TEXT_DIRECTION_LTR
        crossfadeSubject(translatedSubject ?: subjectText)
        crossfadeBody(restoredBody)
    }

    private fun failTranslation() {
        main.removeCallbacks(modelHint)
        translateButton.isEnabled = true
        translateButton.text =
            getString(if (showingTranslation) R.string.show_original else R.string.translate)
        snackbar(getString(R.string.translate_failed))
    }

    private fun showOriginal() {
        showingTranslation = false
        translateButton.text = getString(R.string.translate)
        subjectView.textDirection = directionFor(subjectText)
        bodyView.textDirection = directionFor(plainBody)
        crossfadeSubject(subjectText)
        crossfadeBody(originalBody)
    }

    private fun pickLanguage() {
        val popup = PopupMenu(this, languageButton)
        MessageInsights.TRANSLATION_TARGETS.forEachIndexed { index, tag ->
            popup.menu.add(Menu.NONE, index, index, Locale.forLanguageTag(tag).getDisplayName(Locale.getDefault()))
        }
        popup.setOnMenuItemClickListener { item ->
            val tag = MessageInsights.TRANSLATION_TARGETS[item.itemId]
            if (tag != targetLanguage) {
                prefs.translateTarget = tag
                if (showingTranslation) showOriginal()
                resetTranslation()
                updateTranslateRow()
            }
            true
        }
        popup.show()
    }

    private fun crossfadeBody(text: CharSequence) {
        bodyView.animate().cancel()
        bodyView
            .animate()
            .alpha(0f)
            .setDuration(120)
            .withEndAction {
                if (isFinishing || isDestroyed) return@withEndAction
                bodyView.text = text
                bodyView
                    .animate()
                    .alpha(1f)
                    .setDuration(180)
                    .start()
            }.start()
    }

    private fun crossfadeSubject(text: CharSequence) {
        subjectView.animate().cancel()
        subjectView
            .animate()
            .alpha(0f)
            .setDuration(100)
            .withEndAction {
                if (isFinishing || isDestroyed) return@withEndAction
                subjectView.text = text
                subjectView
                    .animate()
                    .alpha(1f)
                    .setDuration(150)
                    .start()
            }.start()
    }

    private fun directionFor(text: String): Int =
        if (MessageInsights.arabicRatio(text) > 0.2) {
            View.TEXT_DIRECTION_FIRST_STRONG
        } else {
            View.TEXT_DIRECTION_LTR
        }

    private fun addAttachmentRow(attachment: AttachmentInfo) {
        val row = layoutInflater.inflate(R.layout.item_attachment, attachmentsLayout, false)
        row.findViewById<TextView>(R.id.name).text = attachment.filename
        row.findViewById<TextView>(R.id.size).text = formatSize(attachment.size)
        row.findViewById<ImageButton>(R.id.download).setOnClickListener { download(attachment) }
        attachmentsLayout.addView(row)
    }

    private fun download(attachment: AttachmentInfo) {
        snackbar(getString(R.string.loading))
        io.execute {
            try {
                val directory = File(cacheDir, "attachments").apply { mkdirs() }
                pruneOldAttachments(directory)
                val file = File(directory, sanitizeFileName(attachment.filename))
                withFreshToken(prefs) { token -> Api.download(token, attachment.downloadUrl, file) }
                ui {
                    snackbar(getString(R.string.downloaded))
                    openFile(file)
                }
            } catch (t: Throwable) {
                ui { snackbar(describeFailure(t)) }
            }
        }
    }

    private fun describeFailure(t: Throwable): String =
        when {
            t is ApiException && t.status == 413 -> getString(R.string.error_too_large)
            Failures.kind(t) == FailureKind.THROTTLED -> getString(R.string.error_rate_limited_seconds, RateLimit.seconds(t))
            Failures.kind(t) == FailureKind.OFFLINE -> getString(R.string.error_network)
            else -> getString(R.string.error_generic)
        }

    /** Attachments are cached only so the file can be handed to another app; drop old ones. */
    private fun pruneOldAttachments(directory: File) {
        val cutoff = System.currentTimeMillis() - CACHE_MAX_AGE_MS
        directory.listFiles()?.forEach { if (it.lastModified() < cutoff) it.delete() }
    }

    private fun openFile(file: File) {
        val uri: Uri = FileProvider.getUriForFile(this, "${BuildConfig.APPLICATION_ID}.fileprovider", file)
        val mime = contentResolver.getType(uri) ?: guessMimeType(file.name)
        val viewIntent =
            Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, mime)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try {
            startActivity(viewIntent)
        } catch (e: Exception) {
            val shareIntent =
                Intent(Intent.ACTION_SEND)
                    .setType(mime)
                    .putExtra(Intent.EXTRA_STREAM, uri)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            try {
                startActivity(Intent.createChooser(shareIntent, getString(R.string.download)))
            } catch (e2: Exception) {
                snackbar(getString(R.string.open_failed))
            }
        }
    }

    private fun guessMimeType(name: String): String {
        val extension = name.substringAfterLast('.', "").lowercase()
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension)
            ?: "application/octet-stream"
    }

    private fun confirmDelete() {
        Dialogs.confirmDelete(this, R.string.confirm_delete_message, R.string.delete) { deleteMessage() }
    }

    private fun deleteMessage() {
        io.execute {
            try {
                withFreshToken(prefs) { token -> Api.deleteMessage(token, messageId) }
                ui {
                    snackbar(getString(R.string.message_deleted))
                    finish()
                }
            } catch (t: Throwable) {
                ui { snackbar(getString(R.string.error_generic)) }
            }
        }
    }

    /**
     * The message belonged to an address the server has deleted, so it cannot be shown or deleted. Replace the
     * address and return to the inbox, which will load the new one.
     */
    private fun leaveDeadAddress() {
        io.execute {
            val recovered = runCatching { SessionRecovery.recover(prefs) }.getOrNull()
            ui {
                if (recovered != null) {
                    Toast.makeText(this, getString(R.string.recovered_address, recovered), Toast.LENGTH_LONG).show()
                    finish()
                } else {
                    snackbar(getString(R.string.error_session_expired))
                }
            }
        }
    }

    private fun snackbar(message: String) {
        Snackbar.make(findViewById(android.R.id.content), message, Snackbar.LENGTH_SHORT).show()
    }

    companion object {
        const val EXTRA_ID = "extra_id"
        private const val CACHE_MAX_AGE_MS = 7L * 24 * 60 * 60 * 1000
    }
}
