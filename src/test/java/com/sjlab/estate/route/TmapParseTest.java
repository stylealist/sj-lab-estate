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

    @Test
    void placesPreferEntranceAndRoadAddress() {
        Map<String, Object> station = new java.util.HashMap<>();
        station.put("name", "강남역[수도권2호선]");
        station.put("frontLon", "127.02796290");
        station.put("frontLat", "37.49804637");
        station.put("noorLon", "127.1");
        station.put("noorLat", "37.6");
        station.put("upperAddrName", "서울");
        station.put("middleAddrName", "강남구");
        station.put("lowerAddrName", "역삼동");
        station.put("firstNo", "858");
        station.put("secondNo", "0");
        station.put("newAddressList", Map.of("newAddress", List.of(Map.of("fullAddressRoad", "서울 강남구 강남대로 지하 396"))));
        Map<String, Object> lot = new java.util.HashMap<>();
        lot.put("name", "서울 강남구 대치동 316");
        lot.put("frontLon", "0");
        lot.put("frontLat", "0");
        lot.put("noorLon", "127.06526508");
        lot.put("noorLat", "37.49738045");
        lot.put("upperAddrName", "서울");
        lot.put("middleAddrName", "강남구");
        lot.put("lowerAddrName", "대치동");
        lot.put("firstNo", "316");
        lot.put("secondNo", "0");
        Map<String, Object> noCoord = Map.of("name", "좌표 없음");
        List<Map<String, Object>> out = TmapClient.parsePlaces(
                Map.of("searchPoiInfo", Map.of("pois", Map.of("poi", List.of(station, lot, noCoord)))));
        assertEquals(2, out.size());
        assertEquals("서울 강남구 강남대로 지하 396", out.get(0).get("address"));
        assertEquals(127.0279629, (Double) out.get(0).get("lon"), 1e-7);
        assertEquals("서울 강남구 대치동 316", out.get(1).get("address"));
        assertEquals(127.06526508, (Double) out.get(1).get("lon"), 1e-7);
    }

    @Test
    void noPlacesIsEmpty() {
        assertEquals(0, TmapClient.parsePlaces(null).size());
        assertEquals(0, TmapClient.parsePlaces(Map.of("searchPoiInfo", Map.of())).size());
    }

    @Test
    void addressUsesBuildingNameAndRoad() {
        Map<String, Object> info = new java.util.HashMap<>();
        info.put("city_do", "서울특별시");
        info.put("gu_gun", "강남구");
        info.put("eup_myun", "");
        info.put("legalDong", "대치동");
        info.put("ri", "");
        info.put("bunji", "316");
        info.put("roadName", "삼성로");
        info.put("buildingIndex", "212");
        info.put("buildingName", "은마아파트(29동)");
        Map<String, Object> out = TmapClient.parseAddress(Map.of("addressInfo", info));
        assertEquals("은마아파트(29동)", out.get("name"));
        assertEquals("서울특별시 강남구 삼성로 212", out.get("address"));

        info.put("buildingName", "");
        info.put("roadName", "");
        info.put("buildingIndex", "");
        info.put("roadName", "역삼로70길");
        info.put("buildingIndex", "22");
        out = TmapClient.parseAddress(Map.of("addressInfo", info));
        assertEquals("역삼로70길 22", out.get("name"));
        assertEquals("서울특별시 강남구 대치동 316", out.get("address"));

        info.put("roadName", "");
        info.put("buildingIndex", "");
        out = TmapClient.parseAddress(Map.of("addressInfo", info));
        assertEquals("대치동 316", out.get("name"));
        assertEquals("서울특별시 강남구", out.get("address"));
        assertNull(TmapClient.parseAddress(Map.of()));
    }
    @Test
    void guideComesFromPointDescriptions() {
        Map<String, Object> response = Map.of("features", List.of(
                point("SP", Map.of("totalDistance", 900, "totalTime", 600, "description", "강남역 출발"), 127.0, 37.5),
                line(new double[] {127.0, 37.5}, new double[] {127.01, 37.5}),
                point("GP", Map.of("description", "역삼역사거리에서  우회전 후 테헤란로를 따라 500m 이동"), 127.01, 37.5),
                point("GP", Map.of("description", "역삼역사거리에서  우회전 후 테헤란로를 따라 500m 이동"), 127.01, 37.5),
                line(new double[] {127.01, 37.5}, new double[] {127.02, 37.5}),
                point("EP", Map.of("description", "도착"), 127.02, 37.5)));
        TmapClient.Leg leg = TmapClient.parse(response);
        // 빈칸을 하나로 줄이고, 바로 앞과 같은 줄은 한 번만 남긴다
        assertEquals(List.of("강남역 출발", "역삼역사거리에서 우회전 후 테헤란로를 따라 500m 이동", "도착"), leg.guide());
    }
}
