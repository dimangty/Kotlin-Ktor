package com.example.kursovikkmp.auth.ui.signup

import com.example.kursovikkmp.uikit.component.button.defaultbutton.EpsButtonState
import com.example.kursovikkmp.uikit.component.checkbox.EpsCheckboxState
import com.example.kursovikkmp.uikit.component.textfield.defaulttextfield.EpsTextFieldState
import com.example.kursovikkmp.uikit.component.textfield.passwordtextfield.EpsPasswordTextFieldState

data class SignUpState(
    val fullName: String = "",
    val email: String = "",
    val phone: String = "",
    val password: String = "",
    val repeatedPassword: String = "",
    val passwordVisible: Boolean = false,
    val repeatedPasswordVisible: Boolean = false,
    val termsAccepted: Boolean = false,
    val errorMessage: String? = null,
    val fullNameTextFieldState: EpsTextFieldState = EpsTextFieldState(
        value = "",
        label = "Имя и фамилия",
    ),
    val emailTextFieldState: EpsTextFieldState = EpsTextFieldState(
        value = "",
        label = "Email",
    ),
    val phoneTextFieldState: EpsTextFieldState = EpsTextFieldState(
        value = "",
        label = "Телефон",
    ),
    val passwordTextFieldState: EpsPasswordTextFieldState = EpsPasswordTextFieldState(
        value = "",
        label = "Пароль",
    ),
    val repeatedPasswordTextFieldState: EpsPasswordTextFieldState = EpsPasswordTextFieldState(
        value = "",
        label = "Повторите пароль",
    ),
    val termsCheckboxState: EpsCheckboxState = EpsCheckboxState(
        label = "Принимаю условия сервиса",
        checked = false,
    ),
    val createAccountButtonState: EpsButtonState = EpsButtonState(text = "Создать аккаунт"),
) {
    val isValid: Boolean
        get() = fullName.length >= 2
                && email.contains("@")
                && phone.isNotEmpty()
                && password.length >= 6
                && password == repeatedPassword
                && termsAccepted
}
