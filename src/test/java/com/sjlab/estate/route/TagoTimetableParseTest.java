package com.sjlab.estate.route;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.LocalDateTime;
import java.util.List;
import org.junit.jupiter.api.Test;

/** TAGO 열차 · 고속버스 시각표 읽기 — 2026-12-17 실제 응답 모양을 줄여 옮겼다. */
class TagoTimetableParseTest {

    @Test
    void trainList() {
        String body = "{\"response\":{\"header\":{\"resultCode\":\"00\"},\"body\":{\"items\":{\"item\":["
                + "{\"trainno\":\"00003\",\"traingradename\":\"KTX\",\"depplandtime\":\"20261217052700\",\"arrplandtime\":\"20261217081600\",\"adultcharge\":\"54400\"},"
                + "{\"trainno\":\"00001\",\"traingradename\":\"KTX\",\"depplandtime\":\"20261217051300\",\"arrplandtime\":\"20261217075000\",\"adultcharge\":\"0\"}]}}}}";
        List<IntercityPlanner.Departure> rows = TagoTimetableClient.parse("train", body);
        assertEquals(2, rows.size());
        assertEquals(LocalDateTime.of(2026, 12, 17, 5, 13), rows.get(0).departAt()); // 출발 순서로 다시 놓는다
        assertEquals("1", rows.get(0).number());
        assertNull(rows.get(0).charge()); // 0 원은 모르는 값
        assertEquals(54400, rows.get(1).charge());
    }

    @Test
    void expressSingleItemIsObject() {
        String body = "{\"response\":{\"body\":{\"items\":{\"item\":{\"routeId\":\"NAEK010700\",\"depPlandTime\":202612170600,"
                + "\"arrPlandTime\":202612171000,\"charge\":43300,\"gradeNm\":\"우등\"}},\"totalCount\":1}}}";
        List<IntercityPlanner.Departure> rows = TagoTimetableClient.parse("express", body);
        assertEquals(1, rows.size());
        assertEquals("우등", rows.get(0).grade());
        assertEquals(LocalDateTime.of(2026, 12, 17, 10, 0), rows.get(0).arriveAt());
    }

    @Test
    void emptyAndBroken() {
        assertTrue(TagoTimetableClient.parse("train", "{\"response\":{\"body\":{\"items\":\"\",\"totalCount\":0}}}").isEmpty());
        assertTrue(TagoTimetableClient.parse("train", "<html>").isEmpty());
    }

    /** 공공데이터포털 문지기 오류는 200 으로도 온다 — 관리자 페이지 "외부 연동" 기록용(2026-12-23). */
    @Test
    void gateCodeFindsKeyAndQuotaErrors() {
        assertEquals("KEY_REJECTED", TagoTimetableClient.gateCode(
                "<OpenAPI_ServiceResponse><cmmMsgHeader><errMsg>SERVICE ERROR</errMsg>"
                        + "<returnReasonCode>30</returnReasonCode></cmmMsgHeader></OpenAPI_ServiceResponse>"));
        assertEquals("QUOTA_EXCEEDED", TagoTimetableClient.gateCode("<returnReasonCode>22</returnReasonCode>"));
        assertNull(TagoTimetableClient.gateCode("{\"response\":{\"header\":{\"resultCode\":\"00\"}}}"));
        assertNull(TagoTimetableClient.gateCode("{\"response\":{\"header\":{\"resultCode\":\"03\"}}}")); // 결과 없음
        assertEquals("KEY_REJECTED", TagoTimetableClient.gateCode("{\"response\":{\"header\":{\"resultCode\":\"30\"}}}"));
        assertNull(TagoTimetableClient.gateCode(null));
    }
}