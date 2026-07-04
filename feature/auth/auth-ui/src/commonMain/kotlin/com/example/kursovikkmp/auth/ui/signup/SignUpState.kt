package com.example.kursovikkmp.auth.ui.signup

import com.example.kursovikkmp.uikit.component.button.defaultbutton.EpsButtonState
import com.example.kursovikkmp.uikit.component.checkbox.EpsCheckboxState
import com.example.kursovikkmp.uikit.component.textfield.defaulttextfield.EpsTextFieldState
import com.example.kursovikkmp.uikit.component.textfield.passwordtextfield.EpsPasswordTextFieldState

data class SignUpState(
    val fullName: String = "Иван Петров",
    val email: String = "user@example.com",
    val phone: String = "+7 913 000-00-00",
    val password: String = "S3cret!pass",
    val repeatedPassword: String = "S3cret!pass",
    val passwordVisible: Boolean = false,
    val repeatedPasswordVisible: Boolean = false,
    val termsAccepted: Boolean = true,
    val errorMessage: String? = null,
    val fullNameTextFieldState: EpsTextFieldState = EpsTextFieldState(
        value = "Иван Петров",
        label = "Имя и фамилия",
    ),
    val emailTextFieldState: EpsTextFieldState = EpsTextFieldState(
        value = "user@example.com",
        label = "Email",
    ),
    val phoneTextFieldState: EpsTextFieldState = EpsTextFieldState(
        value = "+7 913 000-00-00",
        label = "Телефон",
    ),
    val passwordTextFieldState: EpsPasswordTextFieldState = EpsPasswordTextFieldState(
        value = "S3cret!pass",
        label = "Пароль",
    ),
    val repeatedPasswordTextFieldState: EpsPasswordTextFieldState = EpsPasswordTextFieldState(
        value = "S3cret!pass",
        label = "Повторите пароль",
    ),
    val termsCheckboxState: EpsCheckboxState = EpsCheckboxState(
        label = "Принимаю условия сервиса",
        checked = true,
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
