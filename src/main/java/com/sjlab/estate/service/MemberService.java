package com.sjlab.estate.service;

import com.sjlab.estate.controller.EstateController;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DataAccessException;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

/**
 * 회원 데이터 — <b>즐겨찾기 · 최근 본 단지 · 단지 메모</b>.
 *
 * <p>이 서비스에서 <b>유일하게 쓰기를 하는 곳</b>이다. 실거래 표는 종전대로 읽기 전용 커넥션으로만
 * 보고, 여기서는 {@code member} 스키마만 쓰기 가능한 작은 풀을 쓴다({@code MemberDataSourceConfig}).
 *
 * <p><b>표가 없으면 오류가 아니라 "준비 안 됨" 이다.</b> DDL 은 DB 담당자가 실행하므로, 아직
 * 만들지 않은 상태가 정상적인 상태다. 그때는 {@code ready:false} 로 답하고 화면이 즐겨찾기
 * 단추를 숨긴다 — 지도·단지 조회는 전혀 영향이 없다. 한 번 "있다"고 확인한 뒤에는 뒤집지
 * 않는다(실거래 단지 표에서 겪은 것과 같은 이유 — DB 가 잠깐 끊겼다고 기능이 사라지면 안 된다).
 */
@Service
public class MemberService {

    private static final Logger log = LoggerFactory.getLogger(MemberService.class);

    /** 표가 아직 없을 때 다시 확인하는 간격. 스크립트를 실행하면 재기동 없이 켜진다. */
    private static final long PROBE_TTL_MS = 60_000L;
    /** 한 사람의 즐겨찾기·최근 본 단지 상한. 화면이 한 번에 보여 줄 수 있는 양을 넘기지 않는다. */
    private static final int FAVORITE_MAX = 200;
    private static final int RECENT_KEEP = 30;
    private static final int NOTE_MAX_LENGTH = 1000;

    /** 목표 금액의 상한(만원) — 1,000억. 오타로 0 을 더 찍은 값이 저장되지 않게 한다. */
    private static final int TARGET_MAX_AMOUNT = 10_000_000;

    private final ObjectProvider<JdbcTemplate> jdbcProvider;

    private volatile boolean tablesReady = false;
    private volatile long probedAt = 0L;

    /**
     * 목표가 컬럼이 있는지. 표 확인과 <b>따로</b> 둔다 — 표는 있는데 컬럼만 아직 없는 상태가
     * 정상적인 상태이고(스크립트를 나중에 실행), 그때 관심 담기·메모까지 함께 꺼지면 안 된다.
     */
    private volatile boolean targetReady = false;
    private volatile long targetProbedAt = 0L;

    /** 카카오 알림의 "보낸 기록" 컬럼. 이것도 목표가 컬럼과 따로 확인한다(스크립트가 다르다). */
    private volatile boolean noticeReady = false;
    private volatile long noticeProbedAt = 0L;

    /**
     * 새 거래 카카오톡 알림의 컬럼 2개(2026-12-08). 또 따로 확인한다 — 스크립트가 다르고,
     * <b>목표가 알림만 쓰고 이것은 안 쓰는 상태가 정상</b>이다.
     */
    private volatile boolean newDealReady = false;
    private volatile long newDealProbedAt = 0L;

    /** 임장 체크리스트 표. 표가 하나 더 느는 기능이라 역시 따로 확인한다. */
    private volatile boolean reviewReady = false;
    private volatile long reviewProbedAt = 0L;

    /** 임장 사진·동영상 표. 점수 표와 또 따로다(스크립트가 다르고, 점수만 쓰는 것도 정상이다). */
    private volatile boolean reviewFileReady = false;
    private volatile long reviewFileProbedAt = 0L;

    /** 주차 점수·사진 설명 컬럼(2026-12-02). 나중에 더한 칸이라 또 따로 확인한다. */
    private volatile boolean reviewExtraReady = false;
    private volatile long reviewExtraProbedAt = 0L;

    /** 호가·중개사 칸(2026-12-16). 나중에 더한 칸이라 또 따로 확인한다. */
    private volatile boolean reviewAskingReady = false;
    private volatile long reviewAskingProbedAt = 0L;

    /**
     * 매물 여러 개(2026-12-17, `member.estate_review_listing` + `estate_review.listing_count`).
     * 없으면 호가는 예전처럼 기록 한 줄에 하나다.
     */
    private volatile boolean reviewListingReady = false;
    private volatile long reviewListingProbedAt = 0L;

    /** 매물 저장(지우고 다시 넣기)을 한 덩어리로 묶는다. 회원 DataSource 에 붙여 처음 쓸 때 만든다. */
    private volatile org.springframework.transaction.support.TransactionTemplate memberTx;

    /** 임장 계획 표(2026-12-15). 또 하나 느는 표라 역시 따로 확인한다. */
    private volatile boolean planReady = false;
    private volatile long planProbedAt = 0L;

    /**
     * 임장 날 카카오 알림 칸 2개(2026-12-15). 계획 표가 있어도 이 칸이 없으면
     * 알림만 꺼진다. 이미 저장해 둔 계획이 갑자기 쪽지를 보내면 안 된다.
     */
    private volatile boolean planNotifyReady = false;
    private volatile long planNotifyProbedAt = 0L;

    /**
     * <b>@Qualifier 를 빼지 말 것.</b> Spring Boot 는 DataSource 가 하나로 보이면
     * (실거래 쪽이 @Primary 다) 그 위에 {@code jdbcTemplate} 빈을 자동으로 하나 더 만든다.
     * 이름을 집어 주지 않으면 후보가 둘이라 {@code getIfAvailable()} 이 그냥 null 을 돌려주고,
     * 회원 기능이 "설정 없음" 으로 조용히 꺼진다. 집어 줘도 엉뚱한 쪽(읽기 전용)이 잡히면
     * 즐겨찾기 저장이 DB 에서 거부된다.
     */
    public MemberService(
            @Qualifier("memberJdbcTemplate") ObjectProvider<JdbcTemplate> jdbcProvider) {
        this.jdbcProvider = jdbcProvider;
    }

    // ── 준비 상태 ────────────────────────────────────────────────────────────

    /** 화면이 "즐겨찾기를 쓸 수 있는 상태인지" 묻는 곳. 로그인 없이도 부를 수 있다. */
    public Map<String, Object> status() {
        Map<String, Object> result = new LinkedHashMap<>();
        boolean configured = jdbcProvider.getIfAvailable() != null;
        boolean ready = configured && tablesReady();
        result.put("ready", ready);
        result.put("configured", configured);
        if (!configured) {
            result.put("reason", "NOT_CONFIGURED");
            result.put("message", "DB 접속 정보가 없어 회원 기능을 쓸 수 없습니다.");
        } else if (!ready) {
            result.put("reason", "NO_TABLE");
            result.put("message", "회원 데이터 표가 아직 만들어지지 않았습니다.");
        } else {
            result.put("reason", "READY");
            result.put("message", "즐겨찾기·메모를 쓸 수 있습니다.");
        }
        /*
          목표가 알림은 **같은 표에 컬럼만 더한 기능**이라 따로 알린다
          (`db/estate/estate_member_target.sql`, 2026-11-25). 컬럼이 없으면 화면이 목표가
          단추를 숨기고 나머지는 그대로 쓴다 — 눌러도 저장되지 않는 단추를 두지 않는다.
        */
        result.put("target_ready", ready && targetColumnsReady());
        /*
          임장 체크리스트는 **표가 하나 더 있는 기능**이라 따로 알린다
          (`db/estate/estate_member_review.sql`, 2026-12-01). 표가 없으면 화면이 그 영역만
          숨기고 관심 단지·메모·목표가는 그대로 쓴다.
        */
        result.put("review_ready", ready && reviewTableReady());
        // 사진·동영상은 표가 또 하나다 — 점수만 쓰는 상태도 정상이라 따로 알린다
        result.put("review_file_ready", ready && reviewFileTableReady());
        /*
          주차 점수·사진 설명은 **나중에 더한 칸**이라 또 따로 알린다
          (`db/estate/estate_member_review_extra.sql`). 없으면 화면이 그 두 가지만 숨기고
          교통·학군·소음·관리·한 줄평·사진은 그대로 쓴다.
        */
        result.put("review_extra_ready", ready && reviewExtraColumnsReady());
        /*
          임장 계획도 **표가 하나 더 있는 기능**이라 따로 알린다
          (`db/estate/estate_member_visit_plan.sql`, 2026-12-15). 없으면 화면이 계획 탭과
          "가 볼 날 정하기" 만 숨기고 나머지는 그대로 쓴다.
        */
        result.put("plan_ready", ready && planTableReady());
        /*
          호가·중개사도 **나중에 더한 칸**이라 또 따로 알린다
          (`db/estate/estate_member_review_asking.sql`, 2026-12-16). 없으면 화면이
          호가 영역만 숨기고 점수·한 줄평·사진·비교는 그대로 쓴다.
        */
        result.put("review_asking_ready", ready && reviewAskingColumnsReady());
        /*
          매물 여러 개(`db/estate/estate_member_review_listing.sql`, 2026-12-17). 없으면 임장
          기록 창이 호가를 한 건만 받는다 — 기록 응답의 `listing_max` 로도 알린다.
        */
        result.put("review_listing_ready", ready && reviewListingTableReady());
        return result;
    }

    private JdbcTemplate jdbc() {
        JdbcTemplate jdbcTemplate = jdbcProvider.getIfAvailable();
        if (jdbcTemplate == null) {
            throw new EstateController.NotReadyException(
                    "NOT_CONFIGURED", "DB 접속 정보가 없어 회원 기능을 쓸 수 없습니다.");
        }
        if (!tablesReady()) {
            throw new EstateController.NotReadyException(
                    "NO_TABLE", "회원 데이터 표가 아직 만들어지지 않았습니다. 관리자에게 문의해 주세요.");
        }
        return jdbcTemplate;
    }

    private boolean tablesReady() {
        // 한 번 있다고 확인했으면 다시 묻지 않는다 — 표는 사라지지 않는다.
        if (tablesReady) {
            return true;
        }
        if (System.currentTimeMillis() - probedAt < PROBE_TTL_MS) {
            return false;
        }
        probedAt = System.currentTimeMillis();
        JdbcTemplate jdbcTemplate = jdbcProvider.getIfAvailable();
        if (jdbcTemplate == null) {
            return false;
        }
        try {
            Integer found = jdbcTemplate.queryForObject(
                    "select count(*) from information_schema.tables"
                            + " where table_schema = 'member'"
                            + "   and table_name in ('estate_favorite', 'estate_recent', 'estate_note')",
                    Integer.class);
            tablesReady = found != null && found == 3;
        } catch (RuntimeException e) {
            log.info("회원 표 확인 실패: {}", e.getClass().getSimpleName());
            tablesReady = false;
        }
        return tablesReady;
    }

    /**
     * 목표가 컬럼 6개가 다 있는지. 표 확인과 <b>같은 규칙</b>이다 — 한 번 있다고 확인하면
     * 뒤집지 않고, 없으면 60초마다 다시 묻는다(스크립트를 실행하면 재기동 없이 켜진다).
     *
     * <p>6개를 모두 세는 이유: 일부만 있는 상태로 질의를 보내면 <b>목록 전체가 오류</b>가 되어
     * 관심 단지가 통째로 안 보인다. 컬럼을 더할 때 이 숫자도 함께 고칠 것.
     */
    private boolean targetColumnsReady() {
        if (targetReady) {
            return true;
        }
        if (!tablesReady()) {
            return false;
        }
        if (System.currentTimeMillis() - targetProbedAt < PROBE_TTL_MS) {
            return false;
        }
        targetProbedAt = System.currentTimeMillis();
        JdbcTemplate jdbcTemplate = jdbcProvider.getIfAvailable();
        if (jdbcTemplate == null) {
            return false;
        }
        try {
            Integer found = jdbcTemplate.queryForObject(
                    "select count(*) from information_schema.columns"
                            + " where table_schema = 'member' and table_name = 'estate_favorite'"
                            + "   and column_name in ('target_amount', 'target_kind', 'target_dir',"
                            + "                       'target_pyeong', 'target_base_ymd', 'target_at')",
                    Integer.class);
            targetReady = found != null && found == 6;
        } catch (RuntimeException e) {
            log.info("목표가 컬럼 확인 실패: {}", e.getClass().getSimpleName());
            targetReady = false;
        }
        return targetReady;
    }

    /**
     * 임장 체크리스트 표가 있는지. 표 확인과 <b>같은 규칙</b>이다 — 한 번 있다고 확인하면
     * 뒤집지 않고, 없으면 60초마다 다시 묻는다(스크립트를 실행하면 재기동 없이 켜진다).
     */
    private boolean reviewTableReady() {
        if (reviewReady) {
            return true;
        }
        if (!tablesReady()) {
            return false;
        }
        if (System.currentTimeMillis() - reviewProbedAt < PROBE_TTL_MS) {
            return false;
        }
        reviewProbedAt = System.currentTimeMillis();
        JdbcTemplate jdbcTemplate = jdbcProvider.getIfAvailable();
        if (jdbcTemplate == null) {
            return false;
        }
        try {
            /*
              표 하나가 아니라 **컬럼까지 센다**(6개). 항목을 더하면서 컬럼만 빠진 상태로
              질의를 보내면 목록 전체가 오류가 되어 임장 기록이 통째로 안 보인다 —
              목표가 컬럼에서 겪은 것과 같은 규칙이다. 항목을 늘리면 이 숫자도 고칠 것.
            */
            Integer found = jdbcTemplate.queryForObject(
                    "select count(*) from information_schema.columns"
                            + " where table_schema = 'member' and table_name = 'estate_review'"
                            + "   and column_name in ('score_traffic', 'score_school', 'score_quiet',"
                            + "                       'score_manage', 'visit_date', 'remark')",
                    Integer.class);
            reviewReady = found != null && found == 6;
        } catch (RuntimeException e) {
            log.info("임장 체크리스트 표 확인 실패: {}", e.getClass().getSimpleName());
            reviewReady = false;
        }
        return reviewReady;
    }

    /**
     * 호가·중개사 칸이 <b>다섯 개 다</b> 있는지. 일부만 있는 상태로 질의하면 임장 기록
     * 목록 전체가 오류다(주차 칸에서 겪은 것과 같은 규칙).
     */
    private boolean reviewAskingColumnsReady() {
        if (reviewAskingReady) {
            return true;
        }
        if (!tablesReady()) {
            return false;
        }
        if (System.currentTimeMillis() - reviewAskingProbedAt < PROBE_TTL_MS) {
            return false;
        }
        reviewAskingProbedAt = System.currentTimeMillis();
        JdbcTemplate jdbcTemplate = jdbcProvider.getIfAvailable();
        if (jdbcTemplate == null) {
            return false;
        }
        try {
            Integer found = jdbcTemplate.queryForObject(
                    "select count(*) from information_schema.columns"
                            + " where table_schema = 'member' and table_name = 'estate_review'"
                            + "   and column_name in ('asking_price', 'asking_pyeong',"
                            + "                       'agent_nm', 'agent_tel', 'agent_memo')",
                    Integer.class);
            reviewAskingReady = found != null && found == 5;
        } catch (RuntimeException e) {
            log.info("호가 칸 확인 실패: {}", e.getClass().getSimpleName());
            reviewAskingReady = false;
        }
        return reviewAskingReady;
    }

    /**
     * 매물 표와 기록 표의 매물 수 칸이 <b>둘 다</b> 있는지(한 스크립트가 함께 만든다).
     * 호가 칸이 먼저 있어야 한다 — 스크립트가 그 칸을 옮겨 적고 빈 행 제약도 그 칸을 센다.
     */
    private boolean reviewListingTableReady() {
        if (reviewListingReady) {
            return true;
        }
        if (!reviewAskingColumnsReady()) {
            return false;
        }
        if (System.currentTimeMillis() - reviewListingProbedAt < PROBE_TTL_MS) {
            return false;
        }
        reviewListingProbedAt = System.currentTimeMillis();
        JdbcTemplate jdbcTemplate = jdbcProvider.getIfAvailable();
        if (jdbcTemplate == null) {
            return false;
        }
        try {
            Integer found = jdbcTemplate.queryForObject(
                    "select count(*) from information_schema.columns"
                            + " where (table_schema = 'member' and table_name = 'estate_review_listing'"
                            + "        and column_name = 'listing_id')"
                            + "    or (table_schema = 'member' and table_name = 'estate_review'"
                            + "        and column_name = 'listing_count')",
                    Integer.class);
            reviewListingReady = found != null && found == 2;
        } catch (RuntimeException e) {
            log.info("매물 표 확인 실패: {}", e.getClass().getSimpleName());
            reviewListingReady = false;
        }
        return reviewListingReady;
    }

    /** 임장 사진·동영상 표가 있는지. 점수 표와 같은 규칙으로 확인한다. */
    private boolean reviewFileTableReady() {
        if (reviewFileReady) {
            return true;
        }
        if (!tablesReady()) {
            return false;
        }
        if (System.currentTimeMillis() - reviewFileProbedAt < PROBE_TTL_MS) {
            return false;
        }
        reviewFileProbedAt = System.currentTimeMillis();
        JdbcTemplate jdbcTemplate = jdbcProvider.getIfAvailable();
        if (jdbcTemplate == null) {
            return false;
        }
        try {
            Integer found = jdbcTemplate.queryForObject(
                    "select count(*) from information_schema.tables"
                            + " where table_schema = 'member' and table_name = 'estate_review_file'",
                    Integer.class);
            reviewFileReady = found != null && found == 1;
        } catch (RuntimeException e) {
            log.info("임장 첨부 표 확인 실패: {}", e.getClass().getSimpleName());
            reviewFileReady = false;
        }
        return reviewFileReady;
    }

    /**
     * 주차 점수(`estate_review.score_parking`)와 사진 설명(`estate_review_file.caption`)이
     * 둘 다 있는지. <b>한 스크립트가 둘을 함께 만들므로 함께 센다</b> — 한쪽만 있는 상태는
     * 실행이 중간에 끊긴 경우뿐이고, 그때는 둘 다 끄는 편이 덜 헷갈린다.
     */
    private boolean reviewExtraColumnsReady() {
        if (reviewExtraReady) {
            return true;
        }
        if (!tablesReady()) {
            return false;
        }
        if (System.currentTimeMillis() - reviewExtraProbedAt < PROBE_TTL_MS) {
            return false;
        }
        reviewExtraProbedAt = System.currentTimeMillis();
        JdbcTemplate jdbcTemplate = jdbcProvider.getIfAvailable();
        if (jdbcTemplate == null) {
            return false;
        }
        try {
            Integer found = jdbcTemplate.queryForObject(
                    "select count(*) from information_schema.columns"
                            + " where (table_schema = 'member' and table_name = 'estate_review'"
                            + "        and column_name = 'score_parking')"
                            + "    or (table_schema = 'member' and table_name = 'estate_review_file'"
                            + "        and column_name = 'caption')",
                    Integer.class);
            reviewExtraReady = found != null && found == 2;
        } catch (RuntimeException e) {
            log.info("임장 보강 컬럼 확인 실패: {}", e.getClass().getSimpleName());
            reviewExtraReady = false;
        }
        return reviewExtraReady;
    }

    /** 임장 계획 표가 있는지. 점수 표와 같은 규칙으로 확인한다. */
    private boolean planTableReady() {
        if (planReady) {
            return true;
        }
        if (!tablesReady()) {
            return false;
        }
        if (System.currentTimeMillis() - planProbedAt < PROBE_TTL_MS) {
            return false;
        }
        planProbedAt = System.currentTimeMillis();
        JdbcTemplate jdbcTemplate = jdbcProvider.getIfAvailable();
        if (jdbcTemplate == null) {
            return false;
        }
        try {
            Integer found = jdbcTemplate.queryForObject(
                    "select count(*) from information_schema.tables"
                            + " where table_schema = 'member' and table_name = 'estate_visit_plan'",
                    Integer.class);
            planReady = found != null && found == 1;
        } catch (RuntimeException e) {
            log.info("임장 계획 표 확인 실패: {}", e.getClass().getSimpleName());
            planReady = false;
        }
        return planReady;
    }

    /**
     * 임장 날 카카오 알림 칸이 <b>둘 다</b> 있는지.
     *
     * <p>하나만 있으면 질의가 오류라 둘을 함께 센다. 없으면 계획 기능은 그대로 두고
     * 알림만 끈다.
     */
    public boolean planNotifyColumnsReady() {
        if (planNotifyReady) {
            return true;
        }
        if (!planTableReady()) {
            return false;
        }
        if (System.currentTimeMillis() - planNotifyProbedAt < PROBE_TTL_MS) {
            return false;
        }
        planNotifyProbedAt = System.currentTimeMillis();
        JdbcTemplate jdbcTemplate = jdbcProvider.getIfAvailable();
        if (jdbcTemplate == null) {
            return false;
        }
        try {
            Integer found = jdbcTemplate.queryForObject(
                    "select count(*) from information_schema.columns"
                            + " where table_schema = 'member' and table_name = 'estate_visit_plan'"
                            + "   and column_name in ('notify_kakao', 'kakao_notified_at')",
                    Integer.class);
            planNotifyReady = found != null && found == 2;
        } catch (RuntimeException e) {
            log.info("임장 알림 칸 확인 실패: {}", e.getClass().getSimpleName());
            planNotifyReady = false;
        }
        return planNotifyReady;
    }

    /**
     * 목록 질의에 붙일 알림 칸. 칸이 없으면 {@code false} 로 채워 목록 전체가 깨지지 않게 한다.
     */
    private String planNotifyExpr(String prefix) {
        if (!planNotifyColumnsReady()) {
            return "false as notify_kakao";
        }
        return (prefix == null || prefix.isEmpty() ? "notify_kakao" : prefix + ".notify_kakao");
    }

    private void requirePlan() {
        if (!planTableReady()) {
            throw new EstateController.NotReadyException(
                    "NO_PLAN_TABLE",
                    "임장 계획이 아직 준비되지 않았습니다(표를 만들어야 합니다).");
        }
    }

    private void requireReviewFile() {
        if (!reviewFileTableReady()) {
            throw new EstateController.NotReadyException(
                    "NO_REVIEW_FILE_TABLE",
                    "임장 사진·동영상이 아직 준비되지 않았습니다(표를 만들어야 합니다).");
        }
    }

    private void requireReview() {
        if (!reviewTableReady()) {
            throw new EstateController.NotReadyException(
                    "NO_REVIEW_TABLE",
                    "임장 체크리스트가 아직 준비되지 않았습니다(표를 만들어야 합니다).");
        }
    }

    private void requireTarget() {
        if (!targetColumnsReady()) {
            throw new EstateController.NotReadyException(
                    "NO_TARGET_COLUMN",
                    "목표가 알림이 아직 준비되지 않았습니다(관심 단지 표에 컬럼을 더해야 합니다).");
        }
    }

    // ── 즐겨찾기 ─────────────────────────────────────────────────────────────

    /**
     * 내 즐겨찾기 목록. <b>단지마다 "마지막으로 본 뒤 올라온 새 거래"를 함께 센다.</b>
     *
     * <p>한 단지씩 따로 묻지 않고 {@code left join lateral} 로 <b>한 번에</b> 가져온다 —
     * 즐겨찾기 40개면 왕복이 80번이 된다. 안쪽 질의는 {@code (sgg_cd, apt_seq)} 인덱스
     * (2026-11-17 추가)를 타므로 단지 하나당 1ms 아래다. <b>그 인덱스가 없으면 이 기능은
     * 쓸 수 없을 만큼 느려진다</b>(그때는 단지 하나에 2초였다).
     *
     * <p>계약일을 {@code 연*10000 + 월*100 + 일} 로 만드는 것은 <b>조건이 아니라 집계</b>다 —
     * 이미 단지 하나로 좁힌 뒤라 인덱스와 무관하다(기간 조건을 식으로 쓰지 말라는 규칙은
     * 표 전체를 훑게 되는 경우에 대한 것이다).
     *
     * <p><b>좌표(`lon`·`lat`)를 함께 보낸다</b>(2026-11-25). 없으면 화면이 "지도에서 보기" 를
     * 눌러도 <b>패널만 열리고 지도는 그대로</b>다 — 어느 단지인지 보이지 않는다.
     * {@code estate.apt_complex.apt_seq} 가 기본키라 단지당 색인 한 번이고, 목록은 많아야
     * {@value #FAVORITE_MAX} 건이라 비용이 사실상 없다. 좌표를 아직 못 받은 단지는 null 이고,
     * 화면은 그때 지도를 옮기지 않는다.
     */
    public List<Map<String, Object>> listFavorites(String username) {
        return favoriteRows(username, false);
    }

    /**
     * 목표가를 정해 둔 관심 단지만 — 지도·팝업의 🔔 표시용.
     *
     * <p><b>목록 전체를 세지 않는 것이 핵심이다.</b> 이 질의는 화면을 열 때마다 불리는데,
     * 조건이 {@code target_amount is not null} 이라 목표가를 하나도 안 정했으면 <b>행이 0개</b>라
     * 무거운 {@code lateral} 이 아예 돌지 않는다. 비용은 "관심 단지 수" 가 아니라
     * "목표가를 정한 단지 수" 에 비례한다.
     */
    public List<Map<String, Object>> listTargets(String username) {
        if (!targetColumnsReady()) {
            return List.of();
        }
        return favoriteRows(username, true);
    }

    /**
     * 관심 단지 목록의 본체. {@code onlyTargets} 면 목표가를 정한 것만 추린다.
     *
     * <p><b>목표가 컬럼이 없으면 그 부분을 질의에서 통째로 뺀다</b> — 없는 컬럼을 적으면
     * 목록 전체가 오류가 되어 관심 단지가 하나도 안 보인다. 스크립트를 실행하기 전에도
     * 종전 기능은 그대로 돌아야 한다.
     */
    private List<Map<String, Object>> favoriteRows(String username, boolean onlyTargets) {
        boolean withTarget = targetColumnsReady();
        String sql =
                "select f.apt_seq, f.property_type, f.sgg_cd,"
                        // **이름은 단지 표로 보완한다**(2026-11-26). 담을 때 이름을 안 보낸 경로가
                        // 있으면 목록에 `11650-3500` 같은 키가 그대로 찍힌다(사용자 지적).
                        + "       coalesce(f.umd_nm, c.umd_nm, oc.umd_nm, rc.umd_nm, ge.emd_nm) as umd_nm,"
                        + "       coalesce(f.apt_nm, c.apt_nm, oc.offi_nm, rc.mhouse_nm, case when ge.emd_nm is not null then ge.emd_nm || ' 단독·다가구' end) as apt_nm, f.seen_deal_ymd,"
                        + "       to_char(f.reg_date, 'YYYY-MM-DD HH24:MI:SS') as reg_date,"
                        + "       n.note,"
                        + "       coalesce(c.lon, oc.lon, rc.lon, ST_X(ST_PointOnSurface(ge.geom))) as lon,"
                        + "       coalesce(c.lat, oc.lat, rc.lat, ST_Y(ST_PointOnSurface(ge.geom))) as lat,"
                        + "       coalesce(c.build_year, oc.build_year, rc.build_year) as build_year,"
                        + "       coalesce(tl.ymd, 0)      as trade_last_ymd,"
                        + "       coalesce(t.new_count, 0) as trade_new_count,"
                        + "       tl.amount                as trade_last_amount,"
                        + "       coalesce(rl.ymd, 0)      as rent_last_ymd,"
                        + "       coalesce(r.new_count, 0) as rent_new_count,"
                        + "       rj.amount                as rent_last_amount"
                        + (withTarget ? targetSelect() : "")
                        + "  from member.estate_favorite f"
                        + "  left join member.estate_note n"
                        + "    on n.username = f.username and n.apt_seq = f.apt_seq"
                        + "  left join estate.apt_complex c on c.apt_seq = f.apt_seq"
                        + "  left join estate.offi_complex oc on oc.offi_seq = f.apt_seq"
                        + "  left join estate.rh_complex rc on rc.rh_seq = f.apt_seq"
                        + "  left join public.g_emd ge on f.apt_seq like '_____-S%' and ge.emd_cd = substring(f.apt_seq from 8)"
                        + "  left join lateral (" + latestDeal("apt_trade", "x.deal_amount", "") + ") tl on true"
                        + "  left join lateral ("
                        + "       select count(*) filter ("
                        + "                 where x.deal_year * 10000 + x.deal_month * 100 + x.deal_day"
                        + "                       > f.seen_deal_ymd) as new_count"
                        + (withTarget ? targetAggregate("x.deal_amount",
                                "coalesce(f.target_kind, 'trade') = 'trade'", "") : "")
                        + "         from estate.apt_trade x"
                        + "        where x.sgg_cd = coalesce(f.sgg_cd, left(f.apt_seq, 5))"
                        + "          and x.apt_seq = f.apt_seq"
                        + "          and " + sinceBase(withTarget) + ") t on true"
                        // 전월세의 "최근 금액" 은 **전세 보증금**이다(월세 보증금과 섞으면 읽히지 않는다).
                        // 그래서 최근 계약일(rl)과 최근 전세(rj)를 따로 고른다.
                        + "  left join lateral (" + latestDeal("apt_rent", "x.deposit", "") + ") rl on true"
                        + "  left join lateral ("
                        + latestDeal("apt_rent", "x.deposit", " and x.monthly_rent = 0") + ") rj on true"
                        + "  left join lateral ("
                        + "       select count(*) filter ("
                        + "                 where x.deal_year * 10000 + x.deal_month * 100 + x.deal_day"
                        + "                       > f.seen_deal_ymd) as new_count"
                        + (withTarget ? targetAggregate("x.deposit",
                                "f.target_kind = 'jeonse'", " and x.monthly_rent = 0") : "")
                        + "         from estate.apt_rent x"
                        + "        where x.sgg_cd = coalesce(f.sgg_cd, left(f.apt_seq, 5))"
                        + "          and x.apt_seq = f.apt_seq"
                        + "          and " + sinceBase(withTarget) + ") r on true"
                        + " where f.username = ?"
                        + (onlyTargets ? "   and f.target_amount is not null" : "")
                        + " order by f.reg_date desc"
                        + " limit " + FAVORITE_MAX;
        return jdbc().queryForList(sql, username);
    }

    /** 그 단지의 가장 최근 계약일(자리표 {@code ?} 두 개: 시군구 · 단지). 최근 한 건만 읽는다. */
    private static String latestYmd(String table) {
        return "(select deal_year * 10000 + deal_month * 100 + deal_day from estate." + table
                + " where sgg_cd = ? and apt_seq = ?"
                + " order by deal_year desc, deal_month desc, deal_day desc limit 1)";
    }

    /**
     * 그 단지의 <b>가장 최근 거래 한 건</b>(계약일 · 금액)을 고르는 {@code lateral} 본문(2026-12-17).
     *
     * <p>종전에는 단지의 거래 <b>전부</b>를 {@code max(array[...])} 로 훑었다. 관심 단지 12곳이면
     * 매매 1.5만 건 · 전월세 6만 건을 흩어진 자리에서 읽어 <b>목록 하나에 6~15초</b>였고, 게이트웨이가
     * 기다리다 502 를 냈다(사용자 지적: "내 임장 노트가 너무 느려"). 인덱스
     * {@code (sgg_cd, apt_seq, deal_year desc, deal_month desc)} 순서대로 <b>맨 앞 한 달치</b>만
     * 읽으면 되므로 단지 하나에 1ms 안쪽이다. 같은 날 거래가 여럿이면 큰 금액을 고른다(종전
     * {@code max(array)} 와 같은 결과).
     */
    private static String latestDeal(String table, String amountExpr, String extraCond) {
        return "select x.deal_year * 10000 + x.deal_month * 100 + x.deal_day as ymd, " + amountExpr + " as amount"
                + "  from estate." + table + " x"
                + " where x.sgg_cd = coalesce(f.sgg_cd, left(f.apt_seq, 5))"
                + "   and x.apt_seq = f.apt_seq" + extraCond
                + " order by x.deal_year desc, x.deal_month desc, x.deal_day desc, " + amountExpr + " desc nulls last"
                + " limit 1";
    }

    /**
     * "기준일 뒤의 거래" 만 읽게 좁히는 조건(2026-12-17). 새 거래는 담은(열어 본) 날 뒤의 것이고
     * 목표가 도달은 목표를 정한 날 뒤의 것이라, <b>둘 중 이른 날이 있는 달부터</b>만 읽으면 된다.
     *
     * <p>{@code (deal_year, deal_month) >= (연, 월)} 은 <b>행 비교라 인덱스 범위 조건이 된다</b>
     * (실행 계획에서 Index Cond 로 확인). 날짜를 {@code 연*10000+...} 식으로 만들어 비교하면
     * 인덱스를 못 탄다 — 이 서비스의 "기간을 식으로 비교하지 말 것" 규칙과 같은 이야기다.
     * 기준일이 둘 다 없으면 비교가 null 이 되어 한 건도 읽지 않는데, 그때는 세는 값도 원래 0 이다.
     * 목표가를 끈 단지는 {@code target_base_ymd} 가 0 으로 남아 있으므로 <b>목표가가 있을 때만</b> 넣는다
     * (0 을 넣으면 처음부터 다 읽는다).
     */
    private static String sinceBase(boolean withTarget) {
        String base = withTarget
                ? "least(f.seen_deal_ymd, case when f.target_amount is not null then f.target_base_ymd end)"
                : "f.seen_deal_ymd";
        return "(x.deal_year, x.deal_month) >= (" + base + " / 10000, " + base + " / 100 % 100)";
    }

    /**
     * 목표가 관련 바깥 컬럼. 어느 쪽 {@code lateral} 에서 가져올지는 <b>종류가 정한다</b> —
     * 전세 목표면 전월세 쪽, 그 밖에는 매매 쪽이다(종류를 안 적었으면 매매로 본다).
     */
    private String targetSelect() {
        return ",      f.target_amount, f.target_kind, f.target_dir, f.target_pyeong,"
                + "       to_char(f.target_at, 'YYYY-MM-DD HH24:MI:SS') as target_at,"
                + "       case when f.target_kind = 'jeonse' then coalesce(r.hit_count, 0)"
                + "            else coalesce(t.hit_count, 0) end as target_hit_count,"
                + "       case when f.target_kind = 'jeonse' then r.hit_ymd"
                + "            else t.hit_ymd end as target_hit_ymd,"
                + "       case when f.target_kind = 'jeonse' then r.hit_amount"
                + "            else t.hit_amount end as target_hit_amount";
    }

    /**
     * 목표가에 닿은 거래를 세는 집계 — 매매·전월세 {@code lateral} 에 같은 모양으로 들어간다.
     *
     * <p>세 가지를 <b>같은 배열 하나</b>에서 꺼낸다(날짜를 앞에 둔 {@code max(array[...])}).
     * 금액과 날짜가 따로 놀면 "8.5억(11-20)" 처럼 <b>서로 다른 거래의 숫자가 한 줄에</b>
     * 적힐 수 있다 — 가장 최근에 닿은 거래 하나를 가리키게 한다.
     *
     * <p>조건에 {@code target_base_ymd}(목표가를 정한 시점의 최근 계약일)가 들어가는 것이
     * 중요하다. 없으면 <b>정하자마자 과거 거래가 전부 "도달"</b> 로 떠서 알림이 무의미해진다.
     *
     * @param amountExpr 비교할 금액 컬럼 — 매매는 {@code deal_amount}, 전세는 {@code deposit}
     * @param kindCond   이 {@code lateral} 이 맡을 종류인지
     * @param extraCond  종류별 추가 조건(전세는 월세 0 인 것만)
     */
    private String targetAggregate(String amountExpr, String kindCond, String extraCond) {
        String ymd = "(x.deal_year * 10000 + x.deal_month * 100 + x.deal_day)";
        String cond = "(" + kindCond
                + "   and f.target_amount is not null"
                + "   and " + ymd + " > f.target_base_ymd" + extraCond
                + "   and (f.target_pyeong is null"
                + "        or round(x.exclu_use_ar / 3.3058 / 0.75) = f.target_pyeong)"
                + "   and ((f.target_dir = 'above'  and " + amountExpr + " >= f.target_amount)"
                + "     or (f.target_dir is distinct from 'above'"
                + "         and " + amountExpr + " <= f.target_amount)))";
        String best = "max(array[" + ymd + "::bigint, " + amountExpr + "]) filter (where " + cond + ")";
        return ",              count(*) filter (where " + cond + ") as hit_count,"
                + "              (" + best + ")[1] as hit_ymd,"
                + "              (" + best + ")[2] as hit_amount";
    }

    /**
     * 즐겨찾기에 담는다. 이미 있으면 아무 일도 하지 않는다(단추를 두 번 눌러도 안전하다).
     *
     * <p><b>담는 순간의 "가장 최근 계약일" 을 기준점으로 함께 적는다.</b> 0 으로 두면 담자마자
     * 과거 거래 전부가 "새 거래 N건" 으로 뜬다.
     */
    /**
     * <b>메모 · 임장 기록 · 목표가를 남기면 그 단지를 관심에 함께 담는다</b>(2026-12-01 사용자
     * 결정). 종전에는 관심에 담지 않고도 메모를 남길 수 있어 "메모만 남긴 단지" 라는 따로
     * 관리해야 하는 상태가 생겼다 — 마이페이지에 그 탭이 따로 있고, 지도 표시도 관심과
     * 메모를 따로 들고 다녔다.
     *
     * <p><b>막지 않고 담는 쪽을 골랐다.</b> "먼저 별부터 누르세요" 로 막으면 걸음만 하나 늘고
     * 얻는 것이 없다. 무언가를 적는다는 것은 이미 그 단지에 관심이 있다는 뜻이다.
     *
     * <p><b>서비스에 둔다</b> — 화면(단지 상세·마이페이지·지도)이 저마다 담기를 먼저 부르게
     * 하면 한 곳만 빠뜨려도 규칙이 깨진다.
     *
     * <p>이름·지역은 <b>단지 표에서 채운다</b>. 부르는 쪽이 늘 아는 값이 아니고(메모 저장은
     * 단지 키만 받는다), 목록 질의가 이미 같은 방식으로 이름을 빌려 온다.
     *
     * <p><b>상한에 걸리면 조용히 넘어간다.</b> 관심이 200개 찼다고 메모 저장이 실패하면
     * 곤란하다 — 하려던 일(적기)이 먼저다.
     *
     * @return 이번에 새로 담았으면 true
     */
    private boolean ensureFavorite(String username, String propertyType, String aptSeq) {
        Integer exists = jdbc().queryForObject(
                "select count(*) from member.estate_favorite where username = ? and apt_seq = ?",
                Integer.class, username, aptSeq);
        if (exists != null && exists > 0) {
            return false;
        }
        if (countFavorites(username) >= FAVORITE_MAX) {
            return false;
        }
        String sggCd = sggCdOf(aptSeq);
        List<Map<String, Object>> rows;
        if ("offi".equals(propertyType) || (aptSeq != null && aptSeq.contains("-O"))) {
            rows = jdbc().queryForList(
                    "select offi_nm as apt_nm, umd_nm from estate.offi_complex where offi_seq = ?", aptSeq);
        } else if (aptSeq != null && aptSeq.contains("-S")) {
            rows = jdbc().queryForList(
                    "select emd_nm || ' 단독·다가구' as apt_nm, emd_nm as umd_nm from public.g_emd where emd_cd = substring(? from 8)", aptSeq);
        } else if ("rh".equals(propertyType) || "villa".equals(propertyType) || (aptSeq != null && aptSeq.contains("-R"))) {
            rows = jdbc().queryForList(
                    "select mhouse_nm as apt_nm, umd_nm from estate.rh_complex where rh_seq = ?", aptSeq);
        } else {
            rows = jdbc().queryForList(
                    "select apt_nm, umd_nm from estate.apt_complex where apt_seq = ?", aptSeq);
        }
        String aptNm = rows.isEmpty() ? null : (String) rows.get(0).get("apt_nm");
        String umdNm = rows.isEmpty() ? null : (String) rows.get(0).get("umd_nm");
        addFavorite(username, propertyType == null ? "apt" : propertyType, aptSeq, umdNm, aptNm);
        return true;
    }

    public Map<String, Object> addFavorite(
            String username, String propertyType, String aptSeq, String umdNm, String aptNm) {
        String sggCd = sggCdOf(aptSeq);
        int count = countFavorites(username);
        if (count >= FAVORITE_MAX) {
            throw new EstateController.BadRequestException(
                    "FAVORITE_LIMIT", "즐겨찾기는 " + FAVORITE_MAX + "개까지 담을 수 있습니다.");
        }
        String sql =
                "insert into member.estate_favorite"
                        + " (username, apt_seq, property_type, sgg_cd, umd_nm, apt_nm, seen_deal_ymd, seen_at)"
                        + " values (?, ?, ?, ?, ?, ?, greatest("
                        + "   coalesce(" + latestYmd("apt_trade") + ", 0),"
                        + "   coalesce(" + latestYmd("apt_rent") + ", 0)), now())"
                        + " on conflict (username, apt_seq) do nothing";
        jdbc().update(sql, username, aptSeq, propertyType, sggCd, umdNm, aptNm,
                sggCd, aptSeq, sggCd, aptSeq);
        return Map.of("apt_seq", aptSeq, "favorite", true);
    }

    /**
     * 관심에서 뺀다. <b>메모와 목표가도 함께 지운다</b>(2026-11-26 사용자 결정).
     *
     * <p>목표가는 관심 단지 행에 붙어 있어 전부터 함께 사라졌는데, 메모는 다른 표라 남아
     * "메모만 남긴 단지" 로 옮겨 갔다. <b>한 동작에 어떤 것은 지워지고 어떤 것은 남는 것이
     * 더 헷갈린다</b>는 판단이다 — 뺄 때 그 단지에 달아 둔 것을 다 거둔다.
     *
     * <p><b>화면이 미리 알려야 한다.</b> 지워진 것을 돌려줄 수 없으므로, 메모나 목표가가 있을 때는
     * 별을 끄기 전에 "함께 지워집니다" 를 묻는다(프론트 `FavoriteBar` · `MyPage` · `MyEstate`).
     * 응답의 {@code note_removed}·{@code target_removed} 는 실제로 무엇이 지워졌는지다.
     */
    public Map<String, Object> removeFavorite(String username, String aptSeq) {
        boolean hadTarget = false;
        if (targetColumnsReady()) {
            Integer found = jdbc().queryForObject(
                    "select count(*) from member.estate_favorite"
                            + " where username = ? and apt_seq = ? and target_amount is not null",
                    Integer.class, username, aptSeq);
            hadTarget = found != null && found > 0;
        }
        jdbc().update(
                "delete from member.estate_favorite where username = ? and apt_seq = ?",
                username, aptSeq);
        int notes = jdbc().update(
                "delete from member.estate_note where username = ? and apt_seq = ?",
                username, aptSeq);
        return Map.of(
                "apt_seq", aptSeq,
                "favorite", false,
                "note_removed", notes > 0,
                "target_removed", hadTarget);
    }

    /**
     * "새 거래" 표시를 지운다 — 기준점을 지금의 최근 계약일로 올린다.
     * 화면이 그 단지 상세를 열 때 부른다.
     */
    public Map<String, Object> markSeen(String username, String aptSeq) {
        String sggCd = sggCdOf(aptSeq);
        String sql =
                "update member.estate_favorite"
                        + "    set seen_deal_ymd = greatest("
                        + "          coalesce(" + latestYmd("apt_trade") + ", 0),"
                        + "          coalesce(" + latestYmd("apt_rent") + ", 0)),"
                        + "        seen_at = now()"
                        + "  where username = ? and apt_seq = ?";
        int changed = jdbc().update(sql, sggCd, aptSeq, sggCd, aptSeq, username, aptSeq);
        return Map.of("apt_seq", aptSeq, "updated", changed > 0);
    }

    private int countFavorites(String username) {
        Integer count = jdbc().queryForObject(
                "select count(*) from member.estate_favorite where username = ?",
                Integer.class, username);
        return count == null ? 0 : count;
    }

    // ── 목표가 알림 ──────────────────────────────────────────────────────────

    /**
     * 관심 단지에 <b>"얼마가 되면 알려 줘"</b> 를 적는다(2026-11-25).
     *
     * <p>금액을 비우면 <b>지운다</b> — 메모와 같은 규칙이다(사람들은 그만 보려고 값을 비우지,
     * "삭제" 를 따로 찾지 않는다).
     *
     * <p><b>정한 시점의 최근 계약일을 함께 적는다</b>({@code target_base_ymd}). 0 으로 두면
     * 과거에 그 값에 닿은 적이 있는 단지는 정하자마자 "도달" 로 떠서 알림이 뜻을 잃는다.
     * 담을 때 {@code seen_deal_ymd} 를 적는 것과 같은 이유다.
     *
     * <p><b>관심 단지가 아니면 먼저 담는다</b>(2026-12-01). 목표가는 관심 단지 행에 붙는
     * 속성이라 담을 곳이 필요한데, 종전처럼 거절하면 걸음만 하나 늘었다. 지울 때는 담지
     * 않는다 — 끄려는 동작이 담기로 이어지면 이상하다(그때는 종전대로 거절한다).
     *
     * @param amount 목표 금액(만원). null·0 이하면 지운다
     * @param kind   {@code trade}(매매가) | {@code jeonse}(전세 보증금). 비우면 매매
     * @param dir    {@code below}(이하로 내려오면) | {@code above}(이상이면). 비우면 below
     * @param pyeong 분양 평형. null 이면 단지의 모든 평형을 본다
     */
    public Map<String, Object> setTarget(
            String username, String aptSeq, Integer amount, String kind, String dir, Integer pyeong) {
        requireTarget();
        String sggCd = sggCdOf(aptSeq);

        if (amount == null || amount <= 0) {
            int cleared = jdbc().update(
                    "update member.estate_favorite"
                            + "    set target_amount = null, target_kind = null, target_dir = null,"
                            + "        target_pyeong = null, target_base_ymd = 0, target_at = null"
                            + "  where username = ? and apt_seq = ?",
                    username, aptSeq);
            requireFavoriteChanged(cleared);
            // 지운 뒤에는 **null** 로 답한다(빈 문자열로 주면 화면이 "0원" 으로 읽는다).
            Map<String, Object> empty = new LinkedHashMap<>();
            empty.put("apt_seq", aptSeq);
            empty.put("target_amount", null);
            empty.put("cleared", true);
            return empty;
        }

        if (amount > TARGET_MAX_AMOUNT) {
            throw new EstateController.BadRequestException(
                    "TARGET_TOO_LARGE",
                    "목표 금액이 너무 큽니다(만원 단위로 적어 주세요).");
        }
        String kindValue = "jeonse".equals(kind) ? "jeonse" : "trade";
        String dirValue = "above".equals(dir) ? "above" : "below";
        if (pyeong != null && pyeong <= 0) {
            throw new EstateController.BadRequestException("INVALID_PYEONG", "평형이 올바르지 않습니다.");
        }
        /*
          **담지 않은 단지면 먼저 담는다**(2026-12-01 사용자 결정). 종전에는 "먼저 관심 단지로
          담으세요" 로 거절했는데, 금액을 적는다는 것은 이미 그 단지를 지켜보겠다는 뜻이다.
          지우는 쪽(금액 없음)은 담지 않는다 — 끄려는 동작이 담기로 이어지면 이상하다.
        */
        ensureFavorite(username, "apt", aptSeq);

        /*
          기준점은 **매매·전월세 중 더 최근인 계약일**이다. 전세 목표라고 전월세만 보면,
          그 단지에 전세 거래가 뜸한 동안 올라온 과거 기록이 "방금 도달" 로 뜰 수 있다.
          담을 때 쓰는 식(addFavorite)과 같은 것을 쓴다.
        */
        int changed = jdbc().update(
                "update member.estate_favorite"
                        + "    set target_amount = ?, target_kind = ?, target_dir = ?, target_pyeong = ?,"
                        + "        target_at = now(),"
                        + "        target_base_ymd = greatest("
                        + "          coalesce(" + latestYmd("apt_trade") + ", 0),"
                        + "          coalesce(" + latestYmd("apt_rent") + ", 0))"
                        + "  where username = ? and apt_seq = ?",
                amount, kindValue, dirValue, pyeong, sggCd, aptSeq, sggCd, aptSeq, username, aptSeq);
        requireFavoriteChanged(changed);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("apt_seq", aptSeq);
        result.put("target_amount", amount);
        result.put("target_kind", kindValue);
        result.put("target_dir", dirValue);
        result.put("target_pyeong", pyeong);
        return result;
    }

    /**
     * <b>아직 알리지 않은 목표가 도달</b>을 모아 온다 — 카카오톡 발송 감시가 쓴다.
     *
     * <p>세 가지로 좁혀 두어 평소에는 거의 공짜다. ① 카카오를 <b>연결한 사람</b>만
     * ② 목표가를 <b>정해 둔 단지</b>만 ③ 마지막으로 알린 거래보다 <b>뒤의 도달</b>만.
     * 아무도 연결하지 않았으면 첫 조인에서 행이 0개라 무거운 집계가 돌지 않는다.
     *
     * <p>화면 배지와 달리 <b>카카오톡은 한 번 가면 되돌릴 수 없다</b> — 그래서 "알린 기록"
     * (`target_notified_ymd`)을 조건에 넣는다. 이것이 없으면 감시가 돌 때마다 같은 알림이
     * 또 간다.
     */
    public List<Map<String, Object>> listPendingTargetAlerts(int limit) {
        if (!targetColumnsReady() || !noticeColumnReady()) {
            return List.of();
        }
        String sql =
                "select * from ("
                        + "select f.username, f.apt_seq, f.apt_nm, f.umd_nm,"
                        + "       f.target_amount, f.target_kind, f.target_dir, f.target_pyeong,"
                        + "       coalesce(f.target_notified_ymd, 0) as notified_ymd,"
                        + "       case when f.target_kind = 'jeonse' then coalesce(r.hit_count, 0)"
                        + "            else coalesce(t.hit_count, 0) end as hit_count,"
                        + "       case when f.target_kind = 'jeonse' then r.hit_ymd"
                        + "            else t.hit_ymd end as hit_ymd,"
                        + "       case when f.target_kind = 'jeonse' then r.hit_amount"
                        + "            else t.hit_amount end as hit_amount"
                        + "  from member.estate_favorite f"
                        + "  join member.estate_kakao k"
                        + "    on k.username = f.username and k.enabled"
                        + "  left join lateral ("
                        + "       select 1 as one"
                        + targetAggregate("x.deal_amount", "coalesce(f.target_kind, 'trade') = 'trade'", "")
                        + "         from estate.apt_trade x"
                        + "        where x.sgg_cd = coalesce(f.sgg_cd, left(f.apt_seq, 5))"
                        + "          and x.apt_seq = f.apt_seq) t on true"
                        + "  left join lateral ("
                        + "       select 1 as one"
                        + targetAggregate("x.deposit", "f.target_kind = 'jeonse'", " and x.monthly_rent = 0")
                        + "         from estate.apt_rent x"
                        + "        where x.sgg_cd = coalesce(f.sgg_cd, left(f.apt_seq, 5))"
                        + "          and x.apt_seq = f.apt_seq) r on true"
                        + " where f.target_amount is not null) q"
                        + " where q.hit_count > 0 and q.hit_ymd > q.notified_ymd"
                        + " limit " + Math.max(1, limit);
        return jdbc().queryForList(sql);
    }

    /**
     * "이 도달은 내가 알린다" 고 <b>먼저 적어 두고</b> 보낸다.
     *
     * <p>적히지 않으면(이미 다른 쪽이 가져갔으면) 0 을 돌려주고 보내지 않는다. 서버가 여러 대로
     * 늘어나도 <b>같은 알림이 두 번 가지 않게</b> 하는 장치다 — 보낸 뒤에 적으면 그사이에 다른
     * 서버가 같은 건을 집어 간다.
     *
     * <p>보내기가 실패하면 {@link #releaseTargetNotice} 로 되돌린다.
     */
    public boolean claimTargetNotice(String username, String aptSeq, long hitYmd) {
        int changed = jdbc().update(
                "update member.estate_favorite"
                        + "    set target_notified_ymd = ?"
                        + "  where username = ? and apt_seq = ?"
                        + "    and coalesce(target_notified_ymd, 0) < ?",
                hitYmd, username, aptSeq, hitYmd);
        return changed > 0;
    }

    /** 보내기가 실패했을 때 표식을 되돌린다 — 다음 감시 때 다시 시도한다. */
    public void releaseTargetNotice(String username, String aptSeq, long previousYmd) {
        jdbc().update(
                "update member.estate_favorite set target_notified_ymd = ?"
                        + " where username = ? and apt_seq = ?",
                previousYmd, username, aptSeq);
    }

    /**
     * <b>아직 알리지 않은 "새 거래"</b>를 모아 온다 — 새 거래 카카오톡 알림이 쓴다(2026-12-08).
     *
     * <p>목표가 알림과 다른 점은 하나다. 목표가는 <b>조건을 만족하는 거래</b>를 찾지만, 이것은
     * <b>마지막으로 알린 뒤에 올라온 거래</b>를 찾는다. 그래서 세 가지로 좁힌다.
     * ① 카카오를 연결하고 <b>새 거래 알림까지 켠 사람</b>만(`notify_new_deal`)
     * ② 그 사람의 관심 단지만 ③ 기준일보다 뒤의 거래만.
     *
     * <p><b>기준일은 `greatest(deal_notified_ymd, seen_deal_ymd)` 다.</b> 담은(또는 마지막으로
     * 열어 본) 시점보다 뒤여야 하고, 이미 알린 것보다도 뒤여야 한다. 둘 중 하나만 보면
     * 켜자마자 과거 거래가 쏟아지거나(seen 만 볼 때) 같은 거래를 또 보낸다(notified 만 볼 때).
     *
     * <p>매매·전월세를 <b>둘 다</b> 본다(화면 배지와 같은 기준). 둘 중 <b>더 최근</b> 거래
     * 하나만 알린다 — 한 단지에서 같은 날 열 건이 올라와도 쪽지는 한 줄이다.
     *
     * <p>금액·평형·계약일은 <b>배열 하나의 max</b> 로 함께 꺼낸다. 따로 집계하면 금액은 A 거래,
     * 날짜는 B 거래가 되어 <b>한 줄에 서로 다른 거래의 숫자</b>가 적힌다(목표가와 같은 함정).
     */
    public List<Map<String, Object>> listPendingDealAlerts(int limit) {
        if (!newDealColumnsReady()) {
            return List.of();
        }
        String sql =
                "select * from ("
                        + "select f.username, f.apt_seq,"
                        + "       coalesce(f.apt_nm, c.apt_nm, oc.offi_nm, rc.mhouse_nm) as apt_nm,"
                        + "       coalesce(f.umd_nm, c.umd_nm, oc.umd_nm, rc.umd_nm) as umd_nm,"
                        + "       greatest(coalesce(f.deal_notified_ymd, 0),"
                        + "                coalesce(f.seen_deal_ymd, 0)) as base_ymd,"
                        + "       coalesce((t.latest)[1], 0) as trade_ymd,"
                        + "       (t.latest)[2] as trade_amount,"
                        + "       (t.latest)[3] as trade_pyeong,"
                        + "       coalesce((r.latest)[1], 0) as rent_ymd,"
                        + "       (r.latest)[2] as rent_amount,"
                        + "       (r.latest)[3] as rent_pyeong,"
                        + "       (r.latest)[4] as rent_monthly"
                        + "  from member.estate_favorite f"
                        + "  join member.estate_kakao k"
                        + "    on k.username = f.username and k.enabled and k.notify_new_deal"
                        + "  left join estate.apt_complex c on c.apt_seq = f.apt_seq"
                        + "  left join estate.offi_complex oc on oc.offi_seq = f.apt_seq"
                        + "  left join estate.rh_complex rc on rc.rh_seq = f.apt_seq"
                        + "  left join public.g_emd ge on f.apt_seq like '_____-S%' and ge.emd_cd = substring(f.apt_seq from 8)"
                        + "  left join lateral ("
                        + "       select array[(x.deal_year * 10000 + x.deal_month * 100"
                        + "                         + x.deal_day)::numeric, x.deal_amount::numeric,"
                        + "                        round(x.exclu_use_ar / 3.3058 / 0.75)] as latest"
                        + "         from estate.apt_trade x"
                        + "        where x.sgg_cd = coalesce(f.sgg_cd, left(f.apt_seq, 5))"
                        + "          and x.apt_seq = f.apt_seq"
                        // 최근 한 건만 읽는다(2026-12-17) — 종전 max(array) 는 단지 거래 전부를 훑었다
                        + "        order by x.deal_year desc, x.deal_month desc, x.deal_day desc,"
                        + "                 x.deal_amount desc nulls last, x.exclu_use_ar desc nulls last"
                        + "        limit 1) t on true"
                        + "  left join lateral ("
                        + "       select array[(x.deal_year * 10000 + x.deal_month * 100"
                        + "                         + x.deal_day)::numeric, x.deposit::numeric,"
                        + "                        round(x.exclu_use_ar / 3.3058 / 0.75),"
                        + "                        x.monthly_rent::numeric] as latest"
                        + "         from estate.apt_rent x"
                        + "        where x.sgg_cd = coalesce(f.sgg_cd, left(f.apt_seq, 5))"
                        + "          and x.apt_seq = f.apt_seq"
                        + "        order by x.deal_year desc, x.deal_month desc, x.deal_day desc,"
                        + "                 x.deposit desc nulls last, x.exclu_use_ar desc nulls last,"
                        + "                 x.monthly_rent desc nulls last"
                        + "        limit 1) r on true) q"
                        + " where greatest(q.trade_ymd, q.rent_ymd) > q.base_ymd"
                        // 사람끼리 묶어 한 통으로 보내므로 같은 사람의 줄이 붙어 나와야 한다.
                        + " order by q.username, greatest(q.trade_ymd, q.rent_ymd) desc"
                        + " limit " + Math.max(1, limit);
        return jdbc().queryForList(sql);
    }

    /**
     * "이 새 거래는 내가 알린다" 고 <b>먼저 적어 두고</b> 보낸다(목표가와 같은 규칙).
     *
     * <p>적히지 않으면 이미 다른 쪽이 가져간 것이라 보내지 않는다.
     */
    public boolean claimDealNotice(String username, String aptSeq, long dealYmd) {
        int changed = jdbc().update(
                "update member.estate_favorite"
                        + "    set deal_notified_ymd = ?"
                        + "  where username = ? and apt_seq = ?"
                        + "    and coalesce(deal_notified_ymd, 0) < ?",
                dealYmd, username, aptSeq, dealYmd);
        return changed > 0;
    }

    /** 보내기가 실패했을 때 표식을 되돌린다 — 다음 감시 때 다시 시도한다. */
    public void releaseDealNotice(String username, String aptSeq, long previousYmd) {
        jdbc().update(
                "update member.estate_favorite set deal_notified_ymd = ?"
                        + " where username = ? and apt_seq = ?",
                previousYmd <= 0 ? null : previousYmd, username, aptSeq);
    }

    /**
     * 새 거래 알림 컬럼 2개가 <b>둘 다</b> 있는지(`estate_member_new_deal.sql` 을 실행했는지).
     *
     * <p>하나만 있는 상태로 질의하면 <b>오류</b>다 — 그래서 둘을 함께 센다(임장 점수 칸에서
     * 세운 규칙과 같다).
     */
    public boolean newDealColumnsReady() {
        if (newDealReady) {
            return true;
        }
        if (!tablesReady()) {
            return false;
        }
        if (System.currentTimeMillis() - newDealProbedAt < PROBE_TTL_MS) {
            return false;
        }
        newDealProbedAt = System.currentTimeMillis();
        JdbcTemplate jdbcTemplate = jdbcProvider.getIfAvailable();
        if (jdbcTemplate == null) {
            return false;
        }
        try {
            Integer found = jdbcTemplate.queryForObject(
                    "select count(*) from information_schema.columns"
                            + " where (table_schema = 'member' and table_name = 'estate_favorite'"
                            + "        and column_name = 'deal_notified_ymd')"
                            + "    or (table_schema = 'member' and table_name = 'estate_kakao'"
                            + "        and column_name = 'notify_new_deal')",
                    Integer.class);
            newDealReady = found != null && found == 2;
        } catch (RuntimeException e) {
            log.info("새 거래 알림 컬럼 확인 실패: {}", e.getClass().getSimpleName());
            newDealReady = false;
        }
        return newDealReady;
    }

    /** `target_notified_ymd` 컬럼이 있는지(카카오 스크립트를 실행했는지). */
    public boolean noticeColumnReady() {
        if (noticeReady) {
            return true;
        }
        if (!tablesReady()) {
            return false;
        }
        if (System.currentTimeMillis() - noticeProbedAt < PROBE_TTL_MS) {
            return false;
        }
        noticeProbedAt = System.currentTimeMillis();
        JdbcTemplate jdbcTemplate = jdbcProvider.getIfAvailable();
        if (jdbcTemplate == null) {
            return false;
        }
        try {
            Integer found = jdbcTemplate.queryForObject(
                    "select count(*) from information_schema.columns"
                            + " where table_schema = 'member' and table_name = 'estate_favorite'"
                            + "   and column_name = 'target_notified_ymd'",
                    Integer.class);
            noticeReady = found != null && found == 1;
        } catch (RuntimeException e) {
            log.info("알림 기록 컬럼 확인 실패: {}", e.getClass().getSimpleName());
            noticeReady = false;
        }
        return noticeReady;
    }

    private void requireFavoriteChanged(int changed) {
        if (changed == 0) {
            throw new EstateController.BadRequestException(
                    "NOT_FAVORITE", "관심 단지가 아니라 끌 목표가가 없습니다.");
        }
    }

    // ── 최근 본 단지 ─────────────────────────────────────────────────────────

    /**
     * 최근 본 단지로 올린다. 같은 단지를 다시 보면 <b>행을 늘리지 않고 시각만 갱신</b>한다.
     *
     * <p>오래된 것은 그때그때 정리한다 — 목록 질의에 {@code limit} 만 걸면 표가 끝없이 자란다.
     */
    public void touchRecent(String username, String propertyType, String aptSeq, String umdNm, String aptNm) {
        jdbc().update(
                "insert into member.estate_recent"
                        + " (username, apt_seq, property_type, sgg_cd, umd_nm, apt_nm, viewed_at)"
                        + " values (?, ?, ?, ?, ?, ?, now())"
                        + " on conflict (username, apt_seq)"
                        + " do update set viewed_at = now(),"
                        + "               umd_nm = excluded.umd_nm,"
                        + "               apt_nm = excluded.apt_nm",
                username, aptSeq, propertyType, sggCdOf(aptSeq), umdNm, aptNm);

        jdbc().update(
                "delete from member.estate_recent"
                        + " where username = ?"
                        + "   and apt_seq not in ("
                        + "       select apt_seq from member.estate_recent"
                        + "        where username = ? order by viewed_at desc limit " + RECENT_KEEP + ")",
                username, username);
    }

    public List<Map<String, Object>> listRecent(String username) {
        return jdbc().queryForList(
                // 좌표는 "지도에서 보기" 용이다(2026-11-25) — listFavorites 의 설명 참고
                "select v.apt_seq, v.property_type, v.sgg_cd,"
                        // 이름이 비어 있으면 단지 표로 채운다 — listFavorites 와 같은 이유
                        + "       coalesce(v.umd_nm, c.umd_nm, oc.umd_nm, rc.umd_nm, ge.emd_nm) as umd_nm,"
                        + "       coalesce(v.apt_nm, c.apt_nm, oc.offi_nm, rc.mhouse_nm, case when ge.emd_nm is not null then ge.emd_nm || ' 단독·다가구' end) as apt_nm,"
                        + "       coalesce(c.lon, oc.lon, rc.lon, ST_X(ST_PointOnSurface(ge.geom))) as lon,"
                        + "       coalesce(c.lat, oc.lat, rc.lat, ST_Y(ST_PointOnSurface(ge.geom))) as lat,"
                        + "       to_char(v.viewed_at, 'YYYY-MM-DD HH24:MI:SS') as viewed_at"
                        + "  from member.estate_recent v"
                        + "  left join estate.apt_complex c on c.apt_seq = v.apt_seq"
                        + "  left join estate.offi_complex oc on oc.offi_seq = v.apt_seq"
                        + "  left join estate.rh_complex rc on rc.rh_seq = v.apt_seq"
                        + "  left join public.g_emd ge on v.apt_seq like '_____-S%' and ge.emd_cd = substring(v.apt_seq from 8)"
                        + " where v.username = ?"
                        + " order by v.viewed_at desc"
                        + " limit " + RECENT_KEEP,
                username);
    }

    public Map<String, Object> clearRecent(String username) {
        int removed = jdbc().update("delete from member.estate_recent where username = ?", username);
        return Map.of("removed", removed);
    }

    // ── 메모 ─────────────────────────────────────────────────────────────────

    /**
     * 메모를 쓰거나 고친다. <b>빈 내용은 저장하지 않고 지운다</b> — 사람들은 지우려고 내용을
     * 비우고 저장하지, "삭제" 를 따로 찾지 않는다.
     */
    public Map<String, Object> saveNote(String username, String propertyType, String aptSeq, String note) {
        String trimmed = note == null ? "" : note.trim();
        if (!StringUtils.hasText(trimmed)) {
            jdbc().update("delete from member.estate_note where username = ? and apt_seq = ?",
                    username, aptSeq);
            return Map.of("apt_seq", aptSeq, "note", "");
        }
        if (trimmed.length() > NOTE_MAX_LENGTH) {
            throw new EstateController.BadRequestException(
                    "NOTE_TOO_LONG", "메모는 " + NOTE_MAX_LENGTH + "자까지 쓸 수 있습니다.");
        }
        jdbc().update(
                "insert into member.estate_note (username, apt_seq, property_type, note)"
                        + " values (?, ?, ?, ?)"
                        + " on conflict (username, apt_seq)"
                        + " do update set note = excluded.note, update_at = now()",
                username, aptSeq, propertyType, trimmed);
        // 적었다는 것은 이미 관심이 있다는 뜻이다 — 담아 두면 "메모만 남긴 단지" 가 생기지 않는다
        boolean kept = ensureFavorite(username, propertyType, aptSeq);
        return Map.of("apt_seq", aptSeq, "note", trimmed, "favorite_added", kept);
    }

    public Map<String, Object> getNote(String username, String aptSeq) {
        List<Map<String, Object>> rows = jdbc().queryForList(
                "select apt_seq, note, to_char(update_at, 'YYYY-MM-DD HH24:MI:SS') as update_at"
                        + "  from member.estate_note where username = ? and apt_seq = ?",
                username, aptSeq);
        return rows.isEmpty() ? Map.of("apt_seq", aptSeq, "note", "") : rows.get(0);
    }

    public List<Map<String, Object>> listNotes(String username) {
        return jdbc().queryForList(
                // 단지 이름은 관심·최근에서 빌려 온다(메모 표에는 이름을 두지 않는다).
                // 그 둘에도 없으면 단지 이름 대신 `apt_complex` 의 이름을 쓴다 — 담아 둔 적
                // 없이 메모만 남긴 단지도 목록에서 "11680-218" 이 아니라 이름으로 보여야 한다.
                // 좌표도 같은 조인에서 가져온다(2026-11-25, "지도에서 보기").
                "select n.apt_seq, n.property_type, n.note,"
                        + "       to_char(n.update_at, 'YYYY-MM-DD HH24:MI:SS') as update_at,"
                        + "       coalesce(f.apt_nm, r.apt_nm, c.apt_nm, oc.offi_nm, rc.mhouse_nm) as apt_nm,"
                        + "       coalesce(f.umd_nm, r.umd_nm, c.umd_nm, oc.umd_nm, rc.umd_nm) as umd_nm,"
                        + "       coalesce(f.sgg_cd, r.sgg_cd, c.sgg_cd, oc.sgg_cd, rc.sgg_cd) as sgg_cd,"
                        + "       (f.apt_seq is not null) as favorite,"
                        + "       coalesce(c.lon, oc.lon, rc.lon) as lon, coalesce(c.lat, oc.lat, rc.lat) as lat"
                        + "  from member.estate_note n"
                        + "  left join member.estate_favorite f"
                        + "    on f.username = n.username and f.apt_seq = n.apt_seq"
                        + "  left join member.estate_recent r"
                        + "    on r.username = n.username and r.apt_seq = n.apt_seq"
                        + "  left join estate.apt_complex c on c.apt_seq = n.apt_seq"
                        + "  left join estate.offi_complex oc on oc.offi_seq = n.apt_seq"
                        + "  left join estate.rh_complex rc on rc.rh_seq = n.apt_seq"
                        + " where n.username = ?"
                        + " order by n.update_at desc"
                        + " limit 200",
                username);
    }

    // ── 임장 체크리스트 ──────────────────────────────────────────────────────

    /**
     * 점수 항목. 화면·SQL·검증이 <b>이 배열 하나</b>를 보게 해 항목을 늘릴 때 빠뜨리지 않는다.
     *
     * <p><b>주차는 나중에 더한 칸이라 따로다</b> — 컬럼이 아직 없는 DB 에서 섞어 쓰면 질의가
     * 통째로 깨진다. 컬럼이 있을 때만 뒤에 붙인다({@link #reviewScoreColumns()}).
     */
    private static final String[] REVIEW_SCORES = {
        "score_traffic", "score_school", "score_quiet", "score_manage"
    };
    private static final String REVIEW_SCORE_PARKING = "score_parking";

    /** 지금 쓸 수 있는 점수 칸. 주차 컬럼이 없으면 넷뿐이다. */
    private java.util.List<String> reviewScoreColumns() {
        java.util.List<String> list = new ArrayList<>(java.util.Arrays.asList(REVIEW_SCORES));
        if (reviewExtraColumnsReady()) {
            list.add(REVIEW_SCORE_PARKING);
        }
        return list;
    }
    private static final int REVIEW_REMARK_MAX = 300;

    /**
     * 임장 기록을 쓰거나 고친다. <b>전부 비우면 지운다</b> — 메모와 같은 규칙이다
     * (사람들은 지우려고 내용을 비우지, "삭제" 를 따로 찾지 않는다).
     *
     * <p>안 매긴 항목은 <b>null 로 둔다(0 이 아니다)</b>. 0 으로 두면 "최악" 과 "안 봤음" 이
     * 같은 값이 되어 평균이 깎인다.
     */
    public Map<String, Object> saveReview(
            String username, String propertyType, String aptSeq, Map<String, Object> body) {
        requireReview();
        java.util.List<String> columns = reviewScoreColumns();
        Map<String, Integer> scores = new LinkedHashMap<>();
        boolean anyScore = false;
        for (String key : columns) {
            Integer value = reviewScore(body, key);
            scores.put(key, value);
            anyScore = anyScore || value != null;
        }
        String visitDate = reviewVisitDate(body);
        /*
          호가·중개사(2026-12-16). **칸이 없는 DB 에서는 아예 읽지 않는다** — 읽어 두고
          버리면 사람은 적었는데 아무 말 없이 사라진다. 화면이 그 영역을 숨기므로 값도 오지 않는다.
        */
        boolean askingReady = reviewAskingColumnsReady();
        /*
          매물 여러 개(2026-12-17). 화면은 `listings` 목록으로 보낸다.
          - 표가 있으면: 목록을 통째로 바꿔 넣고 예전 호가 칸은 비운다(옮겨 적기는 스크립트가 했다).
          - 표가 없으면: 한 건만 받아 예전 호가 칸에 적는다. 두 건 이상이면 400 — 조용히
            버리면 적은 사람이 모른다.
          - `listings` 가 아예 없으면(옛 화면): 표가 있을 때는 매물을 건드리지 않는다. 옛 화면은
            빈 호가 칸도 함께 보내므로, 그것으로 바꿔 넣으면 새 화면에서 적은 매물이 지워진다.
        */
        boolean listingReady = askingReady && reviewListingTableReady();
        boolean hasListingKey = body != null && body.containsKey("listings");
        List<Map<String, Object>> listings = hasListingKey ? reviewListings(body) : List.of();
        boolean replaceListings = listingReady && hasListingKey;
        Map<String, Object> legacy = body;
        if (askingReady && !listingReady && hasListingKey) {
            if (listings.size() > 1) {
                throw new EstateController.BadRequestException(
                        "LISTING_NOT_READY", "아직 매물을 하나만 적을 수 있습니다.");
            }
            legacy = listings.isEmpty() ? Map.of() : listings.get(0);
        }
        boolean writeLegacy = askingReady && !listingReady;
        Long askingPrice = writeLegacy ? reviewAskingPrice(legacy) : null;
        Integer askingPyeong = writeLegacy ? reviewAskingPyeong(legacy) : null;
        String agentNm = writeLegacy ? reviewText(legacy, "agent_nm", 60, "AGENT_NM_TOO_LONG") : null;
        String agentTel = writeLegacy ? reviewText(legacy, "agent_tel", 30, "AGENT_TEL_TOO_LONG") : null;
        String agentMemo = writeLegacy ? reviewText(legacy, "agent_memo", 300, "AGENT_MEMO_TOO_LONG") : null;
        boolean anyAsking = askingPrice != null || askingPyeong != null
                || StringUtils.hasText(agentNm) || StringUtils.hasText(agentTel)
                || StringUtils.hasText(agentMemo);
        if (listingReady) {
            // 바꿔 넣지 않는 경우(옛 화면)에는 이미 있는 매물이 남으므로 그것을 센다
            anyAsking = replaceListings ? !listings.isEmpty() : countListings(username, aptSeq) > 0;
        }
        Object remarkRaw = body == null ? null : body.get("remark");
        String remark = remarkRaw == null ? "" : String.valueOf(remarkRaw).trim();
        if (remark.length() > REVIEW_REMARK_MAX) {
            throw new EstateController.BadRequestException(
                    "REMARK_TOO_LONG", "한 줄평은 " + REVIEW_REMARK_MAX + "자까지 쓸 수 있습니다.");
        }

        /*
           **첨부가 있으면 비워도 지우지 않는다**(2026-12-01). 점수를 지우려고 별을 모두 끄면
           행이 사라지는데, 그때 사진까지 함께 사라지면 "지운 적 없는 것" 이 없어진다.
           첨부를 포함해 정말 아무것도 없을 때만 지운다.
         */
        if (!anyScore && visitDate == null && !StringUtils.hasText(remark) && !anyAsking
                && countReviewFiles(username, aptSeq) == 0) {
            jdbc().update("delete from member.estate_review where username = ? and apt_seq = ?",
                    username, aptSeq);
            return Map.of("apt_seq", aptSeq, "saved", false);
        }

        /*
          **칸 목록으로 문장을 만든다.** 주차 컬럼이 없는 DB 에서도 같은 코드가 돌아야 하고,
          항목을 또 늘릴 때 `REVIEW_SCORES` 한 곳만 고치면 되게 한다.
        */
        StringBuilder cols = new StringBuilder();
        StringBuilder vals = new StringBuilder();
        StringBuilder sets = new StringBuilder();
        for (String key : columns) {
            cols.append(key).append(", ");
            vals.append("?, ");
            sets.append("  ").append(key).append(" = excluded.").append(key).append(",");
        }
        /*
          호가 칸도 **같은 방식으로 문장에 끼운다**(칸이 없으면 통째로 빠진다). 점수처럼
          목록 한 곳에서 꺼내 쓰므로 칸을 더할 때 세 군데(칸·값·갱신)가 어긋나지 않는다.
        */
        java.util.List<String> askingCols = new ArrayList<>(askingReady
                ? java.util.List.of("asking_price", "asking_pyeong", "agent_nm", "agent_tel", "agent_memo")
                : java.util.List.<String>of());
        /*
          옛 화면이 보낸 저장(매물을 건드리지 않는 경우)에는 예전 호가 칸과 매물 수를 그대로 둔다.
          그 밖에는 매물 수를 적는다 — 빈 행 금지 제약이 이 칸을 세서, 매물만 적은 기록이 남는다.
        */
        if (listingReady && !replaceListings) {
            askingCols.clear();
        } else if (listingReady) {
            askingCols.add("listing_count");
        }
        for (String key : askingCols) {
            cols.append(key).append(", ");
            vals.append("?, ");
            sets.append("  ").append(key).append(" = excluded.").append(key).append(",");
        }
        java.util.List<Object> args = new ArrayList<>();
        args.add(username);
        args.add(aptSeq);
        args.add(propertyType);
        for (String key : columns) {
            args.add(scores.get(key));
        }
        if (!askingCols.isEmpty()) {
            // 표가 있으면 예전 칸은 null 로 비운다(위에서 writeLegacy 가 거짓이라 모두 null)
            args.add(askingPrice);
            args.add(askingPyeong);
            args.add(StringUtils.hasText(agentNm) ? agentNm : null);
            args.add(StringUtils.hasText(agentTel) ? agentTel : null);
            args.add(StringUtils.hasText(agentMemo) ? agentMemo : null);
            if (listingReady) {
                args.add(listings.size());
            }
        }
        args.add(visitDate);
        args.add(StringUtils.hasText(remark) ? remark : null);

        String upsert = "insert into member.estate_review (username, apt_seq, property_type, "
                + cols + "visit_date, remark)"
                + " values (?, ?, ?, " + vals + "cast(? as date), ?)"
                + " on conflict (username, apt_seq) do update set"
                + sets
                + "   visit_date    = excluded.visit_date,"
                + "   remark        = excluded.remark,"
                + "   update_at     = now()";
        if (replaceListings) {
            /*
              기록과 매물을 <b>한 덩어리</b>로 쓴다. 매물은 기록을 가리키므로(FK) 기록을 먼저 쓰고,
              지우고 다시 넣는 사이에 실패하면 매물 수 칸과 실제 매물이 어긋난다.
            */
            memberTx().executeWithoutResult(status -> {
                jdbc().update(upsert, args.toArray());
                replaceListingRows(username, aptSeq, listings);
            });
        } else {
            jdbc().update(upsert, args.toArray());
        }
        boolean kept = ensureFavorite(username, propertyType, aptSeq);
        int planDone = markPlanVisited(username, aptSeq, visitDate);
        Map<String, Object> saved = getReview(username, aptSeq);
        saved.put("favorite_added", kept);
        /* 화면이 이 값으로 "계획도 다녀옴으로 바꿨다" 를 알린다(0 이면 바뀐 계획이 없다) */
        saved.put("plan_done", planDone);
        return saved;
    }

    /**
     * 기록을 남기면 <b>그날 가기로 한 계획을 다녀옴으로 바꾼다</b>(2026-12-15).
     *
     * <p>계획과 기록이 이어지지 않아, 다녀와서 점수를 매긴 뒤에도 계획은 "갈 예정" 으로
     * 남아 있었다. 그 줄의 "다녀옴" 을 따로 눌러야 했는데, <b>기록을 남긴 것보다 더 분명한
     * 증거는 없다.</b>
     *
     * <p><b>날짜가 같은 계획만 바꾼다.</b> 가장 가까운 계획을 찾아 바꾸면 "12/20 에 가려다
     * 비가 와서 못 갔고, 12/27 에 가서 기록을 남긴" 경우에 <b>가지 않은 계획까지</b>
     * 다녀온 것이 된다. 날짜를 적지 않은 기록(=다녀온 날 모름)도 건드리지 않는다 —
     * 어느 계획을 가리키는지 알 수 없다.
     *
     * <p>표가 없으면 아무 일도 하지 않는다(기록 저장은 그대로 끝난다).
     *
     * @return 다녀옴으로 바뀐 계획 수(보통 0 또는 1)
     */
    private int markPlanVisited(String username, String aptSeq, String visitDate) {
        if (visitDate == null || !planTableReady()) return 0;
        try {
            return jdbc().update(
                    "update member.estate_visit_plan"
                            + "    set plan_status = 'DONE', update_at = now()"
                            + "  where username = ? and apt_seq = ?"
                            + "    and plan_date = cast(? as date)"
                            + "    and plan_status = 'PLANNED'",
                    username, aptSeq, visitDate);
        } catch (DataAccessException e) {
            /* 계획을 못 바꿔도 기록은 남아야 한다 — 이것은 곁들이는 일이다 */
            log.warn("임장 계획을 다녀옴으로 바꾸지 못했습니다: {}", e.getMessage());
            return 0;
        }
    }

    /**
     * 한 단지의 기록. <b>첨부 목록도 함께 담는다</b> — 화면이 점수와 사진을 한 자리에서
     * 보여 주므로, 따로 부르면 창이 두 번에 걸쳐 채워진다. 점수가 없어도 사진만 있을 수 있다.
     */
    public Map<String, Object> getReview(String username, String aptSeq) {
        requireReview();
        List<Map<String, Object>> rows = jdbc().queryForList(
                // 별칭 `v` 를 빼지 말 것 — `reviewColumns()` 가 `v.` 로 칸을 적는다
                "select " + reviewColumns() + askingRefSelect() + " from member.estate_review v"
                        + askingRefJoin()
                        + " where v.username = ? and v.apt_seq = ?",
                username, aptSeq);
        Map<String, Object> result = new LinkedHashMap<>();
        if (rows.isEmpty()) {
            result.put("apt_seq", aptSeq);
            result.put("saved", false);
        } else {
            result.putAll(rows.get(0));
        }
        result.put("files", listReviewFiles(username, aptSeq));
        attachListings(username, java.util.List.of(result), aptSeq);
        return result;
    }

    /** 기록을 지우면 <b>붙여 둔 사진·동영상도 함께</b> 지운다(화면이 미리 알린다). */
    public Map<String, Object> deleteReview(String username, String aptSeq) {
        requireReview();
        if (reviewFileTableReady()) {
            jdbc().update(
                    "update member.estate_review_file set use_yn = 'n'"
                            + " where username = ? and apt_seq = ? and use_yn = 'y'",
                    username, aptSeq);
        }
        int removed = jdbc().update(
                "delete from member.estate_review where username = ? and apt_seq = ?", username, aptSeq);
        return Map.of("apt_seq", aptSeq, "removed", removed, "saved", false);
    }

    /**
     * 내가 점수 매긴 단지 전부. <b>비교 창도 이것을 쓴다</b> — 단지마다 따로 묻지 않고 한 번에
     * 받아 화면이 단지 키로 찾아 쓴다(한 사람의 행은 많아야 수백 개다).
     *
     * <p>단지 이름·좌표는 메모 목록과 <b>같은 방식</b>으로 빌려 온다(이 표에는 이름을 두지 않는다).
     */
    public List<Map<String, Object>> listReviews(String username) {
        requireReview();
        /*
          첨부 개수는 **표가 있을 때만** 센다. 없는 표를 조인하면 목록 전체가 오류가 된다.
          단지마다 따로 세지 않고 한 질의 안에서 센다(목록이 200개까지 올 수 있다).
        */
        String fileCounts = reviewFileTableReady()
                ? "       (select count(*) from member.estate_review_file x"
                        + "   where x.username = v.username and x.apt_seq = v.apt_seq"
                        + "     and x.use_yn = 'y' and x.kind = 'PHOTO') as photo_count,"
                        + " (select count(*) from member.estate_review_file x"
                        + "   where x.username = v.username and x.apt_seq = v.apt_seq"
                        + "     and x.use_yn = 'y' and x.kind = 'VIDEO') as video_count,"
                : " 0 as photo_count, 0 as video_count,";
        List<Map<String, Object>> rows = jdbc().queryForList(
                "select " + reviewColumns() + ","
                        + fileCounts
                        + "       coalesce(f.apt_nm, r.apt_nm, c.apt_nm, oc.offi_nm, rc.mhouse_nm) as apt_nm,"
                        + "       coalesce(f.umd_nm, r.umd_nm, c.umd_nm, oc.umd_nm, rc.umd_nm) as umd_nm,"
                        + "       coalesce(f.sgg_cd, r.sgg_cd, c.sgg_cd, oc.sgg_cd, rc.sgg_cd) as sgg_cd,"
                        + "       (f.apt_seq is not null) as favorite,"
                        + "       coalesce(c.lon, oc.lon, rc.lon) as lon, coalesce(c.lat, oc.lat, rc.lat) as lat"
                        + askingRefSelect()
                        + "  from member.estate_review v"
                        + askingRefJoin()
                        + "  left join member.estate_favorite f"
                        + "    on f.username = v.username and f.apt_seq = v.apt_seq"
                        + "  left join member.estate_recent r"
                        + "    on r.username = v.username and r.apt_seq = v.apt_seq"
                        + "  left join estate.apt_complex c on c.apt_seq = v.apt_seq"
                        + "  left join estate.offi_complex oc on oc.offi_seq = v.apt_seq"
                        + "  left join estate.rh_complex rc on rc.rh_seq = v.apt_seq"
                        + " where v.username = ?"
                        + " order by v.update_at desc"
                        + " limit 200",
                username);
        attachListings(username, rows, null);
        return rows;
    }

    /**
     * 돌려줄 칸. <b>평균은 DB 가 낸다</b> — 화면 두 곳(단지 상세·비교 창)이 같은 식을
     * 따로 쓰면 언젠가 어긋난다. 안 매긴 항목은 빼고 나눈다(null 은 평균에서 제외된다).
     *
     * <p><b>칸 목록으로 만든다</b>(2026-12-02) — 주차 컬럼이 없는 DB 에서도 같은 코드가 돌고,
     * 항목을 또 늘릴 때 평균 식을 손으로 고치다 빠뜨리는 일이 없다.
     */
    private String reviewColumns() {
        java.util.List<String> columns = reviewScoreColumns();
        StringBuilder picked = new StringBuilder();
        StringBuilder sum = new StringBuilder();
        StringBuilder cnt = new StringBuilder();
        for (String key : columns) {
            picked.append(" v.").append(key).append(",");
            sum.append(" + coalesce(v.").append(key).append(", 0)");
            cnt.append(" + (case when v.").append(key).append(" is null then 0 else 1 end)");
        }
        /*
          호가·중개사는 **칸이 있을 때만** 읽는다(2026-12-16). 없는 칸을 적으면 목록 전체가
          오류라 임장 기록이 통째로 안 보인다 — 주차 칸과 같은 규칙이다.
        */
        String asking = reviewAskingColumnsReady() && !reviewListingTableReady()
                ? " v.asking_price, v.asking_pyeong, v.agent_nm, v.agent_tel, v.agent_memo,"
                : "";
        return "v.apt_seq, v.property_type,"
                + picked
                + asking
                + " to_char(v.visit_date, 'YYYY-MM-DD') as visit_date, v.remark,"
                + " round(((0" + sum + ")::numeric) / nullif(0" + cnt + ", 0), 1) as score_avg,"
                + " to_char(v.update_at, 'YYYY-MM-DD HH24:MI:SS') as update_at,"
                + " true as saved";
    }

    /** 호가와 견줄 실거래를 몇 달 안에서 고르는가. 이보다 오래된 거래는 지금 값과 견주기 어렵다. */
    private static final int ASKING_REF_MONTHS = 12;

    /** 호가와 견줄 실거래 건수. 한 건만 보면 그 거래 하나(저층·급매)에 휘둘린다. */
    private static final int ASKING_REF_DEALS = 3;

    /**
     * <b>호가를 같은 평형의 최근 실거래와 견준다</b>(2026-12-16).
     *
     * <p>호가 칸을 만들었는데 숫자만 적혀 있어 <b>비싼지 싼지 판단할 수 없었다.</b>
     * 같은 단지 · 같은 분양 평형 · 최근 {@value #ASKING_REF_MONTHS}개월의 거래 중
     * <b>가장 최근 {@value #ASKING_REF_DEALS}건</b>의 평균과 견준다.
     *
     * <ul>
     *   <li><b>해제된 거래(`cdeal_type = 'O'`)는 뺀다.</b> 계약이 깨진 값이라 시세가 아니다
     *       (강남구 2025년 이후 6.6%).</li>
     *   <li><b>평형을 안 적은 호가는 견주지 않는다.</b> 24평과 34평을 섞으면 틀린 숫자가 된다
     *       (목표가와 같은 까닭). 화면이 "평형을 적으면 견줍니다" 를 알린다.</li>
     *   <li><b>차이(%)도 DB 가 낸다.</b> 화면 세 곳(카드 · 비교 창 · 보고서)이 같은 식을 따로
     *       쓰면 언젠가 어긋난다 — 점수 평균과 같은 규칙이다.</li>
     *   <li>단지 키에 인덱스(`sgg_cd, apt_seq`)가 있어 한 기록에 한 번 훑는다. 호가가 없는
     *       기록은 조건이 처음부터 거짓이라 표를 읽지 않는다.</li>
     * </ul>
     *
     * <p>호가 칸이 없는 DB 에서는 빈 문자열이다(칸을 적으면 질의 전체가 오류다).
     */
    private String askingRefJoin() {
        // 매물 표가 생기면 예전 호가 칸은 읽지 않는다 — 견주기는 매물마다 한다(listingRows)
        if (!reviewAskingColumnsReady() || reviewListingTableReady()) return "";
        return askingRefJoinFor("v");
    }

    /**
     * 호가 칸을 가진 별칭(`v` = 기록, `l` = 매물)으로 견주기 join 을 만든다.
     * 매물 쪽에서 부를 때도 매매 종류는 기록(`v`)에서 읽는다 — 그래서 매물 질의도 `v` 를 함께 조인한다.
     */
    private String askingRefJoinFor(String a) {
        String ymd = "(x.deal_year * 10000 + x.deal_month * 100 + x.deal_day)";
        return "  left join lateral ("
                + "       select count(*) as ref_count,"
                + "              round(avg(z.deal_amount)) as ref_avg,"
                + "              min(z.ymd) as ref_from, max(z.ymd) as ref_to"
                + "         from (select x.deal_amount, " + ymd + " as ymd"
                + "                 from estate.apt_trade x"
                + "                where " + a + ".asking_price is not null"
                + "                  and " + a + ".asking_pyeong is not null"
                + "                  and v.property_type = 'apt'"
                + "                  and x.sgg_cd = left(" + a + ".apt_seq, 5)"
                + "                  and x.apt_seq = " + a + ".apt_seq"
                + "                  and x.cdeal_type is distinct from 'O'"
                + "                  and round(x.exclu_use_ar / 3.3058 / 0.75) = " + a + ".asking_pyeong"
                + "                  and " + ymd + " >= to_char(current_date - interval '"
                + ASKING_REF_MONTHS + " months', 'YYYYMMDD')::int"
                + "                order by " + ymd + " desc"
                + "                limit " + ASKING_REF_DEALS + ") z"
                + "  ) ar on true";
    }

    /** {@link #askingRefJoin()} 이 붙었을 때 함께 읽는 칸. 날짜는 화면이 바로 쓰는 꼴로 낸다. */
    private String askingRefSelect() {
        if (!reviewAskingColumnsReady() || reviewListingTableReady()) return "";
        return askingRefSelectFor("v");
    }

    private String askingRefSelectFor(String a) {
        return ", ar.ref_count as asking_ref_count,"
                + " ar.ref_avg as asking_ref_avg,"
                + " to_char(to_date(ar.ref_from::text, 'YYYYMMDD'), 'YYYY-MM-DD') as asking_ref_from,"
                + " to_char(to_date(ar.ref_to::text, 'YYYYMMDD'), 'YYYY-MM-DD') as asking_ref_to,"
                + " " + ASKING_REF_MONTHS + " as asking_ref_months,"
                + " case when ar.ref_avg > 0"
                + "      then round(((" + a + ".asking_price - ar.ref_avg) * 100.0 / ar.ref_avg)::numeric, 1)"
                + " end as asking_gap_pct";
    }

    /** 한 기록에 적을 수 있는 매물 수. 한 단지에서 하루에 보는 매물은 많아야 몇 개다. */
    static final int LISTING_MAX = 10;

    /** 매물 칸. 저장 · 조회가 같은 목록을 쓴다(칸을 늘릴 때 한 곳만 고친다). */
    private static final String LISTING_COLUMNS =
            "asking_price, asking_pyeong, dong, floor_info, agent_nm, agent_tel, agent_memo";

    /**
     * 화면이 보낸 매물 목록을 읽는다. 칸 이름은 예전 호가 칸과 같다(`asking_price` 등)
     * — 그래서 값 검사도 같은 메서드를 쓴다. <b>아무것도 안 적은 매물은 건너뛴다</b>
     * (화면에서 "매물 추가" 만 누르고 비워 둔 줄).
     */
    private List<Map<String, Object>> reviewListings(Map<String, Object> body) {
        Object raw = body.get("listings");
        if (raw == null) {
            return List.of();
        }
        if (!(raw instanceof List<?> items)) {
            throw new EstateController.BadRequestException("INVALID_LISTINGS", "매물은 목록으로 보냅니다.");
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object item : items) {
            if (!(item instanceof Map<?, ?> m)) {
                throw new EstateController.BadRequestException("INVALID_LISTINGS", "매물은 목록으로 보냅니다.");
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> one = (Map<String, Object>) m;
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("asking_price", reviewAskingPrice(one));
            row.put("asking_pyeong", reviewAskingPyeong(one));
            row.put("dong", blankToNull(reviewText(one, "dong", 20, "DONG_TOO_LONG")));
            row.put("floor_info", blankToNull(reviewText(one, "floor_info", 20, "FLOOR_TOO_LONG")));
            row.put("agent_nm", blankToNull(reviewText(one, "agent_nm", 60, "AGENT_NM_TOO_LONG")));
            row.put("agent_tel", blankToNull(reviewText(one, "agent_tel", 30, "AGENT_TEL_TOO_LONG")));
            row.put("agent_memo", blankToNull(reviewText(one, "agent_memo", 300, "AGENT_MEMO_TOO_LONG")));
            if (row.values().stream().anyMatch(java.util.Objects::nonNull)) {
                out.add(row);
            }
        }
        if (out.size() > LISTING_MAX) {
            throw new EstateController.BadRequestException(
                    "TOO_MANY_LISTINGS", "매물은 한 단지에 " + LISTING_MAX + "개까지 적습니다.");
        }
        return out;
    }

    private static String blankToNull(String text) {
        return StringUtils.hasText(text) ? text : null;
    }

    /** 이 기록의 매물을 통째로 바꾼다. 적은 순서를 그대로 `sort_no` 로 둔다. */
    private void replaceListingRows(String username, String aptSeq, List<Map<String, Object>> listings) {
        jdbc().update("delete from member.estate_review_listing where username = ? and apt_seq = ?",
                username, aptSeq);
        int order = 0;
        for (Map<String, Object> row : listings) {
            jdbc().update(
                    "insert into member.estate_review_listing (username, apt_seq, sort_no, "
                            + LISTING_COLUMNS + ") values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    username, aptSeq, order++,
                    row.get("asking_price"), row.get("asking_pyeong"), row.get("dong"),
                    row.get("floor_info"), row.get("agent_nm"), row.get("agent_tel"), row.get("agent_memo"));
        }
    }

    private int countListings(String username, String aptSeq) {
        Integer n = jdbc().queryForObject(
                "select count(*) from member.estate_review_listing where username = ? and apt_seq = ?",
                Integer.class, username, aptSeq);
        return n == null ? 0 : n;
    }

    private org.springframework.transaction.support.TransactionTemplate memberTx() {
        if (memberTx == null) {
            memberTx = new org.springframework.transaction.support.TransactionTemplate(
                    new org.springframework.jdbc.datasource.DataSourceTransactionManager(
                            java.util.Objects.requireNonNull(jdbc().getDataSource())));
        }
        return memberTx;
    }

    /**
     * 기록마다 <b>`listings`(매물 목록)와 `listing_max`</b> 를 붙인다(2026-12-17).
     *
     * <p>화면은 <b>이 목록만</b> 읽는다. 매물 표가 없으면 예전 호가 칸을 매물 한 개로 꾸며
     * 넣는다(`listing_id` 는 null) — 그래야 카드 · 비교 창 · 보고서가 두 가지 꼴을 따로 다루지 않는다.
     * 표가 있으면 한 질의로 그 사람의 매물을 모두 읽어(실거래 견주기 포함) 단지 키로 나눠 붙인다.
     *
     * @param onlyAptSeq 한 단지만 읽을 때(상세). null 이면 그 사람의 매물 전부
     */
    private void attachListings(String username, List<Map<String, Object>> rows, String onlyAptSeq) {
        boolean askingReady = reviewAskingColumnsReady();
        boolean listingReady = askingReady && reviewListingTableReady();
        int max = listingReady ? LISTING_MAX : (askingReady ? 1 : 0);
        if (!listingReady) {
            for (Map<String, Object> row : rows) {
                row.put("listing_max", max);
                row.put("listings", legacyListing(row));
            }
            return;
        }
        Map<String, List<Map<String, Object>>> byApt = new LinkedHashMap<>();
        if (rows.stream().anyMatch(r -> Boolean.TRUE.equals(r.get("saved")))) {
            List<Object> args = new ArrayList<>();
            args.add(username);
            String filter = "";
            if (onlyAptSeq != null) {
                filter = " and l.apt_seq = ?";
                args.add(onlyAptSeq);
            }
            List<Map<String, Object>> found = jdbc().queryForList(
                    "select l.listing_id, l.apt_seq, l.asking_price, l.asking_pyeong, l.dong, l.floor_info,"
                            + " l.agent_nm, l.agent_tel, l.agent_memo"
                            + askingRefSelectFor("l")
                            + "  from member.estate_review_listing l"
                            + "  join member.estate_review v"
                            + "    on v.username = l.username and v.apt_seq = l.apt_seq"
                            + askingRefJoinFor("l")
                            + " where l.username = ?" + filter
                            + " order by l.apt_seq, l.sort_no, l.listing_id",
                    args.toArray());
            for (Map<String, Object> one : found) {
                String key = String.valueOf(one.remove("apt_seq"));
                byApt.computeIfAbsent(key, k -> new ArrayList<>()).add(one);
            }
        }
        for (Map<String, Object> row : rows) {
            row.put("listing_max", max);
            row.put("listings", byApt.getOrDefault(String.valueOf(row.get("apt_seq")), List.of()));
        }
    }

    /** 매물 표가 없을 때 예전 호가 칸을 매물 한 개로 꾸민다. 아무것도 없으면 빈 목록이다. */
    private static List<Map<String, Object>> legacyListing(Map<String, Object> row) {
        Map<String, Object> one = new LinkedHashMap<>();
        one.put("listing_id", null);
        for (String key : List.of("asking_price", "asking_pyeong")) {
            one.put(key, row.get(key));
        }
        one.put("dong", null);
        one.put("floor_info", null);
        for (String key : List.of("agent_nm", "agent_tel", "agent_memo")) {
            Object v = row.get(key);
            one.put(key, v == null || String.valueOf(v).isBlank() ? null : v);
        }
        boolean any = one.values().stream().anyMatch(java.util.Objects::nonNull);
        if (!any) {
            return List.of();
        }
        for (Map.Entry<String, Object> e : row.entrySet()) {
            if (e.getKey().startsWith("asking_ref_") || "asking_gap_pct".equals(e.getKey())) {
                one.put(e.getKey(), e.getValue());
            }
        }
        return List.of(one);
    }

    /** 호가 상한. 1조(만원 단위로 1억)다 — 자릿수를 잘못 넣은 값을 걸러 낸다. */
    private static final long ASKING_PRICE_MAX = 100_000_000L;
    private static final int ASKING_PYEONG_MAX = 200;

    /**
     * 중개사에게 들은 호가(만원). 비우면 null 로 지운다.
     *
     * <p><b>0 은 지움으로 받는다</b> — 화면에서 칸을 비우면 0 이나 빈 글자가 오는데,
     * 0 을 그대로 넣으면 "0원에 나왔다" 라는 틀린 정보가 쌓인다.
     */
    private Long reviewAskingPrice(Map<String, Object> body) {
        if (body == null || body.get("asking_price") == null) {
            return null;
        }
        String text = String.valueOf(body.get("asking_price")).trim().replace(",", "");
        if (text.isEmpty() || "0".equals(text)) {
            return null;
        }
        long value;
        try {
            value = Long.parseLong(text);
        } catch (NumberFormatException e) {
            throw new EstateController.BadRequestException(
                    "INVALID_ASKING_PRICE", "호가는 숫자로 적습니다(만원 단위).");
        }
        if (value <= 0 || value > ASKING_PRICE_MAX) {
            throw new EstateController.BadRequestException(
                    "INVALID_ASKING_PRICE", "호가는 1만원에서 1조 사이로 적습니다.");
        }
        return value;
    }

    /**
     * 그 호가가 몇 평짜리인지(분양 평형).
     *
     * <p><b>평형 없는 호가는 비교할 수 없다</b> — 한 단지에 24평·34평이 있어 금액만으로는
     * 어느 쪽 값인지 알 수 없다. 다만 <b>필수로 막지는 않는다</b>(듣고 온 값을 적는 자리라,
     * 평형을 못 들었다고 호가까지 못 적게 하면 적을 것이 없어진다).
     */
    private Integer reviewAskingPyeong(Map<String, Object> body) {
        if (body == null || body.get("asking_pyeong") == null) {
            return null;
        }
        String text = String.valueOf(body.get("asking_pyeong")).trim();
        if (text.isEmpty() || "0".equals(text)) {
            return null;
        }
        int value;
        try {
            value = Integer.parseInt(text);
        } catch (NumberFormatException e) {
            throw new EstateController.BadRequestException(
                    "INVALID_ASKING_PYEONG", "평형은 숫자로 적습니다.");
        }
        if (value <= 0 || value > ASKING_PYEONG_MAX) {
            throw new EstateController.BadRequestException(
                    "INVALID_ASKING_PYEONG", "평형은 1~" + ASKING_PYEONG_MAX + " 사이로 적습니다.");
        }
        return value;
    }

    /** 글자 한 칸. 길이를 넘으면 400 — 잘라서 저장하면 적은 사람이 모른다. */
    private String reviewText(Map<String, Object> body, String key, int max, String code) {
        Object raw = body == null ? null : body.get(key);
        String text = raw == null ? "" : String.valueOf(raw).trim();
        if (text.length() > max) {
            throw new EstateController.BadRequestException(code, "이 칸은 " + max + "자까지 적습니다.");
        }
        return text;
    }

    /** 점수 한 칸. 1~5 밖이면 400 — 화면 버그를 조용히 저장하지 않는다. */
    private Integer reviewScore(Map<String, Object> body, String key) {
        if (body == null || body.get(key) == null) {
            return null;
        }
        Object raw = body.get(key);
        String text = String.valueOf(raw).trim();
        if (text.isEmpty() || "0".equals(text)) {
            // 0 은 화면에서 "지움" 으로 쓴다 — 저장은 null 로 한다
            return null;
        }
        int value;
        try {
            value = raw instanceof Number ? ((Number) raw).intValue() : Integer.parseInt(text);
        } catch (NumberFormatException e) {
            throw new EstateController.BadRequestException(
                    "INVALID_SCORE", "점수는 1~5 사이의 숫자여야 합니다.");
        }
        if (value < 1 || value > 5) {
            throw new EstateController.BadRequestException(
                    "INVALID_SCORE", "점수는 1~5 사이여야 합니다.");
        }
        return value;
    }

    /** 다녀온 날(YYYY-MM-DD). 형식이 틀리면 400 — DB 가 뱉는 오류보다 알아보기 쉽다. */
    private String reviewVisitDate(Map<String, Object> body) {
        if (body == null || body.get("visit_date") == null) {
            return null;
        }
        String text = String.valueOf(body.get("visit_date")).trim();
        if (text.isEmpty()) {
            return null;
        }
        if (!text.matches("\\d{4}-\\d{2}-\\d{2}")) {
            throw new EstateController.BadRequestException(
                    "INVALID_DATE", "다녀온 날은 YYYY-MM-DD 형식으로 보내 주세요.");
        }
        return text;
    }

    // ── 임장 계획 ────────────────────────────────────────────────────────────

    /** 한 사람이 들고 다닐 수 있는 계획. 목록을 한 화면에서 훑을 수 있는 크기로 둔다. */
    private static final int PLAN_MAX = 200;
    private static final int PLAN_MEMO_MAX = 300;
    private static final java.util.Set<String> PLAN_STATUSES =
            java.util.Set.of("PLANNED", "DONE", "CANCELED");

    /**
     * 계획 목록. <b>가까운 날 먼저</b>다 — 이 화면을 여는 까닭이 "다음에 어디 가지" 라서
     * 최근 고친 순(기록 목록의 규칙)으로 두면 쓸모가 없다.
     *
     * <p>단지 이름·좌표는 기록 목록과 <b>같은 방식</b>으로 빌려 온다(계획 표에 이름을 두지
     * 않는다 — 단지 이름이 바뀌면 두 군데가 어긋난다).
     *
     * @param status {@code null} 이면 전부, 주면 그 상태만
     * @param from   {@code null} 이면 전부, 주면 그 날짜부터(오늘 이후만 볼 때 쓴다)
     */
    public List<Map<String, Object>> listPlans(String username, String status, String from) {
        requirePlan();
        StringBuilder sql = new StringBuilder(
                "select p.plan_id, p.apt_seq, p.property_type,"
                        + "       to_char(p.plan_date, 'YYYY-MM-DD') as plan_date,"
                        + "       p.plan_time, p.plan_status, p.memo, " + planNotifyExpr("p") + ","
                        + "       to_char(p.update_at, 'YYYY-MM-DD HH24:MI:SS') as update_at,"
                        + "       coalesce(f.apt_nm, r.apt_nm, c.apt_nm, oc.offi_nm, rc.mhouse_nm) as apt_nm,"
                        + "       coalesce(f.umd_nm, r.umd_nm, c.umd_nm, oc.umd_nm, rc.umd_nm) as umd_nm,"
                        + "       coalesce(f.sgg_cd, r.sgg_cd, c.sgg_cd, oc.sgg_cd, rc.sgg_cd) as sgg_cd,"
                        + "       (f.apt_seq is not null) as favorite,"
                        + "       coalesce(c.lon, oc.lon, rc.lon) as lon, coalesce(c.lat, oc.lat, rc.lat) as lat"
                        + "  from member.estate_visit_plan p"
                        + "  left join member.estate_favorite f"
                        + "    on f.username = p.username and f.apt_seq = p.apt_seq"
                        + "  left join member.estate_recent r"
                        + "    on r.username = p.username and r.apt_seq = p.apt_seq"
                        + "  left join estate.apt_complex c on c.apt_seq = p.apt_seq"
                        + "  left join estate.offi_complex oc on oc.offi_seq = p.apt_seq"
                        + "  left join estate.rh_complex rc on rc.rh_seq = p.apt_seq"
                        + " where p.username = ?");
        List<Object> args = new ArrayList<>();
        args.add(username);
        if (StringUtils.hasText(status)) {
            String wanted = status.trim().toUpperCase(java.util.Locale.ROOT);
            if (!PLAN_STATUSES.contains(wanted)) {
                throw new EstateController.BadRequestException(
                        "INVALID_STATUS", "상태는 PLANNED · DONE · CANCELED 중 하나입니다.");
            }
            sql.append(" and p.plan_status = ?");
            args.add(wanted);
        }
        if (StringUtils.hasText(from)) {
            sql.append(" and p.plan_date >= cast(? as date)");
            args.add(planDate(Map.of("plan_date", from), true));
        }
        sql.append(" order by p.plan_date, p.plan_time nulls last, p.plan_id limit ")
                .append(PLAN_MAX);
        return jdbc().queryForList(sql.toString(), args.toArray());
    }

    /**
     * 계획을 쓰거나 고친다. <b>같은 단지·같은 날이면 덮어쓴다</b> — 날짜를 다시 고르는 것은
     * "그날 간다" 를 고치는 일이지 계획을 하나 더 만드는 일이 아니다.
     *
     * <p>메모·임장 기록과 같은 규칙으로 <b>관심 단지에도 함께 담는다</b>(`ensureFavorite`).
     * 가 보겠다고 날짜까지 정한 단지는 이미 관심이 있는 단지다.
     */
    public Map<String, Object> savePlan(
            String username, String propertyType, String aptSeq, Map<String, Object> body) {
        requirePlan();
        if (!StringUtils.hasText(aptSeq)) {
            throw new EstateController.BadRequestException("INVALID_APT_SEQ", "단지를 골라 주세요.");
        }
        String planDate = planDate(body, true);
        String planTime = planTime(body);
        String status = planStatus(body);
        String memo = planMemo(body);
        boolean notify = notifyKakao(body) && planNotifyColumnsReady();
        /*
          **고치는 중이면 그 계획의 번호를 함께 받는다**(2026-12-16). 이 질의는
          (사람 · 단지 · 날짜)가 같으면 덮어쓰므로, **날짜를 바꾼 경우에는 새 행이 생기고
          옛 행이 그대로 남는다** — 쓰는 사람에게는 고쳤는데 계획이 둘로 보인다. 번호를
          받아 두고 날짜가 옮겨 갔으면 옛 행을 지운다.
        */
        long fromPlanId = fromPlanId(body);
        Map<String, Object> from = fromPlanId > 0 ? findPlanOrNull(username, fromPlanId) : null;

        /*
          **상한은 PLANNED 만 센다.** 다녀온 계획이 쌓였다고 새 계획을 막으면, 오래 쓴
          사람일수록 기능을 못 쓰게 된다(관심 단지 상한과 다른 점이다).
        */
        Integer planned = jdbc().queryForObject(
                "select count(*) from member.estate_visit_plan"
                        + " where username = ? and plan_status = 'PLANNED'",
                Integer.class, username);
        boolean exists = jdbc().queryForObject(
                "select count(*) from member.estate_visit_plan"
                        + " where username = ? and apt_seq = ? and plan_date = cast(? as date)",
                Integer.class, username, aptSeq, planDate) > 0;
        /*
          **날짜를 옮기는 것은 새 계획이 아니다.** 옛 행을 곧 지우므로 개수가 늘지 않는데,
          상한에 닿은 사람이 날짜만 고치려 할 때 막히면 고칠 길이 없어진다.
        */
        boolean moving = from != null && aptSeq.equals(String.valueOf(from.get("apt_seq")));
        if (!exists && !moving && planned != null && planned >= PLAN_MAX) {
            throw new EstateController.BadRequestException(
                    "PLAN_LIMIT", "갈 예정인 계획은 " + PLAN_MAX + "개까지 둘 수 있습니다.");
        }

        if (planNotifyColumnsReady()) {
            /*
              시각이 바뀌거나 알림을 다시 켜면 보낸 기록을 비운다. 메모만 고친 계획에
              같은 쪽지를 또 보내지 않기 위해서다. 날짜를 바꾸면 키가 달라 새 행이다.
            */
            jdbc().update(
                    "insert into member.estate_visit_plan"
                            + " (username, apt_seq, property_type, plan_date, plan_time,"
                            + "  plan_status, memo, notify_kakao)"
                            + " values (?, ?, ?, cast(? as date), ?, ?, ?, ?)"
                            + " on conflict (username, apt_seq, plan_date) do update set"
                            + "   property_type = excluded.property_type,"
                            + "   plan_time     = excluded.plan_time,"
                            + "   plan_status   = excluded.plan_status,"
                            + "   memo          = excluded.memo,"
                            + "   notify_kakao  = excluded.notify_kakao,"
                            + "   kakao_notified_at = case"
                            + "     when member.estate_visit_plan.plan_time is distinct from excluded.plan_time"
                            + "       or member.estate_visit_plan.notify_kakao is distinct from excluded.notify_kakao"
                            + "     then null"
                            + "     else member.estate_visit_plan.kakao_notified_at"
                            + "   end,"
                            + "   update_at     = now()",
                    username, aptSeq, propertyType, planDate, planTime, status, memo, notify);
        } else {
            jdbc().update(
                    "insert into member.estate_visit_plan"
                            + " (username, apt_seq, property_type, plan_date, plan_time, plan_status, memo)"
                            + " values (?, ?, ?, cast(? as date), ?, ?, ?)"
                            + " on conflict (username, apt_seq, plan_date) do update set"
                            + "   property_type = excluded.property_type,"
                            + "   plan_time     = excluded.plan_time,"
                            + "   plan_status   = excluded.plan_status,"
                            + "   memo          = excluded.memo,"
                            + "   update_at     = now()",
                    username, aptSeq, propertyType, planDate, planTime, status, memo);
        }
        /*
          **같은 단지일 때만 지운다.** 번호는 화면이 보내는 값이라 다른 단지의 계획을
          가리킬 수 있는데, 그것까지 지우면 엉뚱한 계획이 사라진다. 날짜가 그대로면
          위에서 이미 덮어썼으므로 지울 것이 없다.
        */
        if (moving && !planDate.equals(String.valueOf(from.get("plan_date")))) {
            jdbc().update(
                    "delete from member.estate_visit_plan where username = ? and plan_id = ?",
                    username, fromPlanId);
        }
        boolean kept = ensureFavorite(username, propertyType, aptSeq);
        Map<String, Object> saved = new LinkedHashMap<>(getPlanRow(username, aptSeq, planDate));
        saved.put("favorite_added", kept);
        return saved;
    }

    /**
     * 상태만 바꾼다(다녀옴·취소·되돌리기). 날짜·메모는 그대로 둔다 — 현장에서 누르는
     * 단추라 다른 값까지 함께 보내게 하면 화면이 들고 있던 값으로 덮어쓸 수 있다.
     */
    public Map<String, Object> updatePlanStatus(
            String username, long planId, Map<String, Object> body) {
        requirePlan();
        String status = planStatus(body);
        int changed = jdbc().update(
                "update member.estate_visit_plan set plan_status = ?, update_at = now()"
                        + " where username = ? and plan_id = ?",
                status, username, planId);
        if (changed == 0) {
            throw new EstateController.BadRequestException("NO_PLAN", "그 계획이 없습니다.");
        }
        return getPlanById(username, planId);
    }

    /**
     * 임장 날 카카오톡 알림만 바꾼다. 갈 예정인 계획만 된다.
     *
     * <p>다시 켜면 보낸 기록을 비운다. 이미 알린 계획을 다시 켜도 그날이면 한 번 더
     * 보낼 수 있게 하기 위해서다. 끄면 기록은 남겨 두고 보내지 않는다.
     */
    public Map<String, Object> setPlanNotify(String username, long planId, boolean on) {
        if (!planNotifyColumnsReady()) {
            throw new EstateController.NotReadyException(
                    "NO_PLAN_NOTIFY", "임장 날 알림이 아직 준비되지 않았습니다.");
        }
        int changed = jdbc().update(
                "update member.estate_visit_plan set"
                        + " notify_kakao = ?,"
                        + " kakao_notified_at = case when ? then null else kakao_notified_at end,"
                        + " update_at = now()"
                        + " where username = ? and plan_id = ? and plan_status = 'PLANNED'",
                on, on, username, planId);
        if (changed == 0) {
            throw new EstateController.BadRequestException(
                    "NO_PLAN", "갈 예정인 계획이 없습니다.");
        }
        return getPlanById(username, planId);
    }

    public Map<String, Object> deletePlan(String username, long planId) {
        requirePlan();
        int removed = jdbc().update(
                "delete from member.estate_visit_plan where username = ? and plan_id = ?",
                username, planId);
        return Map.of("plan_id", planId, "removed", removed > 0);
    }

    /**
     * 고치려는 계획의 번호(`from_plan_id`). 화면이 안 보내면 0 이다 — 새 계획이라는 뜻이다.
     *
     * <p>숫자가 아니면 <b>막지 않고 0 으로 본다.</b> 이 값은 거들기만 하는 값이라, 이것
     * 때문에 저장 자체가 실패하면 적어 둔 것을 잃는다.
     */
    private long fromPlanId(Map<String, Object> body) {
        Object raw = body == null ? null : body.get("from_plan_id");
        if (raw == null) {
            return 0L;
        }
        try {
            return Long.parseLong(String.valueOf(raw).trim());
        } catch (NumberFormatException e) {
            return 0L;
        }
    }

    /** 그 계획이 있으면 돌려주고 없으면 null — 번호가 묵은 값일 수 있어 막지 않는다. */
    private Map<String, Object> findPlanOrNull(String username, long planId) {
        List<Map<String, Object>> rows = jdbc().queryForList(
                "select plan_id, apt_seq,"
                        + "       to_char(plan_date, 'YYYY-MM-DD') as plan_date"
                        + "  from member.estate_visit_plan where username = ? and plan_id = ?",
                username, planId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private Map<String, Object> getPlanById(String username, long planId) {
        List<Map<String, Object>> rows = jdbc().queryForList(
                "select plan_id, apt_seq, property_type,"
                        + "       to_char(plan_date, 'YYYY-MM-DD') as plan_date,"
                        + "       plan_time, plan_status, memo, " + planNotifyExpr("") + ","
                        + "       to_char(update_at, 'YYYY-MM-DD HH24:MI:SS') as update_at"
                        + "  from member.estate_visit_plan where username = ? and plan_id = ?",
                username, planId);
        if (rows.isEmpty()) {
            throw new EstateController.BadRequestException("NO_PLAN", "그 계획이 없습니다.");
        }
        return rows.get(0);
    }

    private Map<String, Object> getPlanRow(String username, String aptSeq, String planDate) {
        List<Map<String, Object>> rows = jdbc().queryForList(
                "select plan_id, apt_seq, property_type,"
                        + "       to_char(plan_date, 'YYYY-MM-DD') as plan_date,"
                        + "       plan_time, plan_status, memo, " + planNotifyExpr("") + ","
                        + "       to_char(update_at, 'YYYY-MM-DD HH24:MI:SS') as update_at"
                        + "  from member.estate_visit_plan"
                        + " where username = ? and apt_seq = ? and plan_date = cast(? as date)",
                username, aptSeq, planDate);
        return rows.isEmpty() ? Map.of("apt_seq", aptSeq, "plan_date", planDate) : rows.get(0);
    }

    /**
     * 오늘 알려야 할 임장 계획. 한국 날짜가 가 볼 날과 같고, 시각이 없거나 그 시각이 지난
     * 갈 예정만 고른다. 지난 날과 이미 보낸 계획은 빠진다.
     *
     * <p>카카오 연결이 켜진 사람만 조인한다. 칸이 없으면 빈 목록이다.
     */
    public List<Map<String, Object>> listPendingVisitAlerts(int limit) {
        if (!planNotifyColumnsReady()) {
            return List.of();
        }
        return jdbc().queryForList(
                "select p.plan_id, p.username, p.apt_seq, p.memo, p.plan_time,"
                        + "       to_char(p.plan_date, 'YYYY-MM-DD') as plan_date,"
                        + "       coalesce(f.apt_nm, r.apt_nm, c.apt_nm, oc.offi_nm, rc.mhouse_nm, p.apt_seq) as apt_nm"
                        + "  from member.estate_visit_plan p"
                        + "  join member.estate_kakao k"
                        + "    on k.username = p.username and k.enabled = true"
                        + "  left join member.estate_favorite f"
                        + "    on f.username = p.username and f.apt_seq = p.apt_seq"
                        + "  left join member.estate_recent r"
                        + "    on r.username = p.username and r.apt_seq = p.apt_seq"
                        + "  left join estate.apt_complex c on c.apt_seq = p.apt_seq"
                        + "  left join estate.offi_complex oc on oc.offi_seq = p.apt_seq"
                        + "  left join estate.rh_complex rc on rc.rh_seq = p.apt_seq"
                        + " where p.plan_status = 'PLANNED'"
                        + "   and p.notify_kakao = true"
                        + "   and p.kakao_notified_at is null"
                        + "   and p.plan_date = (now() at time zone 'Asia/Seoul')::date"
                        + "   and (p.plan_time is null"
                        + "        or p.plan_time <= to_char(now() at time zone 'Asia/Seoul', 'HH24:MI'))"
                        + " order by p.username, p.plan_time nulls first, p.plan_id"
                        + " limit ?",
                limit);
    }

    /**
     * 보내기 전에 보낸 것으로 적는다. 이미 적혀 있으면 false 라 같은 쪽지가 두 번 가지 않는다.
     */
    public boolean claimVisitNotice(String username, long planId) {
        if (!planNotifyColumnsReady() || planId <= 0) {
            return false;
        }
        int changed = jdbc().update(
                "update member.estate_visit_plan set kakao_notified_at = now()"
                        + " where username = ? and plan_id = ?"
                        + "   and plan_status = 'PLANNED'"
                        + "   and notify_kakao = true"
                        + "   and kakao_notified_at is null",
                username, planId);
        return changed > 0;
    }

    /** 보내기가 실패하면 기록을 비워 다음 감시에 다시 시도한다. */
    public void releaseVisitNotice(String username, long planId) {
        if (!planNotifyColumnsReady() || planId <= 0) {
            return;
        }
        jdbc().update(
                "update member.estate_visit_plan set kakao_notified_at = null"
                        + " where username = ? and plan_id = ?",
                username, planId);
    }

    /** 화면이 켠 계획만 알린다. 칸이 없거나 값이 없으면 끈다. */
    private static boolean notifyKakao(Map<String, Object> body) {
        Object raw = body == null ? null : body.get("notify_kakao");
        if (raw instanceof Boolean on) {
            return on;
        }
        return raw != null && "true".equalsIgnoreCase(String.valueOf(raw).trim());
    }

    /** 가 볼 날. 임장 기록의 다녀온 날과 달리 <b>필수</b>다(날짜 없는 계획은 관심과 같다). */
    private String planDate(Map<String, Object> body, boolean required) {
        Object raw = body == null ? null : body.get("plan_date");
        String text = raw == null ? "" : String.valueOf(raw).trim();
        if (text.isEmpty()) {
            if (required) {
                throw new EstateController.BadRequestException(
                        "MISSING_PLAN_DATE", "가 볼 날을 골라 주세요.");
            }
            return null;
        }
        if (!text.matches("\\d{4}-\\d{2}-\\d{2}")) {
            throw new EstateController.BadRequestException(
                    "INVALID_DATE", "가 볼 날은 YYYY-MM-DD 형식으로 보내 주세요.");
        }
        return text;
    }

    private String planTime(Map<String, Object> body) {
        Object raw = body == null ? null : body.get("plan_time");
        String text = raw == null ? "" : String.valueOf(raw).trim();
        if (text.isEmpty()) {
            return null;
        }
        if (!text.matches("([01][0-9]|2[0-3]):[0-5][0-9]")) {
            throw new EstateController.BadRequestException(
                    "INVALID_TIME", "시간은 14:30 형식으로 보내 주세요.");
        }
        return text;
    }

    private String planStatus(Map<String, Object> body) {
        Object raw = body == null ? null : body.get("plan_status");
        String text = raw == null ? "" : String.valueOf(raw).trim().toUpperCase(java.util.Locale.ROOT);
        if (text.isEmpty()) {
            return "PLANNED";
        }
        if (!PLAN_STATUSES.contains(text)) {
            throw new EstateController.BadRequestException(
                    "INVALID_STATUS", "상태는 PLANNED · DONE · CANCELED 중 하나입니다.");
        }
        return text;
    }

    private String planMemo(Map<String, Object> body) {
        Object raw = body == null ? null : body.get("memo");
        String text = raw == null ? "" : String.valueOf(raw).trim();
        if (text.length() > PLAN_MEMO_MAX) {
            throw new EstateController.BadRequestException(
                    "MEMO_TOO_LONG", "메모는 " + PLAN_MEMO_MAX + "자까지 쓸 수 있습니다.");
        }
        return StringUtils.hasText(text) ? text : null;
    }

    // ── 임장 사진·동영상 ─────────────────────────────────────────────────────

    /*
      **상한은 두 겹이다** — 여기(서비스)와 `application.yml` 의 multipart 설정.
      톰캣 쪽이 더 작으면 우리 메시지 대신 톰캣 오류가 나가 화면이 이유를 알릴 수 없다.
      바꿀 때는 **둘을 함께** 고칠 것.

      동영상을 크게 열어 두지 않는 이유: 화면이 파일을 **통째로 받아** 재생한다(내 것만 볼 수
      있어야 해서 주소에 토큰을 실을 수 없다). 크면 재생까지 한참 기다리고 DB 백업도 무거워진다.
    */
    private static final int PHOTO_MAX_BYTES = 10 * 1024 * 1024;
    private static final int VIDEO_MAX_BYTES = 30 * 1024 * 1024;
    private static final int PHOTO_MAX_COUNT = 10;
    private static final int VIDEO_MAX_COUNT = 2;

    /**
     * 첨부 한 개를 올린다.
     *
     * <p><b>확장자·Content-Type 을 믿지 않고 파일 앞부분(시그니처)을 본다</b> — 둘 다 보내는
     * 쪽이 정하는 값이라 이름만 바꾼 파일이 그대로 들어온다(내업 사진에서 쓰는 규칙과 같다).
     */
    public Map<String, Object> addReviewFile(
            String username, String aptSeq, String kindRaw, String fileName, byte[] bytes) {
        requireReviewFile();
        String kind = kindRaw == null ? "" : kindRaw.trim().toUpperCase();
        if (!"PHOTO".equals(kind) && !"VIDEO".equals(kind)) {
            throw new EstateController.BadRequestException(
                    "INVALID_KIND", "사진(PHOTO) 또는 동영상(VIDEO) 만 올릴 수 있습니다.");
        }
        if (bytes == null || bytes.length == 0) {
            throw new EstateController.BadRequestException("EMPTY_FILE", "빈 파일입니다.");
        }
        int max = "PHOTO".equals(kind) ? PHOTO_MAX_BYTES : VIDEO_MAX_BYTES;
        if (bytes.length > max) {
            throw new EstateController.BadRequestException(
                    "FILE_TOO_LARGE",
                    ("PHOTO".equals(kind) ? "사진" : "동영상") + "은 "
                            + (max / (1024 * 1024)) + "MB까지 올릴 수 있습니다.");
        }
        String mime = sniffMime(bytes, kind);
        if (mime == null) {
            throw new EstateController.BadRequestException(
                    "UNSUPPORTED_FILE",
                    "PHOTO".equals(kind)
                            ? "사진은 JPG · PNG · WebP 만 올릴 수 있습니다."
                            : "동영상은 MP4 · WebM 만 올릴 수 있습니다.");
        }
        int limit = "PHOTO".equals(kind) ? PHOTO_MAX_COUNT : VIDEO_MAX_COUNT;
        Integer have = jdbc().queryForObject(
                "select count(*) from member.estate_review_file"
                        + " where username = ? and apt_seq = ? and kind = ? and use_yn = 'y'",
                Integer.class, username, aptSeq, kind);
        if (have != null && have >= limit) {
            throw new EstateController.BadRequestException(
                    "TOO_MANY_FILES",
                    ("PHOTO".equals(kind) ? "사진은 " : "동영상은 ") + limit + "개까지 올릴 수 있습니다.");
        }
        String safeName = fileName == null || fileName.isBlank() ? "첨부" : fileName.trim();
        if (safeName.length() > 255) {
            safeName = safeName.substring(safeName.length() - 255);
        }
        Long fileId = jdbc().queryForObject(
                "insert into member.estate_review_file"
                        + " (username, apt_seq, kind, file_name, mime_type, file_size, content)"
                        + " values (?, ?, ?, ?, ?, ?, ?) returning file_id",
                Long.class, username, aptSeq, kind, safeName, mime, bytes.length, bytes);
        boolean kept = ensureFavorite(username, "apt", aptSeq);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("favorite_added", kept);
        result.put("file_id", fileId);
        result.put("kind", kind);
        result.put("file_name", safeName);
        result.put("mime_type", mime);
        result.put("file_size", bytes.length);
        return result;
    }

    /** 첨부 목록(내용은 빼고). 사진 먼저, 올린 순서대로. */
    public List<Map<String, Object>> listReviewFiles(String username, String aptSeq) {
        if (!reviewFileTableReady()) {
            // 표가 없으면 빈 목록이다 — 여기서 오류를 내면 임장 기록 전체가 안 열린다
            return new ArrayList<>();
        }
        // 설명 칸이 없는 DB 에서도 같은 코드가 돌아야 한다 — 없으면 빈 값으로 채워 보낸다
        String caption = reviewExtraColumnsReady() ? "caption" : "null as caption";
        return jdbc().queryForList(
                "select file_id, kind, file_name, mime_type, file_size, " + caption + ","
                        + "       to_char(reg_date, 'YYYY-MM-DD HH24:MI:SS') as reg_date"
                        + "  from member.estate_review_file"
                        + " where username = ? and apt_seq = ? and use_yn = 'y'"
                        + " order by case kind when 'PHOTO' then 0 else 1 end, file_id",
                username, aptSeq);
    }

    /**
     * 첨부 하나의 내용. <b>반드시 username 까지 조건에 넣는다</b> — 번호만으로 내려주면
     * 번호를 바꿔 가며 남의 사진을 받아 갈 수 있다.
     */
    public Map<String, Object> readReviewFile(String username, String aptSeq, long fileId) {
        requireReviewFile();
        List<Map<String, Object>> rows = jdbc().queryForList(
                "select file_name, mime_type, file_size, content"
                        + "  from member.estate_review_file"
                        + " where file_id = ? and username = ? and apt_seq = ? and use_yn = 'y'",
                fileId, username, aptSeq);
        if (rows.isEmpty()) {
            throw new EstateController.NotFoundException("NO_FILE", "첨부를 찾을 수 없습니다.");
        }
        return rows.get(0);
    }

    /**
     * 공유 링크가 보여 줄 <b>사진</b> 하나(2026-12-30, {@code ReportShareService}).
     *
     * <p>{@link #readReviewFile} 과 같은 조건(주인 · 단지 · 번호)에 <b>사진 종류</b>를 더한다 —
     * 보고서에는 동영상을 싣지 않으므로 링크로 동영상을 받아 갈 길도 두지 않는다.
     */
    public Map<String, Object> readReviewPhoto(String username, String aptSeq, long fileId) {
        requireReviewFile();
        List<Map<String, Object>> rows = jdbc().queryForList(
                "select file_name, mime_type, file_size, content"
                        + "  from member.estate_review_file"
                        + " where file_id = ? and username = ? and apt_seq = ? and use_yn = 'y'"
                        + "   and kind = 'PHOTO'",
                fileId, username, aptSeq);
        if (rows.isEmpty()) {
            throw new EstateController.NotFoundException("NO_FILE", "사진을 찾을 수 없습니다.");
        }
        return rows.get(0);
    }

    /** 첨부 한 줄 설명. 사진이 여러 장 쌓이면 "이게 어디였지" 가 되어 한 줄이 필요하다. */
    private static final int CAPTION_MAX = 200;

    public Map<String, Object> setReviewFileCaption(
            String username, String aptSeq, long fileId, String caption) {
        requireReviewFile();
        if (!reviewExtraColumnsReady()) {
            throw new EstateController.NotReadyException(
                    "NO_CAPTION_COLUMN",
                    "사진 설명이 아직 준비되지 않았습니다(첨부 표에 칸을 더해야 합니다).");
        }
        String trimmed = caption == null ? "" : caption.trim();
        if (trimmed.length() > CAPTION_MAX) {
            throw new EstateController.BadRequestException(
                    "CAPTION_TOO_LONG", "사진 설명은 " + CAPTION_MAX + "자까지 쓸 수 있습니다.");
        }
        int changed = jdbc().update(
                "update member.estate_review_file set caption = ?"
                        + " where file_id = ? and username = ? and apt_seq = ? and use_yn = 'y'",
                StringUtils.hasText(trimmed) ? trimmed : null, fileId, username, aptSeq);
        if (changed == 0) {
            throw new EstateController.NotFoundException("NO_FILE", "첨부를 찾을 수 없습니다.");
        }
        return Map.of("file_id", fileId, "caption", trimmed);
    }

    /** 지우기는 소프트 삭제다(내업 사진과 같은 규칙). */
    public Map<String, Object> removeReviewFile(String username, String aptSeq, long fileId) {
        requireReviewFile();
        int removed = jdbc().update(
                "update member.estate_review_file set use_yn = 'n'"
                        + " where file_id = ? and username = ? and apt_seq = ? and use_yn = 'y'",
                fileId, username, aptSeq);
        if (removed == 0) {
            throw new EstateController.NotFoundException("NO_FILE", "첨부를 찾을 수 없습니다.");
        }
        return Map.of("file_id", fileId, "removed", removed);
    }

    private int countReviewFiles(String username, String aptSeq) {
        if (!reviewFileTableReady()) {
            return 0;
        }
        Integer found = jdbc().queryForObject(
                "select count(*) from member.estate_review_file"
                        + " where username = ? and apt_seq = ? and use_yn = 'y'",
                Integer.class, username, aptSeq);
        return found == null ? 0 : found;
    }

    /**
     * 파일 앞부분으로 실제 형식을 가린다. 이름·Content-Type 은 보내는 쪽이 정하는 값이라
     * 믿지 않는다.
     */
    private String sniffMime(byte[] b, String kind) {
        if ("PHOTO".equals(kind)) {
            if (b.length > 3 && (b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0xD8 && (b[2] & 0xFF) == 0xFF) {
                return "image/jpeg";
            }
            if (b.length > 8 && (b[0] & 0xFF) == 0x89 && b[1] == 'P' && b[2] == 'N' && b[3] == 'G') {
                return "image/png";
            }
            if (b.length > 12 && b[0] == 'R' && b[1] == 'I' && b[2] == 'F' && b[3] == 'F'
                    && b[8] == 'W' && b[9] == 'E' && b[10] == 'B' && b[11] == 'P') {
                return "image/webp";
            }
            return null;
        }
        // MP4 계열은 4바이트 뒤에 'ftyp' 가 온다. WebM(마트로스카)은 0x1A45DFA3 로 시작한다.
        if (b.length > 12 && b[4] == 'f' && b[5] == 't' && b[6] == 'y' && b[7] == 'p') {
            return "video/mp4";
        }
        if (b.length > 4 && (b[0] & 0xFF) == 0x1A && (b[1] & 0xFF) == 0x45
                && (b[2] & 0xFF) == 0xDF && (b[3] & 0xFF) == 0xA3) {
            return "video/webm";
        }
        return null;
    }

    // ── 내 정보 화면 ─────────────────────────────────────────────────────────

    /** 즐겨찾기·메모·최근 본 단지 개수와 "새 거래가 있는 단지" 수를 한 번에 센다. */
    public Map<String, Object> summary(String username) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("username", username);
        result.put("favorite_count", countFavorites(username));
        Integer notes = jdbc().queryForObject(
                "select count(*) from member.estate_note where username = ?", Integer.class, username);
        Integer recent = jdbc().queryForObject(
                "select count(*) from member.estate_recent where username = ?", Integer.class, username);
        result.put("note_count", notes == null ? 0 : notes);
        result.put("recent_count", recent == null ? 0 : recent);
        // 표가 아직 없으면 0 이다 — 여기서 오류를 내면 내 정보 화면 전체가 안 열린다
        int reviews = 0;
        if (reviewTableReady()) {
            Integer counted = jdbc().queryForObject(
                    "select count(*) from member.estate_review where username = ?",
                    Integer.class, username);
            reviews = counted == null ? 0 : counted;
        }
        result.put("review_count", reviews);

        int alerts = 0;
        int targets = 0;
        int targetHits = 0;
        for (Map<String, Object> row : listFavorites(username)) {
            long fresh = asLong(row.get("trade_new_count")) + asLong(row.get("rent_new_count"));
            if (fresh > 0) {
                alerts++;
            }
            if (row.get("target_amount") != null) {
                targets++;
                if (asLong(row.get("target_hit_count")) > 0) {
                    targetHits++;
                }
            }
        }
        result.put("alert_count", alerts);
        // 목표가를 정한 단지 수와 그중 닿은 단지 수(컬럼이 없으면 둘 다 0 이다)
        result.put("target_count", targets);
        result.put("target_hit_count", targetHits);
        return result;
    }

    private long asLong(Object value) {
        return value instanceof Number ? ((Number) value).longValue() : 0L;
    }

    /**
     * 단지 키 앞 5자리가 시군구 코드다 — 실거래 표에서 단지를 찾을 때 <b>반드시</b> 함께 건다
     * ({@code apt_seq} 단독 조회는 990만 행을 훑는다). {@code EstateService.sggCdOf} 와 같은 규칙이다.
     */
    private String sggCdOf(String aptSeq) {
        if (aptSeq == null || aptSeq.length() < 5) {
            throw new EstateController.BadRequestException("INVALID_APT_SEQ", "단지 키가 올바르지 않습니다.");
        }
        return aptSeq.substring(0, 5);
    }

    /** 즐겨찾기 여부만 빠르게 묻는다(단지 상세가 별 모양을 정할 때). */
    public List<String> favoriteKeys(String username) {
        List<Map<String, Object>> rows = jdbc().queryForList(
                "select apt_seq from member.estate_favorite where username = ?", username);
        List<String> keys = new ArrayList<>(rows.size());
        for (Map<String, Object> row : rows) {
            keys.add(String.valueOf(row.get("apt_seq")));
        }
        return keys;
    }
}
