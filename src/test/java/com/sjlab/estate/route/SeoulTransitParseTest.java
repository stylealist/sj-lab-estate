package com.sjlab.estate.route;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** 서울 환승경로 응답 읽기 — 명세에 틀이 없어 넓게 읽는 부분을 지킨다(2026-12-17). */
class SeoulTransitParseTest {

    @Test
    void readsJsonWithListAndSingleObject() {
        String body = "{\"comMsgHeader\":{},\"msgHeader\":{\"headerCd\":\"0\",\"headerMsg\":\"정상\",\"itemCount\":0},"
                + "\"msgBody\":{\"itemList\":["
                + "{\"distance\":\"5012\",\"time\":\"26\",\"pathList\":["
                + "{\"fname\":\"강남\",\"fx\":\"127.0276\",\"fy\":\"37.4979\",\"routeNm\":\"2호선\",\"tname\":\"교대\",\"tx\":\"127.0141\",\"ty\":\"37.4934\",\"railLinkList\":[{\"railLinkId\":\"1\"}]},"
                + "{\"fname\":\"교대\",\"fx\":\"127.0141\",\"fy\":\"37.4934\",\"routeNm\":\"3호선\",\"tname\":\"대치\",\"tx\":\"127.0634\",\"ty\":\"37.4946\"}]},"
                + "{\"distance\":\"4700\",\"time\":\"29\",\"pathList\":"
                + "{\"fname\":\"강남역8번출구\",\"fx\":\"127.028\",\"fy\":\"37.499\",\"routeNm\":\"340\",\"tname\":\"은마아파트\",\"tx\":\"127.063\",\"ty\":\"37.498\"}}"
                + "]}}";
        List<SeoulTransitClient.Path> paths = SeoulTransitClient.parse(body);
        assertEquals(2, paths.size());
        assertEquals(26, paths.get(0).timeMin());
        assertEquals(5012, paths.get(0).distanceM());
        assertEquals(2, paths.get(0).rides().size());
        assertEquals("subway", paths.get(0).rides().get(0).kind());
        assertEquals("subway", paths.get(0).rides().get(1).kind());
        // pathList 가 배열이 아니라 객체 하나로 와도 읽는다
        assertEquals(1, paths.get(1).rides().size());
        assertEquals("bus", paths.get(1).rides().get(0).kind());
        assertEquals("은마아파트", paths.get(1).rides().get(0).toName());
    }

    @Test
    void readsXmlToo() {
        String body = "<?xml version=\"1.0\" encoding=\"UTF-8\"?><ServiceResult><msgHeader><headerCd>0</headerCd>"
                + "<headerMsg>정상</headerMsg></msgHeader><msgBody><itemList><distance>3000</distance><time>18</time>"
                + "<pathList><fname>A</fname><fx>127.01</fx><fy>37.50</fy><routeNm>146</routeNm><tname>B</tname>"
                + "<tx>127.03</tx><ty>37.51</ty></pathList></itemList></msgBody></ServiceResult>";
        List<SeoulTransitClient.Path> paths = SeoulTransitClient.parse(body);
        assertEquals(1, paths.size());
        assertEquals(18, paths.get(0).timeMin());
        assertEquals("146", paths.get(0).rides().get(0).routeNm());
        assertEquals("bus", paths.get(0).rides().get(0).kind());
    }

    @Test
    void noResultIsEmptyNotError() {
        String body = "{\"msgHeader\":{\"headerCd\":\"4\",\"headerMsg\":\"결과가 없습니다.\"},\"msgBody\":{\"itemList\":null}}";
        assertTrue(SeoulTransitClient.parse(body).isEmpty());
        assertTrue(SeoulTransitClient.parse("").isEmpty());
    }

    @Test
    void gatekeeperErrorsHaveCodes() {
        String notRegistered = "<OpenAPI_ServiceResponse><cmmMsgHeader><errMsg>SERVICE ERROR</errMsg>"
                + "<returnAuthMsg>SERVICE_KEY_IS_NOT_REGISTERED_ERROR</returnAuthMsg><returnReasonCode>30</returnReasonCode>"
                + "</cmmMsgHeader></OpenAPI_ServiceResponse>";
        SeoulTransitClient.TransitException e1 =
                assertThrows(SeoulTransitClient.TransitException.class, () -> SeoulTransitClient.parse(notRegistered));
        assertEquals("KEY_REJECTED", e1.code());
        String quota = notRegistered.replace(">30<", ">22<");
        assertEquals("QUOTA_EXCEEDED",
                assertThrows(SeoulTransitClient.TransitException.class, () -> SeoulTransitClient.parse(quota)).code());
    }

    @Test
    void rideKindByName() {
        assertEquals("subway", SeoulTransitClient.rideKind("신분당선", false));
        assertEquals("subway", SeoulTransitClient.rideKind("공항철도", false));
        assertEquals("bus", SeoulTransitClient.rideKind("강남06", false));
        assertEquals("bus", SeoulTransitClient.rideKind("N13", false));
        assertEquals("subway", SeoulTransitClient.rideKind("", true));
    }

    @Test
    void capitalAreaOnly() {
        assertTrue(RouteService.inTransitArea(new double[] {127.0276, 37.4979}));
        assertTrue(!RouteService.inTransitArea(new double[] {129.0756, 35.1796})); // 부산
    }

    /** 2026-12-17 실제 응답(서울역 → 판교)의 꼴 그대로 — 앞의 세 경로가 버스 번호만 다른 같은 길이었다. */
    @Test
    void sameStopPathsAreGrouped() {
        String body = "{\"comMsgHeader\":{\"errMsg\":null,\"returnCode\":null},"
                + "\"msgHeader\":{\"headerMsg\":\"\",\"headerCd\":\"0\",\"itemCount\":0},\"msgBody\":{\"itemList\":["
                + bus("26", "9000-1성남") + "," + bus("26", "9000예성남") + "," + bus("26", "1150용인") + ","
                + "{\"time\":\"31\",\"distance\":\"5000\",\"pathList\":[{\"routeNm\":\"4호선\",\"fname\":\"서울역\","
                + "\"fx\":\"126.9723\",\"fy\":\"37.5530\",\"tname\":\"사당\",\"tx\":\"126.9816\",\"ty\":\"37.4765\","
                + "\"railLinkList\":[{\"railLinkId\":\"1\"}]}]},"
                + bus("33", "9003") + "]}}";
        List<SeoulTransitClient.Path> paths = SeoulTransitClient.parse(body);
        assertEquals(5, paths.size());
        assertEquals(26, paths.get(0).timeMin());
        List<Map<String, Object>> out = RouteService.buildTransitPaths(paths, 3);
        assertEquals(2, out.size()); // 같은 길 넷이 하나로, 지하철이 둘째
        @SuppressWarnings("unchecked")
        Map<String, Object> first = ((List<Map<String, Object>>) out.get(0).get("rides")).get(0);
        assertEquals("9000-1성남", first.get("route_nm"));
        assertEquals(List.of("9000예성남", "1150용인", "9003"), first.get("also"));
        @SuppressWarnings("unchecked")
        Map<String, Object> second = ((List<Map<String, Object>>) out.get(1).get("rides")).get(0);
        assertEquals("subway", second.get("kind"));
        assertTrue(!out.get(0).containsKey("distance_m"));
    }

    private static String bus(String time, String name) {
        return "{\"time\":\"" + time + "\",\"distance\":\"4176\",\"pathList\":[{\"routeNm\":\"" + name + "\","
                + "\"fname\":\"서울역버스환승센터\",\"fx\":\"126.9727\",\"fy\":\"37.5553\","
                + "\"tname\":\"판교역.낙생육교.현대백화점\",\"tx\":\"127.1110\",\"ty\":\"37.3940\",\"railLinkList\":null}]}";
    }

    @Test
    void shortTripsAreWalked() {
        assertTrue(RouteService.meters(new double[] {127.0655, 37.4974}, new double[] {127.0656, 37.4975}) < RouteService.TRANSIT_MIN_M);
        double gangnamToEunma = RouteService.meters(new double[] {127.0276, 37.4979}, new double[] {127.0655, 37.4974});
        assertTrue(gangnamToEunma > 3300 && gangnamToEunma < 3400, "강남역 → 은마 약 3.35km");
    }

    /** 2026-12-17 실측 — 수원역 → 수원시청처럼 서울을 지나지 않는 구간은 코드 1 로 온다. */
    @Test
    void codeOneIsNoResult() {
        String body = "{\"msgHeader\":{\"headerMsg\":\"XML Parsing Error\",\"headerCd\":\"1\",\"itemCount\":0},"
                + "\"msgBody\":{\"itemList\":null}}";
        assertTrue(SeoulTransitClient.parse(body).isEmpty());
    }
}
