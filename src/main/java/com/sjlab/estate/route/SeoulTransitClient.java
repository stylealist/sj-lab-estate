package com.sjlab.estate.route;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayInputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import javax.xml.parsers.DocumentBuilderFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import com.sjlab.estate.integration.IntegrationMeter;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.util.UriUtils;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

/**
 * 대중교통 길찾기(2026-12-17 사용자 요청: "길찾기에서 대중교통도 넣어 줄 수 있어?" · "무료로,
 * 적어도 하루 1,000건").
 *
 * <p><b>왜 이 API 인가.</b> TMAP 대중교통은 무료가 하루 10건, ODsay 는 30건이다. 공공데이터포털의
 * <b>서울특별시_대중교통환승경로 조회 서비스</b>(15000414)는 무료이고 개발계정이 하루 1,000건이다.
 * 대신 <b>서울시가 만든 것이라 수도권 밖은 나오지 않는다</b> — 그때 화면은 카카오맵 · 네이버지도로
 * 넘겨 준다.
 *
 * <p><b>응답 꼴을 넓게 읽는다.</b> 포털 명세에는 칸 이름(distance · time · pathList · fname · fx · fy
 * · tname · tx · ty · routeNm · railLinkId)만 있고 감싸는 틀 · 단위 · 버스/지하철 구분이 없다
 * (2026-12-17 확인). 그래서 ① {@code resultType=json} 을 붙이되 XML 로 와도 읽고 ② 목록이 하나면
 * 배열이 아니라 객체로 오는 일도 받아 준다. 시간은 분, 거리는 m 로 본다 — <b>첫 응답을 로그로
 * 남기니 키가 생기면 반드시 확인할 것</b>.
 *
 * <p><b>키를 로그에 찍지 말 것.</b> 실패를 남길 때도 HTTP 상태 · 결과 코드까지만 적는다.
 */
@Component
public class SeoulTransitClient {

    private static final Logger log = LoggerFactory.getLogger(SeoulTransitClient.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    /** 지하철 노선 이름의 끝 — "2호선" · "신분당선" · "공항철도" · "우이신설경전철" */
    private static final Pattern SUBWAY_NAME = Pattern.compile(".*(호선|선|철도|경전철|라인)$");

    private final RestTemplate restTemplate;
    private final String serviceKey;
    private final String busRouteUrl;
    private final String url;
    private volatile boolean firstLogged = false;
    private final IntegrationMeter meter;

    /** 관리자 페이지 "외부 연동" 탭의 이름(2026-12-23). 같은 키지만 활용신청이 따로라 둘로 센다. */
    static final String METER_ID = "seoul-transit";
    static final String BUS_METER_ID = "seoul-bus-route";

    public SeoulTransitClient(
            RestTemplateBuilder builder,
            @Value("${estate.transit.service-key:}") String serviceKey,
            @Value("${estate.transit.url}") String url,
            @Value("${estate.transit.bus-route-url:http://ws.bus.go.kr/api/rest/busRouteInfo/getRoutePath}") String busRouteUrl,
            IntegrationMeter meter) {
        this.busRouteUrl = busRouteUrl;
        this.restTemplate = builder
                .setConnectTimeout(Duration.ofSeconds(3))
                .setReadTimeout(Duration.ofSeconds(10))
                .build();
        this.serviceKey = serviceKey == null ? "" : serviceKey.trim();
        this.url = url;
        this.meter = meter;
        meter.register(METER_ID, "서울시 환승경로", "공공데이터포털",
                "대중교통 길찾기 대비 동작(수도권)", this::isConfigured, RouteService.TRANSIT_DAILY_TOTAL);
        meter.register(BUS_METER_ID, "서울시 버스 노선 길", "공공데이터포털",
                "대중교통 버스 구간의 실제 모양", this::isConfigured, RouteService.BUS_LINE_DAILY);
    }

    public boolean isConfigured() {
        return !serviceKey.isEmpty();
    }

    /** 탄 구간 하나. {@code kind} 는 {@code subway} · {@code bus}. */
    public record Ride(
            String kind, String routeNm, String routeId,
            String fromName, double fromLon, double fromLat,
            String toName, double toLon, double toLat) {}

    /** 경로 하나 — 시간(분) · 거리(m) · 탄 구간들(타는 순서). */
    public record Path(int timeMin, int distanceM, List<Ride> rides) {}

    /** 실패 — {@code code} 는 화면이 이유를 고르는 데 쓴다. */
    public static class TransitException extends RuntimeException implements IntegrationMeter.Coded {
        private final String code;

        public TransitException(String code, String message) {
            super(message);
            this.code = code;
        }

        @Override
        public String code() {
            return code;
        }
    }

    /**
     * 출발 → 도착 대중교통 경로들. 결과가 없으면 빈 목록이다(오류가 아니다).
     */
    public List<Path> route(double fromLon, double fromLat, double toLon, double toLat) {
        return meter.track(METER_ID, () -> routeOnce(fromLon, fromLat, toLon, toLat));
    }

    private List<Path> routeOnce(double fromLon, double fromLat, double toLon, double toLat) {
        // 포털 키는 "인코딩된 값" 과 "디코딩된 값" 두 가지로 준다 — % 가 있으면 이미 인코딩된 것이다.
        // 두 번 인코딩하면 키가 틀린 것으로 거절된다(docs/backfill-workflow.md 의 함정).
        String key = serviceKey.contains("%") ? serviceKey : UriUtils.encode(serviceKey, StandardCharsets.UTF_8);
        String full = url + (url.contains("?") ? "&" : "?")
                + "serviceKey=" + key
                + "&startX=" + fromLon + "&startY=" + fromLat
                + "&endX=" + toLon + "&endY=" + toLat
                + "&resultType=json";
        String body;
        try {
            body = restTemplate.getForObject(URI.create(full), String.class);
        } catch (HttpStatusCodeException e) {
            int status = e.getStatusCode().value();
            log.warn("서울 환승경로 실패: HTTP {}", status);
            if (status == 401 || status == 403) {
                throw new TransitException("KEY_REJECTED",
                        "공공데이터포털에서 서울특별시_대중교통환승경로 조회 서비스 활용신청이 필요합니다.");
            }
            if (status == 429) throw new TransitException("QUOTA_EXCEEDED", "오늘 대중교통 길찾기 한도를 다 썼습니다.");
            throw new TransitException("UPSTREAM_ERROR", "대중교통 길찾기 서비스가 응답하지 않습니다.");
        } catch (RestClientException e) {
            log.warn("서울 환승경로 실패: {}", e.getClass().getSimpleName());
            throw new TransitException("UPSTREAM_ERROR", "대중교통 길찾기 서비스에 닿지 못했습니다.");
        }
        List<Path> paths = parse(body);
        if (!firstLogged) {
            // 단위를 확정하려고 기동 뒤 첫 응답만 남긴다(좌표 · 키는 남기지 않는다)
            firstLogged = true;
            log.info("서울 환승경로 첫 응답: 경로 {}개{}", paths.size(),
                    paths.isEmpty() ? "" : " · 첫 경로 time=" + paths.get(0).timeMin()
                            + " distance=" + paths.get(0).distanceM()
                            + " 탄 구간 " + paths.get(0).rides().size() + "개");
        }
        return paths;
    }

    /**
     * 버스 노선이 실제로 다니는 길(2026-12-17). 공공데이터포털 <b>서울특별시_노선정보조회 서비스</b>
     * (15000193)의 {@code getRoutePath} 이고, 환승경로와 <b>따로 활용신청</b>해야 한다(같은 키).
     * 노선 하나의 전체 길(갔다 오는 길까지)을 차례대로 돌려준다. 없으면 빈 목록이다.
     */
    public List<double[]> busRoutePath(String routeId) {
        return meter.track(BUS_METER_ID, () -> busRoutePathOnce(routeId));
    }

    private List<double[]> busRoutePathOnce(String routeId) {
        String key = serviceKey.contains("%") ? serviceKey : UriUtils.encode(serviceKey, StandardCharsets.UTF_8);
        String full = busRouteUrl + (busRouteUrl.contains("?") ? "&" : "?")
                + "serviceKey=" + key
                + "&busRouteId=" + UriUtils.encode(routeId, StandardCharsets.UTF_8)
                + "&resultType=json";
        String body;
        try {
            body = restTemplate.getForObject(URI.create(full), String.class);
        } catch (HttpStatusCodeException e) {
            int status = e.getStatusCode().value();
            if (status == 401 || status == 403) {
                throw new TransitException("KEY_REJECTED",
                        "공공데이터포털에서 서울특별시_노선정보조회 서비스 활용신청이 필요합니다.");
            }
            throw new TransitException("UPSTREAM_ERROR", "버스 노선 정보 서비스가 응답하지 않습니다.");
        } catch (RestClientException e) {
            throw new TransitException("UPSTREAM_ERROR", "버스 노선 정보 서비스에 닿지 못했습니다.");
        }
        return parseRoutePath(body);
    }

    /** {@code msgBody.itemList[{no, gpsX, gpsY}]} → 차례대로 {@code [경도, 위도]}. */
    static List<double[]> parseRoutePath(String body) {
        if (body == null || body.isBlank()) return List.of();
        String text = body.trim();
        Map<String, Object> root = text.startsWith("<") ? xmlToMap(text) : jsonToMap(text);
        Object gate = find(root, "cmmMsgHeader");
        if (gate instanceof Map<?, ?> g && g.get("returnReasonCode") != null) {
            String code = String.valueOf(g.get("returnReasonCode")).trim();
            if (!"00".equals(code) && !"0".equals(code)) {
                throw new TransitException(code.startsWith("3") || "20".equals(code) || "12".equals(code)
                        ? "KEY_REJECTED" : "UPSTREAM_ERROR", "버스 노선 정보를 받지 못했습니다.");
            }
        }
        Object header = find(root, "msgHeader");
        if (header instanceof Map<?, ?> h && h.get("headerCd") != null) {
            String code = String.valueOf(h.get("headerCd")).trim();
            if ("4".equals(code)) return List.of();
            if ("7".equals(code)) throw new TransitException("KEY_REJECTED", "버스 노선 정보 활용신청이 필요합니다.");
            if (!"0".equals(code)) throw new TransitException("UPSTREAM_ERROR", "버스 노선 정보를 받지 못했습니다.");
        }
        List<double[]> points = new ArrayList<>();
        List<Double> order = new ArrayList<>();
        for (Object item : asList(find(root, "itemList"))) {
            if (!(item instanceof Map<?, ?> m)) continue;
            Double x = number(m.get("gpsX"));
            Double y = number(m.get("gpsY"));
            if (x == null || y == null) continue;
            Double no = number(m.get("no"));
            order.add(no == null ? (double) order.size() : no);
            points.add(new double[] {x, y});
        }
        // 차례 번호(no)가 있으면 그 순서로 — 대개 이미 그 순서다
        List<Integer> idx = new ArrayList<>();
        for (int i = 0; i < points.size(); i++) idx.add(i);
        idx.sort((a, b) -> Double.compare(order.get(a), order.get(b)));
        List<double[]> sorted = new ArrayList<>();
        for (int i : idx) sorted.add(points.get(i));
        return sorted;
    }

    // ── 응답 읽기 ───────────────────────────────────────────────────────────

    /** JSON 이든 XML 이든 경로 목록으로 바꾼다. 결과 없음은 빈 목록, 그 밖의 실패는 예외. */
    static List<Path> parse(String body) {
        if (body == null || body.isBlank()) return List.of();
        String text = body.trim();
        Map<String, Object> root = text.startsWith("<") ? xmlToMap(text) : jsonToMap(text);
        // 포털 문지기(키 · 한도)의 오류 — <OpenAPI_ServiceResponse><cmmMsgHeader><returnReasonCode>
        Object gate = find(root, "cmmMsgHeader");
        if (gate instanceof Map<?, ?> g && g.get("returnReasonCode") != null) {
            String code = String.valueOf(g.get("returnReasonCode")).trim();
            if (!"00".equals(code) && !"0".equals(code)) {
                log.warn("서울 환승경로 문지기 오류: {}", code);
                if ("22".equals(code)) throw new TransitException("QUOTA_EXCEEDED", "오늘 대중교통 길찾기 한도를 다 썼습니다.");
                if (code.startsWith("3") || "20".equals(code) || "12".equals(code)) {
                    throw new TransitException("KEY_REJECTED",
                            "공공데이터포털에서 서울특별시_대중교통환승경로 조회 서비스 활용신청이 필요합니다.");
                }
                throw new TransitException("UPSTREAM_ERROR", "대중교통 길찾기 서비스가 요청을 받지 않았습니다.");
            }
        }
        Object header = find(root, "msgHeader");
        if (header instanceof Map<?, ?> h && h.get("headerCd") != null) {
            String code = String.valueOf(h.get("headerCd")).trim();
            if ("4".equals(code)) return List.of(); // 결과 없음
            // 1 은 "XML Parsing Error" 로 오지만 실제로는 길을 못 찾은 것이다(2026-12-17 실측) — 수원 ·
            // 평택 · 동탄 · 춘천처럼 서울을 지나지 않는 구간이 모두 이렇게 왔다. 오류 문구를 화면에
            // 그대로 보이지 않고 결과 없음으로 다룬다(화면이 카카오맵 · 네이버지도로 넘긴다).
            if ("1".equals(code)) return List.of();
            if (!"0".equals(code)) {
                log.warn("서울 환승경로 결과 코드: {}", code);
                if ("7".equals(code)) {
                    throw new TransitException("KEY_REJECTED",
                            "공공데이터포털에서 서울특별시_대중교통환승경로 조회 서비스 활용신청이 필요합니다.");
                }
                if ("8".equals(code)) throw new TransitException("QUOTA_EXCEEDED", "오늘 대중교통 길찾기 한도를 다 썼습니다.");
                Object msg = h.get("headerMsg");
                throw new TransitException("UPSTREAM_ERROR",
                        msg == null ? "대중교통 길을 찾지 못했습니다." : String.valueOf(msg));
            }
        }
        List<Path> paths = new ArrayList<>();
        for (Object item : asList(find(root, "itemList"))) {
            if (!(item instanceof Map<?, ?> m)) continue;
            List<Ride> rides = new ArrayList<>();
            for (Object leg : asList(m.get("pathList"))) {
                if (!(leg instanceof Map<?, ?> p)) continue;
                Double fx = number(p.get("fx"));
                Double fy = number(p.get("fy"));
                Double tx = number(p.get("tx"));
                Double ty = number(p.get("ty"));
                if (fx == null || fy == null || tx == null || ty == null) continue;
                String routeNm = text(p.get("routeNm"));
                boolean rail = !asList(p.get("railLinkList")).isEmpty() || !text(p.get("railLinkId")).isEmpty();
                rides.add(new Ride(rideKind(routeNm, rail), routeNm, text(p.get("routeId")),
                        text(p.get("fname")), fx, fy, text(p.get("tname")), tx, ty));
            }
            if (rides.isEmpty()) continue;
            Double time = number(m.get("time"));
            Double distance = number(m.get("distance"));
            paths.add(new Path(
                    time == null ? 0 : (int) Math.round(time),
                    distance == null ? 0 : (int) Math.round(distance),
                    rides));
        }
        return paths;
    }

    /** 지하철인지 버스인지 — 지하철 구간에는 경유역 목록이 붙고, 노선 이름이 "~선" 으로 끝난다. */
    static String rideKind(String routeNm, boolean hasRail) {
        if (hasRail) return "subway";
        String name = routeNm == null ? "" : routeNm.trim();
        return SUBWAY_NAME.matcher(name).matches() ? "subway" : "bus";
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> jsonToMap(String text) {
        try {
            return JSON.readValue(text, Map.class);
        } catch (Exception e) {
            log.warn("서울 환승경로 응답을 읽지 못했습니다: {}", e.getClass().getSimpleName());
            throw new TransitException("UPSTREAM_ERROR", "대중교통 길찾기 응답을 읽지 못했습니다.");
        }
    }

    /** XML 을 같은 꼴의 Map 으로 — 같은 이름의 자식이 여럿이면 목록이 된다. */
    private static Map<String, Object> xmlToMap(String text) {
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            // 외부 엔티티를 읽지 않는다(XXE)
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setExpandEntityReferences(false);
            Document doc = factory.newDocumentBuilder()
                    .parse(new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8)));
            Map<String, Object> root = new LinkedHashMap<>();
            Element el = doc.getDocumentElement();
            root.put(el.getTagName(), elementValue(el));
            return root;
        } catch (TransitException e) {
            throw e;
        } catch (Exception e) {
            log.warn("서울 환승경로 XML 을 읽지 못했습니다: {}", e.getClass().getSimpleName());
            throw new TransitException("UPSTREAM_ERROR", "대중교통 길찾기 응답을 읽지 못했습니다.");
        }
    }

    @SuppressWarnings("unchecked")
    private static Object elementValue(Element el) {
        NodeList children = el.getChildNodes();
        Map<String, Object> map = new LinkedHashMap<>();
        boolean hasElement = false;
        for (int i = 0; i < children.getLength(); i += 1) {
            Node node = children.item(i);
            if (node.getNodeType() != Node.ELEMENT_NODE) continue;
            hasElement = true;
            Element child = (Element) node;
            Object value = elementValue(child);
            Object before = map.get(child.getTagName());
            if (before == null) {
                map.put(child.getTagName(), value);
            } else if (before instanceof List<?> list) {
                ((List<Object>) list).add(value);
            } else {
                List<Object> list = new ArrayList<>();
                list.add(before);
                list.add(value);
                map.put(child.getTagName(), list);
            }
        }
        return hasElement ? map : el.getTextContent().trim();
    }

    /** 몇 겹으로 싸여 있든 그 이름의 값을 처음 나오는 대로 찾는다. */
    static Object find(Object node, String name) {
        if (node instanceof Map<?, ?> map) {
            if (map.containsKey(name)) return map.get(name);
            for (Object value : map.values()) {
                Object found = find(value, name);
                if (found != null) return found;
            }
        } else if (node instanceof List<?> list) {
            for (Object value : list) {
                Object found = find(value, name);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static List<?> asList(Object value) {
        if (value == null) return List.of();
        if (value instanceof List<?> list) return list;
        if (value instanceof String s && s.isBlank()) return List.of();
        return List.of(value);
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value).trim();
    }

    private static Double number(Object value) {
        if (value instanceof Number n) return n.doubleValue();
        if (value instanceof String s && !s.isBlank()) {
            try {
                return Double.parseDouble(s.trim());
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return null;
    }
}
