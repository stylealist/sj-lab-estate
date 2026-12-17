package com.sjlab.estate.route;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** 먼 거리 기차 · 고속버스 경로 짜기(2026-12-17). 시각표 · 앞뒤 길은 가짜로 준다. */
class IntercityPlannerTest {

    private static final double[] GANGNAM = {127.0276, 37.4979};
    private static final double[] HAEUNDAE = {129.1604, 35.1631};
    private static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 17, 10, 0);

    private static final List<IntercityPlanner.Hub> HUBS = List.of(
            new IntercityPlanner.Hub("train", "SUSEO", "수서역", 127.1042, 37.4876),
            new IntercityPlanner.Hub("train", "SEOUL", "서울역", 126.9707, 37.5547),
            new IntercityPlanner.Hub("train", "BUSAN", "부산역", 129.0413, 35.1151),
            new IntercityPlanner.Hub("express", "EXP_SEOUL", "서울경부 터미널", 127.0050, 37.5049),
            new IntercityPlanner.Hub("express", "EXP_BUSAN", "부산 터미널", 129.0920, 35.2840));

    /** 걷기 아님 · 항상 30분 · 요금 1,500원 · 지하철 한 구간. */
    private static final IntercityPlanner.LegFinder LEGS = (from, to) -> new IntercityPlanner.Leg(30, 1500,
            List.of(Map.of("kind", "subway", "route_nm", "2호선")), false);

    private static IntercityPlanner.Departure at(String grade, int depH, int depM, int arrH, int arrM, Integer charge) {
        LocalDate day = NOW.toLocalDate();
        return new IntercityPlanner.Departure(grade, "1",
                day.atTime(depH, depM), day.atTime(arrH, arrM), charge);
    }

    private static class FakeTimetables implements IntercityPlanner.Timetables {
        final List<String> asked = new ArrayList<>();
        Map<String, List<IntercityPlanner.Departure>> today = Map.of();
        Map<String, List<IntercityPlanner.Departure>> tomorrow = Map.of();

        public boolean isConfigured() {
            return true;
        }

        public List<IntercityPlanner.Departure> departures(String mode, String dep, String arr, LocalDate day) {
            asked.add(dep + ">" + arr + "@" + day);
            Map<String, List<IntercityPlanner.Departure>> book = day.equals(NOW.toLocalDate()) ? today : tomorrow;
            return book.getOrDefault(dep + ">" + arr, List.of());
        }
    }

    @Test
    void picksFirstCatchableTrainAndFastestStation() {
        FakeTimetables tt = new FakeTimetables();
        tt.today = Map.of(
                // 10:20 은 역까지 30분 + 여유 10분이라 못 탄다 → 10:45
                "SUSEO>BUSAN", List.of(at("KTX", 10, 20, 12, 50, 52900), at("KTX", 10, 45, 13, 15, 52900),
                        at("KTX", 11, 30, 14, 0, 52900)),
                "SEOUL>BUSAN", List.of(at("KTX", 11, 0, 13, 40, 59800)));
        List<Map<String, Object>> paths = new IntercityPlanner(tt, HUBS).plan(GANGNAM, HAEUNDAE, NOW, LEGS);
        Map<String, Object> train = paths.stream().filter(p -> "train".equals(p.get("intercity"))).findFirst().orElseThrow();
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> rides = (List<Map<String, Object>>) train.get("rides");
        Map<String, Object> main = rides.get(1);
        assertEquals("수서역", main.get("from_name"));
        assertEquals("SRT", main.get("route_nm")); // 수서에서 타는 KTX 등급은 SRT
        assertEquals("10:45", main.get("dep_time"));
        assertEquals(List.of("11:30"), main.get("later"));
        assertEquals("13:45", train.get("arrive_at")); // 13:15 + 30분
        assertEquals(225, train.get("time_min")); // 10:00 → 13:45
        assertEquals(52900 + 1500 + 1500, train.get("fare"));
        assertEquals(3, rides.size());
        assertEquals(2, train.get("transfers"));
        assertFalse((Boolean) train.get("next_day"));
    }

    @Test
    void usesTomorrowWhenNothingLeftToday() {
        FakeTimetables tt = new FakeTimetables();
        tt.tomorrow = Map.of("SUSEO>BUSAN", List.of(new IntercityPlanner.Departure("KTX", "1",
                NOW.toLocalDate().plusDays(1).atTime(5, 30), NOW.toLocalDate().plusDays(1).atTime(8, 6), 52900)));
        List<Map<String, Object>> paths = new IntercityPlanner(tt, HUBS).plan(GANGNAM, HAEUNDAE, NOW, LEGS);
        assertEquals(1, paths.size());
        assertTrue((Boolean) paths.get(0).get("next_day"));
        assertEquals("05:30", paths.get(0).get("depart_at"));
    }

    @Test
    void estimatedLegsKeepTrainButDropFare() {
        FakeTimetables tt = new FakeTimetables();
        tt.today = Map.of("EXP_SEOUL>EXP_BUSAN", List.of(at("우등", 12, 0, 16, 10, 43300)));
        IntercityPlanner.LegFinder unknown = (from, to) -> new IntercityPlanner.Leg(40, null, List.of(), true);
        List<Map<String, Object>> paths = new IntercityPlanner(tt, HUBS).plan(GANGNAM, HAEUNDAE, NOW, unknown);
        assertEquals("express", paths.get(0).get("intercity"));
        assertNull(paths.get(0).get("fare"));
        assertTrue((Boolean) paths.get(0).get("legs_estimated"));
    }

    @Test
    void nearbyTripAsksNothing() {
        FakeTimetables tt = new FakeTimetables();
        double[] jamsil = {127.1000, 37.5133};
        assertTrue(new IntercityPlanner(tt, HUBS).plan(GANGNAM, jamsil, NOW, LEGS).isEmpty());
        assertTrue(tt.asked.isEmpty()); // 30km 넘게 떨어진 역 짝이 없다
    }

    @Test
    void earliestArrivalBeatsEarliestDeparture() {
        List<IntercityPlanner.Departure> rows = List.of(
                at("무궁화호", 14, 2, 19, 53, 30100), at("KTX", 14, 30, 17, 10, 59800), at("KTX", 14, 30, 17, 10, 59800),
                at("KTX", 15, 0, 17, 40, 59800));
        IntercityPlanner.Departure best = IntercityPlanner.firstAfter(rows, NOW.withHour(13).withMinute(50));
        assertEquals("KTX", best.grade());
        assertEquals(14, best.departAt().getHour());
        assertEquals(30, best.departAt().getMinute());
    }

    @Test
    void walkingEstimate() {
        assertEquals(5, IntercityPlanner.estimateMinutes(400));
        assertEquals(35, IntercityPlanner.estimateMinutes(10_000));
    }
}
