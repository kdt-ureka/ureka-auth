package com.ureka.auth.account

import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Query
import java.util.UUID

interface AccountRepository : JpaRepository<Account, UUID> {
    fun findByEmail(email: String): Account?

    fun findByUsername(username: String): Account?

    fun existsByEmail(email: String): Boolean

    fun existsByUsername(username: String): Boolean

    @Query("select count(a) > 0 from Account a where lower(a.nickname) = lower(:nickname)")
    fun existsByNicknameIgnoreCase(nickname: String): Boolean

    @Query("select count(a) > 0 from Account a where lower(a.nickname) = lower(:nickname) and a.id <> :id")
    fun nicknameTakenByOther(nickname: String, id: UUID): Boolean
}
