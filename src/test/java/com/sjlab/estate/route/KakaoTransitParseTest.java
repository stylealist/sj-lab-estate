package com.sjlab.estate.route;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** 카카오 대중교통 응답 읽기 — 2026-12-17 실제 응답(강남역 → 은마 · 제주공항 → 제주시청)의 모양을 줄여 옮겼다. */
class KakaoTransitParseTest {

    private static String step(String type, String vehicles, String stops, String points) {
        return "{\"properties\":{\"type\":\"" + type + "\",\"distance\":1000,\"time\":300"
                + (vehicles == null ? "" : ",\"vehicles\":[" + vehicles + "]")
                + ",\"stops\":[" + stops + "]},\"path\":{\"points\":[" + points + "]}}";
    }

    private static String route(int totalTimeS, int transfers, int fare, String... steps) {
        return "{\"properties\":{\"type\":\"BUS\",\"totalDistance\":5000,\"totalTime\":" + totalTimeS
                + ",\"transfers\":" + transfers + ",\"fare\":{\"value\":" + fare + "}},\"steps\":["
                + String.join(",", steps) + "]}";
    }

    private static final String SUBWAY_A = step("SUBWAY", "{\"name\":\"신분당선\",\"type\":\"일반\"}",
            "{\"name\":\"강남\"},{\"name\":\"양재(서초구청)\"}", "[127.0281,37.4967],[127.0300,37.4900],[127.0351,37.4834]");
    private static final String WALK = step("WALKING", null,
            "{\"name\":\"양재(서초구청)\"},{\"name\":\"양재(서초구청)\"}", "[127.0351,37.4834],[127.0341,37.4845]");
    private static final String SUBWAY_B = step("SUBWAY", "{\"name\":\"3호선\",\"type\":\"일반\"}",
            "{\"name\":\"양재(서초구청)\"},{\"name\":\"매봉\"},{\"name\":\"대치\"}", "[127.0341,37.4845],[127.0470,37.4870],[127.0630,37.4945]");
    private static final String BUS_340 = step("BUS", "{\"name\":\"340\",\"type\":\"간선\"}",
            "{\"name\":\"강남역\"},{\"name\":\"은마아파트\"}", "[127.0276,37.4979],[127.0500,37.4990],[127.0655,37.4974]");

    @Test
    void readsRidesWithShapeAndFare() {
        String body = "{\"status\":\"OK\",\"properties\":{\"total\":2},\"routes\":["
                + route(1745, 0, 1500, BUS_340) + "," + route(1217, 1, 2550, SUBWAY_A, WALK, SUBWAY_B) + "]}";
        List<Map<String, Object>> paths = KakaoTransitClient.parse(body, 3);
        assertEquals(2, paths.size());
        Map<String, Object> fastest = paths.get(0);
        assertEquals(20, fastest.get("time_min"), "초를 분으로 반올림하고 빠른 순서로 놓는다");
        assertEquals(1, fastest.get("transfers"));
        assertEquals(2550, fastest.get("fare"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> rides = (List<Map<String, Object>>) fastest.get("rides");
        assertEquals(2, rides.size(), "걷는 구간은 탄 구간에 넣지 않는다");
        assertEquals("subway", rides.get(0).get("kind"));
        assertEquals("신분당선", rides.get(0).get("route_nm"));
        assertEquals("강남", rides.get(0).get("from_name"));
        assertEquals("양재(서초구청)", rides.get(0).get("to_name"));
        assertEquals(127.0281, (Double) rides.get(0).get("from_lon"), 1e-9, "타는 자리는 그 구간 길의 첫 점");
        assertEquals("대치", rides.get(1).get("to_name"));
        assertEquals("kakao", rides.get(1).get("shape_source"));
        assertEquals(3, ((List<?>) rides.get(1).get("shape")).size());
        // 자세히 보기 창용 — 탄 시간 · 정거장 수 · 갈아타며 걸은 시간(첫 구간에는 없다)
        assertEquals(5, rides.get(0).get("time_min"));
        assertEquals(1, rides.get(0).get("stop_count"));
        assertEquals(null, rides.get(0).get("walk_min"));
        assertEquals(2, rides.get(1).get("stop_count"));
        assertEquals(5, rides.get(1).get("walk_min"));
    }

    @Test
    void sameStopsAreGroupedAndExtraVehiclesBecomeAlso() {
        String jeju = step("BUS", "{\"name\":\"111\"},{\"name\":\"132\"},{\"name\":\"111\"}",
                "{\"name\":\"제주국제공항\"},{\"name\":\"제주시청\"}", "[126.4930,33.5070],[126.5312,33.4996]");
        String jeju2 = step("BUS", "{\"name\":\"122\"}",
                "{\"name\":\"제주국제공항\"},{\"name\":\"제주시청\"}", "[126.4930,33.5070],[126.5312,33.4996]");
        String body = "{\"status\":\"OK\",\"routes\":[" + route(1320, 0, 2000, jeju) + "," + route(1400, 0, 1150, jeju2) + "]}";
        List<Map<String, Object>> paths = KakaoTransitClient.parse(body, 3);
        assertEquals(1, paths.size(), "같은 정류장에서 타고 내리면 하나로 묶는다");
        @SuppressWarnings("unchecked")
        Map<String, Object> ride = ((List<Map<String, Object>>) paths.get(0).get("rides")).get(0);
        assertEquals("111", ride.get("route_nm"));
        assertEquals(List.of("132", "122"), ride.get("also"), "중복은 빼고 다른 노선만 적는다");
    }

    @Test
    void limitKeepsFastest() {
        String other = step("BUS", "{\"name\":\"4412\"}", "{\"name\":\"가\"},{\"name\":\"나\"}", "[127.0,37.5],[127.1,37.5]");
        String body = "{\"status\":\"OK\",\"routes\":[" + route(1745, 0, 1500, BUS_340) + ","
                + route(1217, 1, 2550, SUBWAY_A, WALK, SUBWAY_B) + "," + route(1300, 0, 1500, other) + "]}";
        assertEquals(2, KakaoTransitClient.parse(body, 2).size());
    }

    @Test
    void noRouteIsEmpty() {
        assertTrue(KakaoTransitClient.parse("{\"status\":\"NO_RESULTS\",\"properties\":{\"total\":0}}", 3).isEmpty());
        assertTrue(KakaoTransitClient.parse("{\"status\":\"STARTNODES_NULL\"}", 3).isEmpty());
        assertTrue(KakaoTransitClient.parse("{\"status\":\"EQUAL_POINTS\"}", 3).isEmpty());
    }

    @Test
    void invalidRequestIsError() {
        assertThrows(SeoulTransitClient.TransitException.class,
                () -> KakaoTransitClient.parse("{\"status\":\"INVALID_REQUEST\"}", 3));
        assertThrows(SeoulTransitClient.TransitException.class,
                () -> KakaoTransitClient.parse("<html>", 3));
    }

    @Test
    void nightOnlyRoutesGoLastAndDayNameLeads() {
        String night = step("BUS", "{\"name\":\"3001(심야)\"}", "{\"name\":\"공항\"},{\"name\":\"시청\"}", "[126.49,33.50],[126.53,33.49]");
        String mixed = step("BUS", "{\"name\":\"10(심야)\"},{\"name\":\"10\"}", "{\"name\":\"역\"},{\"name\":\"청\"}", "[127.0,37.5],[127.1,37.5]");
        String body = "{\"status\":\"OK\",\"routes\":[" + route(1260, 0, 1150, night) + "," + route(1400, 0, 1500, mixed) + "]}";
        List<Map<String, Object>> paths = KakaoTransitClient.parse(body, 3);
        @SuppressWarnings("unchecked")
        Map<String, Object> first = ((List<Map<String, Object>>) paths.get(0).get("rides")).get(0);
        assertEquals("10", first.get("route_nm"), "더 빨라도 심야 노선뿐인 경로는 뒤로 가고, 낮 노선이 대표가 된다");
        assertEquals(List.of("10(심야)"), first.get("also"));
    }
}
