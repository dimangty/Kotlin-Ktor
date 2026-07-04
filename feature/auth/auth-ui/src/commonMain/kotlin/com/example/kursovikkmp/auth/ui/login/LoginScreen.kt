package com.example.kursovikkmp.auth.ui.login

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import com.example.kursovikkmp.mvvm.BaseScreen
import com.example.kursovikkmp.uikit.component.auth.EpsLoginContent
import com.example.kursovikkmp.uikit.component.auth.EpsLoginContentState
import org.koin.compose.viewmodel.koinViewModel

@Composable
fun LoginScreen() {
    val viewModel = koinViewModel<LoginViewModel>()
    val screenState by viewModel.stateFlow.collectAsState()
    val state = screenState.state

    BaseScreen(
        lceState = screenState.lceState,
        topBarState = screenState.topBarState,
        defaultEffectFlow = viewModel.defaultEffectFlow,
        onDefaultUiEvent = viewModel::onDefaultUiEvent,
        addTopBar = false,
    ) {
        EpsLoginContent(state.toContentState())
    }
}

private fun LoginState.toContentState(): EpsLoginContentState =
    EpsLoginContentState(
        headerState = headerState,
        emailTextFieldState = emailTextFieldState,
        passwordTextFieldState = passwordTextFieldState,
        error = error,
        loginButtonState = loginButtonState,
        forgotPasswordButtonState = forgotPasswordButtonState,
        pinLoginButtonState = pinLoginButtonState,
        authDividerState = authDividerState,
        signUpInlineActionState = signUpInlineActionState,
    )
