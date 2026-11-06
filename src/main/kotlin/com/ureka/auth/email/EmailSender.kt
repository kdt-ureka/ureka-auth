package com.ureka.auth.email

interface EmailSender {
    fun sendVerificationCode(email: String, code: String)
}
