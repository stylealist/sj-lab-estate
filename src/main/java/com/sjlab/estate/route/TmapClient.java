package com.sjlab.estate.route;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;

/**
 * TMAP(SK open API) 길찾기를 부르는 유일한 곳 — <b>걷기 · 차</b> 두 가지다(2026-12-16).
 *
 * <p><b>왜 서버가 대신 부르는가.</b> 키를 화면 코드에 넣으면 이 저장소가 public 이라 누구나
 * 가져다 쓸 수 있고, 하루 무료 한도(걷기 1,000건)를 남이 써 버린다. 그래서 키는 환경변수
 * ({@code TMAP_APP_KEY})로만 받고, 화면은 로그인한 상태로 이 서비스를 부른다.
 *
 * <p><b>키가 없으면 이 기능만 꺼진다.</b> {@link #isConfigured()} 가 false 면 화면이 지금처럼
 * 직선거리로 보여 준다(카카오 키와 같은 규칙). 기동을 막지 않는다.
 *
 * <p><b>응답 꼴.</b> 두 API 모두 GeoJSON FeatureCollection 이고, 총 거리(m)·총 시간(초)은
 * 출발점 Point(첫 피처)의 {@code properties.totalDistance}·{@code totalTime} 에 있다. 길은
 * LineString 피처들의 좌표({@code [경도, 위도]})를 이어 붙인 것이다. 문서마다 조금씩 달라
 * (2026-12-16 확인) <b>합계는 "처음 나오는 값", 좌표는 "LineString 전부"</b> 로 넓게 읽는다.
 *
 * <p><b>키를 로그에 찍지 말 것.</b> 실패를 남길 때도 HTTP 상태까지만 적는다.
 */
@Component
public class TmapClient {

    private static final Logger log = LoggerFactory.getLogger(TmapClient.class);

    private final RestTemplate restTemplate;
    private final String appKey;
    private final String walkUrl;
    private final String carUrl;

    public TmapClient(
            RestTemplateBuilder builder,
            @Value("${estate.tmap.app-key:}") String appKey,
            @Value("${estate.tmap.walk-url}") String walkUrl,
            @Value("${estate.tmap.car-url}") String carUrl) {
        /*
          시간 제한을 따로 둔다. 로그인 확인용(읽기 3초)보다 길게 — 길찾기는 몇 곳을 차례로
          부르므로 한 번이 조금 느려도 기다리는 편이 낫다. 다만 무한정 기다리지는 않는다.
        */
        this.restTemplate = builder
                .setConnectTimeout(Duration.ofSeconds(3))
                .setReadTimeout(Duration.ofSeconds(8))
                .build();
        this.appKey = appKey == null ? "" : appKey.trim();
        this.walkUrl = walkUrl;
        this.carUrl = carUrl;
    }

    public boolean isConfigured() {
        return StringUtils.hasText(appKey);
    }

    /** 한 구간의 결과. 실패하면 {@link TmapException}. */
    public record Leg(double distanceM, double timeS, Integer taxiFare, List<double[]> path) {}

    /** TMAP 을 부르다 실패했다. {@code code} 는 화면이 이유를 가르는 데 쓴다. */
    public static class TmapException extends RuntimeException {
        private final String code;

        public TmapException(String code, String message) {
            super(message);
            this.code = code;
        }

        public String code() {
            return code;
        }
    }

    /**
     * 두 점 사이 길을 찾는다.
     *
     * @param mode {@code walk} 또는 {@code car}
     */
    public Leg route(String mode, double fromLon, double fromLat, double toLon, double toLat) {
        boolean walk = "walk".equals(mode);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("startX", String.valueOf(fromLon));
        body.put("startY", String.valueOf(fromLat));
        body.put("endX", String.valueOf(toLon));
        body.put("endY", String.valueOf(toLat));
        body.put("reqCoordType", "WGS84GEO");
        body.put("resCoordType", "WGS84GEO");
        if (walk) {
            // 걷기는 출발·도착 이름이 필수다. 화면에 쓰이지 않으므로 고정 글자를 보낸다
            body.put("startName", "start");
            body.put("endName", "end");
            body.put("searchOption", "0");
        } else {
            // 0 = 추천 경로
            body.put("searchOption", "0");
            // 구간마다 붙는 교통 정보는 화면이 쓰지 않는다 — 응답만 커진다
            body.put("trafficInfo", "N");
        }

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setAccept(List.of(MediaType.APPLICATION_JSON));
        headers.set("appKey", appKey);

        Map<?, ?> response;
        try {
            response = restTemplate
                    .exchange(walk ? walkUrl : carUrl, HttpMethod.POST, new HttpEntity<>(body, headers), Map.class)
                    .getBody();
        } catch (HttpStatusCodeException e) {
            int status = e.getStatusCode().value();
            log.warn("TMAP {} 길찾기 실패: HTTP {}", mode, status);
            if (status == 429) {
                throw new TmapException("QUOTA_EXCEEDED", "오늘 길찾기 한도를 다 썼습니다.");
            }
            if (status == 401 || status == 403) {
                throw new TmapException("KEY_REJECTED", "길찾기 키가 거절되었습니다.");
            }
            if (status == 400) {
                // 길이 없는 두 점(바다 건너 등)도 여기로 온다
                throw new TmapException("NO_ROUTE", "길을 찾지 못했습니다.");
            }
            throw new TmapException("UPSTREAM_ERROR", "길찾기 서비스가 응답하지 않습니다.");
        } catch (RestClientException e) {
            log.warn("TMAP {} 길찾기 실패: {}", mode, e.getClass().getSimpleName());
            throw new TmapException("UPSTREAM_ERROR", "길찾기 서비스에 닿지 못했습니다.");
        }
        return parse(response);
    }

    /** GeoJSON 응답에서 합계와 길 좌표를 꺼낸다. 패키지 밖 시험에서도 쓰므로 정적으로 둔다. */
    static Leg parse(Map<?, ?> response) {
        Object featuresObj = response == null ? null : response.get("features");
        if (!(featuresObj instanceof List<?> features) || features.isEmpty()) {
            throw new TmapException("NO_ROUTE", "길을 찾지 못했습니다.");
        }
        Double distance = null;
        Double time = null;
        Integer taxi = null;
        List<double[]> path = new ArrayList<>();
        for (Object item : features) {
            if (!(item instanceof Map<?, ?> feature)) continue;
            if (feature.get("properties") instanceof Map<?, ?> props) {
                if (distance == null) distance = number(props.get("totalDistance"));
                if (time == null) time = number(props.get("totalTime"));
                if (taxi == null) {
                    Double fare = number(props.get("taxiFare"));
                    if (fare != null) taxi = (int) Math.round(fare);
                }
            }
            if (feature.get("geometry") instanceof Map<?, ?> geometry
                    && "LineString".equals(geometry.get("type"))
                    && geometry.get("coordinates") instanceof List<?> coords) {
                for (Object c : coords) {
                    if (c instanceof List<?> pair && pair.size() >= 2) {
                        Double lon = number(pair.get(0));
                        Double lat = number(pair.get(1));
                        if (lon == null || lat == null) continue;
                        double[] point = {lon, lat};
                        // 구간이 이어지는 자리에서 같은 점이 두 번 나온다 — 하나만 남긴다
                        if (!path.isEmpty()) {
                            double[] last = path.get(path.size() - 1);
                            if (last[0] == point[0] && last[1] == point[1]) continue;
                        }
                        path.add(point);
                    }
                }
            }
        }
        if (distance == null || time == null) {
            throw new TmapException("NO_ROUTE", "길찾기 결과에 거리·시간이 없습니다.");
        }
        return new Leg(distance, time, taxi, path);
    }

    private static Double number(Object value) {
        if (value instanceof Number n) return n.doubleValue();
        if (value instanceof String s && StringUtils.hasText(s)) {
            try {
                return Double.parseDouble(s.trim());
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return null;
    }
}
