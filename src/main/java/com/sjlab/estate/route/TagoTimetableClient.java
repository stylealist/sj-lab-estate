package com.sjlab.estate.route;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import com.sjlab.estate.integration.IntegrationMeter;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;

/**
 * 기차 · 고속버스 시각표(2026-12-17 사용자 요청: "강남에서 부산으로 찍었을 때 대중교통 경로가 안내되지 않아").
 *
 * <p>카카오 대중교통에는 KTX · 고속버스가 없어 먼 거리를 못 그렸다. 공공데이터포털
 * <b>국토교통부_(TAGO)_열차정보</b> · <b>고속버스정보</b>가 출발 · 도착 번호와 날짜로 그날 시각표를 준다
 * (열차는 코레일 · SRT 둘 다 — 수서 → 부산 41편 실측). 서울시 환승경로와 <b>같은 포털 키</b>를 쓴다
 * (계정마다 활용신청을 따로 해야 통한다).
 *
 * <ul>
 *   <li>주소가 바뀌었다 — 옛 {@code TrainInfoService} · {@code ExpBusInfoService} 는 "없어진 서비스"(코드 12)로
 *       답하고 지금은 {@code TrainInfo} · {@code ExpBusInfo} 다(2026-12-17 확인).</li>
 *   <li>시각은 열차가 {@code "yyyyMMddHHmmss"} 글자, 고속버스가 {@code yyyyMMddHHmm} 숫자로 온다.</li>
 *   <li>항목이 하나면 목록이 아니라 객체로, 없으면 빈 글자로 온다(포털 공통).</li>
 *   <li>시각표는 하루 동안 바뀌지 않으므로 6시간 담아 둔다. 서버 전체 하루 3,000번에서 멈춘다.</li>
 * </ul>
 *
 * <p><b>키를 로그에 찍지 말 것.</b> 주소에 키가 들어 있으므로 실패를 남길 때도 상태 · 종류만 적는다.
 */
@Component
public class TagoTimetableClient implements IntercityPlanner.Timetables {

    private static final Logger log = LoggerFactory.getLogger(TagoTimetableClient.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyyyMMdd");
    private static final DateTimeFormatter TRAIN_TIME = DateTimeFormatter.ofPattern("yyyyMMddHHmmss");
    private static final DateTimeFormatter BUS_TIME = DateTimeFormatter.ofPattern("yyyyMMddHHmm");
    private static final long CACHE_TTL_MS = 6 * 60 * 60 * 1000L;
    static final int DAILY_CALLS = 3000;

    private final RestTemplate restTemplate;
    private final String serviceKey;
    private final String baseUrl;
    private final Map<String, Cached> cache = new ConcurrentHashMap<>();
    private final AtomicInteger calls = new AtomicInteger();
    private volatile LocalDate callDay = LocalDate.now();
    /** 활용신청 전 키(403 · 코드 30)면 한 시간 동안 묻지 않는다. */
    private volatile long blockedUntil = 0;
    private volatile boolean firstLogged = false;
    private final IntegrationMeter meter;

    /** 관리자 페이지 "외부 연동" 탭의 이름(2026-12-23). */
    static final String METER_ID = "tago";

    private record Cached(long at, List<IntercityPlanner.Departure> rows) {}

    public TagoTimetableClient(
            RestTemplateBuilder builder,
            @Value("${estate.transit.service-key:}") String serviceKey,
            @Value("${estate.transit.tago-url:https://apis.data.go.kr/1613000}") String baseUrl,
            IntegrationMeter meter) {
        this.restTemplate = builder
                .setConnectTimeout(Duration.ofSeconds(3))
                .setReadTimeout(Duration.ofSeconds(8))
                .build();
        this.serviceKey = serviceKey == null ? "" : serviceKey.trim();
        this.baseUrl = baseUrl;
        this.meter = meter;
        meter.register(METER_ID, "TAGO 열차 · 고속버스 시각표", "공공데이터포털",
                "먼 거리 길찾기의 기차 · 고속버스 편", () -> !this.serviceKey.isEmpty(), DAILY_CALLS);
    }

    @Override
    public boolean isConfigured() {
        return !serviceKey.isEmpty() && System.currentTimeMillis() >= blockedUntil;
    }

    @Override
    public List<IntercityPlanner.Departure> departures(String mode, String depId, String arrId, LocalDate day) {
        String key = mode + "|" + depId + "|" + arrId + "|" + day;
        long now = System.currentTimeMillis();
        Cached hit = cache.get(key);
        if (hit != null && now - hit.at() < CACHE_TTL_MS) return hit.rows();
        if (!isConfigured()) return List.of();
        LocalDate today = LocalDate.now();
        if (!today.equals(callDay)) {
            callDay = today;
            calls.set(0);
        }
        if (calls.incrementAndGet() > DAILY_CALLS) return List.of();
        boolean train = "train".equals(mode);
        String url = baseUrl + (train
                ? "/TrainInfo/GetStrtpntAlocFndTrainInfo?depPlaceId=" + depId + "&arrPlaceId=" + arrId
                : "/ExpBusInfo/GetStrtpntAlocFndExpbusInfo?depTerminalId=" + depId + "&arrTerminalId=" + arrId)
                + "&depPlandTime=" + DAY.format(day) + "&numOfRows=300&pageNo=1&_type=json&serviceKey=" + encodedKey();
        String body;
        long t0 = IntegrationMeter.start();
        try {
            body = restTemplate.getForObject(URI.create(url), String.class);
        } catch (HttpStatusCodeException e) {
            int status = e.getStatusCode().value();
            log.warn("{} 시각표 실패: HTTP {}", train ? "열차" : "고속버스", status);
            meter.failStatus(METER_ID, t0, status);
            if (status == 401 || status == 403) {
                blockedUntil = now + 60 * 60 * 1000L;
                meter.block(METER_ID, blockedUntil, "KEY_REJECTED");
            }
            return List.of();
        } catch (RestClientException e) {
            log.warn("{} 시각표 실패: {}", train ? "열차" : "고속버스", e.getClass().getSimpleName());
            meter.failException(METER_ID, t0, e);
            return List.of();
        }
        // 포털 문지기 오류(키 미등록 · 한도)는 200 으로 오기도 한다 — 빈 시각표와 가르려고 코드만 본다
        meter.record(METER_ID, t0, gateCode(body), 0);
        List<IntercityPlanner.Departure> rows = parse(mode, body);
        if (!firstLogged) {
            firstLogged = true;
            log.info("TAGO 시각표 첫 응답: {} {}편", train ? "열차" : "고속버스", rows.size());
        }
        if (cache.size() > 3000) cache.clear();
        cache.put(key, new Cached(now, rows));
        return rows;
    }

    private String encodedKey() {
        // 포털이 주는 키는 이미 인코딩된 꼴(%2B …)과 풀린 꼴 두 가지다 — 이미 인코딩됐으면 그대로 쓴다
        return serviceKey.contains("%") ? serviceKey : URLEncoder.encode(serviceKey, StandardCharsets.UTF_8);
    }

    /**
     * 공공데이터포털 문지기 오류 코드 → 기록용 이유. {@code <returnReasonCode>30</returnReasonCode>}(XML) 이나
     * {@code response.header.resultCode}(JSON)를 본다. 정상 · 결과 없음이면 null.
     */
    static String gateCode(String body) {
        if (body == null) return null;
        String code = null;
        java.util.regex.Matcher xml = java.util.regex.Pattern.compile("<returnReasonCode>\\s*(\\d+)\\s*<").matcher(body);
        if (xml.find()) {
            code = xml.group(1);
        } else {
            try {
                String json = JSON.readTree(body).path("response").path("header").path("resultCode").asText("");
                if (!json.isEmpty()) code = json;
            } catch (Exception ignored) {
                return null;
            }
        }
        if (code == null) return null;
        if ("22".equals(code)) return "QUOTA_EXCEEDED";
        if ("30".equals(code) || "31".equals(code) || "32".equals(code) || "20".equals(code) || "12".equals(code)) {
            return "KEY_REJECTED";
        }
        return null;
    }

    /** 응답 → 출발 시각 순서의 목록. 읽지 못하면 빈 목록이다(길찾기 전체를 막지 않는다). */
    static List<IntercityPlanner.Departure> parse(String mode, String body) {
        List<IntercityPlanner.Departure> rows = new ArrayList<>();
        JsonNode root;
        try {
            root = JSON.readTree(body == null ? "" : body);
        } catch (Exception e) {
            return rows;
        }
        if (root == null) return rows;
        JsonNode items = root.path("response").path("body").path("items").path("item");
        List<JsonNode> list = new ArrayList<>();
        if (items.isArray()) items.forEach(list::add);
        else if (items.isObject()) list.add(items);
        boolean train = "train".equals(mode);
        for (JsonNode item : list) {
            try {
                String dep = item.path(train ? "depplandtime" : "depPlandTime").asText("");
                String arr = item.path(train ? "arrplandtime" : "arrPlandTime").asText("");
                LocalDateTime depAt = LocalDateTime.parse(dep, train ? TRAIN_TIME : BUS_TIME);
                LocalDateTime arrAt = LocalDateTime.parse(arr, train ? TRAIN_TIME : BUS_TIME);
                if (!arrAt.isAfter(depAt)) continue;
                int charge = item.path(train ? "adultcharge" : "charge").asInt(0);
                String grade = item.path(train ? "traingradename" : "gradeNm").asText("").trim();
                String number = train ? item.path("trainno").asText("").replaceFirst("^0+(?=\\d)", "") : "";
                rows.add(new IntercityPlanner.Departure(grade.isEmpty() ? (train ? "열차" : "고속버스") : grade,
                        number, depAt, arrAt, charge > 0 ? charge : null));
            } catch (Exception ignored) {
                // 시각이 비어 있는 줄은 건너뛴다
            }
        }
        rows.sort((x, y) -> x.departAt().compareTo(y.departAt()));
        return rows;
    }
}
