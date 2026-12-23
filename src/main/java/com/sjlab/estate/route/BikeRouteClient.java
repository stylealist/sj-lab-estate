package com.sjlab.estate.route;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import com.sjlab.estate.integration.IntegrationMeter;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;

/**
 * 자전거 길(2026-12-17 사용자 요청: "자전거도 걷기 오른쪽에 추가해줘").
 *
 * <p>TMAP · 카카오 · 네이버 모두 자전거 길찾기 API 를 주지 않는다. OpenStreetMap 독일 지부(FOSSGIS)가 무료로 여는
 * <b>routing.openstreetmap.de 의 자전거 경로(OSRM)</b>를 서버가 중계한다 — 키가 없고, 국내 길도 나온다
 * (강남역 → 은마 4.3km · 18분 실측, 걷기는 57분). 자전거도로 · 차가 못 가는 길을 따라간다.
 *
 * <ul>
 *   <li><b>공정 사용 규칙이 있는 무료 서버다.</b> 그래서 같은 두 점은 10분 다시 묻지 않고(RouteService 의
 *       미리 담아 둔 값), 서버 전체 하루 2,000구간에서 멈춘다. 이름을 밝히는 User-Agent 를 단다.</li>
 *   <li>화면에 OpenStreetMap 출처를 적는다(데이터 라이선스 ODbL).</li>
 *   <li>시간은 그 서버의 자전거 속도(시속 15km 안팎) 기준이다.</li>
 * </ul>
 */
@Component
public class BikeRouteClient {

    private static final Logger log = LoggerFactory.getLogger(BikeRouteClient.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    static final int DAILY_LEGS = 2000;

    private final RestTemplate restTemplate;
    private final String url;
    private final AtomicInteger calls = new AtomicInteger();
    private volatile LocalDate callDay = LocalDate.now();
    private final IntegrationMeter meter;

    /** 관리자 페이지 "외부 연동" 탭의 이름(2026-12-23). */
    static final String METER_ID = "osm-bike";

    public BikeRouteClient(
            RestTemplateBuilder builder,
            @Value("${estate.bike.url:https://routing.openstreetmap.de/routed-bike/route/v1/driving}") String url,
            IntegrationMeter meter) {
        this.restTemplate = builder
                .setConnectTimeout(Duration.ofSeconds(3))
                .setReadTimeout(Duration.ofSeconds(10))
                .build();
        this.url = url;
        this.meter = meter;
        meter.register(METER_ID, "자전거 길(OSRM)", "OpenStreetMap · FOSSGIS",
                "자전거 길찾기(키 없음)", this::isConfigured, DAILY_LEGS);
    }

    public boolean isConfigured() {
        return url != null && !url.isBlank();
    }

    public TmapClient.Leg route(double fromLon, double fromLat, double toLon, double toLat) {
        // 우리 한도(DAILY_LIMIT)에 걸린 것은 부르지 않은 것이라 기록에서 빠진다
        return meter.track(METER_ID, () -> routeOnce(fromLon, fromLat, toLon, toLat));
    }

    private TmapClient.Leg routeOnce(double fromLon, double fromLat, double toLon, double toLat) {
        LocalDate today = LocalDate.now();
        if (!today.equals(callDay)) {
            callDay = today;
            calls.set(0);
        }
        if (calls.incrementAndGet() > DAILY_LEGS) {
            throw new TmapClient.TmapException("DAILY_LIMIT", "오늘 자전거 길찾기 한도를 다 썼습니다.");
        }
        String full = url + "/" + coord(fromLon) + "," + coord(fromLat) + ";" + coord(toLon) + "," + coord(toLat)
                + "?overview=full&geometries=geojson";
        HttpHeaders headers = new HttpHeaders();
        headers.set(HttpHeaders.USER_AGENT, "sj-lab-estate/1.0 (+https://sj-lab.co.kr)");
        String body;
        try {
            body = restTemplate.exchange(URI.create(full), HttpMethod.GET, new HttpEntity<>(headers), String.class).getBody();
        } catch (RestClientException e) {
            log.warn("자전거 길찾기 실패: {}", e.getClass().getSimpleName());
            throw new TmapClient.TmapException("UPSTREAM_ERROR", "자전거 길찾기가 응답하지 않습니다.");
        }
        return parse(body);
    }

    static TmapClient.Leg parse(String body) {
        JsonNode root;
        try {
            root = JSON.readTree(body == null ? "" : body);
        } catch (Exception e) {
            throw new TmapClient.TmapException("UPSTREAM_ERROR", "자전거 길찾기 응답을 읽지 못했습니다.");
        }
        JsonNode route = root == null ? null : root.path("routes").path(0);
        if (root == null || !"Ok".equals(root.path("code").asText()) || route == null || route.isMissingNode()) {
            throw new TmapClient.TmapException("NO_ROUTE", "자전거로 갈 길을 찾지 못했습니다.");
        }
        List<double[]> path = new ArrayList<>();
        for (JsonNode point : route.path("geometry").path("coordinates")) {
            if (point.size() >= 2) path.add(new double[] {point.get(0).asDouble(), point.get(1).asDouble()});
        }
        if (path.size() < 2) throw new TmapClient.TmapException("NO_ROUTE", "자전거로 갈 길을 찾지 못했습니다.");
        return new TmapClient.Leg(route.path("distance").asDouble(0), route.path("duration").asDouble(0), null, path);
    }

    private static String coord(double value) {
        return String.format(Locale.ROOT, "%.6f", value);
    }
}
