package com.sjlab.estate.controller;

import com.sjlab.estate.auth.AuthClient;
import com.sjlab.estate.service.ReportShareService;
import java.util.Map;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/**
 * <b>임장 보고서 같이 보기</b>(2026-12-30).
 *
 * <p>둘로 나뉜다.
 * <ul>
 *   <li>{@code /member/shares} — 주인이 링크를 만들고 · 보고 · 끈다. 로그인이 필요하다.</li>
 *   <li>{@code /share/{token}} — 링크를 받은 사람이 본다. <b>로그인 없이</b> 부른다.
 *       링크 값(32자 난수)이 곧 열쇠다.</li>
 * </ul>
 *
 * <p>링크로 보는 응답은 모두 {@code Cache-Control: no-store} 다. 끈 링크가 공용 프록시나
 * 브라우저에 남아 계속 보이면 끈 뜻이 없다.
 *
 * <p>공개 API(`sj-lab-openapi`)에는 열지 않는다 — 한 사람의 임장 기록이다
 * (`sj-lab/scripts/check-feature-sync.py` 의 제외 목록).
 */
@RestController
public class ShareController {

    private final ReportShareService shareService;
    private final AuthClient authClient;

    public ShareController(ReportShareService shareService, AuthClient authClient) {
        this.shareService = shareService;
        this.authClient = authClient;
    }

    // ── 주인 ─────────────────────────────────────────────────────────────────

    @PostMapping("/member/shares")
    public ResponseEntity<Map<String, Object>> create(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String auth,
            @RequestBody(required = false) Map<String, Object> body) {
        Map<String, Object> created = shareService.create(authClient.requireUsername(auth), body);
        return ResponseEntity.status(HttpStatus.CREATED).body(created);
    }

    @GetMapping("/member/shares")
    public Map<String, Object> list(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String auth) {
        return Map.of("items", shareService.list(authClient.requireUsername(auth)));
    }

    @DeleteMapping("/member/shares/{shareId}")
    public Map<String, Object> revoke(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String auth,
            @PathVariable long shareId) {
        return shareService.revoke(authClient.requireUsername(auth), shareId);
    }

    // ── 링크를 받은 사람(로그인 없음) ────────────────────────────────────────

    @GetMapping("/share/{token}")
    public ResponseEntity<Map<String, Object>> open(@PathVariable String token) {
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .body(shareService.open(token));
    }

    @GetMapping("/share/{token}/files/{aptSeq}/{fileId}")
    public ResponseEntity<byte[]> photo(
            @PathVariable String token, @PathVariable String aptSeq, @PathVariable long fileId) {
        Map<String, Object> row = shareService.photo(token, aptSeq, fileId);
        byte[] content = (byte[]) row.get("content");
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_TYPE, String.valueOf(row.get("mime_type")))
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .header(HttpHeaders.CONTENT_LENGTH, String.valueOf(content.length))
                .body(content);
    }
}
