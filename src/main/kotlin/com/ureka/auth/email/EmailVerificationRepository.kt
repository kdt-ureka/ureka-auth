package com.ureka.auth.email

import jakarta.persistence.LockModeType
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Lock
import org.springframework.data.jpa.repository.Query
import java.util.UUID

interface EmailVerificationRepository : JpaRepository<EmailVerification, UUID> {
    fun findFirstByEmailAndStatusNotOrderByCreatedAtDesc(email: String, status: VerificationStatus): EmailVerification?

    fun findByProofTokenHash(hash: String): EmailVerification?

    fun findByEmailAndStatusIn(email: String, statuses: Collection<VerificationStatus>): List<EmailVerification>

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select v from EmailVerification v where v.id = :id")
    fun findForUpdate(id: UUID): EmailVerification?

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select v from EmailVerification v where v.proofTokenHash = :hash")
    fun findByProofForUpdate(hash: String): EmailVerification?

    fun deleteByEmail(email: String)
}
