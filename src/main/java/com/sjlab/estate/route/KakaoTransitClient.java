package com.sjlab.estate.route;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import com.sjlab.estate.integration.IntegrationMeter;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;

/**
 * 카카오맵 "대중교통 경로 조회"(2026-12-17 사용자 요청: "전국을 길찾기 할 수 있도록").
 *
 * <p><b>왜 이것을 먼저 쓰나.</b> 서울시 환승경로는 서울을 지나지 않는 구간(수원 · 평택 · 동탄 · 춘천 안)을
 * 못 찾는다. 카카오는 <b>전국</b>이 나오고(강남 · 수원 · 부산 · 대전 · 광주 · 제주 실측), 탄 구간마다
 * <b>실제 길 좌표</b>({@code path.points})와 요금이 함께 온다. 무료가 <b>하루 1,000건</b>이다 — 카카오는
 * 개발자 계정에서 처음 카카오맵을 켠 앱 하나에만 무료 한도를 준다(그래서 키를 그 앱 것으로 바꿨다).
 *
 * <p><b>응답(2026-12-17 실제 응답으로 확인)</b>: {@code {status, properties:{total, landingURL},
 * routes:[{properties:{type, totalDistance(m), totalTime(초), transfers, fare:{value}},
 * steps:[{properties:{type: BUS|SUBWAY|WALKING, guidance, distance, time, stops:[{name}],
 * vehicles:[{name, type}]}, path:{points:[[경도, 위도], ...]}}]}]}}.
 * 걷는 구간은 <b>환승할 때만</b> 오고, 출발 → 첫 정류장 · 마지막 정류장 → 도착은 오지 않는다(화면이 잇는다).
 * 정류장에는 이름만 있어 타고 내리는 자리는 그 구간 길의 첫 점 · 끝 점으로 정한다.
 *
 * <p><b>키를 로그에 찍지 말 것.</b> 실패를 남길 때도 HTTP 상태 · 카카오 오류 종류까지만 적는다.
 */
@Component
public class KakaoTransitClient {

    private static final Logger log = LoggerFactory.getLogger(KakaoTransitClient.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    /** 같은 길을 가는 다른 노선은 이만큼까지만 적는다(서울시 쪽과 같다). */
    private static final int ALSO_MAX = 4;

    private final RestTemplate restTemplate;
    private final String restApiKey;
    private final String url;
    private final IntegrationMeter meter;

    /** 관리자 페이지 "외부 연동" 탭의 이름(2026-12-23). */
    static final String METER_ID = "kakao-transit";
    private volatile boolean firstLogged = false;

    public KakaoTransitClient(
            RestTemplateBuilder builder,
            @Value("${estate.transit.kakao-rest-api-key:}") String restApiKey,
            @Value("${estate.transit.kakao-url:https://dapi.kakao.com/v2/routing/publictraffic}") String url,
            IntegrationMeter meter) {
        this.restTemplate = builder
                .setConnectTimeout(Duration.ofSeconds(3))
                .setReadTimeout(Duration.ofSeconds(8))
                .build();
        this.restApiKey = restApiKey == null ? "" : restApiKey.trim();
        this.url = url;
        this.meter = meter;
        meter.register(METER_ID, "카카오 대중교통", "카카오맵",
                "대중교통 길찾기(전국), 기차 · 고속버스 역까지 길", this::isConfigured, RouteService.KAKAO_TRANSIT_DAILY);
    }

    public boolean isConfigured() {
        return !restApiKey.isEmpty();
    }

    /**
     * 출발 → 도착 대중교통 경로들(빠른 순서, 같은 정류장에서 타고 내리는 경로는 하나로 묶어 {@code limit} 개까지).
     * 결과가 없으면 빈 목록이다(오류가 아니다). 항목 모양은 {@link RouteService#buildTransitPaths} 와 같고
     * 탄 구간마다 {@code shape}(실제 길) · {@code shape_source = "kakao"} 가 붙어 있다.
     */
    public List<Map<String, Object>> route(double fromLon, double fromLat, double toLon, double toLat, int limit) {
        return meter.track(METER_ID, () -> routeOnce(fromLon, fromLat, toLon, toLat, limit));
    }

    private List<Map<String, Object>> routeOnce(double fromLon, double fromLat, double toLon, double toLat, int limit) {
        String full = url + (url.contains("?") ? "&" : "?")
                + "start_x=" + coord(fromLon) + "&start_y=" + coord(fromLat)
                + "&end_x=" + coord(toLon) + "&end_y=" + coord(toLat);
        HttpHeaders headers = new HttpHeaders();
        headers.set(HttpHeaders.AUTHORIZATION, "KakaoAK " + restApiKey);
        String body;
        try {
            body = restTemplate.exchange(URI.create(full), HttpMethod.GET, new HttpEntity<>(headers), String.class).getBody();
        } catch (HttpStatusCodeException e) {
            int status = e.getStatusCode().value();
            String kind = errorKind(e.getResponseBodyAsString());
            log.warn("카카오 대중교통 실패: HTTP {} {}", status, kind);
            if (status == 401 || status == 403) {
                // 403 "disabled OPEN_MAP_AND_LOCAL" = 앱에서 카카오맵을 안 켬, 401 "ip mismatched" = 호출 허용 IP
                throw new SeoulTransitClient.TransitException("KEY_REJECTED", "카카오 대중교통 길찾기를 쓸 수 없는 키입니다.");
            }
            if (status == 429 || (status == 400 && kind.contains("-10"))) {
                throw new SeoulTransitClient.TransitException("QUOTA_EXCEEDED", "오늘 카카오 대중교통 길찾기 한도를 다 썼습니다.");
            }
            throw new SeoulTransitClient.TransitException("UPSTREAM_ERROR", "카카오 대중교통 길찾기가 응답하지 않습니다.");
        } catch (RestClientException e) {
            log.warn("카카오 대중교통 실패: {}", e.getClass().getSimpleName());
            throw new SeoulTransitClient.TransitException("UPSTREAM_ERROR", "카카오 대중교통 길찾기에 닿지 못했습니다.");
        }
        List<Map<String, Object>> paths = parse(body, limit);
        if (!firstLogged) {
            firstLogged = true;
            log.info("카카오 대중교통 첫 응답: 경로 {}개{}", paths.size(),
                    paths.isEmpty() ? "" : " · 첫 경로 " + paths.get(0).get("time_min") + "분");
        }
        return paths;
    }

    /**
     * 응답을 화면이 쓰는 모양으로 바꾼다. {@code status} 가 OK 가 아니면(결과 없음 · 출발/도착 근처에 정류장 없음 ·
     * 같은 자리) 빈 목록이고, 요청이 잘못됐으면({@code INVALID_REQUEST}) 오류다.
     */
    static List<Map<String, Object>> parse(String body, int limit) {
        JsonNode root;
        try {
            root = JSON.readTree(body == null ? "" : body);
        } catch (Exception e) {
            throw new SeoulTransitClient.TransitException("UPSTREAM_ERROR", "카카오 대중교통 응답을 읽지 못했습니다.");
        }
        if (root == null || root.isMissingNode() || root.isNull()) return List.of();
        String status = root.path("status").asText("");
        if ("INVALID_REQUEST".equals(status)) {
            throw new SeoulTransitClient.TransitException("UPSTREAM_ERROR", "카카오가 요청을 받지 않았습니다.");
        }
        if (!"OK".equals(status)) return List.of();
        List<JsonNode> routes = new ArrayList<>();
        root.path("routes").forEach(routes::add);
        // 심야 노선으로만 가는 경로는 뒤로 미룬다. 카카오는 출발 시각을 받지 않아 낮에도 "3001(심야)" 가
        // 가장 빠른 길로 올라왔다(제주공항 → 제주시청, 2026-12-17 실측).
        routes.sort((x, y) -> {
            int night = Boolean.compare(nightOnly(x), nightOnly(y));
            if (night != 0) return night;
            return Double.compare(
                    x.path("properties").path("totalTime").asDouble(Double.MAX_VALUE),
                    y.path("properties").path("totalTime").asDouble(Double.MAX_VALUE));
        });
        Map<String, Map<String, Object>> bySignature = new LinkedHashMap<>();
        for (JsonNode route : routes) {
            List<Map<String, Object>> rides = new ArrayList<>();
            List<List<String>> rideAlso = new ArrayList<>();
            StringBuilder signature = new StringBuilder();
            // 갈아타며 걷는 시간(초) — 다음 탄 구간에 walk_min 으로 붙인다(자세히 보기 창, 2026-12-17)
            double walkSeconds = 0;
            for (JsonNode step : route.path("steps")) {
                JsonNode p = step.path("properties");
                String type = p.path("type").asText("");
                if ("WALKING".equals(type)) {
                    walkSeconds += p.path("time").asDouble(0);
                    continue;
                }
                if (!"BUS".equals(type) && !"SUBWAY".equals(type)) continue;
                List<double[]> points = points(step.path("path").path("points"));
                if (points.size() < 2) continue;
                List<String> names = new ArrayList<>();
                for (JsonNode vehicle : p.path("vehicles")) {
                    String name = vehicle.path("name").asText("").trim();
                    if (!name.isEmpty() && !names.contains(name)) names.add(name);
                }
                // 대표 노선은 낮 노선으로 — 심야 노선은 뒤로 보낸다
                names.sort((x, y) -> Boolean.compare(isNight(x), isNight(y)));
                List<String> stops = new ArrayList<>();
                for (JsonNode stop : p.path("stops")) stops.add(stop.path("name").asText("").trim());
                String kind = "SUBWAY".equals(type) ? "subway" : "bus";
                String fromName = stops.isEmpty() ? "" : stops.get(0);
                String toName = stops.isEmpty() ? "" : stops.get(stops.size() - 1);
                double[] first = points.get(0);
                double[] last = points.get(points.size() - 1);
                Map<String, Object> ride = new LinkedHashMap<>();
                ride.put("kind", kind);
                ride.put("route_nm", names.isEmpty() ? null : names.get(0));
                ride.put("route_id", null);
                ride.put("also", new ArrayList<String>());
                ride.put("from_name", fromName);
                ride.put("from_lon", first[0]);
                ride.put("from_lat", first[1]);
                ride.put("to_name", toName);
                ride.put("to_lon", last[0]);
                ride.put("to_lat", last[1]);
                ride.put("shape", RouteService.thin(points));
                ride.put("shape_source", "kakao");
                // 자세히 보기 창에 쓰는 값 — 탄 시간 · 지나는 정거장 수 · 앞서 걸은 시간(갈아탈 때만 온다)
                double seconds = p.path("time").asDouble(0);
                ride.put("time_min", seconds > 0 ? (int) Math.max(1, Math.round(seconds / 60.0)) : null);
                ride.put("stop_count", stops.size() >= 2 ? stops.size() - 1 : null);
                ride.put("walk_min", rides.isEmpty() || walkSeconds <= 0 ? null : (int) Math.max(1, Math.round(walkSeconds / 60.0)));
                walkSeconds = 0;
                rides.add(ride);
                rideAlso.add(names.size() > 1 ? names.subList(1, names.size()) : List.of());
                signature.append(kind).append('|').append(fromName).append('|').append(toName).append(';');
            }
            if (rides.isEmpty()) continue;
            Map<String, Object> found = bySignature.get(signature.toString());
            if (found == null) {
                if (bySignature.size() >= limit) continue;
                JsonNode props = route.path("properties");
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("time_min", (int) Math.round(props.path("totalTime").asDouble(0) / 60.0));
                item.put("transfers", props.has("transfers")
                        ? props.path("transfers").asInt(0) : Math.max(0, rides.size() - 1));
                int fare = props.path("fare").path("value").asInt(0);
                item.put("fare", fare > 0 ? fare : null);
                item.put("rides", rides);
                bySignature.put(signature.toString(), item);
                found = item;
                // 한 구간에 노선이 여럿 오는 일(제주 111 · 132 · 122 …)은 처음부터 also 에 적는다
                addAlso(found, rideAlso);
            } else {
                List<List<String>> names = new ArrayList<>();
                for (Map<String, Object> ride : rides) {
                    List<String> one = new ArrayList<>();
                    if (ride.get("route_nm") != null) one.add(String.valueOf(ride.get("route_nm")));
                    names.add(one);
                }
                addAlso(found, names);
                addAlso(found, rideAlso);
            }
        }
        return new ArrayList<>(bySignature.values());
    }

    @SuppressWarnings("unchecked")
    private static void addAlso(Map<String, Object> path, List<List<String>> namesPerRide) {
        List<Map<String, Object>> rides = (List<Map<String, Object>>) path.get("rides");
        for (int i = 0; i < rides.size() && i < namesPerRide.size(); i++) {
            List<String> also = (List<String>) rides.get(i).get("also");
            Object main = rides.get(i).get("route_nm");
            for (String name : namesPerRide.get(i)) {
                if (name == null || name.isBlank() || name.equals(main) || also.contains(name)) continue;
                if (also.size() >= ALSO_MAX) break;
                also.add(name);
            }
        }
    }

    static boolean isNight(String routeName) {
        return routeName != null && routeName.contains("심야");
    }

    /** 탄 구간 중 하나라도 심야 노선밖에 없으면 그 경로는 밤에만 쓸 수 있다. */
    private static boolean nightOnly(JsonNode route) {
        for (JsonNode step : route.path("steps")) {
            String type = step.path("properties").path("type").asText("");
            if (!"BUS".equals(type) && !"SUBWAY".equals(type)) continue;
            boolean anyDay = false;
            boolean any = false;
            for (JsonNode vehicle : step.path("properties").path("vehicles")) {
                any = true;
                if (!isNight(vehicle.path("name").asText(""))) anyDay = true;
            }
            if (any && !anyDay) return true;
        }
        return false;
    }

    private static List<double[]> points(JsonNode node) {
        List<double[]> out = new ArrayList<>();
        for (JsonNode point : node) {
            if (point.size() < 2) continue;
            double lon = point.get(0).asDouble(Double.NaN);
            double lat = point.get(1).asDouble(Double.NaN);
            if (Double.isNaN(lon) || Double.isNaN(lat)) continue;
            out.add(new double[] {lon, lat});
        }
        return out;
    }

    /** 오류 본문에서 종류만 꺼낸다(메시지에 IP 같은 값이 들어 있어 통째로 남기지 않는다). */
    private static String errorKind(String body) {
        try {
            JsonNode root = JSON.readTree(body == null ? "" : body);
            String type = root.path("errorType").asText("");
            String code = root.path("code").asText("");
            return (type + " " + code).trim();
        } catch (Exception e) {
            return "";
        }
    }

    private static String coord(double value) {
        return String.format(Locale.ROOT, "%.6f", value);
    }
}
