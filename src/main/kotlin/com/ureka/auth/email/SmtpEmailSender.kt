package com.ureka.auth.email

import com.ureka.auth.config.AuthProperties
import org.springframework.mail.SimpleMailMessage
import org.springframework.mail.javamail.JavaMailSender
import org.springframework.stereotype.Component

@Component
class SmtpEmailSender(
    private val mailSender: JavaMailSender,
    private val properties: AuthProperties,
) : EmailSender {
    override fun sendVerificationCode(email: String, code: String) {
        val message = SimpleMailMessage()
        message.from = properties.mailFrom
        message.setTo(email)
        message.subject = "[ureka] 이메일 인증 코드"
        message.text = "인증 코드는 $code 입니다. 5분 안에 입력해 주세요."
        mailSender.send(message)
    }
}
