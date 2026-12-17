package com.sjlab.estate.route;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.InputStream;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

/**
 * 먼 거리 대중교통 — 기차 · 고속버스를 넣은 길(2026-12-17 사용자 요청: "강남에서 부산으로 찍었을 때
 * 대중교통 경로가 안내되지 않아").
 *
 * <p>카카오 대중교통은 도시 안 교통만 줘 서울 → 부산이 "결과 없음" 이었다. 그래서 세 토막으로 잇는다.
 * <ol>
 *   <li>출발지 → 가까운 기차역 · 고속버스 터미널 — 카카오 대중교통(가까우면 걷기)</li>
 *   <li>역 → 역 — TAGO 시각표에서 <b>지금 가서 탈 수 있는 첫 편</b></li>
 *   <li>도착 역 → 도착지 — 카카오 대중교통</li>
 * </ol>
 *
 * <p><b>역 고르기</b>: 출발 · 도착에서 40km 안의 주요 역(기차 4곳 · 터미널 2곳)을 모두 짝지어 시각표를 묻고,
 * "역까지 어림 시간 + 10분 여유" 뒤에 떠나는 편 중 <b>가장 일찍 도착하는 편</b>으로 짝을 고른다.
 * <b>먼저 떠나는 편이 아니다</b> — 서울역 14:02 무궁화호(19:53 도착)가 14:30 KTX 를 밀어냈다(2026-12-17 실제 발생).
 * 기차 후보가 3곳이면 신사동에서 수서역이 빠졌다(용산 · 서울 · 청량리가 더 가깝다). 고른 짝만 카카오에 실제
 * 길을 물어(호출을 아낀다) 그 시간으로 편을 다시 고른다. 오늘 남은 편이 없으면 내일 첫 편이다.
 *
 * <p>역 목록과 위치는 {@code transit/intercity-hubs.json}(도구 {@code tools/build-intercity-hubs.py})이다 —
 * TAGO 는 위치를 주지 않는다. 작은 역은 넣지 않았다(열차가 거의 서지 않아 시각표가 빈다).
 *
 * <p>기차 · 고속버스 구간은 <b>두 역을 곧게 잇는다</b> — 시각표에는 선로 모양이 없다. 화면이 그렇게 적는다.
 */
@Component
public class IntercityPlanner {

    private static final Logger log = LoggerFactory.getLogger(IntercityPlanner.class);
    private static final DateTimeFormatter HHMM = DateTimeFormatter.ofPattern("HH:mm");
    static final double HUB_RADIUS_M = 40_000;
    static final double MIN_GAP_M = 30_000;
    static final int BUFFER_MIN = 10;
    private static final Map<String, Integer> CANDIDATES = Map.of("train", 4, "express", 2);
    /** SRT 는 TAGO 에서 KTX 등급으로 온다 — 수서 · 동탄에서 타고 내리면 SRT 로 적는다. */
    private static final Set<String> SRT_STATIONS = Set.of("수서역", "동탄역");

    /** 시각표 — 운영은 {@link TagoTimetableClient}, 시험은 가짜. */
    public interface Timetables {
        boolean isConfigured();

        List<Departure> departures(String mode, String depId, String arrId, LocalDate day);
    }

    /** 역까지 · 역에서 길 — 운영은 카카오(RouteService), 시험은 가짜. */
    public interface LegFinder {
        Leg find(double[] from, double[] to);
    }

    public record Departure(String grade, String number, LocalDateTime departAt, LocalDateTime arriveAt, Integer charge) {}

    /** {@code estimated} 면 카카오에 묻지 못해 어림한 시간이고 탄 구간이 없다. 걷기만이면 요금 0. */
    public record Leg(int minutes, Integer fare, List<Map<String, Object>> rides, boolean estimated) {}

    record Hub(String mode, String id, String name, double lon, double lat) {
        double[] point() {
            return new double[] {lon, lat};
        }
    }

    private record Candidate(Hub from, Hub to, List<Departure> today, Departure first, LocalDateTime arrive) {}

    private final Timetables timetables;
    private final List<Hub> hubs;
    private final ExecutorService executor = Executors.newFixedThreadPool(6, runnable -> {
        Thread thread = new Thread(runnable, "intercity");
        thread.setDaemon(true);
        return thread;
    });

    @Autowired
    public IntercityPlanner(TagoTimetableClient timetables) {
        this(timetables, loadHubs());
    }

    IntercityPlanner(Timetables timetables, List<Hub> hubs) {
        this.timetables = timetables;
        this.hubs = hubs;
    }

    public boolean isConfigured() {
        return timetables.isConfigured() && !hubs.isEmpty();
    }

    /**
     * 기차 · 고속버스 경로를 종류마다 하나씩(못 찾은 종류는 빠진다). 모양은 카카오 경로와 같고
     * {@code intercity}(train · express) · {@code depart_at} · {@code arrive_at} · {@code next_day} 가 더 붙는다.
     * {@code time_min} 은 <b>지금 떠나면 도착하기까지</b>(기다리는 시간 포함)다.
     */
    public List<Map<String, Object>> plan(double[] a, double[] b, LocalDateTime now, LegFinder legs) {
        List<CompletableFuture<Map<String, Object>>> jobs = new ArrayList<>();
        for (String mode : List.of("train", "express")) {
            jobs.add(CompletableFuture.supplyAsync(() -> planMode(mode, a, b, now, legs), executor));
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (CompletableFuture<Map<String, Object>> job : jobs) {
            try {
                Map<String, Object> path = job.get(20, TimeUnit.SECONDS);
                if (path != null) out.add(path);
            } catch (Exception e) {
                log.warn("기차 · 고속버스 경로 실패: {}", e.getClass().getSimpleName());
            }
        }
        out.sort(Comparator.comparingInt(path -> (Integer) path.get("time_min")));
        return out;
    }

    private Map<String, Object> planMode(String mode, double[] a, double[] b, LocalDateTime now, LegFinder legs) {
        List<Hub> origins = nearest(mode, a);
        List<Hub> dests = nearest(mode, b);
        List<Hub[]> pairs = new ArrayList<>();
        for (Hub o : origins) {
            for (Hub d : dests) {
                if (!o.id().equals(d.id()) && RouteService.meters(o.point(), d.point()) >= MIN_GAP_M) pairs.add(new Hub[] {o, d});
            }
        }
        if (pairs.isEmpty()) return null;
        // 짝마다 시각표를 함께 묻는다(6시간 담아 두므로 같은 짝은 다시 묻지 않는다)
        List<CompletableFuture<List<Departure>>> fetches = new ArrayList<>();
        for (Hub[] pair : pairs) {
            fetches.add(CompletableFuture.supplyAsync(
                    () -> timetables.departures(mode, pair[0].id(), pair[1].id(), now.toLocalDate()), executor));
        }
        Candidate best = null;
        for (int i = 0; i < pairs.size(); i++) {
            List<Departure> today;
            try {
                today = fetches.get(i).get(15, TimeUnit.SECONDS);
            } catch (Exception e) {
                continue;
            }
            Hub o = pairs.get(i)[0];
            Hub d = pairs.get(i)[1];
            LocalDateTime ready = now.plusMinutes(estimateMinutes(RouteService.meters(a, o.point())) + BUFFER_MIN);
            Departure first = firstAfter(today, ready);
            if (first == null) continue;
            LocalDateTime arrive = first.arriveAt().plusMinutes(estimateMinutes(RouteService.meters(d.point(), b)));
            if (best == null || arrive.isBefore(best.arrive())) best = new Candidate(o, d, today, first, arrive);
        }
        boolean tomorrow = false;
        if (best == null) {
            // 오늘 남은 편이 없다 — 내일 첫 편(가장 일찍 도착하는 짝)
            for (Hub[] pair : pairs) {
                List<Departure> next = timetables.departures(mode, pair[0].id(), pair[1].id(), now.toLocalDate().plusDays(1));
                if (next.isEmpty()) continue;
                Departure first = firstAfter(next, LocalDateTime.MIN);
                LocalDateTime arrive = first.arriveAt().plusMinutes(estimateMinutes(RouteService.meters(pair[1].point(), b)));
                if (best == null || arrive.isBefore(best.arrive())) best = new Candidate(pair[0], pair[1], next, first, arrive);
            }
            tomorrow = true;
        }
        if (best == null) return null;
        Leg access = legs.find(a, best.from().point());
        Leg egress = legs.find(best.to().point(), b);
        List<Departure> sameDay = best.today();
        Departure ride = tomorrow ? best.first() : firstAfter(sameDay, now.plusMinutes(access.minutes() + BUFFER_MIN));
        if (ride == null) {
            // 실제로 가 보니 어림보다 오래 걸려 오늘 편을 놓쳤다 — 내일 첫 편
            sameDay = timetables.departures(mode, best.from().id(), best.to().id(), now.toLocalDate().plusDays(1));
            if (sameDay.isEmpty()) return null;
            ride = firstAfter(sameDay, LocalDateTime.MIN);
        }
        return toPath(mode, best.from(), best.to(), ride, access, egress, now, sameDay);
    }

    /** {@code ready} 뒤에 떠나는 편 중 가장 일찍 도착하는 편(같으면 먼저 떠나는 편). */
    static Departure firstAfter(List<Departure> rows, LocalDateTime ready) {
        Departure best = null;
        for (Departure row : rows) {
            if (row.departAt().isBefore(ready)) continue;
            if (best == null || row.arriveAt().isBefore(best.arriveAt())) best = row;
        }
        return best;
    }

    private Map<String, Object> toPath(String mode, Hub from, Hub to, Departure ride, Leg access, Leg egress,
            LocalDateTime now, List<Departure> sameDay) {
        LocalDateTime arrive = ride.arriveAt().plusMinutes(egress.minutes());
        Map<String, Object> main = new LinkedHashMap<>();
        main.put("kind", mode);
        String grade = ride.grade();
        if ("train".equals(mode) && grade.startsWith("KTX")
                && (SRT_STATIONS.contains(from.name()) || SRT_STATIONS.contains(to.name()))) {
            grade = "SRT";
        }
        main.put("route_nm", grade);
        main.put("route_id", null);
        main.put("number", ride.number().isEmpty() ? null : ride.number());
        main.put("also", List.of());
        main.put("from_name", from.name());
        main.put("from_lon", from.lon());
        main.put("from_lat", from.lat());
        main.put("to_name", to.name());
        main.put("to_lon", to.lon());
        main.put("to_lat", to.lat());
        main.put("shape", List.of(List.of(from.lon(), from.lat()), List.of(to.lon(), to.lat())));
        main.put("shape_source", "straight");
        main.put("dep_time", HHMM.format(ride.departAt()));
        main.put("arr_time", HHMM.format(ride.arriveAt()));
        main.put("charge", ride.charge());
        main.put("time_min", (int) Duration.between(ride.departAt(), ride.arriveAt()).toMinutes());
        main.put("stop_count", null);
        main.put("walk_min", null);
        List<String> later = new ArrayList<>();
        for (Departure row : sameDay) {
            String time = HHMM.format(row.departAt());
            // 같은 시각에 등급만 다른 편이 둘 오기도 한다 — 한 번만 적는다
            if (row.departAt().isAfter(ride.departAt()) && later.size() < 3 && !later.contains(time)) later.add(time);
        }
        main.put("later", later);

        List<Map<String, Object>> rides = new ArrayList<>(access.rides());
        rides.add(main);
        rides.addAll(egress.rides());
        Integer fare = null;
        if (ride.charge() != null && access.fare() != null && egress.fare() != null) {
            fare = ride.charge() + access.fare() + egress.fare();
        }
        Map<String, Object> path = new LinkedHashMap<>();
        path.put("time_min", (int) Math.max(1, Duration.between(now, arrive).toMinutes()));
        path.put("transfers", Math.max(0, rides.size() - 1));
        path.put("fare", fare);
        path.put("rides", rides);
        path.put("intercity", mode);
        path.put("depart_at", HHMM.format(ride.departAt()));
        path.put("arrive_at", HHMM.format(arrive));
        path.put("next_day", ride.departAt().toLocalDate().isAfter(now.toLocalDate()));
        path.put("legs_estimated", access.estimated() || egress.estimated());
        return path;
    }

    private List<Hub> nearest(String mode, double[] p) {
        List<Hub> found = new ArrayList<>();
        for (Hub hub : hubs) {
            if (hub.mode().equals(mode) && RouteService.meters(p, hub.point()) <= HUB_RADIUS_M) found.add(hub);
        }
        found.sort(Comparator.comparingDouble(hub -> RouteService.meters(p, hub.point())));
        return found.subList(0, Math.min(found.size(), CANDIDATES.getOrDefault(mode, 2)));
    }

    /** 역까지 어림 시간(분). 걸어갈 거리는 분당 80m, 그보다 멀면 기다림 10분 + 시속 24km. */
    static int estimateMinutes(double meters) {
        if (meters < RouteService.TRANSIT_MIN_M) return (int) Math.ceil(meters / 80);
        return (int) Math.round(10 + meters / 1000 * 2.5);
    }

    private static List<Hub> loadHubs() {
        List<Hub> list = new ArrayList<>();
        try (InputStream in = new ClassPathResource("transit/intercity-hubs.json").getInputStream()) {
            JsonNode root = new ObjectMapper().readTree(in);
            for (JsonNode node : root.path("hubs")) {
                list.add(new Hub(node.path("mode").asText(), node.path("id").asText(), node.path("name").asText(),
                        node.path("lon").asDouble(), node.path("lat").asDouble()));
            }
            log.info("기차역 · 터미널 {}곳을 읽었습니다.", list.size());
        } catch (Exception e) {
            log.warn("기차역 · 터미널 목록을 읽지 못했습니다: {}", e.getClass().getSimpleName());
        }
        return list;
    }
}
