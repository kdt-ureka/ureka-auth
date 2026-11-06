package com.ureka.common

import java.text.Normalizer
import java.util.Base64
import java.util.UUID

/**
 * 커서는 불투명 문자열이다. 지금은 오프셋을 감싸지만 클라이언트는 구조에 의존하지 않는다.
 * scope는 경로와 필터로 만든 안정적인 문자열이고, 다른 목록의 커서를 쓰면 거부한다.
 * 검사값은 비밀키 없는 해시라 위변조 방지가 아니라 실수와 임의 값 차단용이다. 권한은 서비스가 따로 확인한다.
 * 키셋 페이징은 아직 하지 않았다. 목록이 쓰이는 동안 행이 바뀌면 오프셋이 밀릴 수 있다.
 */
data class Paging(val limit: Int, val offset: Long, private val scope: String) {
    fun <T> page(rows: List<T>): Page<T> {
        val hasNext = rows.size > limit
        val items = rows.take(limit)
        return Page(items, if (hasNext) encode(offset + limit, scope) else null)
    }

    companion object {
        private const val PREFIX = "o"
        private const val SEPARATOR = ":"
        private const val CHECK_LENGTH = 32
        private const val DEFAULT_LIMIT = 20
        private const val MAX_LIMIT = 100

        fun of(limit: String?, cursor: String?, scope: String): Paging {
            val size = if (limit == null) DEFAULT_LIMIT else limit.toIntOrNull()?.takeIf { it in 1..MAX_LIMIT }
                ?: throw ApiException.invalid("limit", "OUT_OF_RANGE")
            return Paging(size, cursor?.let { decode(it, scope) } ?: 0, scope)
        }

        private fun check(offset: Long, scope: String) = Secrets.sha256("$offset\u0000$scope").take(CHECK_LENGTH)

        private fun encode(offset: Long, scope: String) = Base64.getUrlEncoder().withoutPadding()
            .encodeToString("$PREFIX$SEPARATOR$offset$SEPARATOR${check(offset, scope)}".toByteArray())

        private fun decode(cursor: String, scope: String): Long {
            val parts = runCatching { String(Base64.getUrlDecoder().decode(cursor)) }.getOrNull()?.split(SEPARATOR)
            val offset = parts?.takeIf { it.size == 3 && it[0] == PREFIX }?.get(1)?.toLongOrNull()?.takeIf { it >= 0 }
                ?: throw ApiException(ErrorCode.COMMON_INVALID_CURSOR)
            if (!Secrets.constantEquals(parts[2], check(offset, scope))) throw ApiException(ErrorCode.COMMON_INVALID_CURSOR)
            return offset
        }
    }
}

object Requests {
    private val CANONICAL_UUID = Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")

    /** UUID.fromString은 1-1-1-1-1도 받아서 36자 정규 형식만 허용한다. */
    private fun uuidOrNull(value: String?): UUID? = value?.takeIf(CANONICAL_UUID::matches)?.let(UUID::fromString)

    /** 형식이 틀린 경로 ID는 404로 처리한다. */
    fun pathId(value: String): UUID = uuidOrNull(value) ?: throw ApiException(ErrorCode.COMMON_NOT_FOUND)

    fun bodyId(value: String?, field: String): UUID = uuidOrNull(value) ?: throw ApiException.invalid(field, "INVALID_FORMAT")

    fun idempotencyKey(value: String?): String {
        if (value == null) throw ApiException.invalid("Idempotency-Key", "REQUIRED")
        uuidOrNull(value) ?: throw ApiException.invalid("Idempotency-Key", "INVALID_FORMAT")
        return value
    }

    /** NFC 변환과 trim 뒤 글자 수를 코드 포인트로 검사한다. */
    fun text(value: String?, field: String, max: Int, allowLineBreak: Boolean = false): String {
        if (value == null) throw ApiException.invalid(field, "REQUIRED")
        val normalized = Normalizer.normalize(value, Normalizer.Form.NFC).trim()
        if (normalized.isEmpty()) throw ApiException.invalid(field, "BLANK")
        if (normalized.codePointCount(0, normalized.length) > max) throw ApiException.invalid(field, "TOO_LONG")
        if (!allowLineBreak && normalized.any { it == '\n' || it == '\r' }) throw ApiException.invalid(field, "LINE_BREAK")
        if (hasForbiddenCharacter(normalized)) throw ApiException.invalid(field, "INVALID_CHARACTER")
        return normalized
    }

    /** NUL은 드라이버 오류로 이어지고 짝 없는 서로게이트는 UTF-8로 저장할 수 없다. */
    private fun hasForbiddenCharacter(value: String): Boolean {
        var index = 0
        while (index < value.length) {
            val codePoint = value.codePointAt(index)
            if (Character.isSurrogate(value[index]) && !Character.isSupplementaryCodePoint(codePoint)) return true
            if (Character.isISOControl(codePoint) && codePoint != '\n'.code && codePoint != '\r'.code) return true
            index += Character.charCount(codePoint)
        }
        return false
    }

    fun member(actor: Actor): UUID = actor.takeIf { it.isMember }?.id ?: throw ApiException(ErrorCode.AUTH_UNAUTHORIZED)
}
