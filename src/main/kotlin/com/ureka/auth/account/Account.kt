package com.ureka.auth.account

import org.hibernate.annotations.SQLRestriction
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.Id
import jakarta.persistence.Table
import java.time.Instant
import java.util.UUID

object AccountProvider {
    const val LOCAL = "LOCAL"
}

object AccountStatus {
    const val PENDING_SIGNUP = "PENDING_SIGNUP"
    const val ACTIVE = "ACTIVE"
    const val WITHDRAWING = "WITHDRAWING"
}

/**
 * 회원 계정. 관리자 전용 계정(kind = ADMIN)도 같은 표에 있지만 이 엔티티로는 보이지 않는다.
 * 그래서 회원 로그인·내 정보·복구 흐름은 관리자 계정을 없는 계정으로 다룬다. 관리자 계정은 admin 패키지가 SQL로 다룬다.
 *
 * 계정은 로그인 수단마다 따로 있다. 일반(LOCAL) 계정만 아이디·비밀번호·인증된 이메일을 가진다.
 * 소셜 계정은 제공자가 이메일을 주지 않으면 이메일도 없고, 가입을 끝내기 전에는 닉네임이 없다.
 */
@Entity
@Table(name = "accounts")
@SQLRestriction("kind = 'MEMBER'")
class Account(
    @Id @Column(name = "user_id") val id: UUID,
    @Column(nullable = false) val provider: String,
    @Column(name = "provider_subject", nullable = false) val providerSubject: String,
    val username: String?,
    val email: String?,
    @Column(name = "password_hash") var passwordHash: String?,
    var nickname: String?,
    @Column(name = "email_verified_at") val emailVerifiedAt: Instant?,
    /** PENDING_SIGNUP, ACTIVE, WITHDRAWING. 탈퇴를 접수하면 WITHDRAWING으로 잠그고, 정리가 끝나면 행을 지운다. */
    @Column(nullable = false) var status: String,
    @Column(name = "created_at", nullable = false) val createdAt: Instant,
    @Column(name = "updated_at", nullable = false) var updatedAt: Instant,
    @Column(name = "auth_version", nullable = false) var authVersion: Long = 1,
) {
    val isActive: Boolean get() = status == AccountStatus.ACTIVE
}
