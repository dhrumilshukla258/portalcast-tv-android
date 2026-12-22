package com.portalcast.tv.ui.auth

import com.portalcast.tv.ui.Copy
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.portalcast.tv.data.net.ApiError
import com.portalcast.tv.data.repo.AuthRepository
import com.portalcast.tv.ui.components.userMessage
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Email + password fallback (contract §2.4). One attempt per Sign in press, never an
 * automatic retry: the server allows 5 per 5 minutes per IP.
 */
class LoginViewModel(private val auth: AuthRepository) : ViewModel() {

    data class State(
        val email: String = "",
        val password: String = "",
        val busy: Boolean = false,
        val error: String? = null,
        /** Stays true after success so the button cannot fire again while the gate navigates. */
        val signedIn: Boolean = false,
    ) {
        val canSubmit: Boolean get() = !busy && !signedIn
        /** Under a wrong sign-in: the way for an account without a password. */
        val hint: String? get() = Copy.SignIn.NO_PASSWORD.takeIf { error == Copy.SignIn.WRONG_LOGIN }
    }

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state

    fun onEmailChange(value: String) = _state.update { it.copy(email = value, error = null) }
    fun onPasswordChange(value: String) = _state.update { it.copy(password = value, error = null) }

    fun submit() {
        val s = _state.value
        if (!s.canSubmit) return
        val email = s.email.trim()
        if (email.isEmpty() || s.password.isEmpty()) {
            _state.update { it.copy(error = Copy.SignIn.ENTER_BOTH) }
            return
        }
        _state.update { it.copy(busy = true, error = null) }
        viewModelScope.launch {
            auth.loginWithPassword(email, s.password).fold(
                onSuccess = { _state.update { it.copy(busy = false, signedIn = true) } },
                onFailure = { e -> _state.update { it.copy(busy = false, error = messageFor(e)) } },
            )
        }
    }

    private fun messageFor(e: Throwable): String = when (e) {
        is ApiError.Unauthorized -> Copy.SignIn.WRONG_LOGIN
        is ApiError.Forbidden -> e.message?.takeIf { it.isNotBlank() } ?: Copy.SignIn.CANT_SIGN_IN
        is ApiError.RateLimited -> Copy.SignIn.TOO_MANY_ATTEMPTS
        else -> e.userMessage()
    }
}
