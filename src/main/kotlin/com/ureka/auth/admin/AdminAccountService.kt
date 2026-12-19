package com.ureka.auth.admin

import com.ureka.auth.token.TokenService
import com.ureka.common.Actor
import com.ureka.common.ApiException
import com.ureka.common.ErrorCode
import com.ureka.common.ErrorDetail
import com.ureka.common.InputRules
import com.ureka.common.Page
import com.ureka.common.Paging
import com.ureka.common.Requests
import com.ureka.common.Secrets
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.RowMapper
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate
import java.security.SecureRandom
import java.sql.Timestamp
import java.time.Clock
import java.time.Instant
import java.util.UUID

/** 관리자 전용 계정 한 줄. role은 SUPER_ADMIN 역할이 있으면 SUPER_ADMIN, 없으면 ADMIN이다. */
data class AdminAccount(
    val id: UUID,
    val username: String,
    val name: String,
    val role: String,
    val status: String,
    val createdAt: Instant,
    val lastLoginAt: Instant?,
    val passwordChangeRequired: Boolean,
) {
    val isActive: Boolean get() = status == ACTIVE
    val isSuper: Boolean get() = role == SUPER_ADMIN

    companion object {
        const val ACTIVE = "ACTIVE"
        const val DISABLED = "DISABLED"
        const val ADMIN = "ADMIN"
        const val SUPER_ADMIN = "SUPER_ADMIN"
    }
}

/** 회원 목록의 한 줄(API-AUTH-023). 이메일은 가려서 준다. 소셜 계정은 이메일이 없을 수 있고, 가입을 끝내기 전에는 닉네임이 없다. */
data class MemberRow(
    val userId: String,
    val username: String?,
    val nickname: String?,
    val emailMasked: String?,
    val provider: String,
    val status: String,
    val createdAt: Instant,
)

/**
 * 관리자 전용 계정과 회원 목록 (API-AUTH-016~023).
 *
 * 관리자 계정은 auth.accounts에서 kind = 'ADMIN'인 행이다. 회원용 엔티티(Account)에는 보이지 않으므로 여기서 SQL로 다룬다.
 * 권한은 토큰의 roles만 믿지 않고 매번 DB에서 계정을 다시 읽어 확인한다. 그래서 끈 계정은 토큰이 남아 있어도 바로 막힌다.
 */
@Service
class AdminAccountService(
    private val jdbc: JdbcTemplate,
    private val tokens: TokenService,
    private val encoder: PasswordEncoder,
    private val transaction: TransactionTemplate,
    private val clock: Clock,
) {
    // 없는 계정도 같은 시간이 걸리도록 비교에 쓰는 고정 해시.
    private val dummyHash: String = encoder.encode("timing-equalizer")!!
    private val random = SecureRandom()

    /** 비밀번호가 틀렸거나, 일반 회원 계정이거나, 꺼진 계정이면 모두 같은 응답이다. */
    fun login(rawUsername: String?, password: String?): AdminAccount {
        val username = rawUsername?.trim().orEmpty()
        if (username.isEmpty()) throw ApiException.invalid("username", "REQUIRED")
        if (password.isNullOrEmpty()) throw ApiException.invalid("password", "REQUIRED")
        // 아이디 규칙에 안 맞는 값은 저장돼 있을 수 없다. DB에 보내지 않고 없는 계정으로 본다.
        val found = if (InputRules.isValidUsername(username)) find("c.username = ?", username) else null
        val hash = found?.let { jdbc.queryForObject("select password_hash from auth.accounts where user_id = ?", String::class.java, it.id) }
        val matched = encoder.matches(password, hash ?: dummyHash)
        val account = found?.takeIf { matched && it.isActive } ?: throw ApiException(ErrorCode.AUTH_INVALID_CREDENTIALS)
        val now = clock.instant()
        jdbc.update("update auth.accounts set last_login_at = ? where user_id = ?", Timestamp.from(now), account.id)
        return account.copy(lastLoginAt = now)
    }

    /** 토큰의 주인이 켜져 있는 관리자 계정인지 확인한다. 회원·비회원 토큰과 꺼진 계정은 403이다. */
    fun current(actor: Actor): AdminAccount =
        actor.takeIf { it.isMember }?.let { find("c.user_id = ?", it.id) }?.takeIf { it.isActive }
            ?: throw ApiException(ErrorCode.AUTH_FORBIDDEN)

    fun requireSuper(actor: Actor): AdminAccount =
        current(actor).takeIf { it.isSuper } ?: throw ApiException(ErrorCode.AUTH_FORBIDDEN)

    /** 바꾼 뒤에도 쓰던 세션을 끊지 않는다. 첫 로그인 직후 화면이 이어서 쓰기 때문이다. */
    fun changePassword(admin: AdminAccount, newPassword: String?) {
        val password = newPassword ?: throw ApiException.invalid("newPassword", "REQUIRED")
        if (!InputRules.isValidPassword(password)) throw ApiException.invalid("newPassword", "INVALID_FORMAT")
        jdbc.update(
            "update auth.accounts set password_hash = ?, password_change_required = false, updated_at = ? where user_id = ? and kind = 'ADMIN'",
            encoder.encode(password), Timestamp.from(clock.instant()), admin.id,
        )
    }

    fun list(): List<AdminAccount> = jdbc.query("$SELECT order by c.created_at, c.user_id", MAPPER)

    /** 새 계정의 역할은 ADMIN이다. 임시 비밀번호는 돌려주는 값에만 있고 저장은 해시만 한다. */
    fun create(rawUsername: String?, rawName: String?, temporaryPassword: String?): Pair<AdminAccount, String> {
        val username = rawUsername ?: throw ApiException.invalid("username", "REQUIRED")
        if (!InputRules.isValidUsername(username)) throw ApiException.invalid("username", "INVALID_FORMAT")
        val name = Requests.text(rawName, "name", NAME_MAX)
        val password = temporaryPassword?.takeIf { it.isNotEmpty() } ?: generatePassword()
        if (!InputRules.isValidPassword(password)) throw ApiException.invalid("temporaryPassword", "INVALID_FORMAT")
        val duplicate = ApiException(ErrorCode.AUTH_DUPLICATED_VALUE, listOf(ErrorDetail("username", "DUPLICATE")))
        // 회원 아이디와도 겹칠 수 없다. 같은 표의 UNIQUE가 마지막으로 막는다.
        if (jdbc.queryForObject("select exists(select 1 from auth.accounts where username = ?)", Boolean::class.java, username) == true) throw duplicate
        val id = Secrets.uuidV7()
        val hash = encoder.encode(password)!!
        try {
            transaction.executeWithoutResult {
                val now = Timestamp.from(clock.instant())
                jdbc.update(
                    "insert into auth.accounts (user_id, provider, provider_subject, username, password_hash, kind, name, status, password_change_required, created_at, updated_at) " +
                        "values (?, 'LOCAL', ?, ?, ?, 'ADMIN', ?, 'ACTIVE', true, ?, ?)",
                    id, username, username, hash, name, now, now,
                )
                jdbc.update("insert into auth.user_roles (user_id, role) values (?, 'ADMIN')", id)
                // 토큰 모양을 회원과 같게 유지하려고 관리자 계정도 actor 한 줄을 갖는다(JWT 계약).
                jdbc.update("insert into auth.actors (actor_id, kind, user_id, created_at) values (?, 'MEMBER', ?, ?)", Secrets.uuidV7(), id, now)
            }
        } catch (_: DataIntegrityViolationException) {
            throw duplicate
        }
        return find("c.user_id = ?", id)!! to password
    }

    /** 끄면 그 계정의 리프레시 토큰을 모두 없앤다. 본인 계정과 마지막 슈퍼관리자는 끌 수 없다. */
    fun setStatus(caller: AdminAccount, id: UUID, status: String?): AdminAccount {
        if (status != AdminAccount.ACTIVE && status != AdminAccount.DISABLED) throw ApiException.invalid("status", "INVALID_VALUE")
        transaction.executeWithoutResult {
            val target = lockTarget(caller, id)
            if (target.status != status) {
                jdbc.update("update auth.accounts set status = ?, updated_at = ? where user_id = ?", status, Timestamp.from(clock.instant()), id)
            }
            // 마지막 단계로 둬서 Redis 장애면 상태 변경이 함께 되돌아간다.
            if (status == AdminAccount.DISABLED) tokens.revokeAll(id)
        }
        return find("c.user_id = ?", id)!!
    }

    /** 실제로 지운다. 역할과 actor는 FK로 함께 지워진다. */
    fun delete(caller: AdminAccount, id: UUID) {
        transaction.executeWithoutResult {
            lockTarget(caller, id)
            jdbc.update("delete from auth.accounts where user_id = ? and kind = 'ADMIN'", id)
            tokens.revokeAll(id)
        }
    }

    /**
     * 회원 목록. 보기만 한다. 관리자 계정은 나오지 않는다.
     * total은 전체 회원 수라 검색·상태 조건과 상관없다.
     */
    fun members(rawQuery: String?, status: String?, limit: String?, cursor: String?): Pair<Page<MemberRow>, Long> {
        if (status != null && status !in MEMBER_STATUSES) throw ApiException.invalid("status", "INVALID_VALUE")
        val query = rawQuery?.trim()?.takeIf { it.isNotEmpty() }
        if (query != null && (query.length > QUERY_MAX || '\u0000' in query)) throw ApiException.invalid("query", "TOO_LONG")
        val paging = Paging.of(limit, cursor, "admin-users\u0000${status.orEmpty()}\u0000${query.orEmpty()}")
        val where = StringBuilder("kind = 'MEMBER'")
        val args = mutableListOf<Any>()
        if (status != null) { where.append(" and status = ?"); args += status }
        if (query != null) {
            // 사용자가 넣은 %와 _는 글자 그대로 찾는다.
            val pattern = "%" + query.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%"
            where.append(" and (username ilike ? escape '\\' or nickname ilike ? escape '\\')")
            args += pattern
            args += pattern
        }
        args += paging.limit + 1
        args += paging.offset
        val rows = jdbc.query(
            "select user_id, username, nickname, email, provider, status, created_at from auth.accounts where $where " +
                "order by created_at desc, user_id desc limit ? offset ?",
            { rs, _ ->
                MemberRow(
                    rs.getString("user_id"), rs.getString("username"), rs.getString("nickname"), rs.getString("email")?.let(::maskEmail),
                    rs.getString("provider"), rs.getString("status"), rs.getTimestamp("created_at").toInstant(),
                )
            },
            *args.toTypedArray(),
        )
        val total = jdbc.queryForObject("select count(*) from auth.accounts where kind = 'MEMBER'", Long::class.java)!!
        return paging.page(rows) to total
    }

    /** 대상 계정을 잠그고, 바꿔도 되는 계정인지 확인한다. 관리자 행 전체를 잠가 "마지막 슈퍼관리자" 검사가 동시 요청에 깨지지 않게 한다. */
    private fun lockTarget(caller: AdminAccount, id: UUID): AdminAccount {
        jdbc.queryForList("select user_id from auth.accounts where kind = 'ADMIN' order by user_id for update", UUID::class.java)
        val target = find("c.user_id = ?", id) ?: throw ApiException(ErrorCode.COMMON_NOT_FOUND)
        if (target.id == caller.id) throw ApiException(ErrorCode.AUTH_ADMIN_ACCOUNT_PROTECTED)
        if (target.isSuper && target.isActive) {
            val others = jdbc.queryForObject(
                "select count(*) from auth.accounts c join auth.user_roles r on r.user_id = c.user_id " +
                    "where c.kind = 'ADMIN' and c.status = 'ACTIVE' and r.role = 'SUPER_ADMIN' and c.user_id <> ?",
                Long::class.java, id,
            )!!
            if (others == 0L) throw ApiException(ErrorCode.AUTH_ADMIN_ACCOUNT_PROTECTED)
        }
        return target
    }

    private fun find(condition: String, arg: Any): AdminAccount? = jdbc.query("$SELECT and $condition", MAPPER, arg).firstOrNull()

    /** 사람이 받아 적기 쉽게 헷갈리는 글자(0·O, 1·l·I)를 뺀 16자. 영문과 숫자가 모두 들어갈 때까지 다시 뽑는다. */
    private fun generatePassword(): String {
        while (true) {
            val candidate = String(CharArray(GENERATED_LENGTH) { PASSWORD_CHARS[random.nextInt(PASSWORD_CHARS.length)] })
            if (InputRules.isValidPassword(candidate)) return candidate
        }
    }

    /** 이메일은 앞 두 글자만 준다. */
    private fun maskEmail(email: String): String {
        val at = email.lastIndexOf('@')
        if (at < 0) return "***"
        return email.substring(0, minOf(2, at)) + "***" + email.substring(at)
    }

    private companion object {
        const val NAME_MAX = 30
        const val QUERY_MAX = 50
        const val GENERATED_LENGTH = 16
        const val PASSWORD_CHARS = "abcdefghijkmnpqrstuvwxyzABCDEFGHJKLMNPQRSTUVWXYZ23456789"
        val MEMBER_STATUSES = setOf("PENDING_SIGNUP", "ACTIVE", "WITHDRAWING")

        const val SELECT =
            "select c.user_id, c.username, c.name, c.status, c.created_at, c.last_login_at, c.password_change_required, " +
                "exists(select 1 from auth.user_roles r where r.user_id = c.user_id and r.role = 'SUPER_ADMIN') as is_super " +
                "from auth.accounts c where c.kind = 'ADMIN'"

        val MAPPER = RowMapper { rs, _ ->
            AdminAccount(
                rs.getObject("user_id", UUID::class.java), rs.getString("username"), rs.getString("name"),
                if (rs.getBoolean("is_super")) AdminAccount.SUPER_ADMIN else AdminAccount.ADMIN,
                rs.getString("status"), rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("last_login_at")?.toInstant(), rs.getBoolean("password_change_required"),
            )
        }
    }
}
