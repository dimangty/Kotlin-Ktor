package com.example.kursovikkmp.uikit.component.auth

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.example.kursovikkmp.uikit.component.button.defaultbutton.EpsButton
import com.example.kursovikkmp.uikit.component.button.defaultbutton.EpsButtonState
import com.example.kursovikkmp.uikit.component.checkbox.EpsCheckbox
import com.example.kursovikkmp.uikit.component.checkbox.EpsCheckboxState
import com.example.kursovikkmp.uikit.component.pin.EpsPinDots
import com.example.kursovikkmp.uikit.component.pin.EpsPinKeypad
import com.example.kursovikkmp.uikit.component.pin.EpsPinKeypadState
import com.example.kursovikkmp.uikit.component.spacer.EpsSpacer
import com.example.kursovikkmp.uikit.component.spacer.EpsSpacerState
import com.example.kursovikkmp.uikit.component.textfield.defaulttextfield.EpsTextField
import com.example.kursovikkmp.uikit.component.textfield.defaulttextfield.EpsTextFieldState
import com.example.kursovikkmp.uikit.component.textfield.passwordtextfield.EpsPasswordTextField
import com.example.kursovikkmp.uikit.component.textfield.passwordtextfield.EpsPasswordTextFieldState

data class EpsLoginContentState(
    val headerState: EpsAuthHeaderState,
    val emailTextFieldState: EpsTextFieldState,
    val passwordTextFieldState: EpsPasswordTextFieldState,
    val error: String?,
    val loginButtonState: EpsButtonState,
    val forgotPasswordButtonState: EpsButtonState,
    val pinLoginButtonState: EpsButtonState,
    val authDividerState: EpsAuthDividerState,
    val signUpInlineActionState: EpsInlineActionState,
)

@Composable
fun EpsLoginContent(state: EpsLoginContentState) {
    Column(
        modifier = Modifier.fillMaxSize().padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        EpsAuthHeader(state.headerState)
        EpsSpacer(EpsSpacerState.height(32.dp))
        EpsTextField(state.emailTextFieldState)
        EpsSpacer(EpsSpacerState.height(12.dp))
        EpsPasswordTextField(state.passwordTextFieldState)
        EpsStatusError(state.error)
        EpsSpacer(EpsSpacerState.height(20.dp))
        EpsButton(
            state = state.loginButtonState,
            modifier = Modifier.fillMaxWidth(),
        )
        EpsSpacer(EpsSpacerState.height(12.dp))
        EpsButton(state.forgotPasswordButtonState)
        EpsButton(state.pinLoginButtonState)
        EpsSpacer(EpsSpacerState.height(18.dp))
        EpsAuthDivider(state.authDividerState)
        EpsSpacer(EpsSpacerState.height(18.dp))
        EpsInlineAction(state.signUpInlineActionState)
    }
}

data class EpsSignUpContentState(
    val fullNameTextFieldState: EpsTextFieldState,
    val emailTextFieldState: EpsTextFieldState,
    val phoneTextFieldState: EpsTextFieldState,
    val passwordTextFieldState: EpsPasswordTextFieldState,
    val repeatedPasswordTextFieldState: EpsPasswordTextFieldState,
    val termsCheckboxState: EpsCheckboxState,
    val errorMessage: String?,
    val createAccountButtonState: EpsButtonState,
)

@Composable
fun EpsSignUpContent(state: EpsSignUpContentState) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
    ) {
        EpsTextField(state.fullNameTextFieldState)
        EpsSpacer(EpsSpacerState.height(12.dp))
        EpsTextField(state.emailTextFieldState)
        EpsSpacer(EpsSpacerState.height(12.dp))
        EpsTextField(state.phoneTextFieldState)
        EpsSpacer(EpsSpacerState.height(12.dp))
        EpsPasswordTextField(state.passwordTextFieldState)
        EpsSpacer(EpsSpacerState.height(12.dp))
        EpsPasswordTextField(state.repeatedPasswordTextFieldState)
        EpsSpacer(EpsSpacerState.height(12.dp))
        EpsCheckbox(state.termsCheckboxState)
        EpsStatusError(state.errorMessage)
        EpsSpacer(EpsSpacerState.height(24.dp))
        EpsButton(
            state = state.createAccountButtonState,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

data class EpsPinContentState(
    val headerState: EpsAuthHeaderState,
    val pinLength: Int,
    val pinError: String?,
    val keypadState: EpsPinKeypadState,
    val continueButtonState: EpsButtonState,
    val secondaryActionButtonState: EpsButtonState,
)

@Composable
fun EpsPinContent(state: EpsPinContentState) {
    Column(
        modifier = Modifier.fillMaxSize().padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        EpsAuthHeader(state.headerState)
        EpsSpacer(EpsSpacerState.height(28.dp))
        EpsPinDots(count = state.pinLength)
        EpsStatusError(state.pinError)
        EpsSpacer(EpsSpacerState.height(20.dp))
        EpsPinKeypad(state.keypadState)
        EpsSpacer(EpsSpacerState.height(20.dp))
        EpsButton(
            state = state.continueButtonState,
            modifier = Modifier.fillMaxWidth(),
        )
        EpsSpacer(EpsSpacerState.height(8.dp))
        EpsButton(state.secondaryActionButtonState)
    }
}
