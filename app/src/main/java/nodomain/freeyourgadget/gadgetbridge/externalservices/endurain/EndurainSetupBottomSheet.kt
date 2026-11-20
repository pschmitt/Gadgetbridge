/*  Copyright (C) 2026 Arjan Schrijver, José Rebelo, Dany Mestas

    This file is part of Gadgetbridge.

    Gadgetbridge is free software: you can redistribute it and/or modify
    it under the terms of the GNU Affero General Public License as published
    by the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.

    Gadgetbridge is distributed in the hope that it will be useful,
    but WITHOUT ANY WARRANTY; without even the implied warranty of
    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
    GNU Affero General Public License for more details.

    You should have received a copy of the GNU Affero General Public License
    along with this program.  If not, see <https://www.gnu.org/licenses/>. */
package nodomain.freeyourgadget.gadgetbridge.externalservices.endurain

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import android.widget.Toast
import androidx.browser.customtabs.CustomTabsIntent
import androidx.core.content.edit
import androidx.core.net.toUri
import androidx.fragment.app.viewModels
import androidx.localbroadcastmanager.content.LocalBroadcastManager
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import nodomain.freeyourgadget.gadgetbridge.GBApplication
import nodomain.freeyourgadget.gadgetbridge.R
import nodomain.freeyourgadget.gadgetbridge.externalservices.externalServiceLoginResultKey
import nodomain.freeyourgadget.gadgetbridge.util.GB
import nodomain.freeyourgadget.gadgetbridge.util.InternetUtils
import org.slf4j.LoggerFactory

class EndurainSetupBottomSheet : BottomSheetDialogFragment() {

    private val LOG = LoggerFactory.getLogger(EndurainSetupBottomSheet::class.java)

    private companion object {
        /** How long a return from the browser waits for the SSO callback before saying it failed. */
        const val SSO_RETURN_GRACE_MILLIS = 1_500L
    }
    private val prefs get() = GBApplication.getPrefs().preferences
    private val vm: EndurainSetupViewModel by viewModels()

    private lateinit var serverLayout: TextInputLayout
    private lateinit var serverInput: TextInputEditText
    private lateinit var loginTypeGroup: MaterialButtonToggleGroup
    private lateinit var localButton: MaterialButton
    private lateinit var ssoButton: MaterialButton
    private lateinit var userLayout: TextInputLayout
    private lateinit var passLayout: TextInputLayout
    private lateinit var userInput: TextInputEditText
    private lateinit var passInput: TextInputEditText
    private lateinit var mfaLayout: TextInputLayout
    private lateinit var mfaInput: TextInputEditText
    private lateinit var progress: View
    private lateinit var next: MaterialButton

    // Broadcast receiver for SSO callback
    private val ssoCallbackReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val sessionId = intent?.getStringExtra("session_id")
            val error = intent?.getStringExtra("error")
            val success = intent?.getBooleanExtra("success", true) ?: true

            if (sessionId != null && success) {
                handleSsoCallback(sessionId)
            } else if (vm.isSsoLaunchPending) {
                // Anything on the phone can open the callback link, so only a sign-in this setup
                // is waiting for is ended by it, and only a known reason is shown.
                vm.cancelSso()
                activity?.runOnUiThread {
                    showProgress(false)
                    loginTypeGroup.clearChecked()
                    Toast.makeText(requireContext(), ssoErrorMessage(error), Toast.LENGTH_LONG).show()
                }
            } else {
                activity?.runOnUiThread { resetExpiredSso() }
            }
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View = inflater.inflate(
        R.layout.endurain_bottomsheet_setup_wizard,
        container,
        false
    )

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        view.findViewById<TextView>(R.id.title)?.text =
            getString(R.string.service_setup_title, getString(EndurainService.nameRes))

        // Initialize views
        serverLayout = view.findViewById(R.id.server_layout)
        serverInput = view.findViewById(R.id.server_input)
        loginTypeGroup = view.findViewById(R.id.login_type_group)
        localButton = view.findViewById(R.id.local_login_button)
        ssoButton = view.findViewById(R.id.sso_login_button)
        userLayout = view.findViewById(R.id.user_layout)
        passLayout = view.findViewById(R.id.password_layout)
        userInput = view.findViewById(R.id.user_input)
        passInput = view.findViewById(R.id.password_input)
        mfaLayout = view.findViewById(R.id.mfa_layout)
        mfaInput = view.findViewById(R.id.mfa_input)
        progress = view.findViewById(R.id.progress)
        next = view.findViewById(R.id.next_button)

        serverInput.setText(EndurainService.serverUrl().orEmpty())

        // Register broadcast receiver for SSO callbacks
        LocalBroadcastManager.getInstance(requireContext()).registerReceiver(
            ssoCallbackReceiver,
            IntentFilter(EndurainService.SSO_CALLBACK_ACTION)
        )

        next.setOnClickListener {
            when (vm.step) {
                EndurainSetupViewModel.Step.SERVER -> handleServerStep()
                EndurainSetupViewModel.Step.LOCAL_LOGIN -> handleLocalLoginStep()
                EndurainSetupViewModel.Step.MFA_VERIFY -> handleMfaStep()
                EndurainSetupViewModel.Step.PASSWORD_CHANGE -> handlePasswordChangeStep()
                else -> {}
            }
        }

        loginTypeGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            when (checkedId) {
                R.id.local_login_button -> {
                    vm.step = EndurainSetupViewModel.Step.LOCAL_LOGIN
                    userLayout.visibility = View.VISIBLE
                    passLayout.visibility = View.VISIBLE
                    mfaLayout.visibility = View.GONE
                }
                R.id.sso_login_button -> {
                    vm.step = EndurainSetupViewModel.Step.SSO_PROVIDERS
                    startSsoFlow()
                }
            }
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        // Must mirror the registration in onViewCreated (LocalBroadcastManager). Unregistering
        // through the Context leaked the receiver, so every reopened sheet stacked one more and the
        // SSO callback was exchanged several times: the first consumed the PKCE verifier, the rest
        // failed with "No pending code verifier" and showed "SSO login failed".
        LocalBroadcastManager.getInstance(requireContext()).unregisterReceiver(ssoCallbackReceiver)
    }

    private fun startSsoFlow() {
        if (!vm.isSsoRedirectAllowed()) {
            // The server would refuse the sign-in with a bare error page in the browser.
            MaterialAlertDialogBuilder(requireContext())
                .setTitle(R.string.service_sso_redirect_not_allowed_title)
                .setMessage(getString(R.string.service_sso_redirect_not_allowed, vm.ssoRedirectUri))
                .setPositiveButton(android.R.string.ok, null)
                .show()
            // Unchecked, so picking SSO again once the server allows it starts the sign-in.
            loginTypeGroup.clearChecked()
            return
        }
        showProgress(true)
        vm.fetchSsoProviders { success ->
            activity?.runOnUiThread {
                showProgress(false)
                if (success && vm.availableProviders.size == 1) {
                    launchSsoLogin(vm.availableProviders[0])
                } else if (success && vm.availableProviders.isNotEmpty()) {
                    showProviderSelection()
                } else {
                    Toast.makeText(
                        requireContext(),
                        getString(R.string.service_no_sso_providers_available),
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
    }

    private fun showProviderSelection() {
        EndurainSsoProviderDialog(requireContext(), vm.availableProviders) { provider ->
            launchSsoLogin(provider)
        }.show()
    }

    private fun launchSsoLogin(provider: EndurainIdentityProvider) {
        val ssoUrl = vm.generateSsoUrl(provider.slug)

        // Not the address itself: it carries the PKCE challenge, which a log should not.
        LOG.info("Launching secure browser for SSO with provider {}", provider.slug)

        // Launch Custom Tab (secure browser)
        val customTabsIntent = CustomTabsIntent.Builder()
            .setShowTitle(true)
            .setUrlBarHidingEnabled(false)
            .build()

        showProgress(true)

        try {
            customTabsIntent.launchUrl(requireContext(), ssoUrl.toUri())
        } catch (e: Exception) {
            showProgress(false)
            Toast.makeText(
                requireContext(),
                getString(R.string.service_failed_to_open_browser, e.message),
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    /** What to tell the user about an SSO sign-in that came back with [error] (0.21 on). */
    private fun ssoErrorMessage(error: String?): String = getString(
        when (error) {
            "sso_failed" -> R.string.service_sso_error_failed
            "sso_email_missing" -> R.string.service_sso_error_email_missing
            "sso_email_unverified" -> R.string.service_sso_error_email_unverified
            "sso_auto_create_disabled" -> R.string.service_sso_error_auto_create_disabled
            "sso_link_by_email_disabled" -> R.string.service_sso_error_link_by_email_disabled
            "sso_approval_pending" -> R.string.service_sso_error_approval_pending
            "sso_account_disabled" -> R.string.service_sso_error_account_disabled
            else -> R.string.service_sso_login_failed
        }
    )

    private fun handleSsoCallback(sessionId: String) {
        val accepted = vm.exchangeSsoSession(sessionId) { success ->
            activity?.runOnUiThread {
                showProgress(false)
                if (success && vm.step == EndurainSetupViewModel.Step.MFA_VERIFY) {
                    // Endurain 0.21 asks an SSO account with MFA for its own second factor.
                    showMfaInput()
                } else if (success && vm.step == EndurainSetupViewModel.Step.PASSWORD_CHANGE) {
                    showPasswordChangeInput()
                } else if (success) {
                    Toast.makeText(
                        requireContext(),
                        getString(R.string.service_sso_login_successful),
                        Toast.LENGTH_SHORT
                    ).show()
                    parentFragmentManager.setFragmentResult(
                        externalServiceLoginResultKey(EndurainService.id),
                        Bundle().apply { putBoolean("success", true) }
                    )
                    dismiss()
                } else {
                    loginTypeGroup.clearChecked()
                    Toast.makeText(
                        requireContext(),
                        getString(R.string.service_sso_login_failed),
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
        if (accepted) {
            showProgress(true)
        } else {
            resetExpiredSso()
        }
    }

    /**
     * Ends the wait for an SSO sign-in whose callback came too late to be taken, so the wizard does
     * not stay busy. A callback this setup never asked for, at another step, changes nothing.
     */
    private fun resetExpiredSso() {
        if (vm.step != EndurainSetupViewModel.Step.SSO_PROVIDERS || progress.visibility != View.VISIBLE) return
        vm.cancelSso()
        showProgress(false)
        loginTypeGroup.clearChecked()
        Toast.makeText(requireContext(), getString(R.string.service_sso_login_failed), Toast.LENGTH_SHORT).show()
    }

    override fun onResume() {
        super.onResume()
        // Back from the browser without a callback: the server refused the sign-in on a page of
        // its own, as it does for one started from another address than its own. A callback that
        // is on its way still lands, since the sign-in is not dropped.
        view?.postDelayed({
            if (isResumed && vm.step == EndurainSetupViewModel.Step.SSO_PROVIDERS && vm.isSsoLaunchPending &&
                progress.visibility == View.VISIBLE
            ) {
                showProgress(false)
                loginTypeGroup.clearChecked()
                Toast.makeText(requireContext(), getString(R.string.service_sso_not_completed), Toast.LENGTH_LONG).show()
            }
        }, SSO_RETURN_GRACE_MILLIS)
    }

    private fun handleServerStep() {
        val uri = serverInput.text.toString().toUri()
        if (uri.scheme == null || uri.host == null) {
            serverLayout.error = getString(R.string.service_invalid_server_url)
            return
        }
        serverLayout.error = null
        val server = "${uri.scheme}://${uri.host}${if (uri.port > 0) ":${uri.port}" else ""}"
        vm.server = server
        prefs.edit { putString(EndurainService.serverPrefKey, server) }

        showProgress(true)
        vm.fetchServerCapabilities(server) { ok, reason ->
            activity?.runOnUiThread {
                showProgress(false)
                if (!ok) {
                    // Prefer the specific network reason (could-not-resolve / refused / timed-out /
                    // TLS) from the request helper; fall back to the generic could-not-reach message.
                    GB.toast(
                        reason ?: InternetUtils.connectFailureReason(requireContext(), server),
                        Toast.LENGTH_LONG,
                        GB.ERROR
                    )
                    return@runOnUiThread
                }
                vm.step = EndurainSetupViewModel.Step.LOGIN_TYPE
                loginTypeGroup.visibility = View.VISIBLE
                localButton.visibility = if (vm.localLoginEnabled) View.VISIBLE else View.GONE
                ssoButton.visibility = if (vm.ssoEnabled) View.VISIBLE else View.GONE

                // Auto-select if only one option available
                if (vm.localLoginEnabled && !vm.ssoEnabled) {
                    loginTypeGroup.check(R.id.local_login_button)
                } else if (vm.ssoEnabled && !vm.localLoginEnabled) {
                    loginTypeGroup.check(R.id.sso_login_button)
                }
            }
        }
    }

    private fun handleLocalLoginStep() {
        val user = userInput.text.toString()
        val pass = passInput.text.toString()

        var hasError = false
        if (user.isBlank()) {
            userLayout.error = getString(R.string.required)
            hasError = true
        } else {
            userLayout.error = null
        }

        if (pass.isBlank()) {
            passLayout.error = getString(R.string.required)
            hasError = true
        } else {
            passLayout.error = null
        }

        if (hasError) return

        showProgress(true)
        vm.performLocalLogin(vm.server, user, pass) { success ->
            activity?.runOnUiThread {
                showProgress(false)
                when {
                    vm.step == EndurainSetupViewModel.Step.MFA_VERIFY -> showMfaInput()
                    vm.step == EndurainSetupViewModel.Step.PASSWORD_CHANGE -> showPasswordChangeInput()
                    success -> {
                        GB.toast(getString(R.string.service_login_successful), Toast.LENGTH_SHORT, GB.INFO)
                        // Send result to parent fragment
                        parentFragmentManager.setFragmentResult(
                            externalServiceLoginResultKey(EndurainService.id),
                            Bundle().apply { putBoolean("success", true) }
                        )
                        dismiss()
                    }
                    else -> {
                        GB.toast(getString(R.string.service_login_failed), Toast.LENGTH_SHORT, GB.INFO)
                    }
                }
            }
        }
    }

    private fun handleMfaStep() {
        // A backup code (XXXX-XXXX) is taken in capitals only.
        val mfaCode = mfaInput.text.toString().trim().uppercase()
        if (mfaCode.isBlank()) {
            mfaLayout.error = getString(R.string.required)
            return
        }
        mfaLayout.error = null

        showProgress(true)
        vm.verifyMfa(mfaCode) { success ->
            activity?.runOnUiThread {
                showProgress(false)
                if (success && vm.step == EndurainSetupViewModel.Step.PASSWORD_CHANGE) {
                    // An account whose password an administrator set chooses its own first.
                    showPasswordChangeInput()
                } else if (success) {
                    GB.toast(getString(R.string.service_mfa_verification_successful), Toast.LENGTH_SHORT, GB.INFO)
                    // Send result to parent fragment
                    parentFragmentManager.setFragmentResult(
                        externalServiceLoginResultKey(EndurainService.id),
                        Bundle().apply { putBoolean("success", true) }
                    )
                    dismiss()
                } else if (vm.step != EndurainSetupViewModel.Step.MFA_VERIFY) {
                    // The sign-in ended (Endurain 0.21: third wrong code, or expired): start over.
                    showSignInStart()
                    GB.toast(getString(R.string.service_mfa_verification_failed), Toast.LENGTH_SHORT, GB.INFO)
                } else {
                    mfaLayout.error = getString(R.string.service_invalid_mfa_code)
                    GB.toast(getString(R.string.service_mfa_verification_failed), Toast.LENGTH_SHORT, GB.INFO)
                }
            }
        }
    }

    private fun handlePasswordChangeStep() {
        val newPassword = passInput.text.toString()
        if (newPassword.isBlank()) {
            passLayout.error = getString(R.string.required)
            return
        }
        passLayout.error = null

        showProgress(true)
        vm.changePassword(newPassword) { success ->
            activity?.runOnUiThread {
                showProgress(false)
                when {
                    success -> {
                        GB.toast(getString(R.string.service_login_successful), Toast.LENGTH_SHORT, GB.INFO)
                        parentFragmentManager.setFragmentResult(
                            externalServiceLoginResultKey(EndurainService.id),
                            Bundle().apply { putBoolean("success", true) }
                        )
                        dismiss()
                    }

                    vm.step != EndurainSetupViewModel.Step.PASSWORD_CHANGE -> {
                        // The sign-in ended (challenge expired or used): start over.
                        showSignInStart()
                        GB.toast(getString(R.string.service_password_change_failed), Toast.LENGTH_SHORT, GB.INFO)
                    }

                    else -> {
                        passLayout.error = vm.passwordChangeRefusal
                            ?.let { getString(R.string.service_password_change_refused, it) }
                            ?: getString(R.string.service_password_change_failed)
                    }
                }
            }
        }
    }

    /** Swaps the other inputs for the new password an administrator-set password requires. */
    private fun showPasswordChangeInput() {
        userLayout.visibility = View.GONE
        mfaLayout.visibility = View.GONE
        passInput.text = null
        passLayout.error = null
        passLayout.hint = getString(R.string.service_new_password)
        passLayout.visibility = View.VISIBLE
        next.text = getString(R.string.service_change_password)
        GB.toast(getString(R.string.service_password_change_required), Toast.LENGTH_LONG, GB.INFO)
    }

    /** Swaps the credentials for the MFA code input. */
    private fun showMfaInput() {
        userLayout.visibility = View.GONE
        passLayout.visibility = View.GONE
        mfaInput.text = null
        mfaLayout.error = null
        mfaLayout.visibility = View.VISIBLE
        next.text = getString(R.string.service_verify_mfa)
        GB.toast(getString(R.string.service_enter_your_mfa_code), Toast.LENGTH_SHORT, GB.INFO)
    }

    /**
     * Goes back from the MFA code input to where the sign-in started: the credentials for a
     * password sign-in, the choice of sign-in method for SSO.
     */
    private fun showSignInStart() {
        mfaLayout.error = null
        mfaLayout.visibility = View.GONE
        passLayout.error = null
        passLayout.hint = getString(R.string.prefs_password)
        next.text = getString(R.string.service_setup_next)
        if (vm.step == EndurainSetupViewModel.Step.LOCAL_LOGIN) {
            userLayout.visibility = View.VISIBLE
            passLayout.visibility = View.VISIBLE
        } else {
            userLayout.visibility = View.GONE
            passLayout.visibility = View.GONE
            // Unchecked, so picking SSO again starts a new sign-in.
            loginTypeGroup.clearChecked()
        }
    }

    private fun showProgress(show: Boolean) {
        progress.visibility = if (show) View.VISIBLE else View.GONE
        next.isEnabled = !show
    }
}