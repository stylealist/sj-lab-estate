package com.sjlab.estate.route;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * TMAP 응답을 읽는 부분만 시험한다(키 없이 돈다).
 *
 * <p>응답 꼴은 TMAP 문서의 예시를 줄인 것이다 — 출발점 Point 에 합계, LineString 들에 길 좌표.
 */
class TmapParseTest {

    private static Map<String, Object> point(String type, Map<String, Object> props, double lon, double lat) {
        return Map.of(
                "type", "Feature",
                "geometry", Map.of("type", "Point", "coordinates", List.of(lon, lat)),
                "properties", props);
    }

    private static Map<String, Object> line(double[]... coords) {
        List<Object> list = new ArrayList<>();
        for (double[] c : coords) list.add(List.of(c[0], c[1]));
        return Map.of(
                "type", "Feature",
                "geometry", Map.of("type", "LineString", "coordinates", list),
                "properties", Map.of("distance", 100, "time", 80));
    }

    @Test
    void walkResponse() {
        Map<String, Object> response = Map.of(
                "type", "FeatureCollection",
                "features", List.of(
                        point("SP", Map.of("totalDistance", 632, "totalTime", 513, "pointType", "SP"), 127.05, 37.49),
                        line(new double[] {127.05, 37.49}, new double[] {127.051, 37.491}),
                        point("GP", Map.of("pointType", "GP"), 127.051, 37.491),
                        line(new double[] {127.051, 37.491}, new double[] {127.052, 37.492}),
                        point("EP", Map.of("pointType", "EP"), 127.052, 37.492)));
        TmapClient.Leg leg = TmapClient.parse(response);
        assertEquals(632, leg.distanceM());
        assertEquals(513, leg.timeS());
        assertNull(leg.taxiFare());
        // 이어지는 자리의 같은 점은 하나로 — 3개
        assertEquals(3, leg.path().size());
        assertEquals(127.052, leg.path().get(2)[0]);
    }

    @Test
    void carResponseWithTaxiFareAsText() {
        Map<String, Object> response = Map.of(
                "features", List.of(
                        point("S", Map.of("totalDistance", "2411", "totalTime", "420", "taxiFare", 6100), 127.05, 37.49),
                        line(new double[] {127.05, 37.49}, new double[] {127.06, 37.50})));
        TmapClient.Leg leg = TmapClient.parse(response);
        assertEquals(2411, leg.distanceM());
        assertEquals(420, leg.timeS());
        assertEquals(6100, leg.taxiFare());
    }

    @Test
    void emptyResponseIsNoRoute() {
        TmapClient.TmapException e =
                assertThrows(TmapClient.TmapException.class, () -> TmapClient.parse(Map.of("features", List.of())));
        assertEquals("NO_ROUTE", e.code());
    }

    @Test
    void thinKeepsEnds() {
        List<double[]> path = new ArrayList<>();
        for (int i = 0; i < 1000; i += 1) path.add(new double[] {i, i});
        List<double[]> out = RouteService.thin(path);
        assertEquals(300, out.size());
        assertEquals(0, out.get(0)[0]);
        assertEquals(999, out.get(out.size() - 1)[0]);
    }
}
