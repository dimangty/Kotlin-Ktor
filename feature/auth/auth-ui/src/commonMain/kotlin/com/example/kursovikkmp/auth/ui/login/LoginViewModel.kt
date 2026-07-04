package com.example.kursovikkmp.auth.ui.login

import androidx.lifecycle.viewModelScope
import com.example.kursovikkmp.auth.domain.AuthService
import com.example.kursovikkmp.mvvm.BaseViewModel
import com.example.kursovikkmp.navigation.NavigationAction
import com.example.kursovikkmp.uikit.component.button.defaultbutton.EpsButtonState
import com.example.kursovikkmp.uikit.component.button.defaultbutton.EpsButtonType
import com.example.kursovikkmp.uikit.component.auth.EpsAuthDividerState
import com.example.kursovikkmp.uikit.component.auth.EpsInlineActionState
import com.example.kursovikkmp.uikit.component.divider.EpsDividerState
import com.example.kursovikkmp.uikit.component.textfield.defaulttextfield.EpsTextFieldState
import com.example.kursovikkmp.uikit.component.textfield.passwordtextfield.EpsPasswordTextFieldState
import com.example.kursovikkmp.uikit.component.topbar.EpsTopBarState
import kursovikkmp.core.uikit.generated.resources.Res
import kursovikkmp.core.uikit.generated.resources.login_failed
import kotlinx.coroutines.launch
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType

class LoginViewModel(
    private val authService: AuthService,
) : BaseViewModel<LoginUiEvent, LoginState>(LoginState()) {

    init {
        updateState { buildState(email = email, password = password, passwordVisible = passwordVisible, error = error) }
    }

    override fun initTopBarState(): suspend EpsTopBarState.() -> EpsTopBarState = {
        copy(title = "", showBackButton = false)
    }

    override fun processUiEvent(event: LoginUiEvent) {
        when (event) {
            is LoginUiEvent.OnEmailChanged -> updateState {
                buildState(email = event.email, password = password, passwordVisible = passwordVisible, error = null)
            }
            is LoginUiEvent.OnPasswordChanged -> updateState {
                buildState(email = email, password = event.password, passwordVisible = passwordVisible, error = null)
            }
            LoginUiEvent.OnPasswordVisibilityToggleClicked -> updateState {
                buildState(email = email, password = password, passwordVisible = !passwordVisible, error = error)
            }
            is LoginUiEvent.OnLoginClicked -> {
                viewModelScope.launch {
                    showLoading()
                    val result = authService.login(state.email, state.password)
                    result.onSuccess {
                        replaceRoot(
                            if (authService.shouldCreatePinAfterPasswordLogin()) {
                                NavigationAction.NavigateToPin
                            } else {
                                NavigationAction.NavigateToMain
                            },
                        )
                    }.onFailure {
                        updateState {
                            buildState(
                                email = email,
                                password = password,
                                passwordVisible = passwordVisible,
                                error = it.message,
                            )
                        }
                        showToast(it.message ?: getString(Res.string.login_failed), isErrorToast = true)
                    }
                    hideLoading()
                }
            }
            is LoginUiEvent.OnSignUpClicked -> {
                navigate(NavigationAction.NavigateToSignUp)
            }
            LoginUiEvent.OnPinLoginClicked -> {
                navigate(NavigationAction.NavigateToPinLogin)
            }
        }
    }

    private fun buildState(
        email: String,
        password: String,
        passwordVisible: Boolean,
        error: String?,
    ): LoginState {
        val isLoginEnabled = email.contains("@") && password.length >= 6
        val dividerState = EpsDividerState()
        val signUpButtonState = EpsButtonState(
            text = "Зарегистрироваться",
            type = EpsButtonType.Text,
            onClick = { onUiEvent(LoginUiEvent.OnSignUpClicked) },
        )

        return LoginState(
            email = email,
            password = password,
            passwordVisible = passwordVisible,
            error = error,
            isLoginEnabled = isLoginEnabled,
            emailTextFieldState = EpsTextFieldState(
                value = email,
                label = "Email",
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
                onValueChange = { onUiEvent(LoginUiEvent.OnEmailChanged(it)) },
            ),
            passwordTextFieldState = EpsPasswordTextFieldState(
                value = password,
                label = "Пароль",
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                passwordVisible = passwordVisible,
                onValueChange = { onUiEvent(LoginUiEvent.OnPasswordChanged(it)) },
                onVisibilityToggle = { onUiEvent(LoginUiEvent.OnPasswordVisibilityToggleClicked) },
            ),
            loginButtonState = EpsButtonState(
                text = "Войти",
                enabled = isLoginEnabled,
                onClick = { onUiEvent(LoginUiEvent.OnLoginClicked) },
            ),
            forgotPasswordButtonState = EpsButtonState(
                text = "Забыли пароль?",
                type = EpsButtonType.Text,
            ),
            pinLoginButtonState = EpsButtonState(
                text = "Войти по PIN-коду",
                type = EpsButtonType.Text,
                onClick = { onUiEvent(LoginUiEvent.OnPinLoginClicked) },
            ),
            dividerState = dividerState,
            authDividerState = EpsAuthDividerState(
                label = "или",
                dividerState = dividerState,
            ),
            signUpButtonState = signUpButtonState,
            signUpInlineActionState = EpsInlineActionState(
                label = "Нет аккаунта?",
                buttonState = signUpButtonState,
            ),
        )
    }
}
