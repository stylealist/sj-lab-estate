package com.sjlab.estate.route;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import com.sjlab.estate.integration.IntegrationMeter;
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
import org.springframework.web.util.UriUtils;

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
    private final String poiUrl;
    private final String reverseUrl;
    private final IntegrationMeter meter;

    /** 관리자 페이지 "외부 연동" 탭의 이름(2026-12-23). */
    static final String METER_ID = "tmap";

    public TmapClient(
            RestTemplateBuilder builder,
            @Value("${estate.tmap.app-key:}") String appKey,
            @Value("${estate.tmap.walk-url}") String walkUrl,
            @Value("${estate.tmap.car-url}") String carUrl,
            @Value("${estate.tmap.poi-url}") String poiUrl,
            @Value("${estate.tmap.reverse-url}") String reverseUrl,
            IntegrationMeter meter) {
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
        this.poiUrl = poiUrl;
        this.reverseUrl = reverseUrl;
        this.meter = meter;
        meter.register(METER_ID, "TMAP 길찾기", "SK open API",
                "걷기 · 차 길, 장소 찾기, 지도에서 고른 곳 이름", this::isConfigured, null);
    }

    /**
     * 좌표 → 이름 · 주소(2026-12-16, 지도에서 오른쪽 클릭으로 출발 · 도착 정하기).
     *
     * <p>TMAP 리버스 지오코딩이다. 건물 이름이 있으면 그것이 이름이 되고(은마아파트(29동) ·
     * 강남역), 없으면 도로명 주소, 그것도 없으면 법정동 번지다. 못 찾으면 null.
     */
    public Map<String, Object> reverseGeocode(double lon, double lat) {
        return meter.track(METER_ID, () -> reverseGeocodeOnce(lon, lat));
    }

    private Map<String, Object> reverseGeocodeOnce(double lon, double lat) {
        String url = reverseUrl + (reverseUrl.contains("?") ? "&" : "?")
                + "coordType=WGS84GEO&addressType=A10&lon=" + lon + "&lat=" + lat;
        HttpHeaders headers = new HttpHeaders();
        headers.setAccept(List.of(MediaType.APPLICATION_JSON));
        headers.set("appKey", appKey);
        Map<?, ?> response;
        try {
            response = restTemplate
                    .exchange(URI.create(url), HttpMethod.GET, new HttpEntity<>(headers), Map.class)
                    .getBody();
        } catch (HttpStatusCodeException e) {
            int status = e.getStatusCode().value();
            log.warn("TMAP 주소 변환 실패: HTTP {}", status);
            if (status == 429) throw new TmapException("QUOTA_EXCEEDED", "오늘 주소 확인 한도를 다 썼습니다.");
            if (status == 401 || status == 403) throw new TmapException("KEY_REJECTED", "길찾기 키가 거절되었습니다.");
            // 바다 · 산처럼 주소가 없는 곳은 400 으로 온다 — 오류가 아니라 "이름 없음" 이다
            if (status == 400 || status == 404) return null;
            throw new TmapException("UPSTREAM_ERROR", "주소 확인 서비스가 응답하지 않습니다.");
        } catch (RestClientException e) {
            log.warn("TMAP 주소 변환 실패: {}", e.getClass().getSimpleName());
            throw new TmapException("UPSTREAM_ERROR", "주소 확인 서비스에 닿지 못했습니다.");
        }
        return parseAddress(response);
    }

    /** 리버스 지오코딩 응답({@code addressInfo})을 {@code {name, address}} 로 줄인다. 없으면 null. */
    static Map<String, Object> parseAddress(Map<?, ?> response) {
        if (response == null || !(response.get("addressInfo") instanceof Map<?, ?> info)) return null;
        String building = text(info.get("buildingName"));
        String road = joinWords(info.get("roadName"), info.get("buildingIndex"));
        // roadName 에 건물번호까지 붙어 오는 응답이 있다(삼성로 212) — 같은 숫자를 두 번 적지 않는다
        String roadName = text(info.get("roadName"));
        String index = text(info.get("buildingIndex"));
        if (!index.isEmpty() && roadName.endsWith(" " + index)) road = roadName;
        String legal = joinWords(info.get("legalDong"), info.get("ri"), info.get("bunji"));
        // legalDong 에 번지가 붙어 오기도 한다(대치동 316)
        String legalDong = text(info.get("legalDong"));
        String bunji = text(info.get("bunji"));
        if (!bunji.isEmpty() && legalDong.endsWith(" " + bunji)) legal = joinWords(legalDong, info.get("ri"));
        String area = joinWords(info.get("city_do"), info.get("gu_gun"), info.get("eup_myun"));
        String place = !road.isEmpty() ? road : legal;
        if (building.isEmpty() && place.isEmpty()) return null;
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("name", !building.isEmpty() ? building : place);
        // 이름이 이미 도로명이면 주소 줄에는 지번을 적어 같은 글이 두 번 보이지 않게 한다
        out.put("address", !building.isEmpty() ? joinWords(area, place)
                : !road.isEmpty() && !legal.isEmpty() ? joinWords(area, legal) : area);
        return out;
    }

    public boolean isConfigured() {
        return StringUtils.hasText(appKey);
    }

    /** 한 구간의 결과. 실패하면 {@link TmapException}. */
    /**
     * {@code guide} 는 갈림길마다의 안내 글이다("역삼역사거리에서 우회전 후 테헤란로를 따라 500m 이동").
     * 자세히 보기 창에 쓴다(2026-12-17). 자전거(OpenStreetMap)는 안내 글이 없어 빈 목록이다.
     */
    public record Leg(double distanceM, double timeS, Integer taxiFare, List<double[]> path, List<String> guide) {
        public Leg(double distanceM, double timeS, Integer taxiFare, List<double[]> path) {
            this(distanceM, timeS, taxiFare, path, List.of());
        }
    }

    /** 안내 글은 이만큼까지만 — 긴 차 길은 수백 줄이 된다. */
    static final int GUIDE_MAX = 60;

    /** TMAP 을 부르다 실패했다. {@code code} 는 화면이 이유를 가르는 데 쓴다. */
    public static class TmapException extends RuntimeException implements IntegrationMeter.Coded {
        private final String code;

        public TmapException(String code, String message) {
            super(message);
            this.code = code;
        }

        @Override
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
        return meter.track(METER_ID, () -> routeOnce(mode, fromLon, fromLat, toLon, toLat));
    }

    private Leg routeOnce(String mode, double fromLon, double fromLat, double toLon, double toLat) {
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

    /**
     * 출발지 찾기 — 역 · 주소 · 건물 이름으로 장소를 찾는다(2026-12-16, 단지까지 길찾기).
     *
     * <p>TMAP 장소 통합검색이다. 무료 요금제로 쓸 수 있는 것을 실제 키로 확인했다. 결과가
     * 없으면 <b>204 + 빈 본문</b> 으로 답하므로 빈 목록으로 돌린다(오류가 아니다).
     *
     * @param centerLon 이 근처를 먼저 보여 달라는 기준점(단지 좌표). 없으면 null
     */
    public List<Map<String, Object>> searchPlaces(String query, Double centerLon, Double centerLat, int count) {
        return meter.track(METER_ID, () -> searchPlacesOnce(query, centerLon, centerLat, count));
    }

    private List<Map<String, Object>> searchPlacesOnce(String query, Double centerLon, Double centerLat, int count) {
        StringBuilder url = new StringBuilder(poiUrl)
                .append(poiUrl.contains("?") ? "&" : "?")
                .append("count=").append(count)
                .append("&reqCoordType=WGS84GEO&resCoordType=WGS84GEO")
                .append("&searchKeyword=").append(UriUtils.encodeQueryParam(query, StandardCharsets.UTF_8));
        if (centerLon != null && centerLat != null) {
            url.append("&centerLon=").append(centerLon).append("&centerLat=").append(centerLat);
        }
        HttpHeaders headers = new HttpHeaders();
        headers.setAccept(List.of(MediaType.APPLICATION_JSON));
        headers.set("appKey", appKey);
        Map<?, ?> response;
        try {
            response = restTemplate
                    .exchange(URI.create(url.toString()), HttpMethod.GET, new HttpEntity<>(headers), Map.class)
                    .getBody();
        } catch (HttpStatusCodeException e) {
            int status = e.getStatusCode().value();
            log.warn("TMAP 장소 검색 실패: HTTP {}", status);
            if (status == 429) throw new TmapException("QUOTA_EXCEEDED", "오늘 장소 검색 한도를 다 썼습니다.");
            if (status == 401 || status == 403) throw new TmapException("KEY_REJECTED", "길찾기 키가 거절되었습니다.");
            throw new TmapException("UPSTREAM_ERROR", "장소 검색 서비스가 응답하지 않습니다.");
        } catch (RestClientException e) {
            log.warn("TMAP 장소 검색 실패: {}", e.getClass().getSimpleName());
            throw new TmapException("UPSTREAM_ERROR", "장소 검색 서비스에 닿지 못했습니다.");
        }
        return parsePlaces(response);
    }

    /**
     * 장소 검색 응답({@code searchPoiInfo.pois.poi[]})을 화면이 쓰는 꼴로 줄인다.
     *
     * <p>좌표는 <b>입구 좌표(front)</b> 를 먼저 쓴다 — 건물 가운데(noor)로 길을 찾으면 담장 안쪽
     * 한가운데로 안내된다. 주소는 도로명이 있으면 도로명, 없으면 지번이다.
     */
    static List<Map<String, Object>> parsePlaces(Map<?, ?> response) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (response == null || !(response.get("searchPoiInfo") instanceof Map<?, ?> info)) return out;
        if (!(info.get("pois") instanceof Map<?, ?> pois) || !(pois.get("poi") instanceof List<?> list)) return out;
        for (Object item : list) {
            if (!(item instanceof Map<?, ?> poi)) continue;
            Double lon = number(poi.get("frontLon"));
            Double lat = number(poi.get("frontLat"));
            if (lon == null || lat == null || lon == 0 || lat == 0) {
                lon = number(poi.get("noorLon"));
                lat = number(poi.get("noorLat"));
            }
            if (lon == null || lat == null || lon == 0 || lat == 0) continue;
            String road = null;
            if (poi.get("newAddressList") instanceof Map<?, ?> nal
                    && nal.get("newAddress") instanceof List<?> addrs
                    && !addrs.isEmpty()
                    && addrs.get(0) instanceof Map<?, ?> first
                    && first.get("fullAddressRoad") instanceof String full
                    && StringUtils.hasText(full)) {
                road = full.trim();
            }
            String jibun = joinWords(poi.get("upperAddrName"), poi.get("middleAddrName"), poi.get("lowerAddrName"),
                    poi.get("detailAddrName"), lotNumber(poi.get("firstNo"), poi.get("secondNo")));
            Map<String, Object> place = new LinkedHashMap<>();
            place.put("name", text(poi.get("name")));
            place.put("address", road != null ? road : jibun);
            place.put("lon", lon);
            place.put("lat", lat);
            out.add(place);
        }
        return out;
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value).trim();
    }

    private static String joinWords(Object... parts) {
        StringBuilder sb = new StringBuilder();
        for (Object part : parts) {
            String t = text(part);
            if (t.isEmpty()) continue;
            if (sb.length() > 0) sb.append(' ');
            sb.append(t);
        }
        return sb.toString();
    }

    /** 번지 — "316-0" 처럼 오는 부번 0 은 떼고 적는다. */
    private static String lotNumber(Object first, Object second) {
        String a = text(first);
        String b = text(second);
        if (a.isEmpty() || "0".equals(a)) return "";
        return b.isEmpty() || "0".equals(b) ? a : a + "-" + b;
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
        List<String> guide = new ArrayList<>();
        for (Object item : features) {
            if (!(item instanceof Map<?, ?> feature)) continue;
            // 점(Point) 의 description 이 갈림길 안내다 — 선(LineString) 의 것은 "도로 이름, 거리" 라 겹친다
            if (feature.get("geometry") instanceof Map<?, ?> g && "Point".equals(g.get("type"))
                    && feature.get("properties") instanceof Map<?, ?> pointProps
                    && pointProps.get("description") instanceof String text) {
                String line = text.replaceAll("\\s+", " ").trim();
                if (!line.isEmpty() && guide.size() < GUIDE_MAX && (guide.isEmpty() || !guide.get(guide.size() - 1).equals(line))) {
                    guide.add(line);
                }
            }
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
        return new Leg(distance, time, taxi, path, guide);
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
