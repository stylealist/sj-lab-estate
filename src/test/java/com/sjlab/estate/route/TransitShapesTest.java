package com.sjlab.estate.route;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class TransitShapesTest {

    private static final TransitShapes SHAPES = new TransitShapes();

    private static double length(List<double[]> points) {
        double sum = 0;
        for (int i = 1; i < points.size(); i++) sum += TransitShapes.meters(points.get(i - 1), points.get(i));
        return sum;
    }

    /** 2026-12-17 실제 응답의 역 좌표 그대로 — 강남 → 역삼 → 선릉 → 삼성. */
    @Test
    void line2FollowsTrack() {
        double[] gangnam = {127.0279353277511, 37.4980170747733};
        double[] samseong = {127.06300489504586, 37.50877174611049};
        List<double[]> path = SHAPES.subway("2호선", gangnam, samseong);
        assertNotNull(path);
        double len = length(path);
        // 테헤란로 아래로 거의 곧게 간다 — 점은 적고 길이가 곧은 거리와 비슷하다
        assertTrue(len > 3000 && len < 4500, "강남 → 삼성 선로 길이 " + len);
    }

    /** 굽은 구간 — 교대 → 방배 → 사당. 점이 여럿이어야 선로를 따라간 것이다. */
    @Test
    void line2BendsAlongTrack() {
        List<double[]> path = SHAPES.subway("2호선", new double[] {127.0141, 37.4934}, new double[] {126.9816, 37.4765});
        assertNotNull(path);
        assertTrue(path.size() > 6, "선로를 따라 점이 여럿이어야 한다: " + path.size());
        double len = length(path);
        double straight = TransitShapes.meters(new double[] {127.0141, 37.4934}, new double[] {126.9816, 37.4765});
        assertTrue(len > straight && len < straight * 1.6, "교대 → 사당 " + len + " / 곧은 거리 " + straight);
    }

    @Test
    void sourceNameDiffersFromTrackName() {
        // 원천은 "분당선", 자료는 "수인·분당선"
        List<double[]> path = SHAPES.subway("분당선", new double[] {127.0491, 37.5046}, new double[] {127.0530, 37.4963});
        assertNotNull(path);
        assertTrue(length(path) < 2500);
        assertNotNull(SHAPES.subway("신분당선", new double[] {127.0276, 37.4969}, new double[] {127.0347, 37.4841}));
    }

    @Test
    void farFromAnyTrackGivesNothing() {
        assertNull(SHAPES.subway("2호선", new double[] {126.50, 37.10}, new double[] {126.52, 37.12}));
    }

    /** 가는 길(동쪽으로)과 오는 길(서쪽으로, 30m 북쪽)이 한 줄인 버스 노선. */
    @Test
    void busCutTakesForwardDirection() {
        List<double[]> line = new ArrayList<>();
        for (int i = 0; i <= 20; i++) line.add(new double[] {127.00 + i * 0.001, 37.50});
        for (int i = 20; i >= 0; i--) line.add(new double[] {127.00 + i * 0.001, 37.5003});
        // 서쪽으로 가는 손님 — 오는 길에서 잘라야 한다
        List<double[]> cut = TransitShapes.cutAlong(line, new double[] {127.015, 37.5002}, new double[] {127.005, 37.5002}, 250);
        assertNotNull(cut);
        double len = length(cut);
        assertTrue(len < 1200, "되돌아 한 바퀴 돌면 안 된다: " + len);
        assertEquals(37.5003, cut.get(1)[1], 1e-9);
    }

    @Test
    void busCutWrapsOnLoop() {
        List<double[]> loop = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            double a = 2 * Math.PI * i / 40;
            loop.add(new double[] {127.0 + 0.01 * Math.cos(a), 37.5 + 0.01 * Math.sin(a)});
        }
        // 마지막 점 근처에서 타서 처음 점 근처에서 내린다
        List<double[]> cut = TransitShapes.cutAlong(loop, loop.get(38), loop.get(2), 250);
        assertNotNull(cut);
        assertTrue(cut.size() <= 8, "넘어가서 짧게: " + cut.size());
    }

    @Test
    void routePathParses() {
        String body = "{\"msgHeader\":{\"headerCd\":\"0\"},\"msgBody\":{\"itemList\":["
                + "{\"no\":\"2\",\"gpsX\":\"127.01\",\"gpsY\":\"37.5\"},"
                + "{\"no\":\"1\",\"gpsX\":\"127.00\",\"gpsY\":\"37.5\"}]}}";
        List<double[]> path = SeoulTransitClient.parseRoutePath(body);
        assertEquals(2, path.size());
        assertEquals(127.00, path.get(0)[0], 1e-9);
    }
}
