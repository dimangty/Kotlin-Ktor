package com.example.kursovikkmp.auth.ui.login

import com.example.kursovikkmp.uikit.component.button.defaultbutton.EpsButtonState
import com.example.kursovikkmp.uikit.component.button.defaultbutton.EpsButtonType
import com.example.kursovikkmp.uikit.component.auth.EpsAuthDividerState
import com.example.kursovikkmp.uikit.component.auth.EpsAuthHeaderState
import com.example.kursovikkmp.uikit.component.auth.EpsInlineActionState
import com.example.kursovikkmp.uikit.component.divider.EpsDividerState
import com.example.kursovikkmp.uikit.component.textfield.defaulttextfield.EpsTextFieldState
import com.example.kursovikkmp.uikit.component.textfield.passwordtextfield.EpsPasswordTextFieldState

data class LoginState(
    val email: String = "user@example.com",
    val password: String = "S3cret!pass",
    val passwordVisible: Boolean = false,
    val error: String? = null,
    val isLoginEnabled: Boolean = true,
    val headerState: EpsAuthHeaderState = EpsAuthHeaderState(
        title = "ShopKMP",
        subtitle = "Покупки в несколько касаний",
    ),
    val emailTextFieldState: EpsTextFieldState = EpsTextFieldState(
        value = "user@example.com",
        label = "Email",
    ),
    val passwordTextFieldState: EpsPasswordTextFieldState = EpsPasswordTextFieldState(
        value = "S3cret!pass",
        label = "Пароль",
    ),
    val loginButtonState: EpsButtonState = EpsButtonState(text = "Войти"),
    val forgotPasswordButtonState: EpsButtonState = EpsButtonState(
        text = "Забыли пароль?",
        type = EpsButtonType.Text,
    ),
    val pinLoginButtonState: EpsButtonState = EpsButtonState(
        text = "Войти по PIN-коду",
        type = EpsButtonType.Text,
    ),
    val dividerState: EpsDividerState = EpsDividerState(),
    val authDividerState: EpsAuthDividerState = EpsAuthDividerState(
        label = "или",
        dividerState = dividerState,
    ),
    val signUpButtonState: EpsButtonState = EpsButtonState(
        text = "Зарегистрироваться",
        type = EpsButtonType.Text,
    ),
    val signUpInlineActionState: EpsInlineActionState = EpsInlineActionState(
        label = "Нет аккаунта?",
        buttonState = signUpButtonState,
    ),
)
