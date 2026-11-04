package com.ureka.auth.account

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.Id
import jakarta.persistence.Table
import java.time.Instant
import java.util.UUID

@Entity
@Table(name = "accounts")
class Account(
    @Id @Column(name = "user_id") val id: UUID,
    @Column(nullable = false) val username: String,
    @Column(nullable = false) val email: String,
    @Column(name = "password_hash", nullable = false) val passwordHash: String,
    @Column(nullable = false) var nickname: String,
    @Column(name = "email_verified_at", nullable = false) val emailVerifiedAt: Instant,
    @Column(name = "created_at", nullable = false) val createdAt: Instant,
    @Column(name = "updated_at", nullable = false) var updatedAt: Instant,
)
