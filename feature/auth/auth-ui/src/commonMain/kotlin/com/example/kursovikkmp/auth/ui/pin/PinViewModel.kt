package com.example.kursovikkmp.auth.ui.pin

import androidx.lifecycle.viewModelScope
import com.example.kursovikkmp.auth.domain.AuthService
import com.example.kursovikkmp.mvvm.BaseViewModel
import com.example.kursovikkmp.navigation.NavigationAction
import com.example.kursovikkmp.uikit.component.auth.EpsAuthHeaderState
import com.example.kursovikkmp.uikit.component.button.defaultbutton.EpsButtonState
import com.example.kursovikkmp.uikit.component.button.defaultbutton.EpsButtonType
import com.example.kursovikkmp.uikit.component.pin.EpsPinKeypadState
import com.example.kursovikkmp.uikit.component.text.EpsTextStyle
import com.example.kursovikkmp.uikit.component.topbar.EpsTopBarState
import kursovikkmp.core.uikit.generated.resources.Res
import kursovikkmp.core.uikit.generated.resources.invalid_pin
import kotlinx.coroutines.launch

class PinViewModel(
    private val authService: AuthService,
    private val mode: PinScreenMode,
) : BaseViewModel<PinUiEvent, PinState>(PinState()) {

    init {
        updateState { buildState(pin = pin, pinError = pinError) }
    }

    override fun initTopBarState(): suspend EpsTopBarState.() -> EpsTopBarState = {
        copy(title = "PIN-код", showBackButton = true)
    }

    override fun processUiEvent(event: PinUiEvent) {
        when (event) {
            is PinUiEvent.OnPinChanged -> {
                val pin = event.pin.filter { it.isDigit() }.take(4)
                updateState { buildState(pin = pin, pinError = null) }
            }
            is PinUiEvent.OnDigitClicked -> {
                val pin = (state.pin + event.digit.toString()).take(4)
                updateState { buildState(pin = pin, pinError = null) }
            }
            PinUiEvent.OnBackspaceClicked -> {
                updateState { buildState(pin = pin.dropLast(1), pinError = null) }
            }
            is PinUiEvent.OnVerifyClicked -> {
                submitPin(state.pin)
            }
            PinUiEvent.OnSkipClicked -> {
                replaceRoot(NavigationAction.NavigateToMain)
            }
            PinUiEvent.OnPasswordLoginClicked -> replaceRoot(NavigationAction.NavigateToLogin)
        }
    }

    private fun buildState(
        pin: String,
        pinError: String?,
    ): PinState {
        val isVerifyEnabled = pin.length == 4
        val digitButtonStates = (0..9).associateWith { digit ->
            EpsButtonState(
                text = digit.toString(),
                type = EpsButtonType.Secondary,
                enabled = pin.length < 4,
                onClick = { onUiEvent(PinUiEvent.OnDigitClicked(digit)) },
            )
        }
        val backspaceButtonState = EpsButtonState(
            text = "<",
            type = EpsButtonType.Secondary,
            enabled = pin.isNotEmpty(),
            onClick = { onUiEvent(PinUiEvent.OnBackspaceClicked) },
        )
        val skipButtonState = EpsButtonState(
            text = "Пропустить",
            type = EpsButtonType.Text,
            onClick = { onUiEvent(PinUiEvent.OnSkipClicked) },
        )
        val passwordLoginButtonState = EpsButtonState(
            text = "Войти по паролю",
            type = EpsButtonType.Text,
            onClick = { onUiEvent(PinUiEvent.OnPasswordLoginClicked) },
        )

        return PinState(
            pin = pin,
            pinError = pinError,
            isVerifyEnabled = isVerifyEnabled,
            headerState = EpsAuthHeaderState(
                title = mode.title,
                subtitle = mode.subtitle,
                titleStyle = EpsTextStyle.Title,
            ),
            digitButtonStates = digitButtonStates,
            backspaceButtonState = backspaceButtonState,
            keypadState = EpsPinKeypadState(
                digitButtonStates = digitButtonStates,
                backspaceButtonState = backspaceButtonState,
                showLockAction = mode == PinScreenMode.Login,
            ),
            continueButtonState = EpsButtonState(
                text = "Продолжить",
                enabled = isVerifyEnabled,
                onClick = { onUiEvent(PinUiEvent.OnVerifyClicked) },
            ),
            skipButtonState = skipButtonState,
            passwordLoginButtonState = passwordLoginButtonState,
            secondaryActionButtonState = when (mode) {
                PinScreenMode.Create -> skipButtonState
                PinScreenMode.Login -> passwordLoginButtonState
                PinScreenMode.Change -> skipButtonState.copy(text = "Отмена")
            },
        )
    }

    private fun submitPin(pin: String) {
        viewModelScope.launch {
            if (pin.length == 4) {
                showLoading()
                val result = when (mode) {
                    PinScreenMode.Create -> authService.createPin(pin)
                    PinScreenMode.Change -> authService.createPin(pin)
                    PinScreenMode.Login -> authService.loginByPin(pin)
                }
                result.onSuccess {
                    replaceRoot(NavigationAction.NavigateToMain)
                }.onFailure {
                    updateState { buildState(pin = "", pinError = it.message) }
                    showToast(it.message ?: getString(Res.string.invalid_pin), isErrorToast = true)
                }
                hideLoading()
            }
        }
    }
}
