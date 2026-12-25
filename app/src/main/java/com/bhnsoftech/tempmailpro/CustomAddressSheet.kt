package com.bhnsoftech.tempmailpro

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.TextView
import androidx.core.widget.doAfterTextChanged
import com.bhnsoftech.tempmailpro.provider.Providers
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.button.MaterialButton
import com.google.android.material.snackbar.Snackbar
import com.google.android.material.textfield.MaterialAutoCompleteTextView
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import java.util.concurrent.Executors
import kotlin.random.Random

/**
 * Picks a username and a domain, then asks mail.tm for the account. Nothing is checked per keystroke:
 * the field is validated 650 ms after the user stops typing, and the server is only called once.
 */
class CustomAddressSheet : BottomSheetDialogFragment() {
    private lateinit var prefs: Prefs
    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    private lateinit var usernameLayout: TextInputLayout
    private lateinit var username: TextInputEditText
    private lateinit var domainView: MaterialAutoCompleteTextView
    private lateinit var preview: TextView
    private lateinit var suggestionsRow: View
    private lateinit var suggestions: List<MaterialButton>
    private lateinit var createButton: MaterialButton
    private lateinit var createProgress: View

    private var domains: List<String> = emptyList()
    private var creating = false
    private var pendingValidation: Runnable? = null

    override fun getTheme(): Int = R.style.ThemeOverlay_TempMailPro_BottomSheet

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View = inflater.inflate(R.layout.sheet_custom_address, container, false)

    override fun onViewCreated(
        view: View,
        savedInstanceState: Bundle?,
    ) {
        prefs = Prefs(requireContext())
        usernameLayout = view.findViewById(R.id.usernameLayout)
        username = view.findViewById(R.id.username)
        domainView = view.findViewById(R.id.domain)
        preview = view.findViewById(R.id.preview)
        suggestionsRow = view.findViewById(R.id.suggestionsRow)
        suggestions =
            listOf(
                view.findViewById<MaterialButton>(R.id.suggest1),
                view.findViewById<MaterialButton>(R.id.suggest2),
                view.findViewById<MaterialButton>(R.id.suggest3),
            )
        createButton = view.findViewById(R.id.createButton)
        createProgress = view.findViewById(R.id.createProgress)

        domains = DomainStore.live(prefs)
        bindDomains(prefs.domain)
        if (savedInstanceState == null) {
            username.setText(randomName())
        }

        username.doAfterTextChanged { scheduleValidation() }
        view.findViewById<View>(R.id.randomButton).setOnClickListener {
            username.setText(randomName())
            username.setSelection(username.text?.length ?: 0)
        }
        suggestions.forEach { button ->
            button.setOnClickListener {
                username.setText(button.text.toString())
                suggestionsRow.visibility = View.GONE
            }
        }
        createButton.setOnClickListener { create() }

        validate(showErrors = false)
        if (!DomainStore.isFresh(prefs)) refreshDomains(view)
    }

    override fun onDestroyView() {
        pendingValidation?.let { main.removeCallbacks(it) }
        main.removeCallbacksAndMessages(null)
        io.shutdownNow()
        super.onDestroyView()
    }

    private fun bindDomains(selected: String?) {
        val context = context ?: return
        domainView.setAdapter(ArrayAdapter(context, android.R.layout.simple_list_item_1, domains))
        val pick = selected?.takeIf { domains.contains(it) } ?: domains.firstOrNull()
        domainView.setText(pick.orEmpty(), false)
        domainView.setOnItemClickListener { _, _, _, _ -> updatePreview() }
    }

    private fun refreshDomains(root: View) {
        io.execute {
            val fetched = runCatching { DomainStore.refresh(prefs) }.getOrNull()
            main.post {
                if (!isAdded) return@post
                if (fetched.isNullOrEmpty()) {
                    Snackbar.make(root, getString(R.string.domain_fetch_failed), Snackbar.LENGTH_SHORT).show()
                } else {
                    domains = fetched
                    bindDomains(domainView.text?.toString())
                    updatePreview()
                }
            }
        }
    }

    private fun scheduleValidation() {
        pendingValidation?.let { main.removeCallbacks(it) }
        val task = Runnable { validate(showErrors = true) }
        pendingValidation = task
        main.postDelayed(task, DEBOUNCE_MS)
    }

    private fun validate(showErrors: Boolean): String? {
        val name = usernameText()
        val error =
            when {
                name.isEmpty() -> null
                name.length < MIN_LENGTH || name.length > MAX_LENGTH ->
                    getString(R.string.username_length_error, MIN_LENGTH, MAX_LENGTH)
                !NAME_PATTERN.matches(name) -> getString(R.string.username_rule_error)
                else -> null
            }
        usernameLayout.error = if (showErrors) error else null
        updatePreview()
        createButton.isEnabled = !creating && error == null && name.isNotEmpty()
        return error
    }

    private fun updatePreview() {
        val name = usernameText()
        val domain =
            domainView.text
                ?.toString()
                ?.trim()
                .orEmpty()
        preview.text =
            if (name.isEmpty()) {
                getString(R.string.address_pattern_empty, domain)
            } else {
                getString(R.string.address_pattern, name, domain)
            }
    }

    private fun usernameText(): String =
        username.text
            ?.toString()
            ?.trim()
            .orEmpty()

    private fun create() {
        if (creating) return
        val name = usernameText()
        if (validate(showErrors = true) != null) return
        val domain =
            domainView.text
                ?.toString()
                ?.trim()
                .orEmpty()
        if (domain.isBlank()) return
        val address = "$name@$domain"
        val previousId = prefs.accountId
        val previousToken = prefs.token

        setBusy(true)
        io.execute {
            try {
                RateGate.acquire()
                val password = randomPassword()
                val created = Api.createAccountInfo(address, password)
                val token = Api.login(address, password)
                if (token.isBlank()) throw ApiException(401, "empty token")
                prefs.saveAccount(
                    address,
                    password,
                    created.address,
                    token,
                    domain,
                    created.provider.ifBlank { Providers.forDomain(domain)?.id.orEmpty() },
                )
                if (previousId != null && previousToken != null) {
                    runCatching { Api.deleteAccount(previousToken, previousId) }
                }
                main.post {
                    if (!isAdded) return@post
                    setBusy(false)
                    parentFragmentManager.setFragmentResult(
                        RESULT_KEY,
                        Bundle().apply {
                            putString(RESULT_ADDRESS, address)
                            putString(RESULT_DOMAIN, domain)
                        },
                    )
                    dismiss()
                }
            } catch (e: ApiException) {
                main.post {
                    if (!isAdded) return@post
                    setBusy(false)
                    handleApiError(e, name, domain)
                }
            } catch (t: Throwable) {
                main.post {
                    if (!isAdded) return@post
                    setBusy(false)
                    usernameLayout.error = describe(t)
                }
            }
        }
    }

    private fun handleApiError(
        error: ApiException,
        name: String,
        domain: String,
    ) {
        when (error.status) {
            422 -> {
                usernameLayout.error = getString(R.string.username_taken)
                val alternatives = alternatives(name)
                alternatives.forEachIndexed { index, suggestion ->
                    suggestions.getOrNull(index)?.apply {
                        text = suggestion
                        visibility = View.VISIBLE
                    }
                }
                suggestionsRow.visibility = View.VISIBLE
                preview.text = getString(R.string.address_pattern, name, domain)
            }
            429 -> usernameLayout.error = getString(R.string.error_rate_limited)
            else -> usernameLayout.error = describe(error)
        }
    }

    /** Adds digits to the rejected name, staying inside the length window. */
    private fun alternatives(name: String): List<String> =
        listOf(
            fit(name + Random.nextInt(10, 100)),
            fit(name + Random.nextInt(1000, 10000)),
            fit(name + (2000 + Random.nextInt(1, 30))),
        ).distinct()

    private fun fit(candidate: String): String = candidate.take(MAX_LENGTH).trimEnd('.', '-', '_')

    private fun setBusy(busy: Boolean) {
        creating = busy
        createButton.isEnabled = !busy
        createButton.text = getString(if (busy) R.string.creating_address else R.string.create_address)
        createProgress.visibility = if (busy) View.VISIBLE else View.GONE
        username.isEnabled = !busy
        domainView.isEnabled = !busy
    }

    private fun describe(t: Throwable): String {
        val provider =
            Providers.forDomain(prefs.address?.substringAfter('@', ""))?.displayName
                ?: Providers.displayName(null)
        return Failures.message(requireContext(), t, provider)
    }

    private fun randomName(): String = SessionRecovery.randomName()

    private fun randomPassword(): String = SessionRecovery.randomPassword()

    companion object {
        const val RESULT_KEY = "custom_address"
        const val RESULT_ADDRESS = "address"
        const val RESULT_DOMAIN = "domain"

        const val MIN_LENGTH = 3
        const val MAX_LENGTH = 30
        private const val DEBOUNCE_MS = 650L
        private val NAME_PATTERN = Regex("^[a-z0-9._-]+$")
    }
}
