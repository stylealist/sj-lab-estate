package com.sjlab.estate.controller;

import com.sjlab.estate.auth.AuthClient;
import com.sjlab.estate.route.RouteService;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpHeaders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 임장 동선의 실제 길(2026-12-16) — {@code /estate/member/route/**}.
 *
 * <p><b>회원 경로 아래에 둔다.</b> 길찾기는 외부 서비스의 하루 한도를 쓰는 일이라, 로그인한
 * 사람만 부를 수 있게 해서 한도를 지킨다(로그인 없이 열면 누구나 두드려 한도를 다 쓸 수 있다).
 * 공개 API 에도 열지 않는다 — 같은 까닭이다.
 *
 * <p>{@code /status} 만 로그인 없이 부를 수 있다(화면이 "실제 길" 을 보여 줄지 먼저 정한다).
 */
@RestController
@RequestMapping("/member/route")
public class RouteController {

    private final RouteService routeService;
    private final AuthClient authClient;

    public RouteController(RouteService routeService, AuthClient authClient) {
        this.routeService = routeService;
        this.authClient = authClient;
    }

    @GetMapping("/status")
    public Map<String, Object> status() {
        return routeService.status();
    }

    /**
     * 출발지 찾기 — 역 · 주소 · 건물 이름. {@code lon}·{@code lat} 은 기준점(단지 좌표, 선택).
     * 응답 {@code {"items": [{"name", "address", "lon", "lat"}]}}.
     */
    @GetMapping("/places")
    public Map<String, Object> places(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String auth,
            @RequestParam("q") String q,
            @RequestParam(value = "lon", required = false) Double lon,
            @RequestParam(value = "lat", required = false) Double lat) {
        return routeService.searchPlaces(authClient.requireUsername(auth), q, lon, lat);
    }

    /** 지도에서 고른 점의 이름 · 주소 — 오른쪽 클릭 메뉴가 부른다. 응답 {@code {name, address, lon, lat}}. */
    @GetMapping("/address")
    public Map<String, Object> address(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String auth,
            @RequestParam("lon") Double lon,
            @RequestParam("lat") Double lat) {
        return routeService.addressOf(authClient.requireUsername(auth), lon, lat);
    }

    /**
     * 대중교통 경로(2026-12-17) — 본문 {@code {"from": {"lon", "lat"}, "to": {"lon", "lat"}}}.
     * 수도권 밖 · 키 없음 · 결과 없음은 200 + {@code ok:false} 로 답한다(화면이 다른 지도로 넘긴다).
     */
    @PostMapping("/transit")
    @SuppressWarnings("unchecked")
    public Map<String, Object> transit(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String auth,
            @RequestBody Map<String, Object> body) {
        String username = authClient.requireUsername(auth);
        Object from = body == null ? null : body.get("from");
        Object to = body == null ? null : body.get("to");
        if (!(from instanceof Map<?, ?>) || !(to instanceof Map<?, ?>)) {
            throw new EstateController.BadRequestException("MISSING_PARAMETER", "from · to 는 필수입니다.");
        }
        return routeService.transit(username, (Map<String, Object>) from, (Map<String, Object>) to);
    }

    /**
     * 본문: {@code {"mode": "walk"|"car"|"bike", "stops": [{"lon": .., "lat": ..}, ...]}} — 돌 순서대로.
     */
    @PostMapping
    @SuppressWarnings("unchecked")
    public Map<String, Object> route(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String auth,
            @RequestBody Map<String, Object> body) {
        String username = authClient.requireUsername(auth);
        Object mode = body == null ? null : body.get("mode");
        Object stops = body == null ? null : body.get("stops");
        if (!(stops instanceof List<?>)) {
            throw new EstateController.BadRequestException("MISSING_PARAMETER", "stops 는 필수입니다.");
        }
        return routeService.route(
                username,
                mode == null ? "" : String.valueOf(mode),
                (List<Map<String, Object>>) stops);
    }
}
