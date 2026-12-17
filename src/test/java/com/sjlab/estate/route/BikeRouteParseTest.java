package com.sjlab.estate.route;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

/** 자전거 길(OSRM) 응답 읽기 — 2026-12-17 실제 응답 모양을 줄여 옮겼다. */
class BikeRouteParseTest {

    @Test
    void route() {
        String body = "{\"code\":\"Ok\",\"routes\":[{\"distance\":4287.1,\"duration\":1056.3,"
                + "\"geometry\":{\"type\":\"LineString\",\"coordinates\":[[127.0276,37.4979],[127.04,37.50],[127.0655,37.4974]]}}]}";
        TmapClient.Leg leg = BikeRouteClient.parse(body);
        assertEquals(4287.1, leg.distanceM(), 0.01);
        assertEquals(1056.3, leg.timeS(), 0.01);
        assertEquals(3, leg.path().size());
    }

    @Test
    void noRoute() {
        TmapClient.TmapException e = assertThrows(TmapClient.TmapException.class,
                () -> BikeRouteClient.parse("{\"code\":\"NoRoute\",\"routes\":[]}"));
        assertEquals("NO_ROUTE", e.code());
    }
}
