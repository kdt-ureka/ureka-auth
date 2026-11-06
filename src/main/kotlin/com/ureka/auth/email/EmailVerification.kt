package com.ureka.auth.email

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.Id
import jakarta.persistence.Table
import java.time.Instant
import java.util.UUID

enum class VerificationStatus { PENDING, VERIFIED, INVALIDATED, FAILED }

@Entity
@Table(name = "email_verifications")
class EmailVerification(
    @Id @Column(name = "verification_id") val id: UUID,
    @Column(nullable = false) val email: String,
    @Column(name = "code_digest", nullable = false) val codeDigest: String,
    @Column(name = "created_at", nullable = false) val createdAt: Instant,
    @Column(name = "expires_at", nullable = false) val expiresAt: Instant,
) {
    @Column(name = "proof_token_hash") var proofTokenHash: String? = null
    @Enumerated(EnumType.STRING) @Column(nullable = false) var status: VerificationStatus = VerificationStatus.PENDING
    @Column(name = "failed_attempts", nullable = false) var failedAttempts: Short = 0
    @Column(name = "verified_at") var verifiedAt: Instant? = null
    @Column(name = "consumed_at") var consumedAt: Instant? = null
    @Column(name = "consumed_user_id") var consumedUserId: UUID? = null
}
