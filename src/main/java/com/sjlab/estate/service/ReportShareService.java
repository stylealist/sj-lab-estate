package com.sjlab.estate.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sjlab.estate.controller.EstateController;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

/**
 * <b>임장 보고서 같이 보기</b>(2026-12-30) — 링크 하나로 보고서를 남에게 보여 준다.
 *
 * <p>보고서는 PDF 로 저장해 파일을 건네야만 보여 줄 수 있었다. 같이 집을 보러 다니는 가족 ·
 * 친구는 sj-lab 계정이 없는 경우가 많다. 그래서 <b>링크가 있는 누구나 로그인 없이</b> 본다
 * (사용자 결정: 사진 · 중개사 · 메모까지 모두, 끌 때까지 열어 둠).
 *
 * <ul>
 *   <li><b>기록을 복사하지 않는다.</b> 표에는 주인과 담은 단지 목록만 있고, 링크를 열 때마다
 *       주인의 지금 기록을 {@link MemberService#getReview} 로 읽는다. 그래서 고치면 바로 반영되고
 *       지우면 빠진다. 보고서와 같은 값을 쓰므로 두 화면이 어긋나지 않는다.</li>
 *   <li><b>링크 값은 24바이트 난수</b>(32자)다. 짐작해서 맞힐 수 없다. 주인이 목록에서 다시
 *       복사할 수 있어야 해서 원문으로 둔다(공개 API 키의 원문 칸과 같은 판단).</li>
 *   <li><b>사진은 그 링크에 담긴 단지의 사진만</b> 내려준다. 주인 · 단지 · 사진 종류를 모두
 *       조건에 넣는다 — 번호만 보면 번호를 바꿔 가며 남의 사진을 받아 갈 수 있다.
 *       동영상은 보고서에 싣지 않으므로 내려주지 않는다.</li>
 *   <li><b>끄면 다시 켜지 않는다.</b> 다시 나누려면 새 링크를 만든다 — 끈 주소가 되살아나면
 *       끈 뜻이 없어진다.</li>
 *   <li><b>표가 없으면 오류가 아니라 꺼진 기능이다</b>(다른 회원 표와 같은 규칙).
 *       60초마다 다시 확인해 스크립트를 실행하면 재기동 없이 켜진다.</li>
 * </ul>
 */
@Service
public class ReportShareService {

    private static final Logger log = LoggerFactory.getLogger(ReportShareService.class);

    private static final long PROBE_TTL_MS = 60_000L;
    /** 한 보고서에 담는 단지 수. 비교 창이 고를 수 있는 최대(4)와 같다. */
    static final int ITEMS_MAX = 4;
    /** 한 사람이 켜 둘 수 있는 링크 수. 끈 링크는 세지 않는다. */
    static final int ACTIVE_MAX = 50;
    private static final int TITLE_MAX = 100;
    private static final Pattern TOKEN = Pattern.compile("^[A-Za-z0-9_-]{32}$");
    private static final Pattern APT_SEQ = Pattern.compile("^[0-9A-Za-z_-]{3,40}$");
    /** 머리말 글 칸. 화면이 들고 있던 값이라 길이만 막는다. */
    private static final Map<String, Integer> ITEM_TEXT = Map.of(
            "property_type", 10, "apt_nm", 100, "sgg_nm", 40, "umd_nm", 40, "jibun", 40, "build_year", 8);

    private final ObjectProvider<JdbcTemplate> jdbcProvider;
    private final MemberService memberService;
    private final ObjectMapper objectMapper;
    private final SecureRandom random = new SecureRandom();

    private volatile boolean tableReady = false;
    private volatile long probedAt = 0L;

    public ReportShareService(
            @Qualifier("memberJdbcTemplate") ObjectProvider<JdbcTemplate> jdbcProvider,
            MemberService memberService,
            ObjectMapper objectMapper) {
        this.jdbcProvider = jdbcProvider;
        this.memberService = memberService;
        this.objectMapper = objectMapper;
    }

    // ── 준비 상태 ────────────────────────────────────────────────────────────

    /** 공유를 쓸 수 있는지. `GET /member/status` 의 `share_ready` 로 화면에 알린다. */
    public boolean ready() {
        if (tableReady) {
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
                            + " where table_schema = 'member' and table_name = 'estate_report_share'",
                    Integer.class);
            tableReady = found != null && found == 1;
        } catch (RuntimeException e) {
            log.info("공유 표 확인 실패: {}", e.getClass().getSimpleName());
            tableReady = false;
        }
        return tableReady;
    }

    private JdbcTemplate jdbc() {
        JdbcTemplate jdbcTemplate = jdbcProvider.getIfAvailable();
        if (jdbcTemplate == null) {
            throw new EstateController.NotReadyException(
                    "NOT_CONFIGURED", "DB 접속 정보가 없어 공유 기능을 쓸 수 없습니다.");
        }
        if (!ready()) {
            throw new EstateController.NotReadyException(
                    "NO_SHARE_TABLE", "보고서 공유가 아직 준비되지 않았습니다.");
        }
        return jdbcTemplate;
    }

    // ── 주인이 하는 일 ───────────────────────────────────────────────────────

    /**
     * 링크를 만든다.
     *
     * @param body {@code {title, items:[{apt_seq, property_type, apt_nm, sgg_nm, umd_nm, jibun, build_year}]}}
     */
    public Map<String, Object> create(String username, Map<String, Object> body) {
        List<Map<String, Object>> items = readItems(body);
        String title = readTitle(body);
        JdbcTemplate jdbcTemplate = jdbc();
        Integer active = jdbcTemplate.queryForObject(
                "select count(*) from member.estate_report_share where username = ? and revoked_at is null",
                Integer.class, username);
        if (active != null && active >= ACTIVE_MAX) {
            throw new EstateController.BadRequestException(
                    "TOO_MANY_SHARES",
                    "켜 둔 공유 링크가 " + ACTIVE_MAX + "개입니다. 내 임장 노트의 공유 탭에서 안 쓰는 링크를 꺼 주세요.");
        }
        String token = newToken();
        String json;
        try {
            json = objectMapper.writeValueAsString(items);
        } catch (JsonProcessingException e) {
            throw new EstateController.BadRequestException("INVALID_ITEMS", "담을 단지를 읽지 못했습니다.");
        }
        jdbcTemplate.update(
                "insert into member.estate_report_share (share_token, username, title, items)"
                        + " values (?, ?, ?, ?::jsonb)",
                token, username, title, json);
        return getOwned(username, token);
    }

    /** 내가 켜 둔 링크(최근 것부터). 끈 링크는 보이지 않는다. */
    public List<Map<String, Object>> list(String username) {
        List<Map<String, Object>> rows = jdbc().queryForList(
                "select share_id, share_token, title, items::text as items, view_count,"
                        + "       to_char(last_view_at, 'YYYY-MM-DD HH24:MI') as last_view_at,"
                        + "       to_char(reg_date, 'YYYY-MM-DD HH24:MI') as reg_date"
                        + "  from member.estate_report_share"
                        + " where username = ? and revoked_at is null"
                        + " order by reg_date desc"
                        + " limit " + ACTIVE_MAX,
                username);
        rows.forEach(this::parseItems);
        return rows;
    }

    /** 링크를 끈다. 내 것이 아니거나 이미 꺼졌으면 404. */
    public Map<String, Object> revoke(String username, long shareId) {
        int changed = jdbc().update(
                "update member.estate_report_share set revoked_at = now()"
                        + " where share_id = ? and username = ? and revoked_at is null",
                shareId, username);
        if (changed == 0) {
            throw new EstateController.NotFoundException("NO_SHARE", "공유 링크를 찾을 수 없습니다.");
        }
        return Map.of("share_id", shareId, "revoked", true);
    }

    private Map<String, Object> getOwned(String username, String token) {
        List<Map<String, Object>> rows = jdbc().queryForList(
                "select share_id, share_token, title, items::text as items, view_count,"
                        + "       to_char(last_view_at, 'YYYY-MM-DD HH24:MI') as last_view_at,"
                        + "       to_char(reg_date, 'YYYY-MM-DD HH24:MI') as reg_date"
                        + "  from member.estate_report_share where share_token = ? and username = ?",
                token, username);
        if (rows.isEmpty()) {
            throw new EstateController.NotFoundException("NO_SHARE", "공유 링크를 찾을 수 없습니다.");
        }
        Map<String, Object> row = rows.get(0);
        parseItems(row);
        return row;
    }

    // ── 링크를 받은 사람이 하는 일(로그인 없음) ─────────────────────────────

    /**
     * 링크로 보고서를 연다. 주인 아이디는 내보내지 않는다.
     *
     * <p>단지마다 주인의 지금 기록(점수 · 한 줄평 · 매물 · 사진 목록)과 메모를 붙인다.
     * 한 단지를 못 읽어도 나머지는 보낸다(보고서 묶음과 같은 규칙).
     */
    public Map<String, Object> open(String token) {
        Map<String, Object> share = findActive(token);
        String owner = String.valueOf(share.get("username"));
        List<Map<String, Object>> parts = new ArrayList<>();
        for (Map<String, Object> item : itemsOf(share)) {
            String aptSeq = String.valueOf(item.get("apt_seq"));
            Map<String, Object> part = new LinkedHashMap<>();
            part.put("complex", item);
            try {
                Map<String, Object> review = new LinkedHashMap<>(memberService.getReview(owner, aptSeq));
                // 동영상은 보고서에 싣지 않는다 — 목록에서도 사진만 남기고 개수만 따로 알린다
                List<Map<String, Object>> files = asList(review.remove("files"));
                List<Map<String, Object>> photos = new ArrayList<>();
                int videos = 0;
                for (Map<String, Object> file : files) {
                    if ("PHOTO".equals(file.get("kind"))) {
                        Map<String, Object> photo = new LinkedHashMap<>();
                        photo.put("file_id", file.get("file_id"));
                        photo.put("caption", file.get("caption"));
                        photos.add(photo);
                    } else {
                        videos++;
                    }
                }
                part.put("review", Boolean.TRUE.equals(review.get("saved")) ? review : null);
                part.put("photos", photos);
                part.put("video_count", videos);
            } catch (RuntimeException e) {
                log.info("공유 보고서 기록 읽기 실패: {}", e.getClass().getSimpleName());
                part.put("review", null);
                part.put("photos", List.of());
                part.put("video_count", 0);
            }
            try {
                Object note = memberService.getNote(owner, aptSeq).get("note");
                part.put("note", StringUtils.hasText(note == null ? null : String.valueOf(note)) ? note : null);
            } catch (RuntimeException e) {
                part.put("note", null);
            }
            parts.add(part);
        }
        // 몇 번 열렸는지만 센다. 누가 열었는지는 남기지 않는다
        try {
            jdbc().update(
                    "update member.estate_report_share set view_count = view_count + 1, last_view_at = now()"
                            + " where share_id = ?",
                    share.get("share_id"));
        } catch (RuntimeException e) {
            log.info("공유 열람 수 갱신 실패: {}", e.getClass().getSimpleName());
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("title", share.get("title"));
        result.put("shared_at", share.get("reg_date"));
        result.put("parts", parts);
        return result;
    }

    /** 링크에 담긴 단지의 사진 하나. 그 밖의 단지 · 동영상은 404 다. */
    public Map<String, Object> photo(String token, String aptSeq, long fileId) {
        Map<String, Object> share = findActive(token);
        boolean inShare = itemsOf(share).stream().anyMatch(item -> aptSeq.equals(item.get("apt_seq")));
        if (!inShare) {
            throw new EstateController.NotFoundException("NO_FILE", "사진을 찾을 수 없습니다.");
        }
        return memberService.readReviewPhoto(String.valueOf(share.get("username")), aptSeq, fileId);
    }

    private Map<String, Object> findActive(String token) {
        if (token == null || !TOKEN.matcher(token).matches()) {
            throw new EstateController.NotFoundException("NO_SHARE", "공유 링크를 찾을 수 없습니다.");
        }
        List<Map<String, Object>> rows = jdbc().queryForList(
                "select share_id, username, title, items::text as items, revoked_at,"
                        + "       to_char(reg_date, 'YYYY-MM-DD') as reg_date"
                        + "  from member.estate_report_share where share_token = ?",
                token);
        if (rows.isEmpty()) {
            throw new EstateController.NotFoundException("NO_SHARE", "공유 링크를 찾을 수 없습니다.");
        }
        Map<String, Object> row = rows.get(0);
        if (row.get("revoked_at") != null) {
            throw new EstateController.NotFoundException(
                    "SHARE_REVOKED", "보낸 사람이 이 링크를 껐습니다. 새 링크를 받아 주세요.");
        }
        return row;
    }

    // ── 값 읽기 ──────────────────────────────────────────────────────────────

    /** 본문의 단지 목록. 같은 단지는 한 번만, 1 ~ 4곳. */
    static List<Map<String, Object>> readItems(Map<String, Object> body) {
        Object raw = body == null ? null : body.get("items");
        if (!(raw instanceof List<?> list) || list.isEmpty()) {
            throw new EstateController.BadRequestException("NO_ITEMS", "공유할 단지를 골라 주세요.");
        }
        List<Map<String, Object>> out = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (Object element : list) {
            if (!(element instanceof Map<?, ?> map)) {
                throw new EstateController.BadRequestException("INVALID_ITEMS", "담을 단지를 읽지 못했습니다.");
            }
            Object seq = map.get("apt_seq");
            String aptSeq = seq == null ? "" : String.valueOf(seq).trim();
            if (!APT_SEQ.matcher(aptSeq).matches()) {
                throw new EstateController.BadRequestException("INVALID_APT_SEQ", "단지 키가 올바르지 않습니다.");
            }
            if (!seen.add(aptSeq)) {
                continue;
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("apt_seq", aptSeq);
            for (Map.Entry<String, Integer> field : ITEM_TEXT.entrySet()) {
                Object value = map.get(field.getKey());
                String text = value == null ? null : String.valueOf(value).trim();
                if (!StringUtils.hasText(text)) {
                    continue;
                }
                item.put(field.getKey(), text.length() > field.getValue() ? text.substring(0, field.getValue()) : text);
            }
            out.add(item);
        }
        if (out.size() > ITEMS_MAX) {
            throw new EstateController.BadRequestException(
                    "TOO_MANY_ITEMS", "한 보고서에는 " + ITEMS_MAX + "곳까지 담습니다.");
        }
        return out;
    }

    static String readTitle(Map<String, Object> body) {
        Object raw = body == null ? null : body.get("title");
        String title = raw == null ? "" : String.valueOf(raw).trim();
        if (title.length() > TITLE_MAX) {
            throw new EstateController.BadRequestException(
                    "TITLE_TOO_LONG", "제목은 " + TITLE_MAX + "자까지 쓸 수 있습니다.");
        }
        return StringUtils.hasText(title) ? title : null;
    }

    private String newToken() {
        byte[] bytes = new byte[24];
        random.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private void parseItems(Map<String, Object> row) {
        row.put("items", parseJson(row.get("items")));
    }

    private List<Map<String, Object>> itemsOf(Map<String, Object> row) {
        return parseJson(row.get("items"));
    }

    private List<Map<String, Object>> parseJson(Object raw) {
        if (raw instanceof List<?>) {
            return asList(raw);
        }
        try {
            return objectMapper.readValue(String.valueOf(raw), new TypeReference<List<Map<String, Object>>>() {});
        } catch (JsonProcessingException e) {
            return new ArrayList<>();
        }
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> asList(Object raw) {
        return raw instanceof List<?> list ? (List<Map<String, Object>>) list : new ArrayList<>();
    }
}
