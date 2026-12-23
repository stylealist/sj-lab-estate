package com.sjlab.estate.route;

import com.sjlab.estate.integration.IntegrationMeter;
import com.sjlab.estate.controller.EstateController;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * 같은 날 임장 동선의 실제 길(2026-12-16 사용자 요청: "직선거리가 아니라 외부 길찾기 서비스").
 *
 * <p>화면이 <b>정한 순서대로</b> 단지 좌표를 보내면, 이웃한 두 곳마다 TMAP 에 길을 묻고 구간별
 * 거리 · 시간 · 길 좌표를 돌려준다. 순서는 바꾸지 않는다 — 순서는 화면(`visitRoute.js`)이
 * 시각과 거리로 이미 정했다.
 *
 * <h3>무료 한도를 지키는 장치</h3>
 * <ul>
 *   <li><b>미리 담아 둔 값(10분)</b> — 같은 두 점 · 같은 방법이면 다시 묻지 않는다. 카드에서
 *       걷기 ↔ 차를 오가거나 같은 날을 다시 눌러도 호출이 늘지 않는다. TMAP 약관이 받은 길을
 *       24시간 넘게 저장하지 못하게 하므로 짧게 두고 DB 에는 넣지 않는다.</li>
 *   <li><b>한 사람 하루 상한</b> — 새로 묻는 구간만 센다(미리 담아 둔 값은 세지 않는다).
 *       한 사람이 누르고 또 눌러 모두의 한도를 다 쓰지 않게 한다.</li>
 *   <li><b>한 번에 10곳까지</b>, 그리고 <b>국내 좌표만</b> 받는다.</li>
 * </ul>
 *
 * <p><b>구간 하나가 실패해도 나머지는 돌려준다.</b> 실패한 구간은 {@code ok:false} 와 이유를
 * 담고, 화면은 그 구간만 직선으로 그린다. 한 곳 때문에 동선 전체가 직선으로 돌아가면 안 된다.
 */
@Service
public class RouteService {

    private static final Logger log = LoggerFactory.getLogger(RouteService.class);

    static final int MAX_STOPS = 10;
    static final int USER_DAILY_LEGS = 200;
    /** 출발지 찾기는 글자를 칠 때마다가 아니라 "찾기" 를 누를 때만 부른다. 한 사람 하루 상한. */
    static final int USER_DAILY_SEARCHES = 300;
    private static final int PLACE_COUNT = 8;
    private static final long CACHE_TTL_MS = 10 * 60 * 1000L;
    private static final int CACHE_MAX = 2000;
    /** 한 구간의 길 좌표 상한 — 화면이 선을 그리는 데는 이것으로 충분하다(응답 크기를 줄인다). */
    private static final int PATH_MAX_POINTS = 300;
    private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");

    /**
     * 대중교통(2026-12-17). 공공데이터포털 개발계정이 하루 1,000건이라 서버 전체 900건에서 멈춘다
     * (나머지는 손으로 확인할 몫). 한 사람은 50건 — 미리 담아 둔 값은 세지 않는다.
     */
    static final int TRANSIT_DAILY_TOTAL = 900;
    static final int TRANSIT_USER_DAILY = 50;
    /** 서울시 서비스라 수도권만 묻는다 — 밖이면 묻지 않고 화면이 카카오맵 · 네이버지도로 넘긴다. */
    static final double[] TRANSIT_AREA = {126.3, 36.85, 127.9, 38.3};
    private static final int TRANSIT_PATHS = 3;
    /** 이보다 가까우면 서울시에 묻지 않는다 — 걸어서 갈 거리이고, 너무 가까우면 원천이 "시스템 오류"(코드 1)로 답한다. */
    static final double TRANSIT_MIN_M = 700;
    /** 같은 길을 가는 다른 노선은 이만큼까지만 적는다. */
    private static final int TRANSIT_ALSO_MAX = 4;
    static final int BUS_LINE_DAILY = 900;
    /**
     * 카카오 대중교통(2026-12-17). 무료가 하루 1,000건이라 서버 전체 900건에서 멈추고 서울시로 넘긴다.
     * 월렛을 연결하지 않았으니 넘어도 요금은 나가지 않지만 그날은 카카오가 막는다.
     */
    static final int KAKAO_TRANSIT_DAILY = 900;
    /**
     * 이보다 멀면 {@code far:true} 를 붙인다(2026-12-17). 카카오 대중교통에는 KTX · 고속버스가 없다 —
     * 서울역 → 부산역은 "결과 없음", 서울역 → 대전역은 시외버스를 세 번 갈아타는 174분짜리 길만 왔다.
     * 화면은 그때 카카오맵 · 네이버지도 버튼을 남겨 기차 · 고속버스 길을 보게 한다.
     */
    static final double TRANSIT_FAR_M = 60_000;
    private static final long BUS_LINE_TTL_MS = 24 * 60 * 60 * 1000L;
    private static final long BUS_LINE_RETRY_MS = 10 * 60 * 1000L;

    private final TmapClient tmap;
    private final SeoulTransitClient transit;
    private final KakaoTransitClient kakao;
    private final TransitShapes shapes;
    private final IntercityPlanner intercity;
    private final BikeRouteClient bike;
    /** 키가 막혀 쉬는 동안을 관리자 페이지 "외부 연동" 탭에 알린다(2026-12-23). */
    private final IntegrationMeter meter;
    /** 기차 · 고속버스 경로의 역까지 · 역에서 길(카카오). 같은 역을 오가는 일이 많아 30분 담아 둔다. */
    private final Map<String, CachedLeg> intercityLegs = new ConcurrentHashMap<>();
    private final AtomicInteger kakaoTotal = new AtomicInteger();
    /** 키가 막혔거나(401 · 403) 한도를 넘었으면 그때까지 카카오에 묻지 않고 서울시로 간다. */
    private volatile long kakaoBlockedUntil = 0;
    /** 버스 노선 전체 길(서울시 노선정보조회). 노선은 잘 바뀌지 않아 하루 담아 둔다. */
    private final Map<String, CachedLine> busLines = new ConcurrentHashMap<>();
    private final AtomicInteger busLineTotal = new AtomicInteger();
    /** 노선정보조회 활용신청 전이면(401) 한 시간 동안 다시 묻지 않는다. */
    private volatile long busLineBlockedUntil = 0;
    private final ExecutorService shapeExecutor = Executors.newFixedThreadPool(4, runnable -> {
        Thread thread = new Thread(runnable, "transit-shape");
        thread.setDaemon(true);
        return thread;
    });
    private final Map<String, CachedTransit> transitCache = new ConcurrentHashMap<>();
    private final Map<String, AtomicInteger> transitUsage = new ConcurrentHashMap<>();
    private final AtomicInteger transitTotal = new AtomicInteger();
    private final Map<String, Cached> cache = new ConcurrentHashMap<>();
    private final Map<String, AtomicInteger> usage = new ConcurrentHashMap<>();
    private final Map<String, AtomicInteger> searchUsage = new ConcurrentHashMap<>();
    private final Map<String, CachedPlaces> placeCache = new ConcurrentHashMap<>();
    private volatile LocalDate usageDay = LocalDate.now(SEOUL);

    public RouteService(TmapClient tmap, SeoulTransitClient transit, KakaoTransitClient kakao, TransitShapes shapes,
            IntercityPlanner intercity, BikeRouteClient bike, IntegrationMeter meter) {
        this.meter = meter;
        this.intercity = intercity;
        this.bike = bike;
        this.kakao = kakao;
        this.shapes = shapes;
        this.tmap = tmap;
        this.transit = transit;
    }

    /** 화면에 내보낼 모양 그대로 담는다(실제 길까지 붙인 뒤) — 다시 꺼낼 때 모양을 또 구하지 않는다. */
    private record CachedTransit(long at, String provider, List<Map<String, Object>> paths) {}

    private record CachedLeg(long at, IntercityPlanner.Leg leg) {}

    /**
     * 대중교통 경로(2026-12-17). 실패도 대부분 <b>200 + {@code ok:false} + 이유</b>로 답한다 —
     * 화면은 그 이유를 적고 카카오맵 · 네이버지도로 넘기는 버튼을 보여 주면 되기 때문이다.
     * 로그인 · 좌표 오류만 4xx 다.
     *
     * <p><b>카카오(전국)를 먼저 묻고</b>, 키가 막혔거나 오늘 한도를 넘었거나 응답이 없을 때만 서울시(수도권)로
     * 넘어간다(2026-12-17). 카카오가 "결과 없음" 이라고 하면 서울시에 다시 묻지 않는다 — 카카오가 서울시
     * 자료까지 가지고 있다. {@code provider} 가 어느 쪽 답인지 알린다({@code KAKAO} · {@code SEOUL}).
     *
     * <p>응답: {@code {provider, ok, reason, message, paths: [{time_min, transfers, fare,
     * rides: [{kind, route_nm, also, from_name, from_lon, from_lat, to_name, to_lon, to_lat, shape, shape_source}]}]}}.
     * {@code fare}(원)는 카카오 답에만 있다.
     * 원천의 거리(distance)는 담지 않는다 — 서울역 → 판교가 4,176 으로 와 총거리로 믿을 수 없다(2026-12-17 실측).
     * 걷는 구간은 담지 않는다 — 출발 → 첫 승차, 하차 → 다음 승차, 마지막 하차 → 도착을 화면이 잇는다.
     */
    public Map<String, Object> transit(String username, Map<String, Object> from, Map<String, Object> to) {
        double[] a = point(from);
        double[] b = point(to);
        Map<String, Object> result = new LinkedHashMap<>();
        boolean kakaoOn = kakao.isConfigured();
        boolean seoulOn = transit.isConfigured();
        result.put("provider", kakaoOn ? "KAKAO" : "SEOUL");
        result.put("paths", List.of());
        if (!kakaoOn && !seoulOn) {
            return fail(result, "NOT_CONFIGURED", "대중교통 키가 아직 없어 우리 지도에는 그리지 못합니다.");
        }
        boolean inArea = inTransitArea(a) && inTransitArea(b);
        if (!kakaoOn && !inArea) {
            return fail(result, "OUT_OF_AREA", "대중교통 길은 수도권만 그려 드립니다.");
        }
        double straight = meters(a, b);
        boolean far = straight > TRANSIT_FAR_M;
        result.put("far", far);
        if (straight < TRANSIT_MIN_M) {
            return fail(result, "TOO_CLOSE", "약 " + Math.round(straight / 10) * 10 + "m 로 걸어서 갈 수 있는 거리입니다.");
        }
        String key = round(a[0]) + "," + round(a[1]) + ">" + round(b[0]) + "," + round(b[1]);
        long now = System.currentTimeMillis();
        CachedTransit hit = transitCache.get(key);
        if (hit != null && now - hit.at() < CACHE_TTL_MS) {
            return answer(result, hit.provider(), hit.paths(), far);
        }
        rollDay();
        if (transitUsage.computeIfAbsent(username, k -> new AtomicInteger()).incrementAndGet() > TRANSIT_USER_DAILY) {
            return fail(result, "USER_LIMIT", "오늘 대중교통 길찾기를 많이 쓰셨습니다. 내일 다시 찾을 수 있습니다.");
        }
        String provider = null;
        List<Map<String, Object>> paths = null;
        SeoulTransitClient.TransitException kakaoFailed = null;
        // 카카오를 묻지 않고 건너뛴 까닭 — 서울시로도 못 넘어갈 때 그 까닭대로 알린다. 종전에는 키가 막혀
        // 쉬는 동안에도 "한도를 다 썼습니다" 로 답했다(2026-12-17 운영에서 발견).
        String kakaoSkipped = null;
        // ① 카카오(전국) — 막혀 있지 않고 오늘 한도가 남았을 때
        if (kakaoOn && now < kakaoBlockedUntil) {
            kakaoSkipped = "KEY_REJECTED";
        } else if (kakaoOn && kakaoTotal.incrementAndGet() > KAKAO_TRANSIT_DAILY) {
            kakaoSkipped = "DAILY_LIMIT";
        } else if (kakaoOn) {
            try {
                paths = kakao.route(a[0], a[1], b[0], b[1], TRANSIT_PATHS);
                provider = "KAKAO";
            } catch (SeoulTransitClient.TransitException e) {
                kakaoFailed = e;
                if ("KEY_REJECTED".equals(e.code())) {
                    if (now >= kakaoBlockedUntil) log.warn("카카오 대중교통 키가 막혀 10분 동안 서울시로 묻습니다.");
                    kakaoBlockedUntil = now + 10 * 60 * 1000L;
                    meter.block(KakaoTransitClient.METER_ID, kakaoBlockedUntil, "KEY_REJECTED");
                } else if ("QUOTA_EXCEEDED".equals(e.code())) {
                    kakaoTotal.set(KAKAO_TRANSIT_DAILY + 1); // 날이 바뀌면 rollDay 가 되살린다
                    meter.block(KakaoTransitClient.METER_ID, IntegrationMeter.nextMidnightMs(), "QUOTA_EXCEEDED");
                }
            }
        }
        // ②' 먼 거리는 기차 · 고속버스 경로를 더한다(2026-12-17). 카카오 대중교통에 둘 다 없어 서울 → 부산이
        //     "결과 없음" 이었다. 카카오 길과 함께 빠른 순서로 놓는다.
        List<Map<String, Object>> intercityPaths = List.of();
        if (far && intercity.isConfigured()) {
            intercityPaths = intercity.plan(a, b, java.time.LocalDateTime.now(SEOUL), this::intercityLeg);
            if (!intercityPaths.isEmpty()) {
                List<Map<String, Object>> merged = new ArrayList<>(intercityPaths);
                // 카카오 길은 하나만 남긴다 — 서울 → 대전이 시외버스를 갈아타는 비슷한 길 세 줄이었다
                if (paths != null && !paths.isEmpty()) merged.add(paths.get(0));
                merged.sort((x, y) -> Integer.compare((Integer) x.get("time_min"), (Integer) y.get("time_min")));
                paths = new ArrayList<>(merged.subList(0, Math.min(merged.size(), TRANSIT_PATHS + 1)));
                if (provider == null) provider = kakaoOn ? "KAKAO" : "SEOUL";
            }
        }
        // ② 서울시(수도권) — 카카오를 쓸 수 없을 때만
        if (paths == null) {
            if (!seoulOn || !inArea) {
                String code = kakaoFailed != null ? kakaoFailed.code() : kakaoSkipped != null ? kakaoSkipped : "OUT_OF_AREA";
                if ("DAILY_LIMIT".equals(code) || "QUOTA_EXCEEDED".equals(code)) {
                    return fail(result, code, "오늘 대중교통 길찾기 한도를 다 썼습니다. 카카오맵 · 네이버지도에서 확인해 주세요.");
                }
                return fail(result, code, "지금은 대중교통 길을 그리지 못합니다. 카카오맵 · 네이버지도에서 확인해 주세요.");
            }
            if (transitTotal.incrementAndGet() > TRANSIT_DAILY_TOTAL) {
                return fail(result, "DAILY_LIMIT", "오늘 대중교통 길찾기 한도를 다 썼습니다.");
            }
            List<SeoulTransitClient.Path> raw;
            try {
                raw = transit.route(a[0], a[1], b[0], b[1]);
            } catch (SeoulTransitClient.TransitException e) {
                return fail(result, e.code(), e.getMessage());
            }
            paths = buildTransitPaths(raw, TRANSIT_PATHS);
            attachShapes(username, paths);
            provider = "SEOUL";
        }
        if (transitCache.size() >= CACHE_MAX) transitCache.clear();
        transitCache.put(key, new CachedTransit(now, provider, paths));
        return answer(result, provider, paths, far);
    }

    /**
     * 기차 · 고속버스 경로의 앞뒤 길(역까지 · 역에서). 걸어갈 거리면 걷기, 아니면 카카오 대중교통의 가장 빠른 길이다.
     * 카카오를 쓸 수 없으면(막힘 · 한도 · 결과 없음) 어림 시간만 담는다 — 그래도 기차 · 고속버스는 보여 준다.
     */
    private IntercityPlanner.Leg intercityLeg(double[] from, double[] to) {
        double m = meters(from, to);
        if (m < TRANSIT_MIN_M) {
            return new IntercityPlanner.Leg((int) Math.ceil(m / 80), 0, List.of(), false);
        }
        String key = round(from[0]) + "," + round(from[1]) + ">" + round(to[0]) + "," + round(to[1]);
        long now = System.currentTimeMillis();
        CachedLeg hit = intercityLegs.get(key);
        if (hit != null && now - hit.at() < 30 * 60 * 1000L) return hit.leg();
        IntercityPlanner.Leg leg = null;
        if (kakao.isConfigured() && now >= kakaoBlockedUntil && kakaoTotal.incrementAndGet() <= KAKAO_TRANSIT_DAILY) {
            try {
                List<Map<String, Object>> found = kakao.route(from[0], from[1], to[0], to[1], 1);
                if (!found.isEmpty()) {
                    Map<String, Object> best = found.get(0);
                    @SuppressWarnings("unchecked")
                    List<Map<String, Object>> rides = (List<Map<String, Object>>) best.get("rides");
                    Object fare = best.get("fare");
                    leg = new IntercityPlanner.Leg(((Number) best.get("time_min")).intValue(),
                            fare instanceof Number number ? number.intValue() : null, rides, false);
                }
            } catch (SeoulTransitClient.TransitException e) {
                if ("KEY_REJECTED".equals(e.code())) {
                    kakaoBlockedUntil = now + 10 * 60 * 1000L;
                    meter.block(KakaoTransitClient.METER_ID, kakaoBlockedUntil, "KEY_REJECTED");
                } else if ("QUOTA_EXCEEDED".equals(e.code())) {
                    kakaoTotal.set(KAKAO_TRANSIT_DAILY + 1);
                    meter.block(KakaoTransitClient.METER_ID, IntegrationMeter.nextMidnightMs(), "QUOTA_EXCEEDED");
                }
            }
        }
        if (leg == null) {
            return new IntercityPlanner.Leg(IntercityPlanner.estimateMinutes(m), null, List.of(), true);
        }
        if (intercityLegs.size() >= CACHE_MAX) intercityLegs.clear();
        intercityLegs.put(key, new CachedLeg(now, leg));
        return leg;
    }

    private static Map<String, Object> answer(
            Map<String, Object> result, String provider, List<Map<String, Object>> paths, boolean far) {
        result.put("provider", provider);
        if (paths.isEmpty()) {
            return fail(result, "NO_RESULT", far
                    ? "기차 · 고속버스를 타야 하는 먼 거리는 우리 지도에 그리지 못합니다."
                    : "KAKAO".equals(provider)
                    ? "이 구간의 대중교통 길을 찾지 못했습니다."
                    : "서울시 정보로는 이 구간의 대중교통 길을 찾지 못했습니다.");
        }
        result.put("ok", true);
        result.put("reason", "OK");
        result.put("message", "");
        result.put("paths", paths);
        // 기차 · 고속버스 경로가 들어 있는지 — 화면은 그때 "먼 거리라 빠져 있다" 는 안내와 다른 지도 버튼을 거둔다
        result.put("intercity", paths.stream().anyMatch(path -> path.get("intercity") != null));
        return result;
    }

    /**
     * 빠른 순서로 고르되 <b>같은 정류장에서 타고 같은 정류장에서 내리는 경로는 하나로 묶는다</b>.
     * 서울역 → 판교는 17개 중 앞의 셋이 버스 번호만 다른 같은 길이었다(2026-12-17 실측) — 묶지
     * 않으면 목록이 같은 줄 세 개가 된다. 묶인 다른 노선은 그 구간의 {@code also} 에 적는다.
     */
    static List<Map<String, Object>> buildTransitPaths(List<SeoulTransitClient.Path> paths, int limit) {
        List<SeoulTransitClient.Path> sorted = new ArrayList<>(paths);
        sorted.sort((x, y) -> Integer.compare(x.timeMin(), y.timeMin()));
        Map<String, Map<String, Object>> bySignature = new LinkedHashMap<>();
        for (SeoulTransitClient.Path path : sorted) {
            if (path.rides().isEmpty()) continue;
            StringBuilder signature = new StringBuilder();
            for (SeoulTransitClient.Ride ride : path.rides()) {
                signature.append(ride.kind()).append('|').append(ride.fromName()).append('|').append(ride.toName()).append(';');
            }
            Map<String, Object> found = bySignature.get(signature.toString());
            if (found != null) {
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> rides = (List<Map<String, Object>>) found.get("rides");
                for (int i = 0; i < rides.size(); i++) {
                    String name = path.rides().get(i).routeNm();
                    @SuppressWarnings("unchecked")
                    List<String> also = (List<String>) rides.get(i).get("also");
                    if (name != null && !name.isBlank() && !name.equals(rides.get(i).get("route_nm"))
                            && !also.contains(name) && also.size() < TRANSIT_ALSO_MAX) {
                        also.add(name);
                    }
                }
                continue;
            }
            if (bySignature.size() >= limit) continue;
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("time_min", path.timeMin());
            item.put("transfers", Math.max(0, path.rides().size() - 1));
            List<Map<String, Object>> rides = new ArrayList<>();
            for (SeoulTransitClient.Ride ride : path.rides()) {
                Map<String, Object> r = new LinkedHashMap<>();
                r.put("kind", ride.kind());
                r.put("route_nm", ride.routeNm());
                r.put("route_id", ride.routeId());
                r.put("also", new ArrayList<String>());
                r.put("from_name", ride.fromName());
                r.put("from_lon", ride.fromLon());
                r.put("from_lat", ride.fromLat());
                r.put("to_name", ride.toName());
                r.put("to_lon", ride.toLon());
                r.put("to_lat", ride.toLat());
                rides.add(r);
            }
            item.put("rides", rides);
            bySignature.put(signature.toString(), item);
        }
        return new ArrayList<>(bySignature.values());
    }

    /**
     * 탄 구간마다 실제 모양({@code shape}, {@code [[경도, 위도], ...]})과 출처({@code shape_source})를
     * 붙인다(2026-12-17). {@code rail} 은 지하철 선로(OpenStreetMap), {@code bus_route} 는 서울시 버스
     * 노선 길, {@code road} 는 노선 길이 없어 TMAP 차 길로 어림한 것이다. 못 찾으면 둘 다 없고 화면이
     * 곧은 선으로 잇는다. 같은 구간이 여러 경로에 나오면 한 번만 구하고, 구간들은 동시에 구한다.
     */
    private void attachShapes(String username, List<Map<String, Object>> paths) {
        Map<String, CompletableFuture<Shaped>> memo = new LinkedHashMap<>();
        List<Map<String, Object>> all = new ArrayList<>();
        List<CompletableFuture<Shaped>> futures = new ArrayList<>();
        for (Map<String, Object> path : paths) {
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> rides = (List<Map<String, Object>>) path.get("rides");
            for (Map<String, Object> ride : rides) {
                String kind = String.valueOf(ride.get("kind"));
                String routeId = String.valueOf(ride.get("route_id"));
                String routeNm = String.valueOf(ride.get("route_nm"));
                double[] from = {((Number) ride.get("from_lon")).doubleValue(), ((Number) ride.get("from_lat")).doubleValue()};
                double[] to = {((Number) ride.get("to_lon")).doubleValue(), ((Number) ride.get("to_lat")).doubleValue()};
                String key = kind + "|" + routeId + "|" + routeNm + "|" + round(from[0]) + "," + round(from[1])
                        + ">" + round(to[0]) + "," + round(to[1]);
                CompletableFuture<Shaped> future = memo.computeIfAbsent(key, k -> CompletableFuture.supplyAsync(
                        () -> shapeOf(username, kind, routeId, routeNm, from, to), shapeExecutor));
                all.add(ride);
                futures.add(future);
            }
        }
        for (int i = 0; i < all.size(); i++) {
            Shaped shaped;
            try {
                shaped = futures.get(i).get(8, TimeUnit.SECONDS);
            } catch (Exception e) {
                shaped = null;
            }
            if (shaped != null && shaped.points() != null && shaped.points().size() >= 2) {
                all.get(i).put("shape", thin(shaped.points()));
                all.get(i).put("shape_source", shaped.source());
            }
        }
    }

    private Shaped shapeOf(String username, String kind, String routeId, String routeNm, double[] from, double[] to) {
        try {
            if ("subway".equals(kind)) {
                List<double[]> rail = shapes.subway(routeNm, from, to);
                return rail == null ? null : new Shaped(rail, "rail");
            }
            List<double[]> line = busLine(routeId);
            if (line != null && !line.isEmpty()) {
                List<double[]> cut = TransitShapes.cutAlong(line, from, to, TransitShapes.BUS_SNAP_M);
                if (cut != null) return new Shaped(cut, "bus_route");
            }
            if (tmap.isConfigured()) {
                TmapClient.Leg leg = leg(username, "car", from, to);
                if (leg.path() != null && leg.path().size() >= 2) {
                    List<double[]> road = new ArrayList<>();
                    road.add(from);
                    road.addAll(leg.path());
                    road.add(to);
                    return new Shaped(road, "road");
                }
            }
        } catch (RuntimeException e) {
            log.debug("탄 구간 모양을 못 구함: {}", e.getClass().getSimpleName());
        }
        return null;
    }

    /** 버스 노선 전체 길 — 하루 담아 두고, 활용신청 전(401)이면 한 시간 쉬며, 하루 상한을 센다. */
    private List<double[]> busLine(String routeId) {
        if (routeId == null || routeId.isBlank() || "null".equals(routeId) || !transit.isConfigured()) return null;
        long now = System.currentTimeMillis();
        CachedLine hit = busLines.get(routeId);
        if (hit != null && now < hit.until()) return hit.line();
        if (now < busLineBlockedUntil) return null;
        rollDay();
        if (busLineTotal.incrementAndGet() > BUS_LINE_DAILY) return null;
        try {
            List<double[]> line = transit.busRoutePath(routeId);
            if (busLines.size() >= CACHE_MAX) busLines.clear();
            busLines.put(routeId, new CachedLine(now + BUS_LINE_TTL_MS, line));
            return line;
        } catch (SeoulTransitClient.TransitException e) {
            if ("KEY_REJECTED".equals(e.code())) {
                if (now >= busLineBlockedUntil) log.info("서울 버스 노선정보조회 활용신청 전이라 버스 길은 차 길로 어림합니다.");
                busLineBlockedUntil = now + 60 * 60 * 1000L;
                meter.block(SeoulTransitClient.BUS_METER_ID, busLineBlockedUntil, "KEY_REJECTED");
            } else {
                busLines.put(routeId, new CachedLine(now + BUS_LINE_RETRY_MS, List.of()));
            }
            return null;
        }
    }

    private record Shaped(List<double[]> points, String source) {}

    private record CachedLine(long until, List<double[]> line) {}

    /** 두 점 사이 지구 거리(m). */
    static double meters(double[] a, double[] b) {
        double lat1 = Math.toRadians(a[1]);
        double lat2 = Math.toRadians(b[1]);
        double dLat = lat2 - lat1;
        double dLon = Math.toRadians(b[0] - a[0]);
        double h = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(lat1) * Math.cos(lat2) * Math.sin(dLon / 2) * Math.sin(dLon / 2);
        return 6371008.8 * 2 * Math.atan2(Math.sqrt(h), Math.sqrt(1 - h));
    }

    private static Map<String, Object> fail(Map<String, Object> result, String reason, String message) {
        result.put("ok", false);
        result.put("reason", reason);
        result.put("message", message);
        return result;
    }

    static boolean inTransitArea(double[] p) {
        return p[0] >= TRANSIT_AREA[0] && p[1] >= TRANSIT_AREA[1] && p[0] <= TRANSIT_AREA[2] && p[1] <= TRANSIT_AREA[3];
    }

    private record Cached(long at, TmapClient.Leg leg) {}

    private record CachedPlaces(long at, List<Map<String, Object>> items) {}

    private final Map<String, CachedPlaces> addressCache = new ConcurrentHashMap<>();

    /**
     * 지도에서 고른 점의 이름 · 주소(2026-12-16, 오른쪽 클릭으로 출발 · 도착 정하기).
     * 이름을 못 찾아도 오류가 아니다 — {@code name} 이 null 이고 화면은 "지도에서 고른 곳" 으로 적는다.
     * 같은 자리(소수 넷째 자리, 약 10m)는 10분 다시 묻지 않고, 장소 찾기와 같은 하루 상한을 함께 쓴다.
     */
    public Map<String, Object> addressOf(String username, Double lon, Double lat) {
        if (!tmap.isConfigured()) {
            throw new EstateController.NotReadyException("NOT_CONFIGURED", "길찾기 키가 없어 주소를 확인할 수 없습니다.");
        }
        if (lon == null || lat == null || lon < 124 || lon > 132 || lat < 33 || lat > 39) {
            throw new EstateController.BadRequestException("OUT_OF_RANGE", "국내 좌표만 확인할 수 있습니다.");
        }
        String key = String.format(java.util.Locale.ROOT, "%.4f,%.4f", lon, lat);
        long now = System.currentTimeMillis();
        CachedPlaces hit = addressCache.get(key);
        Map<String, Object> found;
        if (hit != null && now - hit.at() < CACHE_TTL_MS) {
            found = hit.items().isEmpty() ? null : hit.items().get(0);
        } else {
            rollDay();
            int used = searchUsage.computeIfAbsent(username, k -> new AtomicInteger()).incrementAndGet();
            if (used > USER_DAILY_SEARCHES) {
                throw new EstateController.BadRequestException(
                        "USER_LIMIT", "오늘 장소 검색을 많이 쓰셨습니다. 내일 다시 찾을 수 있습니다.");
            }
            try {
                found = tmap.reverseGeocode(lon, lat);
            } catch (TmapClient.TmapException e) {
                throw new EstateController.NotReadyException(e.code(), e.getMessage());
            }
            if (addressCache.size() >= CACHE_MAX) addressCache.clear();
            addressCache.put(key, new CachedPlaces(now, found == null ? List.of() : List.of(found)));
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("name", found == null ? null : found.get("name"));
        result.put("address", found == null ? null : found.get("address"));
        result.put("lon", lon);
        result.put("lat", lat);
        return result;
    }

    /**
     * 출발지 찾기(2026-12-16, 단지까지 길찾기). 역 · 주소 · 건물 이름을 받아 좌표가 있는 장소를
     * 돌려준다. 단지 좌표를 기준점으로 주면 그 근처를 먼저 보여 준다(같은 이름의 역이 여럿이다).
     *
     * <p>같은 글자 · 같은 동네(소수 둘째 자리, 약 1km)는 10분 동안 다시 묻지 않는다.
     */
    public Map<String, Object> searchPlaces(String username, String query, Double lon, Double lat) {
        if (!tmap.isConfigured()) {
            throw new EstateController.NotReadyException(
                    "NOT_CONFIGURED", "길찾기 키가 없어 장소를 찾을 수 없습니다.");
        }
        String q = query == null ? "" : query.trim().replaceAll("\\s+", " ");
        if (q.length() < 2) {
            throw new EstateController.BadRequestException("TOO_SHORT", "두 글자 이상 입력해 주세요.");
        }
        if (q.length() > 50) {
            throw new EstateController.BadRequestException("TOO_LONG", "50자 안으로 입력해 주세요.");
        }
        boolean near = lon != null && lat != null && lon >= 124 && lon <= 132 && lat >= 33 && lat <= 39;
        String key = q + "@" + (near ? String.format(java.util.Locale.ROOT, "%.2f,%.2f", lon, lat) : "-");
        long now = System.currentTimeMillis();
        CachedPlaces hit = placeCache.get(key);
        List<Map<String, Object>> items;
        if (hit != null && now - hit.at() < CACHE_TTL_MS) {
            items = hit.items();
        } else {
            rollDay();
            int used = searchUsage.computeIfAbsent(username, k -> new AtomicInteger()).incrementAndGet();
            if (used > USER_DAILY_SEARCHES) {
                throw new EstateController.BadRequestException(
                        "USER_LIMIT", "오늘 장소 검색을 많이 쓰셨습니다. 내일 다시 찾을 수 있습니다.");
            }
            try {
                items = tmap.searchPlaces(q, near ? lon : null, near ? lat : null, PLACE_COUNT);
            } catch (TmapClient.TmapException e) {
                throw new EstateController.NotReadyException(e.code(), e.getMessage());
            }
            if (placeCache.size() >= CACHE_MAX) {
                placeCache.entrySet().removeIf(e -> now - e.getValue().at() >= CACHE_TTL_MS);
                if (placeCache.size() >= CACHE_MAX) placeCache.clear();
            }
            placeCache.put(key, new CachedPlaces(now, items));
        }
        // 국내 좌표만 — 길찾기가 받지 않는 점은 고를 수 없게 미리 뺀다
        List<Map<String, Object>> inside = new ArrayList<>();
        for (Map<String, Object> item : items) {
            Double x = number(item.get("lon"));
            Double y = number(item.get("lat"));
            if (x != null && y != null && x >= 124 && x <= 132 && y >= 33 && y <= 39) inside.add(item);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("items", inside);
        return result;
    }

    /** 화면이 "실제 길" 버튼을 그릴지. 로그인 없이 부른다. */
    public Map<String, Object> status() {
        Map<String, Object> result = new LinkedHashMap<>();
        boolean ready = tmap.isConfigured();
        result.put("ready", ready);
        result.put("provider", "TMAP");
        result.put("modes", List.of("walk", "car"));
        result.put("max_stops", MAX_STOPS);
        result.put("reason", ready ? "READY" : "NOT_CONFIGURED");
        result.put("message", ready
                ? "걷기 · 차 길찾기를 쓸 수 있습니다."
                : "길찾기 키가 없어 직선거리로 보여 줍니다.");
        // 대중교통은 따로 본다 — 키가 없어도 화면은 카카오맵 · 네이버지도로 넘기는 버튼을 쓴다
        result.put("transit_ready", kakao.isConfigured() || transit.isConfigured());
        result.put("transit_provider", kakao.isConfigured() ? "KAKAO" : "SEOUL");
        // 카카오가 있으면 전국, 서울시만 있으면 수도권
        result.put("transit_nationwide", kakao.isConfigured());
        // 먼 거리 기차 · 고속버스(TAGO 시각표, 서울시와 같은 포털 키)
        result.put("intercity_ready", intercity.isConfigured());
        // 자전거는 키가 없다(OpenStreetMap 무료 서버) — TMAP 키가 없어도 쓸 수 있다
        result.put("bike_ready", bike.isConfigured());
        return result;
    }

    /**
     * 구간별 길을 찾는다.
     *
     * @param mode  {@code walk} · {@code car} · {@code bike}(자전거는 TMAP 이 아니라 OpenStreetMap 자전거 경로, 2026-12-17)
     * @param stops 돌 순서대로 {@code {lon, lat}}
     */
    public Map<String, Object> route(String username, String mode, List<Map<String, Object>> stops) {
        if (!"walk".equals(mode) && !"car".equals(mode) && !"bike".equals(mode)) {
            throw new EstateController.BadRequestException("INVALID_MODE", "mode 는 walk · car · bike 중 하나입니다.");
        }
        if ("bike".equals(mode) ? !bike.isConfigured() : !tmap.isConfigured()) {
            throw new EstateController.NotReadyException(
                    "NOT_CONFIGURED", "길찾기 키가 없어 실제 길을 찾을 수 없습니다.");
        }
        if (stops == null || stops.size() < 2) {
            throw new EstateController.BadRequestException("TOO_FEW_STOPS", "두 곳 이상이어야 길을 찾을 수 있습니다.");
        }
        if (stops.size() > MAX_STOPS) {
            throw new EstateController.BadRequestException(
                    "TOO_MANY_STOPS", "한 번에 " + MAX_STOPS + "곳까지 길을 찾을 수 있습니다.");
        }
        List<double[]> points = new ArrayList<>();
        for (Map<String, Object> stop : stops) {
            points.add(point(stop));
        }

        List<Map<String, Object>> legs = new ArrayList<>();
        double totalDistance = 0;
        double totalTime = 0;
        boolean complete = true;
        for (int i = 1; i < points.size(); i += 1) {
            double[] from = points.get(i - 1);
            double[] to = points.get(i);
            Map<String, Object> leg = new LinkedHashMap<>();
            leg.put("from_index", i - 1);
            leg.put("to_index", i);
            try {
                TmapClient.Leg found = leg(username, mode, from, to);
                leg.put("ok", true);
                leg.put("distance_m", Math.round(found.distanceM()));
                leg.put("time_s", Math.round(found.timeS()));
                if ("car".equals(mode) && found.taxiFare() != null) leg.put("taxi_fare", found.taxiFare());
                leg.put("path", thin(found.path()));
                leg.put("guide", found.guide());
                totalDistance += found.distanceM();
                totalTime += found.timeS();
            } catch (TmapClient.TmapException e) {
                complete = false;
                leg.put("ok", false);
                leg.put("reason", e.code());
                leg.put("message", e.getMessage());
            }
            legs.add(leg);
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("mode", mode);
        result.put("provider", "bike".equals(mode) ? "OSM" : "TMAP");
        result.put("complete", complete);
        result.put("total_distance_m", Math.round(totalDistance));
        result.put("total_time_s", Math.round(totalTime));
        result.put("legs", legs);
        return result;
    }

    /** 한 구간 — 미리 담아 둔 값이 있으면 쓰고, 없으면 하루 상한을 센 뒤 묻는다. */
    private TmapClient.Leg leg(String username, String mode, double[] from, double[] to) {
        String key = mode + ":" + round(from[0]) + "," + round(from[1]) + ">" + round(to[0]) + "," + round(to[1]);
        long now = System.currentTimeMillis();
        Cached hit = cache.get(key);
        if (hit != null && now - hit.at() < CACHE_TTL_MS) {
            return hit.leg();
        }
        countUsage(username);
        TmapClient.Leg found = "bike".equals(mode)
                ? bike.route(from[0], from[1], to[0], to[1])
                : tmap.route(mode, from[0], from[1], to[0], to[1]);
        if (cache.size() >= CACHE_MAX) {
            cache.entrySet().removeIf(e -> now - e.getValue().at() >= CACHE_TTL_MS);
            if (cache.size() >= CACHE_MAX) cache.clear();
        }
        cache.put(key, new Cached(now, found));
        return found;
    }

    /** 날이 바뀌면 사람별 사용량을 비운다. */
    private void rollDay() {
        LocalDate today = LocalDate.now(SEOUL);
        if (!today.equals(usageDay)) {
            usage.clear();
            searchUsage.clear();
            transitUsage.clear();
            transitTotal.set(0);
            kakaoTotal.set(0);
            busLineTotal.set(0);
            usageDay = today;
        }
    }

    private void countUsage(String username) {
        rollDay();
        int used = usage.computeIfAbsent(username, k -> new AtomicInteger()).incrementAndGet();
        if (used > USER_DAILY_LEGS) {
            throw new TmapClient.TmapException(
                    "USER_LIMIT", "오늘 길찾기를 많이 쓰셨습니다. 내일 다시 찾을 수 있습니다.");
        }
    }

    /** 국내 좌표인지 확인하고 {@code [경도, 위도]} 로 바꾼다. */
    private static double[] point(Map<String, Object> stop) {
        Double lon = stop == null ? null : number(stop.get("lon"));
        Double lat = stop == null ? null : number(stop.get("lat"));
        if (lon == null || lat == null || lon < 124 || lon > 132 || lat < 33 || lat > 39) {
            throw new EstateController.BadRequestException("INVALID_POINT", "국내 좌표(경도 · 위도)여야 합니다.");
        }
        return new double[] {lon, lat};
    }

    /** 좌표를 소수 다섯째 자리(약 1m)로 — 같은 단지가 같은 키가 되게 한다. */
    private static String round(double value) {
        return String.format(java.util.Locale.ROOT, "%.5f", value);
    }

    /** 점이 너무 많으면 고르게 덜어 낸다. 처음과 끝 점은 늘 남긴다. */
    static List<double[]> thin(List<double[]> path) {
        if (path.size() <= PATH_MAX_POINTS) return path;
        List<double[]> out = new ArrayList<>();
        double step = (path.size() - 1) / (double) (PATH_MAX_POINTS - 1);
        for (int i = 0; i < PATH_MAX_POINTS; i += 1) {
            out.add(path.get((int) Math.round(i * step)));
        }
        return out;
    }

    private static Double number(Object value) {
        if (value instanceof Number n) return n.doubleValue();
        if (value instanceof String s) {
            try {
                return Double.parseDouble(s.trim());
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return null;
    }
}
