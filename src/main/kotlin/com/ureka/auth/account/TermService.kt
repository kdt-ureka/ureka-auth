package com.ureka.auth.account

import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import java.sql.Timestamp
import java.time.Clock
import java.time.Instant
import java.util.UUID

/** termId는 term_version_id다. body는 문서에 없지만 팝업이 본문을 보여줘야 해서 함께 보낸다. */
data class Term(
    val termId: UUID,
    val code: String,
    val title: String,
    val required: Boolean,
    val version: String,
    val contentUrl: String?,
    val body: String,
)

data class TermChange(val termId: UUID, val title: String, val version: String, val changedAt: Instant)

@Service
class TermService(private val jdbc: JdbcTemplate, private val clock: Clock) {
    fun current(): List<Term> = jdbc.query(
        """
        select distinct on (term_code) term_version_id, term_code, version, title, required, body
        from auth.term_versions
        where effective_at <= ?
        order by term_code, effective_at desc
        """.trimIndent(),
        { rs, _ ->
            Term(
                rs.getObject("term_version_id", UUID::class.java),
                rs.getString("term_code"),
                rs.getString("title"),
                rs.getBoolean("required"),
                rs.getString("version"),
                null,
                rs.getString("body"),
            )
        },
        Timestamp.from(clock.instant()),
    )

    /** after가 있으면 그 시각 뒤에 효력이 생긴 변경만 돌려준다. */
    fun changes(after: Instant? = null): List<TermChange> = jdbc.query(
        """
        select term_version_id, title, version, effective_at
        from auth.term_versions
        where change_summary is not null and effective_at <= ? and effective_at > ?
        order by effective_at desc, term_version_id
        """.trimIndent(),
        { rs, _ -> TermChange(rs.getObject(1, UUID::class.java), rs.getString(2), rs.getString(3), rs.getTimestamp(4).toInstant()) },
        Timestamp.from(clock.instant()),
        Timestamp.from(after ?: Instant.EPOCH),
    )
}
