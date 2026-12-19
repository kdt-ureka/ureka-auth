package com.ureka.auth.sso

import com.ureka.auth.account.AccountStatus
import org.slf4j.LoggerFactory
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import java.sql.Timestamp
import java.time.Clock

/**
 * 제공자 로그인만 하고 닉네임·약관을 내지 않은 계정을 보관 기간(기본 7일) 뒤에 지운다.
 * 가입을 끝내기 전이라 역할·actor·동의 기록이나 다른 서비스의 데이터는 없다. 계정 행만 지우면 된다.
 *
 * 파드 여러 개가 동시에 돌아도 같은 조건의 삭제라 안전하다. 가입 완료와 겹치면 행 잠금으로 순서가 정해진다.
 * 가입이 먼저면 상태가 바뀌어 지우지 않고, 삭제가 먼저면 가입 완료가 401이 되어 소셜 로그인부터 다시 한다.
 */
@Component
class PendingSignupCleaner(private val jdbc: JdbcTemplate, private val properties: SsoProperties, private val clock: Clock) {
    private val log = LoggerFactory.getLogger(javaClass)

    @Scheduled(initialDelayString = "PT10M", fixedDelayString = "PT1H")
    fun scheduled() {
        try {
            val deleted = runOnce()
            if (deleted > 0) log.info("가입을 끝내지 않은 소셜 계정 {}개를 지웠습니다", deleted)
        } catch (e: RuntimeException) {
            log.warn("가입을 끝내지 않은 소셜 계정 정리 실패: {}", e.javaClass.simpleName)
        }
    }

    fun runOnce(): Int = jdbc.update(
        "delete from auth.accounts where kind = 'MEMBER' and provider <> 'LOCAL' and status = ? and created_at <= ?",
        AccountStatus.PENDING_SIGNUP, Timestamp.from(clock.instant().minus(properties.pendingRetention)),
    )
}
