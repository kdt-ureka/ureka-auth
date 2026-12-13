package com.ureka.auth.account

import jakarta.persistence.LockModeType
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Lock
import org.springframework.data.jpa.repository.Query
import java.util.UUID

interface AccountRepository : JpaRepository<Account, UUID> {
    /** 같은 이메일의 소셜 계정이 있을 수 있어서 이메일 조회는 제공자를 함께 준다. */
    fun findByProviderAndEmail(provider: String, email: String): Account?

    fun findByUsername(username: String): Account?

    fun findByProviderAndProviderSubject(provider: String, providerSubject: String): Account?

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select a from Account a where a.id = :id")
    fun findForUpdate(id: UUID): Account?

    fun existsByProviderAndEmail(provider: String, email: String): Boolean

    /** 아이디는 회원과 관리자가 함께 쓰는 값이라 관리자 계정까지 본다. */
    @Query(value = "select exists(select 1 from auth.accounts where username = :username)", nativeQuery = true)
    fun existsByUsername(username: String): Boolean

    @Query("select count(a) > 0 from Account a where lower(a.nickname) = lower(:nickname)")
    fun existsByNicknameIgnoreCase(nickname: String): Boolean

    @Query("select count(a) > 0 from Account a where lower(a.nickname) = lower(:nickname) and a.id <> :id")
    fun nicknameTakenByOther(nickname: String, id: UUID): Boolean
}
