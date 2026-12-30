package com.sjlab.estate.controller;

import com.sjlab.estate.auth.AuthClient;
import com.sjlab.estate.service.MemberService;
import com.sjlab.estate.service.ReportShareService;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

/**
 * 로그인한 사람의 것 — <b>즐겨찾기 · 최근 본 단지 · 메모 · 내 정보</b>.
 *
 * <p>외부 경로는 {@code /estate/member/...} 다(context-path 가 {@code /estate}).
 *
 * <p><b>이 컨트롤러만 쓰기를 한다.</b> 실거래 조회는 종전대로 읽기 전용이고, 여기는
 * {@code member} 스키마에만 쓰는 별도 커넥션을 쓴다.
 *
 * <p><b>누구인지는 토큰으로만 정한다</b> — 요청 본문이나 쿼리의 계정 이름을 믿지 않는다.
 * 그랬다면 남의 즐겨찾기를 아무나 읽고 고칠 수 있다. 확인은 로그인 서버에 위임한다.
 *
 * <p>{@code /status} 만 로그인 없이 부를 수 있다 — 화면이 "이 기능을 보여 줄지" 를 먼저
 * 판단해야 하기 때문이다(표가 아직 없으면 단추 자체를 숨긴다).
 */
@RestController
@RequestMapping("/member")
public class MemberController {

    private final MemberService memberService;
    private final AuthClient authClient;
    private final ReportShareService shareService;

    public MemberController(
            MemberService memberService, AuthClient authClient, ReportShareService shareService) {
        this.memberService = memberService;
        this.authClient = authClient;
        this.shareService = shareService;
    }

    /** 회원 기능을 쓸 수 있는 상태인지. 로그인 없이 부를 수 있다. */
    @GetMapping("/status")
    public Map<String, Object> status() {
        Map<String, Object> result = new java.util.LinkedHashMap<>(memberService.status());
        /*
          보고서 공유(2026-12-30, `db/estate/estate_member_report_share.sql`). 표가 또 하나라 따로 알린다 —
          없으면 화면이 "링크로 공유" 버튼과 공유 탭만 숨긴다.
        */
        result.put("share_ready", Boolean.TRUE.equals(result.get("ready")) && shareService.ready());
        return result;
    }

    /** 내 정보 — 계정과 담아 둔 것들의 개수, 새 거래가 있는 단지 수. */
    @GetMapping("/me")
    public Map<String, Object> me(@RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String auth) {
        return memberService.summary(authClient.requireUsername(auth));
    }

    // ── 즐겨찾기 ─────────────────────────────────────────────────────────────

    @GetMapping("/favorites")
    public Map<String, Object> favorites(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String auth) {
        List<Map<String, Object>> items = memberService.listFavorites(authClient.requireUsername(auth));
        // 목록 응답은 이 서비스의 다른 곳과 같게 {"items": [...]} 다.
        return Map.of("items", items);
    }

    /** 즐겨찾기 키만 — 화면이 별 모양을 정할 때 쓴다(목록 전체를 받을 필요가 없다). */
    @GetMapping("/favorites/keys")
    public Map<String, Object> favoriteKeys(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String auth) {
        return Map.of("items", memberService.favoriteKeys(authClient.requireUsername(auth)));
    }

    @PostMapping("/favorites/{aptSeq}")
    public Map<String, Object> addFavorite(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String auth,
            @PathVariable String aptSeq,
            @RequestBody(required = false) Map<String, Object> body) {
        return memberService.addFavorite(
                authClient.requireUsername(auth),
                text(body, "property_type", "apt"),
                aptSeq,
                text(body, "umd_nm", null),
                text(body, "apt_nm", null));
    }

    @DeleteMapping("/favorites/{aptSeq}")
    public Map<String, Object> removeFavorite(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String auth,
            @PathVariable String aptSeq) {
        return memberService.removeFavorite(authClient.requireUsername(auth), aptSeq);
    }

    /**
     * 목표가를 정해 둔 관심 단지만 — 지도·팝업의 🔔 표시용(2026-11-25).
     *
     * <p>목록 전체(`/favorites`)는 단지마다 거래를 세는 무거운 질의라 화면을 열 때마다 부를 수
     * 없다. 이쪽은 <b>목표가를 정한 단지만</b> 보므로, 하나도 안 정했으면 행이 0개라 그 집계가
     * 아예 돌지 않는다.
     */
    @GetMapping("/favorites/targets")
    public Map<String, Object> favoriteTargets(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String auth) {
        return Map.of("items", memberService.listTargets(authClient.requireUsername(auth)));
    }

    /**
     * 목표가를 정하거나 고친다. <b>금액을 비우면 지운다</b>(메모와 같은 규칙).
     *
     * <p>본문: {@code {amount, kind, dir, pyeong}} — 금액은 <b>만원</b> 단위(이 서비스 공통),
     * {@code kind} 는 {@code trade}·{@code jeonse}, {@code dir} 는 {@code below}·{@code above},
     * {@code pyeong} 은 분양 평형(비우면 모든 평형).
     */
    @PutMapping("/favorites/{aptSeq}/target")
    public Map<String, Object> setTarget(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String auth,
            @PathVariable String aptSeq,
            @RequestBody(required = false) Map<String, Object> body) {
        return memberService.setTarget(
                authClient.requireUsername(auth),
                aptSeq,
                number(body, "amount"),
                text(body, "kind", null),
                text(body, "dir", null),
                number(body, "pyeong"));
    }

    @DeleteMapping("/favorites/{aptSeq}/target")
    public Map<String, Object> clearTarget(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String auth,
            @PathVariable String aptSeq) {
        return memberService.setTarget(authClient.requireUsername(auth), aptSeq, null, null, null, null);
    }

    /** "새 거래" 표시를 지운다(그 단지를 열어 봤다는 뜻). */
    @PostMapping("/favorites/{aptSeq}/seen")
    public Map<String, Object> markSeen(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String auth,
            @PathVariable String aptSeq) {
        return memberService.markSeen(authClient.requireUsername(auth), aptSeq);
    }

    // ── 최근 본 단지 ─────────────────────────────────────────────────────────

    @GetMapping("/recent")
    public Map<String, Object> recent(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String auth) {
        return Map.of("items", memberService.listRecent(authClient.requireUsername(auth)));
    }

    /**
     * 단지를 봤다고 알린다. <b>로그인하지 않았으면 조용히 넘어간다</b>(204) — 단지를 열 때마다
     * 부르는 것이라, 로그인 안 한 사람에게 401 을 던지면 화면에 오류가 깜빡인다.
     */
    @PostMapping("/recent/{aptSeq}")
    public Map<String, Object> touchRecent(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String auth,
            @PathVariable String aptSeq,
            @RequestBody(required = false) Map<String, Object> body) {
        if (auth == null || auth.isBlank()) {
            return Map.of("saved", false, "reason", "LOGIN_REQUIRED");
        }
        memberService.touchRecent(
                authClient.requireUsername(auth),
                text(body, "property_type", "apt"),
                aptSeq,
                text(body, "umd_nm", null),
                text(body, "apt_nm", null));
        return Map.of("saved", true);
    }

    @DeleteMapping("/recent")
    public Map<String, Object> clearRecent(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String auth) {
        return memberService.clearRecent(authClient.requireUsername(auth));
    }

    // ── 메모 ─────────────────────────────────────────────────────────────────

    @GetMapping("/notes")
    public Map<String, Object> notes(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String auth) {
        return Map.of("items", memberService.listNotes(authClient.requireUsername(auth)));
    }

    @GetMapping("/notes/{aptSeq}")
    public Map<String, Object> note(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String auth,
            @PathVariable String aptSeq) {
        return memberService.getNote(authClient.requireUsername(auth), aptSeq);
    }

    /** 빈 내용으로 저장하면 지운다 — 사람들은 "삭제" 를 따로 찾지 않는다. */
    @PutMapping("/notes/{aptSeq}")
    public Map<String, Object> saveNote(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String auth,
            @PathVariable String aptSeq,
            @RequestBody(required = false) Map<String, Object> body) {
        return memberService.saveNote(
                authClient.requireUsername(auth),
                text(body, "property_type", "apt"),
                aptSeq,
                text(body, "note", ""));
    }

    @DeleteMapping("/notes/{aptSeq}")
    public Map<String, Object> deleteNote(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String auth,
            @PathVariable String aptSeq) {
        return memberService.saveNote(authClient.requireUsername(auth), "apt", aptSeq, "");
    }

    // ── 임장 체크리스트 ──────────────────────────────────────────────────────

    /**
     * 내가 점수 매긴 단지 전부. <b>비교 창도 이것을 쓴다</b> — 단지마다 따로 묻지 않고
     * 한 번 받아 화면이 단지 키로 찾아 쓴다.
     */
    @GetMapping("/reviews")
    public Map<String, Object> reviews(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String auth) {
        return Map.of("items", memberService.listReviews(authClient.requireUsername(auth)));
    }

    @GetMapping("/reviews/{aptSeq}")
    public Map<String, Object> review(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String auth,
            @PathVariable String aptSeq) {
        return memberService.getReview(authClient.requireUsername(auth), aptSeq);
    }

    /** 점수·방문일·한 줄평을 모두 비우고 저장하면 지운다(메모와 같은 규칙). */
    @PutMapping("/reviews/{aptSeq}")
    public Map<String, Object> saveReview(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String auth,
            @PathVariable String aptSeq,
            @RequestBody(required = false) Map<String, Object> body) {
        return memberService.saveReview(
                authClient.requireUsername(auth),
                text(body, "property_type", "apt"),
                aptSeq,
                body);
    }

    @DeleteMapping("/reviews/{aptSeq}")
    public Map<String, Object> deleteReview(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String auth,
            @PathVariable String aptSeq) {
        return memberService.deleteReview(authClient.requireUsername(auth), aptSeq);
    }

    // ── 임장 계획 ────────────────────────────────────────────────────────────

    /**
     * 가 볼 단지 목록. <b>가까운 날 먼저</b>다.
     *
     * @param status {@code PLANNED}·{@code DONE}·{@code CANCELED} 중 하나(없으면 전부)
     * @param from   그 날짜부터(폰의 "오늘 갈 곳" 이 오늘을 넣어 부른다)
     */
    @GetMapping("/plans")
    public Map<String, Object> plans(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String auth,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String from) {
        return Map.of(
                "items",
                memberService.listPlans(authClient.requireUsername(auth), status, from));
    }

    /** 같은 단지·같은 날이면 덮어쓴다(계획을 하나 더 만들지 않는다). */
    @PostMapping("/plans/{aptSeq}")
    public Map<String, Object> savePlan(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String auth,
            @PathVariable String aptSeq,
            @RequestBody(required = false) Map<String, Object> body) {
        return memberService.savePlan(
                authClient.requireUsername(auth),
                text(body, "property_type", "apt"),
                aptSeq,
                body);
    }

    /** 임장 날 카카오톡 알림만 켠다·끈다. 날짜·메모·상태는 그대로 둔다. */
    @PutMapping("/plans/{planId}/notify")
    public Map<String, Object> setPlanNotify(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String auth,
            @PathVariable long planId,
            @RequestBody(required = false) Map<String, Object> body) {
        if (body == null || !body.containsKey("notify_kakao")) {
            throw new EstateController.BadRequestException("MISSING_NOTIFY", "알림을 켤지 알려 주세요.");
        }
        Object raw = body.get("notify_kakao");
        boolean on = raw instanceof Boolean flag
                ? flag
                : raw != null && "true".equalsIgnoreCase(String.valueOf(raw).trim());
        return memberService.setPlanNotify(authClient.requireUsername(auth), planId, on);
    }

    /** 다녀옴·취소·되돌리기. 날짜·메모는 건드리지 않는다. */
    @PutMapping("/plans/{planId}/status")
    public Map<String, Object> updatePlanStatus(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String auth,
            @PathVariable long planId,
            @RequestBody(required = false) Map<String, Object> body) {
        return memberService.updatePlanStatus(authClient.requireUsername(auth), planId, body);
    }

    @DeleteMapping("/plans/{planId}")
    public Map<String, Object> deletePlan(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String auth,
            @PathVariable long planId) {
        return memberService.deletePlan(authClient.requireUsername(auth), planId);
    }

    // ── 임장 사진·동영상 ─────────────────────────────────────────────────────

    /**
     * 첨부 올리기. {@code multipart/form-data} 로 {@code file}(필수)·{@code kind}
     * ({@code PHOTO}/{@code VIDEO})를 받는다.
     *
     * <p>확장자·Content-Type 은 믿지 않고 <b>서비스가 파일 앞부분을 본다</b>.
     */
    @PostMapping("/reviews/{aptSeq}/files")
    public ResponseEntity<Map<String, Object>> addReviewFile(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String auth,
            @PathVariable String aptSeq,
            @RequestParam("kind") String kind,
            @RequestParam("file") MultipartFile file) {
        if (file == null || file.isEmpty()) {
            throw new EstateController.BadRequestException("EMPTY_FILE", "파일이 비어 있습니다.");
        }
        byte[] bytes;
        try {
            bytes = file.getBytes();
        } catch (IOException e) {
            throw new EstateController.BadRequestException("READ_FAILED", "파일을 읽지 못했습니다.");
        }
        Map<String, Object> saved = memberService.addReviewFile(
                authClient.requireUsername(auth), aptSeq, kind, file.getOriginalFilename(), bytes);
        return ResponseEntity.status(HttpStatus.CREATED).body(saved);
    }

    @GetMapping("/reviews/{aptSeq}/files")
    public Map<String, Object> reviewFiles(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String auth,
            @PathVariable String aptSeq) {
        return Map.of("items", memberService.listReviewFiles(authClient.requireUsername(auth), aptSeq));
    }

    /**
     * 첨부 내용. <b>캐시하지 않는다</b> — 개인 기록이라 공용 프록시에 남으면 안 된다
     * (내업 사진은 공용 데이터라 캐시하지만 여기는 다르다).
     */
    @GetMapping("/reviews/{aptSeq}/files/{fileId}")
    public ResponseEntity<byte[]> reviewFile(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String auth,
            @PathVariable String aptSeq,
            @PathVariable long fileId) {
        Map<String, Object> row =
                memberService.readReviewFile(authClient.requireUsername(auth), aptSeq, fileId);
        byte[] content = (byte[]) row.get("content");
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_TYPE, String.valueOf(row.get("mime_type")))
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .header(HttpHeaders.CONTENT_LENGTH, String.valueOf(content.length))
                .body(content);
    }

    /** 첨부 한 줄 설명. 비워 저장하면 지운다(메모와 같은 규칙). */
    @PutMapping("/reviews/{aptSeq}/files/{fileId}")
    public Map<String, Object> setReviewFileCaption(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String auth,
            @PathVariable String aptSeq,
            @PathVariable long fileId,
            @RequestBody(required = false) Map<String, Object> body) {
        return memberService.setReviewFileCaption(
                authClient.requireUsername(auth), aptSeq, fileId, text(body, "caption", ""));
    }

    @DeleteMapping("/reviews/{aptSeq}/files/{fileId}")
    public Map<String, Object> deleteReviewFile(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String auth,
            @PathVariable String aptSeq,
            @PathVariable long fileId) {
        return memberService.removeReviewFile(authClient.requireUsername(auth), aptSeq, fileId);
    }

    /**
     * 본문에서 숫자를 꺼낸다. <b>화면이 문자열로 보내도 받는다</b> — 입력칸 값은 문자열이라
     * 숫자로 바꾸는 것을 깜빡하면 조용히 null 이 되어 "지우기" 로 동작한다(찾기 어려운 버그다).
     * 숫자로 읽을 수 없으면 400 으로 분명히 알린다.
     */
    private Integer number(Map<String, Object> body, String key) {
        if (body == null) {
            return null;
        }
        Object value = body.get(key);
        if (value == null) {
            return null;
        }
        if (value instanceof Number) {
            return ((Number) value).intValue();
        }
        String text = String.valueOf(value).trim().replace(",", "");
        if (text.isEmpty()) {
            return null;
        }
        try {
            return (int) Math.round(Double.parseDouble(text));
        } catch (NumberFormatException e) {
            throw new EstateController.BadRequestException(
                    "INVALID_NUMBER", "숫자로 읽을 수 없는 값입니다: " + key);
        }
    }

    private String text(Map<String, Object> body, String key, String fallback) {
        if (body == null) {
            return fallback;
        }
        Object value = body.get(key);
        return value == null ? fallback : String.valueOf(value);
    }
}
