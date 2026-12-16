package com.sjlab.estate.route;

import com.sjlab.estate.controller.EstateController;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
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

    private final TmapClient tmap;
    private final Map<String, Cached> cache = new ConcurrentHashMap<>();
    private final Map<String, AtomicInteger> usage = new ConcurrentHashMap<>();
    private final Map<String, AtomicInteger> searchUsage = new ConcurrentHashMap<>();
    private final Map<String, CachedPlaces> placeCache = new ConcurrentHashMap<>();
    private volatile LocalDate usageDay = LocalDate.now(SEOUL);

    public RouteService(TmapClient tmap) {
        this.tmap = tmap;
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
        return result;
    }

    /**
     * 구간별 길을 찾는다.
     *
     * @param mode  {@code walk} · {@code car}
     * @param stops 돌 순서대로 {@code {lon, lat}}
     */
    public Map<String, Object> route(String username, String mode, List<Map<String, Object>> stops) {
        if (!tmap.isConfigured()) {
            throw new EstateController.NotReadyException(
                    "NOT_CONFIGURED", "길찾기 키가 없어 실제 길을 찾을 수 없습니다.");
        }
        if (!"walk".equals(mode) && !"car".equals(mode)) {
            throw new EstateController.BadRequestException("INVALID_MODE", "mode 는 walk · car 중 하나입니다.");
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
        result.put("provider", "TMAP");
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
        TmapClient.Leg found = tmap.route(mode, from[0], from[1], to[0], to[1]);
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
