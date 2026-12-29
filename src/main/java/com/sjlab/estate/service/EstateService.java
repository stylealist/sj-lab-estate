package com.sjlab.estate.service;

import com.sjlab.estate.mapper.EstateMapper;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.env.Environment;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * 부동산 실거래 조회.
 *
 * <p>금액 단위는 모두 <b>만원</b>이다(원천 공개데이터 그대로). 억/만원 표기는 화면이 한다.
 *
 * <p>매퍼를 {@code ObjectProvider} 로 받는다 — DB 접속 정보가 없으면 매퍼 빈이 아예 없는
 * 상태로 서비스가 뜨기 때문이다(그때는 조회만 503, {@code /status} 는 정상).
 */
@Service
public class EstateService {

    /** 한 번에 내려주는 거래 목록 상한. 더 필요하면 기간을 좁히게 한다. */
    public static final int LIST_LIMIT_DEFAULT = 100;
    public static final int LIST_LIMIT_MAX = 1000;

    private static final String TRADE_TABLE = "estate.apt_trade";
    private static final String RENT_TABLE = "estate.apt_rent";
    private static final String OFFI_TRADE_TABLE = "estate.offi_trade";
    private static final String OFFI_RENT_TABLE = "estate.offi_rent";
    private static final String RH_TRADE_TABLE = "estate.rh_trade";
    private static final String RH_RENT_TABLE = "estate.rh_rent";
    private static final String SH_TRADE_TABLE = "estate.sh_trade";
    private static final String SH_RENT_TABLE = "estate.sh_rent";

    /**
     * 매물 종류와 서비스 여부. 표를 만들고 수집을 붙이면 이 값을 바꾼다 — 화면
     * (sj-lab-estate-web)의 PROPERTY_TYPES 와 id 가 같아야 한다.
     *
     * <p>{@code villa} 는 연립·다세대({@code rh})와 단독·다가구({@code sh})를 한 탭으로 묶어 보여 준다.
     * 세부 필터용 {@code rh}·{@code sh} 경로도 함께 열어 둔다.
     */
    public static final List<Map<String, Object>> PROPERTY_TYPES = List.of(
            propertyType("apt", "아파트", true),
            propertyType("offi", "오피스텔", true),
            propertyType("villa", "빌라 · 다가구", true));

    private static String normType(String propertyType) {
        if ("offi".equals(propertyType)) {
            return "offi";
        }
        if ("villa".equals(propertyType)) {
            return "villa";
        }
        if ("rh".equals(propertyType)) {
            return "rh";
        }
        if ("sh".equals(propertyType)) {
            return "sh";
        }
        return "apt";
    }

    /** 단지 키 접두(-O / -R / -S)를 우선해 실제 대상 표 종류를 정한다. */
    private static String resolveComplexType(String propertyType, String aptSeq) {
        if (aptSeq != null) {
            if (aptSeq.contains("-S")) {
                return "sh";
            }
            if (aptSeq.contains("-R")) {
                return "rh";
            }
            if (aptSeq.contains("-O")) {
                return "offi";
            }
        }
        String norm = normType(propertyType);
        return "villa".equals(norm) ? "rh" : norm;
    }

    private static String tradeTable(String propertyType) {
        return switch (normType(propertyType)) {
            case "offi" -> OFFI_TRADE_TABLE;
            case "rh", "villa" -> RH_TRADE_TABLE;
            case "sh" -> SH_TRADE_TABLE;
            default -> TRADE_TABLE;
        };
    }

    private static String rentTable(String propertyType) {
        return switch (normType(propertyType)) {
            case "offi" -> OFFI_RENT_TABLE;
            case "rh", "villa" -> RH_RENT_TABLE;
            case "sh" -> SH_RENT_TABLE;
            default -> RENT_TABLE;
        };
    }

    private static final Logger log = LoggerFactory.getLogger(EstateService.class);

    /**
     * 지역 목록 캐시 유지 시간.
     *
     * <p>이 조회는 <b>표 전체를 세기 때문에 5초가 걸린다</b>(9.9만→990만 행의 인덱스를 끝까지 읽는다.
     * 실측 5.1초, Parallel Index Only Scan). 그런데 결과는 <b>수집이 돌 때만</b> 바뀌고 수집은 하루
     * 한 번이다. 그래서 받아 두고 다시 쓰는 쪽이 맞다 — 첫 화면이 지역 목록 때문에 멈추던 문제가
     * 이것이었다(2026-10-13).
     *
     * <p>건수는 화면 선택 목록의 보조 표시이므로 몇 시간 뒤처져도 문제가 없다.
     */
    private static final Duration REGIONS_TTL = Duration.ofHours(6);

    /**
     * 적재 현황(meta) 캐시 기한.
     *
     * <p>한 번에 6가지를 읽는다 — 두 표의 추정 행 수, 매매·전월세의 가장 이른·늦은 달,
     * 마지막 적재 시각이다. 하나하나는 인덱스 조회지만 <b>합치면 운영에서 273ms</b> 였고
     * (2026-12-09 실측), 이 값이 와야 화면이 기본 기간을 정하고 <b>그제서야 지도가 핀을
     * 부른다</b> — 첫 화면에서 핀이 늦게 뜨는 사슬의 한 칸이었다.
     *
     * <p>내용은 <b>수집이 돌 때만</b> 바뀌고 수집은 하루 한 번이다. 지역 목록(6시간)보다는
     * 짧게 두어 "마지막 적재 시각"이 너무 뒤처지지 않게 한다.
     */
    private static final Duration META_TTL = Duration.ofMinutes(10);

    private final Map<String, List<Map<String, Object>>> cachedRegionsByType = new ConcurrentHashMap<>();
    private final Map<String, Instant> regionsLoadedAtByType = new ConcurrentHashMap<>();
    private final Map<String, Map<String, Object>> cachedMetaByType = new ConcurrentHashMap<>();
    private final Map<String, Instant> metaLoadedAtByType = new ConcurrentHashMap<>();
    private final java.util.Set<String> metaRefreshingTypes = ConcurrentHashMap.newKeySet();
    /** 갱신이 겹쳐 같은 무거운 조회를 여러 번 돌리지 않게 한다. */
    private final java.util.Set<String> regionsRefreshingTypes = ConcurrentHashMap.newKeySet();

    private final ObjectProvider<EstateMapper> mapperProvider;
    private final Environment environment;

    public EstateService(ObjectProvider<EstateMapper> mapperProvider, Environment environment) {
        this.mapperProvider = mapperProvider;
        this.environment = environment;
    }

    private static Map<String, Object> propertyType(String id, String label, boolean available) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("id", id);
        item.put("label", label);
        item.put("available", available);
        return item;
    }

    public boolean isReady() {
        return "READY".equals(readiness().get("reason"));
    }

    /**
     * 조회가 가능한 상태인지와 <b>아닐 때의 이유</b>를 돌려준다.
     *
     * <p>왜 이유까지 담는가: 운영에서 화면이 "준비되지 않았다"만 보여 주면 접속 정보가 없는 것인지,
     * 있는데 DB 에 못 붙는 것인지 구분할 수 없어 확인이 느려진다(2026-10-12 실제로 겪음).
     * 그래서 세 가지를 구분한다 — 설정 없음 / 붙지 못함 / 정상.
     *
     * <p><b>접속 문자열·비밀번호는 절대 담지 않는다.</b> 접속 주소가 설정됐는지(true/false)와
     * 실패한 예외의 종류 이름만 알려 준다.
     */
    public Map<String, Object> readiness() {
        Map<String, Object> result = new LinkedHashMap<>();
        String url = environment.getProperty("estate.datasource.url", "");
        boolean configured = url != null && !url.isBlank();
        result.put("configured", configured);

        EstateMapper mapper = mapperProvider.getIfAvailable();
        if (!configured || mapper == null) {
            result.put("reason", "NOT_CONFIGURED");
            result.put(
                    "detail",
                    "DB 접속 정보가 없습니다(ESTATE_DB_URL). 운영은 k8s Secret estate-db-credentials,"
                            + " 로컬은 settings.local.json 으로 넣습니다.");
            return result;
        }

        // 접속 정보는 있다 — 실제 표를 한 행 읽어 **접속과 조회 권한까지** 확인한다.
        // 통계(pg_class)만 읽으면 권한 없는 계정도 통과해 "정상"으로 보고된다(실제로 겪음).
        try {
            mapper.selectReadinessProbe();
            result.put("reason", "READY");
            return result;
        } catch (Exception e) {
            log.warn("부동산 DB 접속 확인 실패", e);
            result.put("reason", "CONNECT_FAILED");
            result.put(
                    "detail",
                    "접속 정보는 있지만 조회하지 못했습니다(" + e.getClass().getSimpleName()
                            + "). 접속 주소, 계정의 estate 스키마 읽기 권한, 표 존재를 확인하세요.");
            return result;
        }
    }

    public List<Map<String, Object>> propertyTypes() {
        return PROPERTY_TYPES;
    }

    /** 종류 정보. 모르는 종류면 빈 Map. rh/sh 세부 종류도 함께 허용한다. */
    public Map<String, Object> findPropertyType(String id) {
        for (Map<String, Object> item : PROPERTY_TYPES) {
            if (item.get("id").equals(id)) {
                return item;
            }
        }
        if ("rh".equals(id)) {
            return propertyType("rh", "빌라 · 연립", true);
        }
        if ("sh".equals(id)) {
            return propertyType("sh", "단독 · 다가구", true);
        }
        return Map.of();
    }

    private EstateMapper mapper() {
        EstateMapper mapper = mapperProvider.getIfAvailable();
        if (mapper == null) {
            throw new EstateNotConfiguredException();
        }
        return mapper;
    }

    /**
     * 데이터 범위 요약. 화면 상단 요약 카드와 기간 선택 기본값으로 쓴다.
     *
     * <p>건수는 통계 기반 <b>추정치</b>이고 {@code rows_estimated: true} 로 밝힌다. 지역 수는
     * 세지 않는다({@code count(distinct)} 도 전건 훑기라 느리다) — 화면이 지역 목록 길이로 센다.
     */
    public Map<String, Object> getMeta(String propertyType) {
        String type = normType(propertyType);
        Map<String, Object> cached = cachedMetaByType.get(type);
        Instant loadedAt = metaLoadedAtByType.get(type);
        if (cached != null && loadedAt != null && Instant.now().isBefore(loadedAt.plus(META_TTL))) {
            return cached;
        }
        if (cached != null) {
            refreshMetaInBackground(type);
            return cached;
        }
        return storeMeta(type);
    }

    private Map<String, Object> storeMeta(String type) {
        Map<String, Object> loaded = loadMeta(type);
        cachedMetaByType.put(type, loaded);
        metaLoadedAtByType.put(type, Instant.now());
        return loaded;
    }

    private void refreshMetaInBackground(String type) {
        if (!metaRefreshingTypes.add(type)) {
            return;
        }
        Thread worker = new Thread(() -> {
            try {
                storeMeta(type);
            } catch (Exception e) {
                log.warn("적재 현황 갱신 실패({}) — 이전 값을 계속 사용한다: {}", type, e.getClass().getSimpleName());
            } finally {
                metaRefreshingTypes.remove(type);
            }
        }, "estate-meta-refresh-" + type);
        worker.setDaemon(true);
        worker.start();
    }

    private Map<String, Object> loadMeta(String type) {
        String norm = normType(type);
        if ("villa".equals(norm)) {
            Map<String, Object> rh = getMeta("rh");
            Map<String, Object> sh = getMeta("sh");
            Map<String, Object> merged = new LinkedHashMap<>();
            merged.put("trade_rows", asLong(rh.get("trade_rows")) + asLong(sh.get("trade_rows")));
            merged.put("rent_rows", asLong(rh.get("rent_rows")) + asLong(sh.get("rent_rows")));
            merged.put("trade_last_load", maxObject(rh.get("trade_last_load"), sh.get("trade_last_load")));
            merged.put("trade_from_ym", minInt(rh.get("trade_from_ym"), sh.get("trade_from_ym")));
            merged.put("trade_to_ym", maxInt(rh.get("trade_to_ym"), sh.get("trade_to_ym")));
            merged.put("rent_from_ym", minInt(rh.get("rent_from_ym"), sh.get("rent_from_ym")));
            merged.put("rent_to_ym", maxInt(rh.get("rent_to_ym"), sh.get("rent_to_ym")));
            merged.put("trade_sgg_count", null);
            merged.put("rows_estimated", true);
            return merged;
        }
        EstateMapper mapper = mapper();
        String tTable = tradeTable(norm);
        String rTable = rentTable(norm);
        Map<String, Object> meta = new LinkedHashMap<>(mapper.selectRowEstimates(norm));

        Integer tradeFrom = periodBound(mapper, tTable, false);
        Integer tradeTo = periodBound(mapper, tTable, true);
        Integer rentFrom = periodBound(mapper, rTable, false);
        Integer rentTo = periodBound(mapper, rTable, true);

        meta.put("trade_last_load", lastLoad(mapper, tTable, tradeTo));
        meta.put("trade_from_ym", tradeFrom);
        meta.put("trade_to_ym", tradeTo);
        meta.put("rent_from_ym", rentFrom);
        meta.put("rent_to_ym", rentTo);
        meta.put("trade_sgg_count", null);
        meta.put("rows_estimated", true);
        return meta;
    }

    private static Integer minInt(Object a, Object b) {
        Integer ia = a instanceof Number n ? n.intValue() : null;
        Integer ib = b instanceof Number n ? n.intValue() : null;
        if (ia == null) return ib;
        if (ib == null) return ia;
        return Math.min(ia, ib);
    }

    private static Integer maxInt(Object a, Object b) {
        Integer ia = a instanceof Number n ? n.intValue() : null;
        Integer ib = b instanceof Number n ? n.intValue() : null;
        if (ia == null) return ib;
        if (ib == null) return ia;
        return Math.max(ia, ib);
    }

    private static Object maxObject(Object a, Object b) {
        if (a == null) return b;
        if (b == null) return a;
        return String.valueOf(a).compareTo(String.valueOf(b)) >= 0 ? a : b;
    }

    private Integer periodBound(EstateMapper mapper, String table, boolean desc) {
        Map<String, Object> row = mapper.selectPeriodBound(table, desc);
        if (row == null || row.get("deal_year") == null || row.get("deal_month") == null) {
            return null;
        }
        int year = ((Number) row.get("deal_year")).intValue();
        int month = ((Number) row.get("deal_month")).intValue();
        return year * 100 + month;
    }

    /**
     * 마지막 적재 시각.
     *
     * <p>{@code created_at} 에는 인덱스가 없어 {@code max(created_at)} 을 그냥 부르면 전건을
     * 훑는다(실측 23.4초). 가장 최근 거래 월로 범위를 좁히면 기간 인덱스로 그 달만 읽는다.
     * 수집이 최근 달을 다시 받는 구조라 마지막 적재는 늘 최근 달 안에 있다.
     */
    private Object lastLoad(EstateMapper mapper, String table, Integer latestYm) {
        if (latestYm == null) {
            return null;
        }
        Map<String, Object> row = mapper.selectLastLoad(table, latestYm / 100, latestYm % 100);
        return row == null ? null : row.get("last_load");
    }

    /**
     * 거래가 있는 시군구 목록(시도 코드·이름 포함). 느린 조회라 받아 두고 다시 쓴다.
     *
     * <p><b>기한이 지나도 사용자를 기다리게 하지 않는다</b> — 가진 값을 바로 주고 갱신은 뒤에서
     * 한다(stale-while-revalidate). 만료된 순간에 들어온 사람만 5초를 기다리는 일이 없게 하려는
     * 것이다. 갱신이 겹치지 않도록 한 번에 하나만 돌린다.
     */
    public List<Map<String, Object>> getRegions(String propertyType) {
        String type = normType(propertyType);
        List<Map<String, Object>> cached = cachedRegionsByType.get(type);
        Instant loadedAt = regionsLoadedAtByType.get(type);
        boolean fresh = cached != null && loadedAt != null
                && Instant.now().isBefore(loadedAt.plus(REGIONS_TTL));
        if (fresh) {
            return cached;
        }
        if (cached != null) {
            refreshRegionsInBackground(type);
            return cached;
        }
        return loadRegions(type);
    }

    private void refreshRegionsInBackground(String type) {
        if (!regionsRefreshingTypes.add(type)) {
            return;
        }
        Thread worker = new Thread(() -> {
            try {
                loadRegions(type);
            } catch (Exception e) {
                log.warn("지역 목록 갱신 실패({}) — 이전 값을 계속 사용한다: {}", type, e.getClass().getSimpleName());
            } finally {
                regionsRefreshingTypes.remove(type);
            }
        }, "estate-regions-refresh-" + type);
        worker.setDaemon(true);
        worker.start();
    }

    /** 시군구 건수 + 시도 이름을 합쳐 캐시에 넣는다. */
    private List<Map<String, Object>> loadRegions(String type) {
        EstateMapper mapper = mapper();
        List<Map<String, Object>> rows = mapper.selectRegions(normType(type));

        // 시도 이름은 17행짜리 표에서 따로 읽어 코드 앞 2자리로 붙인다
        // (이 조인을 무거운 집계 쿼리에 넣으면 5.1초 → 19.7초가 된다. 2026-10-13 실측)
        Map<String, String> sidoNames = new LinkedHashMap<>();
        try {
            for (Map<String, Object> sido : mapper.selectSidoNames()) {
                Object code = sido.get("sido_cd");
                Object name = sido.get("sido_nm");
                if (code != null) {
                    sidoNames.put(String.valueOf(code), name == null ? null : String.valueOf(name));
                }
            }
        } catch (RuntimeException e) {
            // 이름을 못 읽어도 코드로 묶으면 화면은 동작한다(권한 누락 등)
            log.warn("시도 이름을 읽지 못해 코드로 표시한다: {}", e.getClass().getSimpleName());
        }

        List<Map<String, Object>> merged = new ArrayList<>(rows.size());
        for (Map<String, Object> row : rows) {
            Map<String, Object> item = new LinkedHashMap<>(row);
            String sggCd = row.get("sgg_cd") == null ? "" : String.valueOf(row.get("sgg_cd"));
            String sidoCd = sggCd.length() >= 2 ? sggCd.substring(0, 2) : sggCd;
            String sidoNm = sidoNames.get(sidoCd);
            item.put("sido_cd", sidoCd);
            item.put("sido_nm", sidoNm != null ? sidoNm : sidoCd);
            merged.add(item);
        }

        cachedRegionsByType.put(type, merged);
        regionsLoadedAtByType.put(type, Instant.now());
        return merged;
    }

    /**
     * 기동 직후 지역 목록을 미리 받아 둔다(예열).
     *
     * <p>예열하지 않으면 <b>첫 방문자가 5초를 기다린다.</b> 기다리는 쪽이 사람이 아니라 서버가
     * 되게 하는 것이 이 메서드의 목적이다. 별도 스레드로 돌려 기동을 늦추지 않고, DB 접속 정보가
     * 없거나 권한이 없으면 조용히 건너뛴다(그 상태는 /estate/status 가 알려 준다).
     */
    /**
     * 검색창이 쓰는 단지 색인을 기동 직후 올린다. **지역 예열과 따로, 자기 스레드에서** 돈다.
     *
     * <p>처음에는 {@link #warmUpRegions()} 안에 순서대로 넣었는데, 그 앞의 지역 목록 예열이
     * 27초를 먹어 색인 차례가 너무 늦게 왔다(2026-11-17 실측). 그 사이에 검색한 사람이
     * 13초를 기다리는 것을 로그로 확인했다 — 색인 적재가 예열 스레드가 아니라 **요청 스레드**에서
     * 돌았다. 그래서 둘을 떼어 나란히 돌린다.
     */
    @EventListener(ApplicationReadyEvent.class)
    public void warmUpComplexIndex() {
        Thread worker = new Thread(() -> {
            for (String type : List.of("apt", "offi", "sh", "rh")) {
                try {
                    long started = System.currentTimeMillis();
                    int count = complexIndex(type).size();
                    log.info("단지 검색 색인 예열 완료({}): {}개 ({}ms)", type, count, System.currentTimeMillis() - started);
                } catch (Exception e) {
                    log.info("단지 검색 색인 예열 건너뜀({}): {}", type, e.getClass().getSimpleName());
                }
            }
        }, "estate-complex-index-warmup");
        worker.setDaemon(true);
        worker.start();
    }

    /**
     * 첫 화면 부근 핀을 기동 직후 한 번 돌린다(DB 가 그 지역 거래를 읽어 두게).
     *
     * <p><b>오피스텔 · 빌라도 함께 한다</b>(2026-12-24 사용자 지적: "아파트, 오피스텔, 빌라 다가구 탭이
     * 최초에 나올 때 10초 이상"). 아파트만 예열해 두어 다른 종류를 처음 고른 사람이 그 값을 혼자
     * 치렀다 — 실측 오피스텔 핀 4.5초 · 빌라 핀 12.1초 · 오피스텔 지역 목록 1.6초 · 단지 목록 2.0초.
     * 아파트 핀을 먼저 끝낸 뒤 <b>같은 스레드에서 차례로</b> 돈다(한꺼번에 몰면 DB 를 오래 붙잡는다).
     */
    @EventListener(ApplicationReadyEvent.class)
    public void warmUpFirstScreenPins() {
        Thread worker = new Thread(() -> {
            warmUpPins("apt");
            for (String type : List.of("offi", "villa")) {
                warmUpOtherType(type);
            }
        }, "estate-pin-warmup");
        worker.setDaemon(true);
        worker.start();
    }

    private void warmUpPins(String type) {
        try {
            int[] period = defaultPeriod(type);
            long started = System.currentTimeMillis();
            getMapComplexPins(type, DEFAULT_PIN_WARM_BBOX[0], DEFAULT_PIN_WARM_BBOX[1],
                    DEFAULT_PIN_WARM_BBOX[2], DEFAULT_PIN_WARM_BBOX[3],
                    period == null ? null : period[0], period == null ? null : period[1],
                    DEFAULT_PIN_LIMIT, java.util.List.of(), false);
            log.info("기본 지역 핀 예열 완료({}): ({}ms)", type, System.currentTimeMillis() - started);
        } catch (Exception e) {
            log.info("기본 지역 핀 예열 건너뜀({}): {}", type, e.getClass().getSimpleName());
        }
    }

    /** 오피스텔 · 빌라를 처음 고를 때 화면이 부르는 것(적재 현황 · 지역 · 기본 지역 패널 · 핀)을 미리 채운다. */
    private void warmUpOtherType(String type) {
        long started = System.currentTimeMillis();
        try {
            getMeta(type);
            getRegions(type);
            getEmdList(type, DEFAULT_SGG_CD);
            getComplexes(type, DEFAULT_SGG_CD, null, null, DEFAULT_COMPLEX_LIMIT);
            log.info("첫 화면 예열 완료({}): 적재 현황 · 지역 · 패널 ({}ms)", type,
                    System.currentTimeMillis() - started);
        } catch (Exception e) {
            log.info("첫 화면 예열 건너뜀({}): {}", type, e.getClass().getSimpleName());
        }
        warmUpPins(type);
    }

    /**
     * 5분마다 세 종류의 첫 화면을 데워 둔다(2026-12-24 사용자 지적: "아파트, 오피스텔, 빌라다가구로 탭 최초
     * 변경시에 너무 느린거같아"). 기동 직후 예열만 있어서 몇 시간이 지나면 캐시 기한이 끝나고 DB 도 식어,
     * 처음 탭을 바꾼 사람이 오피스텔 핀 2.3초 · 빌라 핀 9초를 기다렸다(실측).
     *
     * <p>여기서 부르는 것은 모두 <b>캐시를 거친다</b> — 기한이 남았으면 아무것도 읽지 않고, 지났으면 가진 값을
     * 두고 뒤에서 한 번 다시 읽는다(refreshLater). 그래서 평소에는 10분에 한 번쯤 DB 를 건드릴 뿐이다.
     */
    @Scheduled(initialDelayString = "PT5M", fixedDelayString = "PT5M")
    public void keepFirstScreenWarm() {
        if (mapperProvider.getIfAvailable() == null) {
            return;
        }
        for (String type : List.of("apt", "offi", "villa")) {
            try {
                getMeta(type);
                getRegions(type);
                getEmdList(type, DEFAULT_SGG_CD);
                getComplexes(type, DEFAULT_SGG_CD, null, null, DEFAULT_COMPLEX_LIMIT);
            } catch (RuntimeException e) {
                log.debug("첫 화면 데우기 건너뜀({}): {}", type, e.getClass().getSimpleName());
            }
            try {
                int[] period = defaultPeriod(type);
                getMapComplexPins(type, DEFAULT_PIN_WARM_BBOX[0], DEFAULT_PIN_WARM_BBOX[1],
                        DEFAULT_PIN_WARM_BBOX[2], DEFAULT_PIN_WARM_BBOX[3],
                        period == null ? null : period[0], period == null ? null : period[1],
                        DEFAULT_PIN_LIMIT, java.util.List.of(), false);
            } catch (RuntimeException e) {
                log.debug("첫 화면 핀 데우기 건너뜀({}): {}", type, e.getClass().getSimpleName());
            }
        }
    }

    @EventListener(ApplicationReadyEvent.class)
    public void warmUpRegions() {
        Thread worker = new Thread(() -> {
            try {
                long metaStarted = System.currentTimeMillis();
                getMeta("apt");
                log.info("적재 현황 예열 완료: ({}ms)", System.currentTimeMillis() - metaStarted);

                long started = System.currentTimeMillis();
                int count = getRegions("apt").size();
                log.info("지역 목록 예열 완료: {}개 ({}ms)", count, System.currentTimeMillis() - started);

                int[] firstScreen = defaultPeriod("apt");
                Integer firstFrom = firstScreen == null ? null : firstScreen[0];
                Integer firstTo = firstScreen == null ? null : firstScreen[1];
                long mapStarted = System.currentTimeMillis();
                getMapRegionsSido("apt", firstFrom, firstTo, false);
                getMapRegionsSgg("apt", "11", firstFrom, firstTo);
                getMapRegionsEmd("apt", DEFAULT_SGG_CD, firstFrom, firstTo);
                log.info("지도 경계 예열 완료: 첫 화면 3종 ({}ms)", System.currentTimeMillis() - mapStarted);

                long panelStarted = System.currentTimeMillis();
                getEmdList("apt", DEFAULT_SGG_CD);
                getComplexes("apt", DEFAULT_SGG_CD, null, null, DEFAULT_COMPLEX_LIMIT);
                log.info("기본 지역 패널 예열 완료: {} ({}ms)", DEFAULT_SGG_CD,
                        System.currentTimeMillis() - panelStarted);

                warmUpRemainingSido();
                warmUpSidoStats();
            } catch (Exception e) {
                log.info("지역 목록 예열 건너뜀: {}", e.getClass().getSimpleName());
            }
        }, "estate-regions-warmup");
        worker.setDaemon(true);
        worker.start();
    }

    private void warmUpRemainingSido() {
        List<String> sidoCodes = new ArrayList<>();
        for (Map<String, Object> region : getRegions("apt")) {
            Object code = region.get("sido_cd");
            String sidoCd = code == null ? "" : String.valueOf(code);
            if (!sidoCd.isBlank() && !"11".equals(sidoCd) && !sidoCodes.contains(sidoCd)) {
                sidoCodes.add(sidoCd);
            }
        }

        int[] period = defaultPeriod("apt");
        Integer fromYm = period == null ? null : period[0];
        Integer toYm = period == null ? null : period[1];

        long started = System.currentTimeMillis();
        int done = 0;
        for (String sidoCd : sidoCodes) {
            try {
                getMapRegionsSgg("apt", sidoCd, fromYm, toYm);
                done++;
                Thread.sleep(500L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (RuntimeException e) {
                log.info("지도 경계 예열 건너뜀(시도 {}): {}", sidoCd, e.getClass().getSimpleName());
            }
        }
        log.info("지도 경계 예열 완료: 시도 {}/{}개 ({}ms)", done, sidoCodes.size(),
                System.currentTimeMillis() - started);
    }

    private int[] defaultPeriod(String propertyType) {
        Integer latest = periodBound(mapper(), tradeTable(propertyType), true);
        if (latest == null) {
            return null;
        }
        int toYm = latest;
        int year = toYm / 100;
        int month = toYm % 100;
        month -= 11;
        while (month <= 0) {
            month += 12;
            year -= 1;
        }
        return new int[] {year * 100 + month, toYm};
    }

    private void warmUpSidoStats() {
        try {
            int[] period = defaultPeriod("apt");
            if (period == null) {
                return;
            }
            int fromYm = period[0];
            int toYm = period[1];
            long started = System.currentTimeMillis();
            sidoStatsCache.put("apt:sido:" + fromYm + "-" + toYm,
                    mapper().selectRegionStatsSido("apt", fromYm, toYm));
            log.info("전국 시도 집계 예열 완료: {}~{} ({}ms)", fromYm, toYm,
                    System.currentTimeMillis() - started);
        } catch (RuntimeException e) {
            log.info("전국 시도 집계 예열 건너뜀: {}", e.getClass().getSimpleName());
        }
    }

    /**
     * 시군구별 목록(읍면동 · 단지) 캐시.
     *
     * <p><b>왜 담아 두는가</b>: 화면이 지역을 고르면 이 둘을 바로 부르는데, 그 시군구를 처음
     * 건드릴 때 각각 <b>0.7초 · 1.3초</b>가 걸린다(2026-12-09 실측, 성남 분당 41135. 강남은
     * 0.2 · 0.3초). 990만 건에서 그 시군구만 추려 묶는 일이라 결과는 <b>수집이 돌 때만</b>
     * 바뀐다 — 지역 목록 캐시와 같은 성질이다.
     *
     * <p>키는 "종류:시군구[:상한]"이고 시군구 수(251)만큼만 쌓인다.
     */
    /**
     * 화면이 처음 여는 지역(서울 강남구)과 그때 받는 단지 수.
     *
     * <p>화면의 {@code DEFAULT_SGG_CD}·{@code COMPLEX_LIMIT} 와 <b>같은 값이어야</b> 예열이
     * 맞는다(다르면 캐시 키가 어긋나 예열이 헛돈다). 화면 기본값을 바꾸면 여기도 고칠 것.
     */
    private static final String DEFAULT_SGG_CD = "11680";

    private static final int DEFAULT_COMPLEX_LIMIT = 200;
    /**
     * 핀 예열 상자(EPSG:3857) — 화면 기본 위치(강남구 127.047, 37.5172) 둘레 가로 30km · 세로 16km.
     * 1920px 화면이 여유(25%)를 붙여 묻는 넓이가 28×13km 다. 더 크게 잡으면 DB 를 오래 붙잡는다
     * (DB 가 막 올라온 직후 40×24km 로 54초였다 — 그동안 다른 예열이 함께 느려진다).
     * 화면 기본 위치(`EstateMap.js` 의 View center)를 바꾸면 여기도 고칠 것.
     */
    private static final double[] DEFAULT_PIN_WARM_BBOX = {14128000, 4503000, 14158000, 4519000};
    /** 화면이 핀을 부를 때 쓰는 상한(`EstateMap.js` 의 PIN_LIMIT)과 같게 둔다. */
    private static final int DEFAULT_PIN_LIMIT = 300;

    /**
     * 빌라 핀의 단독·다가구 조회를 연립 조회와 함께 돌리는 일꾼(2026-12-24). 공용 풀(ForkJoin)에
     * 맡기지 않는다 — DB 를 기다리는 일이 공용 풀을 막으면 다른 병렬 작업까지 멈춘다. 4개면 동시에
     * 빌라 화면을 여는 사람 넷까지 함께 돈다(그 이상은 줄을 선다). 연결 풀 16 안이다.
     */
    private final java.util.concurrent.ExecutorService villaPinExecutor =
            java.util.concurrent.Executors.newFixedThreadPool(4, runnable -> {
                Thread thread = new Thread(runnable, "estate-villa-pin");
                thread.setDaemon(true);
                return thread;
            });

    private static final long SGG_LIST_TTL_MS = 6L * 60 * 60 * 1000;

    /** 시군구 251개 × 네 종류를 담고도 남는다(넘치면 통째로 비운다). */
    private static final int SGG_LIST_CACHE_MAX = 1500;

    private final java.util.Map<String, CachedRows> sggListCache =
            new java.util.concurrent.ConcurrentHashMap<>();

    private static final class CachedRows {
        private final List<Map<String, Object>> rows;
        private final long madeAt;

        private CachedRows(List<Map<String, Object>> rows) {
            this.rows = rows;
            this.madeAt = System.currentTimeMillis();
        }

        private boolean fresh() {
            return System.currentTimeMillis() - madeAt < SGG_LIST_TTL_MS;
        }
    }

    /**
     * 담아 둔 목록을 돌려주고, 없으면 읽어서 담는다.
     *
     * <p><b>복사해서 돌려준다</b> — 담아 둔 목록을 그대로 내보내면 받은 쪽이 손대는 순간
     * 다음 사람에게 그 결과가 나간다.
     */
    private List<Map<String, Object>> cachedSggRows(
            String key, java.util.function.Supplier<List<Map<String, Object>>> loader) {
        CachedRows cached = sggListCache.get(key);
        if (cached != null) {
            // 기한(6시간)이 지나도 가진 값을 바로 주고 뒤에서 다시 읽는다(2026-12-24, 핀과 같은 까닭)
            if (!cached.fresh()) {
                refreshLater("rows:" + key, () -> storeSggRows(key, loader.get()));
            }
            return new ArrayList<>(cached.rows);
        }
        return storeSggRows(key, loader.get());
    }

    private List<Map<String, Object>> storeSggRows(String key, List<Map<String, Object>> loaded) {
        List<Map<String, Object>> rows = loaded;
        if (rows == null) {
            rows = List.of();
        }
        if (sggListCache.size() >= SGG_LIST_CACHE_MAX) {
            sggListCache.clear();
        }
        sggListCache.put(key, new CachedRows(new ArrayList<>(rows)));
        return new ArrayList<>(rows);
    }

    /**
     * 그 시군구의 읍면동 목록.
     *
     * <p>종전에는 "자연키 인덱스를 타서 빠르다(51ms)"고 적혀 있었는데 그건 <b>두 번째부터</b>다
     * — 처음 건드리는 시군구는 741ms 였다(2026-12-09 실측). 그래서 담아 둔다.
     */
    public List<Map<String, Object>> getEmdList(String propertyType, String sggCd) {
        String type = normType(propertyType);
        return cachedSggRows(type + ":emd:" + sggCd, () -> mapper().selectEmdList(type, sggCd));
    }

    public List<Map<String, Object>> getTradeMonthly(
            String propertyType, String sggCd, String umdNm, Integer fromYm, Integer toYm) {
        EstateMapper mapper = mapper();
        String type = normType(propertyType);
        boolean hasSgg = sggCd != null && !sggCd.isBlank();
        if (hasSgg && umdNm != null && !umdNm.isBlank()) {
            return mapper.selectTradeMonthlyByUmd(type, sggCd, umdNm, fromYm, toYm);
        }
        if (hasSgg) {
            return mapper.selectTradeMonthlyBySgg(type, sggCd, fromYm, toYm);
        }
        return mapper.selectTradeMonthlyNationwide(type, fromYm, toYm);
    }

    /** 전월세 월별 추세. 범위에 따라 읽는 곳이 다르다(매매와 같은 규칙). */
    public List<Map<String, Object>> getRentMonthly(
            String propertyType, String sggCd, String umdNm, Integer fromYm, Integer toYm) {
        EstateMapper mapper = mapper();
        String type = normType(propertyType);
        boolean hasSgg = sggCd != null && !sggCd.isBlank();
        if (hasSgg && umdNm != null && !umdNm.isBlank()) {
            return mapper.selectRentMonthlyByUmd(type, sggCd, umdNm, fromYm, toYm);
        }
        if (hasSgg) {
            return mapper.selectRentMonthlyBySgg(type, sggCd, fromYm, toYm);
        }
        return mapper.selectRentMonthlyNationwide(type, fromYm, toYm);
    }

    public List<Map<String, Object>> getTrades(
            String propertyType, String sggCd, String umdNm, Integer fromYm, Integer toYm, String aptNm, int limit) {
        return new ArrayList<>(mapper().selectTrades(normType(propertyType), sggCd, umdNm, fromYm, toYm, aptNm, limit));
    }

    // ── 지도 ────────────────────────────────────────────────────────────
    /**
     * 경계를 단순화하는 정도. 화면에서 보이는 차이는 없고 응답 크기만 줄어든다.
     *
     * <p>전국 시군구 원본이 37MB 라 그대로 내보낼 수 없다(단순화 0.005 → 791KB, 실측).
     * 좁은 범위일수록 섬세하게 둔다.
     */
    private static final double TOLERANCE_SIDO = 0.02;       // 전국을 한 화면에
    private static final double TOLERANCE_SGG_ALL = 0.005;   // 전국
    private static final double TOLERANCE_SGG_SIDO = 0.002;  // 한 시도 안
    private static final double TOLERANCE_EMD = 0.0005;      // 한 시군구 안의 읍면동

    private static final String EMPTY_FEATURES = "{\"type\":\"FeatureCollection\",\"features\":[]}";

    /**
     * 경계 캐시.
     *
     * <p>경계는 <b>기간과 무관하고 바뀌지도 않는다</b>. 반면 깎는(단순화) 비용이 커서 매번 읽으면
     * 서울 8.7초·전국 8.4초였다(실측). 한 번 읽어 두고 다시 쓴다 — 기간을 바꿔도 다시 읽지 않는다.
     * 키는 "sgg:11" / "emd:11680" 처럼 단계+코드다.
     */
    private final java.util.Map<String, List<Map<String, Object>>> boundaryCache =
            new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * 시도별 집계 캐시(기간이 키).
     *
     * <p>시도 평균가는 <b>전국 전건을 읽어야</b> 나온다(실측 4~5초). 지도를 끝까지 줌아웃할 때마다
     * 그 시간을 사람이 기다리면 쓸 수 없는 화면이 된다. 기간 조합은 화면 기본값(최근 12개월)에
     * 거의 고정되므로 기간을 키로 담아 두면 대부분 바로 맞는다. 수집이 돌 때만 값이 바뀌므로
     * 오래 들고 있어도 된다.
     */
    private final java.util.Map<String, List<Map<String, Object>>> sidoStatsCache =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** 시도 집계를 뒤에서 계산하는 중인 기간(같은 기간을 여러 번 계산하지 않게). */
    private final java.util.Set<String> sidoStatsLoading =
            java.util.concurrent.ConcurrentHashMap.newKeySet();

    /**
     * 시군구·읍면동 지도 응답(GeoJSON 문자열) 캐시.
     *
     * <p><b>경계만 캐시해서는 부족했다</b>(2026-10-28). 집계는 호출마다 DB 를 읽어, 지도를 옮길
     * 때마다 경기도 시군구가 1.1초였다(서울 0.5초) — `stats=0` 은 시도에만 있어 "경계만" 받는
     * 호출도 같은 값을 냈다. 집계는 수집이 돌 때만 바뀌므로 <b>조립까지 끝낸 응답을 그대로</b>
     * 들고 있다가 다시 내준다(실측 1.1초 → 수 ms). 기간이 키에 들어가 다른 기간은 따로 담긴다.
     */
    private final java.util.Map<String, CachedJson> mapJsonCache =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** 지도 응답 캐시 수명. 지역 목록 캐시와 같은 기준이다(수집이 돌 때만 값이 바뀐다). */
    private static final long MAP_JSON_TTL_MS = 6L * 60 * 60 * 1000;

    private static final class CachedJson {
        private final String json;
        private final long madeAt;

        private CachedJson(String json) {
            this.json = json;
            this.madeAt = System.currentTimeMillis();
        }

        private boolean fresh() {
            return fresh(MAP_JSON_TTL_MS);
        }

        private boolean fresh(long ttlMs) {
            return System.currentTimeMillis() - madeAt < ttlMs;
        }
    }

    /**
     * 전국 시도 경계 + 평균가(GeoJSON). 지도를 끝까지 줌아웃했을 때 쓴다.
     *
     * <p><b>집계가 없으면 기다리지 않는다.</b> 전국 평균은 990만 건을 모두 읽어야 나와서 28초가
     * 걸렸다(2026-10-15 실측). 그 시간을 사람이 지도 앞에서 기다리면 멈춘 화면으로 보이므로,
     * <b>경계를 먼저 돌려주고(회색) 집계는 뒤에서 계산</b>한다. 응답의 {@code stats_pending} 이
     * true 면 화면이 잠시 뒤 다시 물어 색을 채운다.
     *
     * @param withStats false 면 집계를 아예 건드리지 않는다 — 지도가 "지금 어느 시도인가"를
     *                  판단하려고 경계만 필요할 때 쓴다(그 호출이 전국 집계를 깨우면 안 된다).
     */
    public String getMapRegionsSido(String propertyType, Integer fromYm, Integer toYm, boolean withStats) {
        String type = normType(propertyType);
        List<Map<String, Object>> boundaries = boundaryCache.computeIfAbsent(
                "sido:ALL", key -> mapper().selectBoundarySido(TOLERANCE_SIDO));
        if (!withStats) {
            return toFeatureCollection(boundaries, null, "sido", false);
        }
        String key = type + ":sido:" + fromYm + "-" + toYm;
        List<Map<String, Object>> stats = sidoStatsCache.get(key);
        if (stats != null) {
            return toFeatureCollection(boundaries, stats, "sido", false);
        }
        loadSidoStatsInBackground(type, key, fromYm, toYm);
        return toFeatureCollection(boundaries, null, "sido", true);
    }

    private void loadSidoStatsInBackground(String type, String key, Integer fromYm, Integer toYm) {
        if (!sidoStatsLoading.add(key)) {
            return;
        }
        Thread worker = new Thread(() -> {
            try {
                long started = System.currentTimeMillis();
                List<Map<String, Object>> stats = mapper().selectRegionStatsSido(type, fromYm, toYm);
                sidoStatsCache.put(key, stats);
                log.info("전국 시도 집계 완료: {} ({}ms)", key, System.currentTimeMillis() - started);
            } catch (RuntimeException e) {
                log.info("전국 시도 집계 실패: {}", e.getClass().getSimpleName());
            } finally {
                sidoStatsLoading.remove(key);
            }
        }, "estate-sido-stats-" + type);
        worker.setDaemon(true);
        worker.start();
    }

    /** 시군구 경계 + 평균가(GeoJSON). 시도를 주면 그 안만 — 전국은 경계가 크다. */
    public String getMapRegionsSgg(String propertyType, String sidoCd, Integer fromYm, Integer toYm) {
        String type = normType(propertyType);
        boolean hasSido = sidoCd != null && !sidoCd.isBlank();
        String cacheKey = type + ":sgg:" + (hasSido ? sidoCd : "ALL") + ":" + fromYm + "-" + toYm;
        CachedJson cached = mapJsonCache.get(cacheKey);
        if (cached != null) {
            // 기한이 지나도 가진 값을 주고 뒤에서 다시 만든다(2026-12-24, 핀과 같은 까닭)
            if (!cached.fresh()) {
                refreshLater("map:" + cacheKey, () -> loadMapRegionsSgg(type, sidoCd, fromYm, toYm, cacheKey));
            }
            return cached.json;
        }
        return loadMapRegionsSgg(type, sidoCd, fromYm, toYm, cacheKey);
    }

    private String loadMapRegionsSgg(String type, String sidoCd, Integer fromYm, Integer toYm, String cacheKey) {
        boolean hasSido = sidoCd != null && !sidoCd.isBlank();
        double tolerance = hasSido ? TOLERANCE_SGG_SIDO : TOLERANCE_SGG_ALL;
        List<Map<String, Object>> boundaries = boundaryCache.computeIfAbsent(
                "sgg:" + (hasSido ? sidoCd : "ALL"),
                key -> mapper().selectBoundarySgg(hasSido ? sidoCd : null, tolerance));
        List<Map<String, Object>> stats =
                mapper().selectRegionStatsSgg(type, hasSido ? sidoCd : null, fromYm, toYm);
        String json = toFeatureCollection(boundaries, stats, "sgg");
        mapJsonCache.put(cacheKey, new CachedJson(json));
        return json;
    }

    /** 한 시군구 안의 읍면동 경계 + 평균가(GeoJSON). */
    public String getMapRegionsEmd(String propertyType, String sggCd, Integer fromYm, Integer toYm) {
        String type = normType(propertyType);
        String cacheKey = type + ":emd:" + sggCd + ":" + fromYm + "-" + toYm;
        CachedJson cached = mapJsonCache.get(cacheKey);
        if (cached != null) {
            if (!cached.fresh()) {
                refreshLater("map:" + cacheKey, () -> loadMapRegionsEmd(type, sggCd, fromYm, toYm, cacheKey));
            }
            return cached.json;
        }
        return loadMapRegionsEmd(type, sggCd, fromYm, toYm, cacheKey);
    }

    private String loadMapRegionsEmd(String type, String sggCd, Integer fromYm, Integer toYm, String cacheKey) {
        List<Map<String, Object>> boundaries = boundaryCache.computeIfAbsent(
                "emd:" + sggCd, key -> mapper().selectBoundaryEmd(sggCd, TOLERANCE_EMD));
        List<Map<String, Object>> stats = mapper().selectRegionStatsEmd(type, sggCd, fromYm, toYm);
        String json = toFeatureCollection(boundaries, stats, "emd");
        mapJsonCache.put(cacheKey, new CachedJson(json));
        return json;
    }

    // ── 지도 단지 핀 ─────────────────────────────────────────────────────

    /** 단지 핀 1회 조회 상한. 호갱노노처럼 라벨을 달기 때문에 너무 많으면 글자가 겹친다. */
    private static final int PIN_LIMIT_MAX = 500;

    /**
     * 좌표 진행률(전체·받은 수) 캐시.
     *
     * <p>이 숫자는 화면 안내("44,581개 중 N개")에만 쓰는데 <b>핀을 부를 때마다 단지 4.4만 행을
     * 다시 셌다</b>(실측 55ms) — 지도를 옮길 때마다 붙는 비용이었다(2026-10-28). 수집이 돌 때만
     * 바뀌는 값이라 1분 들고 있어도 화면 안내가 늦지 않는다.
     */
    private final Map<String, long[]> complexProgressByType = new ConcurrentHashMap<>();
    private final Map<String, Long> complexProgressAtByType = new ConcurrentHashMap<>();
    /**
     * 10분(2026-12-24, 종전 1분). 이 값을 세는 질의는 단지 표를 처음부터 끝까지 읽는다 — 연립 · 다세대
     * 26만 줄(350MB)은 DB 가 식어 있으면 <b>3.7초</b>였다(실측). 1분마다 요청 자리에서 다시 셌으니,
     * 잠시 쉬었다가 빌라 탭을 누른 사람이 그 시간을 기다렸다. 이제 기한이 지나도 가진 값을 주고 뒤에서 센다.
     */
    private static final long PROGRESS_TTL_MS = 10L * 60 * 1000;

    private final java.util.Map<String, CachedJson> pinJsonCache =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** 핀 캐시 수명. 기간이 키에 들어가므로 짧게 둬도 같은 화면을 오가는 동안은 맞는다. */
    private static final long PIN_JSON_TTL_MS = 10L * 60 * 1000;

    /** 기한이 지난 핀을 그래도 내주는 한계(그 사이에는 뒤에서 다시 읽는다). 넘으면 그 자리에서 읽는다. */
    private static final long PIN_JSON_STALE_MAX_MS = 6L * 60 * 60 * 1000;

    /**
     * 기한이 지난 캐시를 뒤에서 다시 채우는 일꾼(2026-12-24). 두 개만 둔다 — 운영 DB 와 같은 인스턴스라
     * 뒤에서 몰아 읽으면 앞에서 기다리는 사람이 느려진다. 같은 키는 한 번만 돈다.
     */
    private final java.util.concurrent.ExecutorService cacheRefreshExecutor =
            java.util.concurrent.Executors.newFixedThreadPool(2, runnable -> {
                Thread thread = new Thread(runnable, "estate-cache-refresh");
                thread.setDaemon(true);
                return thread;
            });

    private final java.util.Set<String> refreshingKeys = ConcurrentHashMap.newKeySet();

    /** {@code key} 가 이미 도는 중이면 건너뛴다. 실패는 로그만 남긴다(가진 값을 계속 준다). */
    private void refreshLater(String key, Runnable task) {
        if (!refreshingKeys.add(key)) {
            return;
        }
        try {
            cacheRefreshExecutor.execute(() -> {
                try {
                    task.run();
                } catch (RuntimeException e) {
                    log.info("캐시 뒤 새로 고침 실패({}): {}", key, e.getClass().getSimpleName());
                } finally {
                    refreshingKeys.remove(key);
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException e) {
            refreshingKeys.remove(key);
        }
    }

    /** 핀 캐시 항목 수 상한(응답이 100KB 대라 무한정 담을 수 없다). 넘으면 비우고 다시 쌓는다. */
    private static final int PIN_JSON_CACHE_MAX = 300;

    private final Map<String, Boolean> complexTableExistsByType = new ConcurrentHashMap<>();
    private final Map<String, Long> complexTableCheckedAtByType = new ConcurrentHashMap<>();

    private boolean complexTableReady(String propertyType) {
        String type = normType(propertyType);
        if ("villa".equals(type)) {
            return complexTableReady("rh") || complexTableReady("sh");
        }
        if (Boolean.TRUE.equals(complexTableExistsByType.get(type))) {
            return true;
        }
        long now = System.currentTimeMillis();
        if (now - complexTableCheckedAtByType.getOrDefault(type, 0L) > 60_000L) {
            try {
                boolean exists = mapper().existsComplexTable(type) != null;
                complexTableExistsByType.put(type, exists);
            } catch (RuntimeException e) {
                log.info("단지 표 확인 실패({}): {}", type, e.getClass().getSimpleName());
            }
            complexTableCheckedAtByType.put(type, now);
        }
        return Boolean.TRUE.equals(complexTableExistsByType.get(type));
    }

    /**
     * 단지 기본 정보(K-apt) 표를 읽을 수 있고 맞춘 행이 있는지(2026-12-28). 표 생성 · 수집 · 맞추기는 사람이
     * 돌리므로 <b>없는 것이 정상 상태</b>다. 다른 선택 기능과 같이 한 번 있다고 확인하면 뒤집지 않고,
     * 없으면 60초마다 다시 본다 — 수집이 끝나면 재기동 없이 켜진다.
     */
    private volatile boolean kaptExists = false;
    private volatile long kaptCheckedAt = 0L;

    private boolean kaptReady() {
        if (kaptExists) {
            return true;
        }
        long now = System.currentTimeMillis();
        if (now - kaptCheckedAt > 60_000L) {
            try {
                // 순서가 중요하다 — 표가 없는데 행을 물으면 오류다
                kaptExists = mapper().existsKindGrant("estate.apt_kapt") != null
                        && mapper().existsKaptRow() != null;
            } catch (RuntimeException e) {
                log.info("단지 기본 정보 표 확인 실패: {}", e.getClass().getSimpleName());
            }
            kaptCheckedAt = now;
        }
        return kaptExists;
    }

    private final Map<String, Boolean> boundaryColumnExistsByType = new ConcurrentHashMap<>();
    private final Map<String, Long> boundaryColumnCheckedAtByType = new ConcurrentHashMap<>();

    /**
     * 지도 데이터(`map` 스키마) 읽기 권한이 있는지. <b>없는 것이 정상 상태</b>다 —
     * GRANT 는 DB 담당자가 실행한다(`sj-lab/db/map/map_grant_openapi_svc.sql`).
     * 표·컬럼 확인과 같은 규칙으로 <b>한 번 있다고 확인하면 뒤집지 않는다.</b>
     */
    private volatile boolean facilityGrantExists = false;
    private volatile long facilityGrantCheckedAt = 0L;

    private boolean facilityGrantReady() {
        if (facilityGrantExists) {
            return true;
        }
        long now = System.currentTimeMillis();
        if (now - facilityGrantCheckedAt > 60_000L) {
            try {
                facilityGrantExists = mapper().existsFacilityGrant() != null;
            } catch (RuntimeException e) {
                log.info("지도 데이터 권한 확인 실패: {}", e.getClass().getSimpleName());
            }
            facilityGrantCheckedAt = now;
        }
        return facilityGrantExists;
    }

    /**
     * 단지 주변 생활 환경 — <b>종류마다 "가장 가까운 한 곳" 의 이름·거리</b>와 반경 안의 개수.
     *
     * <p>지도 서비스가 이미 모아 둔 자료를 <b>같은 DB 안에서 읽기만</b> 한다 — 새로 수집하지
     * 않는다. 권한이 없으면 오류가 아니라 {@code ready:false} 로 답하고 화면이 그 줄을 숨긴다.
     *
     * <p><b>이름과 거리가 핵심이다</b>(2026-12-09). 종전에는 반경 안 개수와 최단 거리만 줬는데,
     * 그것으로는 <b>"초등학교를 품은 아파트"</b> 인지 알 수 없었다 — 어느 학교인지, 급이 무엇인지가
     * 빠져 있었다. 그래서 초·중·고를 나눠 이름까지 돌려준다.
     *
     * <p><b>거리는 직선거리다.</b> 실제로 걷는 길은 더 길다 — 화면이 그렇게 적는다.
     * 도보 시간은 부동산에서 통용되는 <b>분당 80m</b> 로 환산하고, 식을 화면 여러 곳에
     * 흩지 않도록 <b>여기서 한 번만</b> 계산한다.
     *
     * @param radius 개수를 셀 반경(m). 걸어서 갈 만한 거리라 기본 500m 이고 상한을 둔다 —
     *               넓히면 사각형이 커져 훑는 양이 함께 늘어난다. <b>가장 가까운 한 곳에는
     *               반경을 걸지 않는다</b>(외곽 단지는 줄이 통째로 비어 버린다).
     */
    public Map<String, Object> getNearbyFacilities(String propertyType, String aptSeq, int radius) {
        Map<String, Object> result = new LinkedHashMap<>();
        int capped = Math.max(100, Math.min(radius, 2000));
        result.put("radius_m", capped);
        if (!facilityGrantReady()) {
            result.put("ready", false);
            result.put("reason", "NO_GRANT");
            result.put("message", "지도 데이터를 읽을 권한이 아직 없습니다.");
            result.put("items", List.of());
            return result;
        }

        String type = resolveComplexType(propertyType, aptSeq);
        // 나중에 생긴 표(학교·공원·어린이집·도서관·전통시장)는 따로 본다 —
        // 없으면 그 줄만 빠지고 나머지는 그대로 나온다.
        List<String> optional = readyOptionalKinds();
        String sggCd = sggCdOf(aptSeq);
        List<Map<String, Object>> counts =
                mapper().selectNearbyFacilities(type, sggCd, aptSeq, capped, optional);
        List<Map<String, Object>> nearest =
                mapper().selectNearestFacilities(type, sggCd, aptSeq, optional);

        Map<String, Object> countByKind = new LinkedHashMap<>();
        if (counts != null) {
            for (Map<String, Object> row : counts) {
                countByKind.put(String.valueOf(row.get("kind")), row.get("cnt"));
            }
        }

        // **좌표가 없으면 가장 가까운 곳도 없다** — 개수 줄(CCTV)만 남겨 두면 좌표가 있는 것처럼 보인다.
        boolean hasCoordinates = nearest != null && !nearest.isEmpty();

        List<Map<String, Object>> items = new ArrayList<>();
        if (nearest != null) {
            for (Map<String, Object> row : nearest) {
                String kind = String.valueOf(row.get("kind"));
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("kind", kind);
                item.put("label", NEARBY_LABELS.getOrDefault(kind, kind));
                item.put("name", row.get("name"));
                item.put("distance_m", row.get("distance_m"));
                item.put("walk_min", walkMinutes(row.get("distance_m")));
                item.put("count_in_radius", countByKind.get(kind));
                items.add(item);
            }
        }
        // 가까운 곳을 찾지 않는 종류(CCTV)도 개수는 알려 준다 — 켜 둔 레이어와 짝이 맞는다.
        for (String kind : hasCoordinates ? List.of("cctv_info") : List.<String>of()) {
            if (!countByKind.containsKey(kind)) {
                continue;
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("kind", kind);
            item.put("label", NEARBY_LABELS.getOrDefault(kind, kind));
            item.put("name", null);
            item.put("distance_m", null);
            item.put("walk_min", null);
            item.put("count_in_radius", countByKind.get(kind));
            items.add(item);
        }

        result.put("ready", true);
        result.put("reason", "READY");
        // 좌표가 없는 단지는 줄이 0개다 — 화면이 "좌표가 아직 없다" 로 읽을 수 있게 밝혀 둔다.
        result.put("coordinates_ready", hasCoordinates);
        // 화면이 "그 줄이 왜 없나" 를 알 수 있게 종류마다 밝힌다(`school_ready` · `park_ready` …)
        for (String kind : OPTIONAL_KIND_TABLES.keySet()) {
            result.put(kind + "_ready", optional.contains(kind));
        }
        result.put("items", items);
        return result;
    }

    /** 화면에 그대로 뜨는 이름. 종류를 늘리면 여기도 함께 늘릴 것. */
    private static final Map<String, String> NEARBY_LABELS = Map.ofEntries(
            Map.entry("school_elementary", "초등학교"),
            Map.entry("school_middle", "중학교"),
            Map.entry("school_high", "고등학교"),
            Map.entry("park", "공원"),
            Map.entry("bus_stop_info", "버스정류장"),
            Map.entry("convenience_store", "편의점"),
            Map.entry("pharmacy", "약국"),
            Map.entry("hospital", "병원"),
            Map.entry("government_office", "관공서"),
            Map.entry("cctv_info", "CCTV"),
            Map.entry("daycare", "어린이집"),
            Map.entry("library", "도서관"),
            Map.entry("market", "전통시장"),
            Map.entry("mart", "대형마트·백화점"));

    /** 직선거리(m) → 도보 분. 부동산에서 쓰는 <b>분당 80m</b> 기준이고 최소 1분이다. */
    private static Integer walkMinutes(Object distanceMeters) {
        if (!(distanceMeters instanceof Number n)) {
            return null;
        }
        return Math.max(1, (int) Math.ceil(n.doubleValue() / 80.0));
    }

    /** 지도 레이어로 켤 수 있는 종류. <b>여기 없는 값은 받지 않는다</b>(표 이름을 고르는 열쇠다). */
    private static final List<String> FACILITY_KINDS = List.of(
            "convenience_store", "bus_stop_info", "pharmacy",
            "hospital", "government_office", "cctv_info", "school", "park",
            "daycare", "library", "market", "mart");

    /**
     * <b>나중에 생긴 표라 종류마다 따로 보는 것들</b> → 표 이름.
     *
     * <p>권한 묶음(`existsFacilityGrant`)에 들어 있지 않아, 함께 묶어 보면 <b>한 표가 없을 때
     * 주변시설이 통째로 꺼진다.</b> 종류가 다섯이 되면서 같은 코드가 다섯 벌 복사되던 것을
     * 한 틀로 모았다(2026-12-10) — 늘릴 때는 이 표와 {@code FACILITY_KINDS} · 라벨만 고친다.
     *
     * <p><b>표 이름을 화면에서 받지 않는다.</b> 질의가 이름을 글자로 받으므로 주입 통로는
     * 아니지만, 아는 종류만 고르는 쪽이 실수를 막는다.
     */
    private static final Map<String, String> OPTIONAL_KIND_TABLES = Map.of(
            "school", "map.school",
            "park", "map.park",
            "daycare", "map.daycare",
            "library", "map.library",
            "market", "map.market",
            "mart", "map.mart");

    /**
     * 종류별 "표가 있고 · 읽을 수 있고 · <b>안이 비어 있지 않나</b>".
     * 한 번 된다고 확인하면 뒤집지 않고, 안 되면 60초마다 다시 본다.
     */
    private final Map<String, Boolean> optionalKindExists = new ConcurrentHashMap<>();
    private final Map<String, Long> optionalKindCheckedAt = new ConcurrentHashMap<>();

    /**
     * 그 종류를 지금 켤 수 있는가.
     *
     * <p><b>표가 있어도 비어 있으면 안 켠다</b>(2026-12-14). 어린이집 표를 만들어 두었는데
     * 원천을 못 받아 0건으로 남자 화면에 <b>켜도 점이 하나도 없는 단추</b>가 생겼다(사용자
     * 지적). 쓰는 사람 입장에서는 "표가 없는 것" 과 똑같은 일이므로 판단도 같이 한다 —
     * 수집이 한 번 돌면 <b>60초 안에 재기동 없이</b> 단추가 생긴다.
     */
    private boolean kindReady(String kind) {
        String table = OPTIONAL_KIND_TABLES.get(kind);
        if (table == null) {
            return true;      // 권한 묶음에 함께 들어 있는 종류 — 따로 볼 것이 없다
        }
        if (Boolean.TRUE.equals(optionalKindExists.get(kind))) {
            return true;
        }
        long now = System.currentTimeMillis();
        if (now - optionalKindCheckedAt.getOrDefault(kind, 0L) > 60_000L) {
            try {
                // 순서가 중요하다 — 표가 없는데 행을 물으면 오류다(`&&` 가 앞에서 끊는다)
                boolean ready = mapper().existsKindGrant(table) != null
                        && mapper().existsKindRow(kind) != null;
                optionalKindExists.put(kind, ready);
            } catch (RuntimeException e) {
                log.info("{} 표 확인 실패: {}", kind, e.getClass().getSimpleName());
            }
            optionalKindCheckedAt.put(kind, now);
        }
        return Boolean.TRUE.equals(optionalKindExists.get(kind));
    }

    /** 지금 읽을 수 있는 "따로 보는 종류" 만. 질의의 {@code <if>} 가 이 목록을 본다. */
    private List<String> readyOptionalKinds() {
        List<String> ready = new ArrayList<>();
        for (String kind : OPTIONAL_KIND_TABLES.keySet()) {
            if (kindReady(kind)) {
                ready.add(kind);
            }
        }
        return ready;
    }

    /**
     * 지금 켤 수 있는 주변시설 종류. 화면이 <b>없는 레이어 단추를 그리지 않게</b> 알려 준다.
     *
     * <p>권한이 없으면 빈 목록이다(주변시설 자체가 꺼진 상태). 학교처럼 표가 따로인 종류는
     * 그 표가 있을 때만 들어간다 — 켤 수 없는 단추를 보여 주면 "눌러도 아무것도 안 나온다"가 된다.
     */
    public List<String> availableFacilityKinds() {
        if (!facilityGrantReady()) {
            return List.of();
        }
        List<String> kinds = new ArrayList<>();
        for (String kind : FACILITY_KINDS) {
            if (!kindReady(kind)) {
                continue;       // 표가 아직 없는 종류 — 켤 수 없는 단추를 보여 주지 않는다
            }
            kinds.add(kind);
        }
        return kinds;
    }

    /** 한 종류가 한 화면에 올릴 수 있는 점의 수. 넘으면 지도가 버벅인다. */
    private static final int FACILITY_PER_KIND = 300;

    /**
     * 화면 영역 안의 생활 편의시설(지도 레이어, 2026-11-27).
     *
     * <p><b>종류마다 따로 상한을 둔다.</b> 한 묶음에 걸면 먼저 읽힌 종류가 자리를 다 차지해
     * 다른 종류가 한 점도 안 나온다(버스정류장 20.6만 · 병원 7.8만 행).
     *
     * <p>모르는 종류는 <b>조용히 버린다</b> — 표 이름을 고르는 열쇠라 그대로 흘려보내지 않는다.
     * 권한이 없으면 오류가 아니라 {@code ready:false} 다(단지 상세 쪽과 같은 규칙).
     */
    public String getMapFacilities(
            double minX, double minY, double maxX, double maxY, List<String> kinds) {
        List<String> picked = new ArrayList<>();
        if (kinds != null) {
            for (String kind : kinds) {
                String trimmed = kind == null ? "" : kind.trim();
                if (FACILITY_KINDS.contains(trimmed) && !picked.contains(trimmed)) {
                    picked.add(trimmed);
                }
            }
        }
        // 표가 아직 없는 종류는 조용히 뺀다 — 질의에 넣으면 나머지 종류까지 함께 실패한다
        picked.removeIf(kind -> !kindReady(kind));
        if (picked.isEmpty()) {
            return "{\"ready\":true,\"items\":[]}";
        }
        if (!facilityGrantReady()) {
            return "{\"ready\":false,\"reason\":\"NO_GRANT\",\"items\":[]}";
        }
        String items = mapper().selectFacilityPins(minX, minY, maxX, maxY, picked, FACILITY_PER_KIND);
        return "{\"ready\":true,\"per_kind_limit\":" + FACILITY_PER_KIND
                + ",\"items\":" + (items == null ? "[]" : items) + "}";
    }

    private boolean boundaryColumnReady(String propertyType) {
        String type = normType(propertyType);
        if (!complexTableReady(type)) {
            return false;
        }
        if (Boolean.TRUE.equals(boundaryColumnExistsByType.get(type))) {
            return true;
        }
        long now = System.currentTimeMillis();
        if (now - boundaryColumnCheckedAtByType.getOrDefault(type, 0L) > 60_000L) {
            try {
                boolean exists = mapper().existsComplexBoundaryColumn(type) != null;
                boundaryColumnExistsByType.put(type, exists);
            } catch (RuntimeException e) {
                log.info("테두리 컬럼 확인 실패({}): {}", type, e.getClass().getSimpleName());
            }
            boundaryColumnCheckedAtByType.put(type, now);
        }
        return Boolean.TRUE.equals(boundaryColumnExistsByType.get(type));
    }

    public String getComplexBoundary(String propertyType, String aptSeq, String umdNm) {
        String type = resolveComplexType(propertyType, aptSeq);
        // 단독·다가구(-S)는 행정구역(동) 경계 폴리곤을 그리지 않는다 — 동 경계가 지도를 덮으면
        // 논현동·삼성동 같은 행정 바운더리가 그대로 노출된다.
        if ("sh".equals(type)) {
            return "{\"available\":false,\"reason\":\"NO_BOUNDARY\",\"feature\":null}";
        }
        if (!boundaryColumnReady(type)) {
            return "{\"available\":false,\"reason\":\"NOT_READY\",\"feature\":null}";
        }
        Map<String, Object> row = mapper().selectComplexBoundary(type, sggCdOf(aptSeq), aptSeq);
        Object geometry = row == null ? null : row.get("geometry");
        if (geometry == null) {
            return "{\"available\":false,\"reason\":\"NO_BOUNDARY\",\"feature\":null}";
        }
        return "{\"available\":true,\"feature\":{\"type\":\"Feature\",\"geometry\":" + geometry
                + ",\"properties\":{\"apt_seq\":\"" + escape(aptSeq) + "\""
                + ",\"area_m2\":" + numberOrNull(row, "area_m2") + "}}}";
    }

    public String getMapComplexPins(
            String propertyType,
            double minX, double minY, double maxX, double maxY, Integer fromYm, Integer toYm, int limit,
            java.util.List<String> keys, boolean onlyKeys) {
        String type = normType(propertyType);
        int capped = Math.max(1, Math.min(limit, PIN_LIMIT_MAX));
        java.util.List<String> marked = normalizeKeys(keys);

        if ("villa".equals(type)) {
            return getVillaCombinedPins(minX, minY, maxX, maxY, fromYm, toYm, capped, marked, onlyKeys);
        }

        if (!complexTableReady(type)) {
            return "{\"type\":\"FeatureCollection\",\"features\":[],\"coordinates_ready\":false,"
                    + "\"reason\":\"NO_TABLE\",\"message\":\"단지 좌표 표가 아직 만들어지지 않았습니다.\"}";
        }

        if (onlyKeys && marked.isEmpty()) {
            return "{\"type\":\"FeatureCollection\",\"coordinates_ready\":true,"
                    + "\"pins_truncated\":false,\"features\":[]}";
        }
        String cacheKey = onlyKeys
                ? type + ":k:" + marked.hashCode() + ":" + fromYm + "-" + toYm
                : type + ":" + Math.round(minX) + "," + Math.round(minY) + "," + Math.round(maxX) + ","
                        + Math.round(maxY) + ":" + fromYm + "-" + toYm + ":" + capped;
        String served = servePinCache(cacheKey,
                () -> loadTypePins(type, cacheKey, minX, minY, maxX, maxY, fromYm, toYm, capped, marked, onlyKeys));
        if (served != null) {
            return served;
        }
        return loadTypePins(type, cacheKey, minX, minY, maxX, maxY, fromYm, toYm, capped, marked, onlyKeys);
    }

    /**
     * 핀 캐시에서 꺼낸다. <b>기한(10분)이 지났어도 6시간 안이면 가진 값을 바로 주고</b> 뒤에서 다시 읽는다
     * (2026-12-24 사용자 지적: "탭 최초 변경시에 너무 느린거같아"). 종전에는 10분이 지나면 다음 사람이
     * 그 자리에서 다시 읽어 빌라는 9초를 기다렸다. 거래는 하루 한 번 들어와 10분 · 몇 시간 묵은 값도 같다.
     *
     * @return 가진 값이 없거나 6시간이 넘었으면 null(그때만 부른 쪽이 직접 읽는다)
     */
    private String servePinCache(String cacheKey, Runnable reload) {
        CachedJson cachedPins = pinJsonCache.get(cacheKey);
        if (cachedPins == null || !cachedPins.fresh(PIN_JSON_STALE_MAX_MS)) {
            return null;
        }
        if (!cachedPins.fresh(PIN_JSON_TTL_MS)) {
            refreshLater("pin:" + cacheKey, reload);
        }
        return cachedPins.json;
    }

    private String loadTypePins(
            String type, String cacheKey, double minX, double minY, double maxX, double maxY,
            Integer fromYm, Integer toYm, int capped, java.util.List<String> marked, boolean onlyKeys) {
        long[] progress = complexProgressCached(type);
        long total = progress[0];
        long geocoded = progress[1];

        Map<String, Object> row = geocoded == 0
                ? null
                : mapper().selectComplexPins(type, minX, minY, maxX, maxY, fromYm, toYm,
                        onlyKeys ? Math.max(capped, marked.size()) : capped, marked, onlyKeys);
        String features = row == null ? null : (String) row.get("features");
        if (features == null || features.isBlank()) {
            features = "[]";
        }
        boolean truncated = !onlyKeys && row != null && longOf(row.get("picked_count")) >= capped;

        String json = "{\"type\":\"FeatureCollection\",\"coordinates_ready\":" + (geocoded > 0)
                + ",\"complex_total\":" + total
                + ",\"complex_geocoded\":" + geocoded
                + ",\"pins_truncated\":" + truncated
                + ",\"features\":" + features + "}";

        if (geocoded > 0) {
            if (pinJsonCache.size() >= PIN_JSON_CACHE_MAX) {
                pinJsonCache.clear();
            }
            pinJsonCache.put(cacheKey, new CachedJson(json));
        }
        return json;
    }

    /**
     * 빌라·다가구 통합 탭 핀 — 연립·다세대(rh) 개별 빌라 핀과 단독·다가구(sh) 법정동 대표 핀을
     * 각각 조회해 하나의 FeatureCollection 으로 합친다. 단독·다가구 핀은 화면당 5~15개뿐이라
     * 빌라 300개 상한에 밀리지 않도록 따로 붙여 함께 보여 준다.
     */
    private String getVillaCombinedPins(
            double minX, double minY, double maxX, double maxY, Integer fromYm, Integer toYm, int capped,
            java.util.List<String> marked, boolean onlyKeys) {
        if (onlyKeys && marked.isEmpty()) {
            return "{\"type\":\"FeatureCollection\",\"coordinates_ready\":true,"
                    + "\"pins_truncated\":false,\"features\":[]}";
        }
        String cacheKey = onlyKeys
                ? "villa:k:" + marked.hashCode() + ":" + fromYm + "-" + toYm
                : "villa:" + Math.round(minX) + "," + Math.round(minY) + "," + Math.round(maxX) + ","
                        + Math.round(maxY) + ":" + fromYm + "-" + toYm + ":" + capped;
        String served = servePinCache(cacheKey,
                () -> loadVillaPins(cacheKey, minX, minY, maxX, maxY, fromYm, toYm, capped, marked, onlyKeys));
        if (served != null) {
            return served;
        }
        return loadVillaPins(cacheKey, minX, minY, maxX, maxY, fromYm, toYm, capped, marked, onlyKeys);
    }

    private String loadVillaPins(
            String cacheKey, double minX, double minY, double maxX, double maxY, Integer fromYm, Integer toYm,
            int capped, java.util.List<String> marked, boolean onlyKeys) {
        List<String> rhKeys = new ArrayList<>();
        List<String> shKeys = new ArrayList<>();
        for (String k : marked) {
            if (k.contains("-S")) {
                shKeys.add(k);
            } else {
                rhKeys.add(k);
            }
        }

        long[] rhProg = complexTableReady("rh") ? complexProgressCached("rh") : new long[] {0, 0};
        long[] shProg = complexTableReady("sh") ? complexProgressCached("sh") : new long[] {0, 0};
        long total = rhProg[0] + shProg[0];
        long geocoded = rhProg[1] + shProg[1];

        /*
          단독·다가구(sh) 조회를 먼저 띄워 놓고 연립(rh)을 이 스레드에서 돈다(2026-12-24).
          종전에는 둘을 차례로 돌아 기다리는 시간이 합이 됐다(실측 마포 근처 rh 4.2초 + sh 2.3초).
          둘은 서로 다른 표를 읽어 함께 돌아도 부딪히지 않고, 연결 풀(16)에 여유가 있다.
        */
        java.util.concurrent.CompletableFuture<String> shFuture = null;
        if (shProg[1] > 0 && (!onlyKeys || !shKeys.isEmpty())) {
            int shLimit = onlyKeys ? Math.max(capped, shKeys.size()) : Math.min(capped, 80);
            shFuture = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                Map<String, Object> shRow = mapper().selectComplexPins("sh", minX, minY, maxX, maxY, fromYm, toYm,
                        shLimit, shKeys, onlyKeys);
                String f = shRow == null ? null : (String) shRow.get("features");
                return f == null || f.isBlank() ? "[]" : f;
            }, villaPinExecutor);
        }

        String rhFeatures = "[]";
        boolean truncated = false;
        if (rhProg[1] > 0 && (!onlyKeys || !rhKeys.isEmpty())) {
            Map<String, Object> rhRow = mapper().selectComplexPins("rh", minX, minY, maxX, maxY, fromYm, toYm,
                    onlyKeys ? Math.max(capped, rhKeys.size()) : capped, rhKeys, onlyKeys);
            String f = rhRow == null ? null : (String) rhRow.get("features");
            if (f != null && !f.isBlank()) {
                rhFeatures = f;
            }
            truncated = !onlyKeys && rhRow != null && longOf(rhRow.get("picked_count")) >= capped;
        }

        String shFeatures = "[]";
        if (shFuture != null) {
            try {
                shFeatures = shFuture.join();
            } catch (java.util.concurrent.CompletionException e) {
                // 종전과 같은 오류가 그대로 위로 가게 한다(감싼 껍데기를 벗긴다)
                if (e.getCause() instanceof RuntimeException runtime) {
                    throw runtime;
                }
                throw e;
            }
        }

        String mergedFeatures = mergeJsonArrays(shFeatures, rhFeatures);
        String json = "{\"type\":\"FeatureCollection\",\"coordinates_ready\":" + (geocoded > 0)
                + ",\"complex_total\":" + total
                + ",\"complex_geocoded\":" + geocoded
                + ",\"pins_truncated\":" + truncated
                + ",\"features\":" + mergedFeatures + "}";
        if (geocoded > 0) {
            if (pinJsonCache.size() >= PIN_JSON_CACHE_MAX) {
                pinJsonCache.clear();
            }
            pinJsonCache.put(cacheKey, new CachedJson(json));
        }
        return json;
    }

    private static String mergeJsonArrays(String a, String b) {
        String ia = unwrapJsonArray(a);
        String ib = unwrapJsonArray(b);
        if (ia.isEmpty() && ib.isEmpty()) return "[]";
        if (ia.isEmpty()) return "[" + ib + "]";
        if (ib.isEmpty()) return "[" + ia + "]";
        return "[" + ia + "," + ib + "]";
    }

    private static String unwrapJsonArray(String json) {
        if (json == null) return "";
        String t = json.trim();
        if (t.length() < 2 || t.charAt(0) != '[' || t.charAt(t.length() - 1) != ']') return "";
        return t.substring(1, t.length() - 1).trim();
    }

    /** DB 가 돌려준 수를 long 으로 — 드라이버가 Long·BigDecimal 중 무엇으로 주든 받는다. */
    private static long longOf(Object value) {
        return value instanceof Number number ? number.longValue() : 0L;
    }

    /** 단지 키 상한 — 한 사람의 관심(200) + 메모·임장을 담고도 남는다. */
    private static final int PIN_MARK_MAX = 400;

    /** 빈 값·중복을 걸러 내고 개수를 막는다. 순서를 고정해야 캐시 키가 흔들리지 않는다. */
    private java.util.List<String> normalizeKeys(java.util.List<String> keys) {
        if (keys == null || keys.isEmpty()) {
            return java.util.List.of();
        }
        java.util.TreeSet<String> set = new java.util.TreeSet<>();
        for (String key : keys) {
            if (key == null) {
                continue;
            }
            String trimmed = key.trim();
            if (!trimmed.isEmpty() && trimmed.length() <= 20) {
                set.add(trimmed);
            }
            if (set.size() >= PIN_MARK_MAX) {
                break;
            }
        }
        return new java.util.ArrayList<>(set);
    }

    /**
     * 좌표 진행률. 10분 안이면 들고 있던 값을, 그 뒤에도 들고 있던 값을 주고 뒤에서 다시 센다.
     * <b>처음 한 번만</b> 그 자리에서 센다 — 0 으로 넘겨짚으면 "좌표 없음" 으로 보고 핀을 하나도 내지 않는다.
     */
    private long[] complexProgressCached(String propertyType) {
        String type = normType(propertyType);
        long[] cached = complexProgressByType.get(type);
        long at = complexProgressAtByType.getOrDefault(type, 0L);
        if (cached != null) {
            if (System.currentTimeMillis() - at >= PROGRESS_TTL_MS) {
                refreshLater("progress:" + type, () -> loadComplexProgress(type, cached));
            }
            return cached;
        }
        return loadComplexProgress(type, null);
    }

    private long[] loadComplexProgress(String type, long[] cached) {
        long[] fresh = cached == null ? new long[] {0, 0} : cached;
        try {
            Map<String, Object> progress = mapper().selectComplexGeocodeStats(type);
            if (progress != null) {
                fresh = new long[] {asLong(progress.get("total")), asLong(progress.get("geocoded"))};
            }
        } catch (RuntimeException e) {
            log.info("좌표 진행률을 읽지 못했다({}): {}", type, e.getClass().getSimpleName());
            if (cached == null) {
                return fresh;   // 담지 않는다 — 0 을 10분 들고 있으면 그동안 핀이 하나도 안 나온다
            }
        }
        complexProgressByType.put(type, fresh);
        complexProgressAtByType.put(type, System.currentTimeMillis());
        return fresh;
    }

    private long asLong(Object value) {
        return value instanceof Number ? ((Number) value).longValue() : 0L;
    }

    /**
     * 경계 + 집계를 GeoJSON 문자열로 합친다.
     *
     * <p>JSON 라이브러리를 쓰지 않고 이어 붙인다 — geometry 는 DB 가 만든 JSON 문자열이라 그대로
     * 넣으면 되고, 나머지는 숫자와 짧은 이름뿐이다(이름은 따옴표만 escape 한다).
     */
    private String toFeatureCollection(
            List<Map<String, Object>> boundaries, List<Map<String, Object>> stats, String level) {
        return toFeatureCollection(boundaries, stats, level, false);
    }

    private String toFeatureCollection(
            List<Map<String, Object>> boundaries, List<Map<String, Object>> stats, String level,
            boolean statsPending) {
        if (boundaries == null || boundaries.isEmpty()) {
            return EMPTY_FEATURES;
        }
        Map<String, Map<String, Object>> statByCode = new LinkedHashMap<>();
        if (stats != null) {
            for (Map<String, Object> row : stats) {
                statByCode.put(String.valueOf(row.get("code")), row);
            }
        }

        StringBuilder sb = new StringBuilder(boundaries.size() * 512);
        sb.append("{\"type\":\"FeatureCollection\"");
        if (statsPending) {
            // 화면이 "색이 아직 없는 이유"를 알고 잠시 뒤 다시 묻게 한다
            sb.append(",\"stats_pending\":true");
        }
        sb.append(",\"features\":[");
        boolean first = true;
        for (Map<String, Object> boundary : boundaries) {
            Object geometry = boundary.get("geometry");
            if (geometry == null) {
                continue;
            }
            String code = String.valueOf(boundary.get("code"));
            Map<String, Object> stat = statByCode.get(code);

            if (!first) {
                sb.append(',');
            }
            first = false;
            sb.append("{\"type\":\"Feature\",\"geometry\":").append(geometry)
                    .append(",\"properties\":{\"level\":\"").append(level)
                    .append("\",\"code\":\"").append(code)
                    .append("\",\"name\":\"").append(escape(String.valueOf(boundary.get("name"))))
                    .append("\",\"deal_count\":").append(stat == null ? "0" : String.valueOf(stat.get("deal_count")))
                    .append(",\"avg_amount\":").append(numberOrNull(stat, "avg_amount"))
                    .append(",\"avg_amount_per_m2\":").append(numberOrNull(stat, "avg_amount_per_m2"))
                    .append("}}");
        }
        sb.append("]}");
        return sb.toString();
    }

    private String numberOrNull(Map<String, Object> stat, String key) {
        if (stat == null || stat.get(key) == null) {
            return "null";
        }
        return String.valueOf(stat.get(key));
    }

    private String escape(String text) {
        return text == null ? "" : text.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    // ── 단지(아파트) 단위 ────────────────────────────────────────────────
    // 단지 키 apt_seq 의 앞 5자리가 시군구 코드다. 인덱스가 없는 컬럼이라 **시군구 조건을 함께**
    // 걸어야 그 시군구만 읽는다(실측 134ms). 그 조립을 여기서 한 곳으로 모은다.

    /**
     * 시군구 코드 → 이름. **이미 받아 둔 지역 목록에서만** 찾는다.
     *
     * <p>없으면 null 을 돌려주고 <b>불러오지 않는다</b> — 지역 목록을 처음 만드는 데 5초가
     * 걸리는데, 그것을 단지 상세 요청이 기다리게 하면 안 된다. 지역 목록은 기동 직후 예열되므로
     * 평소에는 늘 들어 있다.
     */
    private String sggNameOf(String propertyType, String sggCd) {
        if (sggCd == null) {
            return null;
        }
        for (String type : List.of(normType(propertyType), "apt")) {
            List<Map<String, Object>> cached = cachedRegionsByType.get(type);
            if (cached == null) {
                continue;
            }
            for (Map<String, Object> row : cached) {
                if (sggCd.equals(String.valueOf(row.get("sgg_cd")))) {
                    Object nm = row.get("sgg_nm");
                    return nm == null ? null : String.valueOf(nm);
                }
            }
        }
        return null;
    }

    /** apt_seq(예: 11680-218) 앞 5자리 = 시군구 코드. */
    private String sggCdOf(String aptSeq) {
        if (aptSeq == null || aptSeq.length() < 5) {
            throw new IllegalArgumentException("aptSeq");
        }
        return aptSeq.substring(0, 5);
    }

    // ── 전국 단지 검색 ──────────────────────────────────────────────────────
    //
    // 화면 헤더의 검색창이 쓴다. 종전에는 **시군구를 먼저 골라야** 단지를 찾을 수 있었다
    // (`/complexes` 는 sggCd 가 필수다). "래미안" 처럼 이름만 아는 경우를 받지 못했다.
    //
    // **DB 를 매번 때리지 않고 메모리 색인에서 찾는다.** 단지 표는 geom/boundary 가 들어 있어
    // 행이 넓고, 이름 부분검색은 인덱스를 못 타 전수 조회가 된다 — 실측 944ms. 키를 칠 때마다
    // 1초가 걸리면 검색창으로 쓸 수 없다. 표가 44,616행뿐이라 전부 올려도 약 7MB 다.
    //
    // 더 빠르게 하려면 trigram 인덱스를 두면 되지만(수 MB) 지금은 필요 없다.

    /** 단지 색인 수명. 수집이 돌 때만 바뀌는 값이라 몇 시간 뒤처져도 문제가 없다. */
    private static final Duration COMPLEX_INDEX_TTL = Duration.ofHours(6);

    /** 검색 결과 기본·최대 개수. */
    private static final int COMPLEX_SEARCH_DEFAULT = 20;
    private static final int COMPLEX_SEARCH_MAX = 50;

    private final Map<String, List<ComplexEntry>> cachedComplexIndexByType = new ConcurrentHashMap<>();
    private final Map<String, Instant> complexIndexLoadedAtByType = new ConcurrentHashMap<>();
    private final java.util.Set<String> complexIndexRefreshingTypes = ConcurrentHashMap.newKeySet();

    /**
     * 색인 한 줄. 검색할 때마다 이름을 다시 다듬지 않도록 **다듬은 이름을 미리 들고 있는다.**
     */
    private static final class ComplexEntry {
        private final String aptSeq;
        private final String aptNm;
        private final String normalized;   // 공백 제거 + 소문자
        private final String sggCd;
        private final String sggNm;
        private final String umdNm;
        private final String jibun;
        /*
          **주소로도 찾을 수 있게 두 가지를 만들어 둔다**(2026-12-04 사용자 요청).
          "대치동 316"(지번)과 "삼성로 212"(도로명)다. 찾을 때 쓰는 값은 시군구 이름까지 붙인
          것이라 "강남구 대치동" 으로도 걸린다.
        */
        private final String addressJibun;
        private final String addressRoad;
        private final String jibunKey;
        private final String roadKey;
        private final Integer buildYear;
        private final Double lon;
        private final Double lat;
        private final int dealCount;       // 매매 + 전월세 건수(인기 순서용)
        private final int tradeCount;      // 매매만 — 0 이면 화면이 "전월세만 있는 단지" 임을 미리 알린다
        private final int rentCount;       // 전월세만

        private ComplexEntry(Map<String, Object> row) {
            this.aptSeq = str(row.get("apt_seq"));
            this.aptNm = str(row.get("apt_nm"));
            this.normalized = normalizeName(this.aptNm);
            this.sggCd = str(row.get("sgg_cd"));
            this.sggNm = str(row.get("sgg_nm"));
            this.umdNm = str(row.get("umd_nm"));
            this.jibun = str(row.get("jibun"));
            this.addressJibun = joinWords(this.umdNm, this.jibun);
            this.addressRoad = joinWords(str(row.get("road_nm")),
                    roadNumber(str(row.get("road_nm_bonbun")), str(row.get("road_nm_bubun"))));
            this.jibunKey = normalizeName(joinWords(this.sggNm, this.addressJibun));
            this.roadKey = normalizeName(joinWords(this.sggNm, this.addressRoad));
            this.buildYear = intOrNull(row.get("build_year"));
            this.lon = dblOrNull(row.get("lon"));
            this.lat = dblOrNull(row.get("lat"));
            this.tradeCount = zero(row.get("trade_count"));
            this.rentCount = zero(row.get("rent_count"));
            this.dealCount = this.tradeCount + this.rentCount;
        }

        private static String str(Object o) { return o == null ? null : String.valueOf(o); }
        private static Integer intOrNull(Object o) {
            return (o instanceof Number n) ? n.intValue() : null;
        }
        private static Double dblOrNull(Object o) {
            return (o instanceof Number n) ? n.doubleValue() : null;
        }
        private static int zero(Object o) { return (o instanceof Number n) ? n.intValue() : 0; }

        private boolean hasCoords() { return lon != null && lat != null; }

        /** 빈 토막을 버리고 사이에 한 칸씩 둔다. */
        private static String joinWords(String... parts) {
            StringBuilder sb = new StringBuilder();
            for (String p : parts) {
                if (p == null || p.isBlank()) {
                    continue;
                }
                if (sb.length() > 0) {
                    sb.append(' ');
                }
                sb.append(p.trim());
            }
            return sb.length() == 0 ? null : sb.toString();
        }

        /**
         * 도로명 번호를 사람이 읽는 꼴로. 원천은 0 으로 채워져 있다("00310" · 부번 "00000").
         *
         * <p>"00310","00000" → "310" · "00310","00005" → "310-5" · 본번이 없으면 null.
         */
        private static String roadNumber(String bonbun, String bubun) {
            Integer main = digits(bonbun);
            if (main == null || main == 0) {
                return null;
            }
            Integer sub = digits(bubun);
            return (sub == null || sub == 0) ? String.valueOf(main) : main + "-" + sub;
        }

        private static Integer digits(String s) {
            if (s == null || s.isBlank()) {
                return null;
            }
            try {
                return Integer.valueOf(s.trim());
            } catch (NumberFormatException e) {
                return null;
            }
        }

        /** 응답 한 줄. **키는 DB 컬럼명 그대로** 둔다(이 서비스의 규칙). */
        private Map<String, Object> toRow() {
            Map<String, Object> m = new java.util.LinkedHashMap<>();
            m.put("apt_seq", aptSeq);
            m.put("apt_nm", aptNm);
            m.put("sgg_cd", sggCd);
            m.put("sgg_nm", sggNm);
            m.put("umd_nm", umdNm);
            m.put("jibun", jibun);
            // 주소로 찾았을 때 화면이 **어느 주소에 걸렸는지** 보여 줄 수 있게 함께 담는다
            m.put("address_jibun", addressJibun);
            m.put("address_road", addressRoad);
            m.put("build_year", buildYear);
            m.put("lon", lon);
            m.put("lat", lat);
            m.put("deal_count", dealCount);
            // 매매·전월세를 따로도 준다 — 매매가 0 인 단지(3,053개)는 화면이 그 사실을 미리 알린다
            m.put("trade_count", tradeCount);
            m.put("rent_count", rentCount);
            return m;
        }
    }

    /**
     * 이름 다듬기 — 공백을 빼고 소문자로 만든다.
     *
     * <p>"래미안 퍼스티지" 와 "래미안퍼스티지" 가 같게 찾히도록 하는 것이 목적이다.
     * 원천 단지명에는 공백이 들쭉날쭉 들어 있다. 영문 단지명("e편한세상")도 있어 소문자로 맞춘다.
     */
    private static String normalizeName(String name) {
        if (name == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(name.length());
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (!Character.isWhitespace(c)) {
                sb.append(Character.toLowerCase(c));
            }
        }
        return sb.toString();
    }

    /**
     * 전국 단지 검색. 이름 일부로 찾고 **거래가 많은 단지를 먼저** 보여 준다.
     *
     * <p>순서 규칙 — ① 이름이 정확히 같음 ② 이름이 그 글자로 시작 ③ 이름 안에 포함.
     * 같은 순위 안에서는 **좌표가 있는 단지가 먼저**(좌표가 없으면 지도를 옮길 수 없다),
     * 그다음 거래가 많은 순이다. 같은 이름의 단지가 많아(36,168 / 44,616) 응답에 시군구·읍면동을
     * 함께 담아 화면이 구분해 보여 준다.
     */
    public List<Map<String, Object>> searchComplexes(String propertyType, String keyword, int limit) {
        String q = normalizeName(keyword);
        if (q.length() < 2) {
            return List.of();
        }
        int size = Math.max(1, Math.min(limit, COMPLEX_SEARCH_MAX));

        String norm = normType(propertyType);
        List<ComplexEntry> hits = new ArrayList<>();
        if ("villa".equals(norm)) {
            for (ComplexEntry e : complexIndex("sh")) {
                if (matchRank(e, q) < NO_MATCH) {
                    hits.add(e);
                }
            }
            for (ComplexEntry e : complexIndex("rh")) {
                if (matchRank(e, q) < NO_MATCH) {
                    hits.add(e);
                }
            }
        } else {
            for (ComplexEntry e : complexIndex(norm)) {
                if (matchRank(e, q) < NO_MATCH) {
                    hits.add(e);
                }
            }
        }
        hits.sort((a, b) -> {
            int ra = matchRank(a, q);
            int rb = matchRank(b, q);
            if (ra != rb) {
                return Integer.compare(ra, rb);
            }
            if (a.hasCoords() != b.hasCoords()) {
                return a.hasCoords() ? -1 : 1;
            }
            if (a.dealCount != b.dealCount) {
                return Integer.compare(b.dealCount, a.dealCount);
            }
            return a.aptNm == null ? 0 : a.aptNm.compareTo(b.aptNm == null ? "" : b.aptNm);
        });

        List<Map<String, Object>> out = new ArrayList<>(Math.min(size, hits.size()));
        for (int i = 0; i < hits.size() && out.size() < size; i++) {
            ComplexEntry e = hits.get(i);
            Map<String, Object> row = e.toRow();
            // 이름으로 걸렸는지 주소로 걸렸는지 — 화면이 주소를 앞세울지 정하는 데 쓴다
            row.put("matched_by", matchRank(e, q) <= 2 ? "name" : "address");
            out.add(row);
        }
        return out;
    }

    /** 어디에도 걸리지 않음. 이 값보다 작아야 결과에 담는다. */
    private static final int NO_MATCH = 9;

    /**
     * 얼마나 잘 맞는지 — 작을수록 먼저 나온다.
     *
     * <p><b>이름이 주소보다 늘 앞이다</b>(2026-12-04). 주소로도 찾게 하면서 섞어 놓았더니
     * "개포" 를 넣었을 때 개포동에 있는 단지 수백 개가 <b>개포주공1단지보다 위에</b> 떴다.
     * 찾는 사람이 이름을 넣었는지 주소를 넣었는지는 알 수 없으므로, 이름에 걸린 것을 먼저
     * 보여 주고 주소에 걸린 것을 뒤에 붙인다.
     *
     * <p>0~2 = 이름(정확히 같음 · 그 글자로 시작 · 안에 포함), 3~4 = 지번 주소,
     * 5~6 = 도로명 주소.
     */
    private static int matchRank(ComplexEntry e, String q) {
        if (e.normalized.contains(q)) {
            if (e.normalized.equals(q)) {
                return 0;
            }
            return e.normalized.startsWith(q) ? 1 : 2;
        }
        if (e.jibunKey != null && e.jibunKey.contains(q)) {
            return e.jibunKey.startsWith(q) ? 3 : 4;
        }
        if (e.roadKey != null && e.roadKey.contains(q)) {
            return e.roadKey.startsWith(q) ? 5 : 6;
        }
        return NO_MATCH;
    }

    /**
     * 색인을 돌려준다. 기한이 지났으면 **가진 값을 바로 주고 갱신은 뒤에서** 한다
     * (지역 목록과 같은 방식) — 만료된 순간에 들어온 사람만 1초를 기다리는 일이 없게 한다.
     */
    private List<ComplexEntry> complexIndex(String propertyType) {
        String type = normType(propertyType);
        List<ComplexEntry> cached = cachedComplexIndexByType.get(type);
        Instant loadedAt = complexIndexLoadedAtByType.get(type);
        boolean fresh = cached != null && loadedAt != null
                && Instant.now().isBefore(loadedAt.plus(COMPLEX_INDEX_TTL));
        if (fresh) {
            return cached;
        }
        if (cached != null) {
            refreshComplexIndexInBackground(type);
            return cached;
        }
        return loadComplexIndex(type);
    }

    private void refreshComplexIndexInBackground(String type) {
        if (!complexIndexRefreshingTypes.add(type)) {
            return;
        }
        Thread worker = new Thread(() -> {
            try {
                loadComplexIndex(type);
            } catch (Exception e) {
                log.warn("단지 색인 갱신 실패({}) — 이전 값을 계속 사용한다: {}", type, e.getClass().getSimpleName());
            } finally {
                complexIndexRefreshingTypes.remove(type);
            }
        }, "estate-complex-index-refresh-" + type);
        worker.setDaemon(true);
        worker.start();
    }

    private synchronized List<ComplexEntry> loadComplexIndex(String type) {
        List<ComplexEntry> cached = cachedComplexIndexByType.get(type);
        Instant loadedAt = complexIndexLoadedAtByType.get(type);
        if (cached != null && loadedAt != null
                && Instant.now().isBefore(loadedAt.plus(COMPLEX_INDEX_TTL))) {
            return cached;   // 기다리는 동안 다른 스레드가 이미 채웠다
        }
        long started = System.currentTimeMillis();
        List<ComplexEntry> built = new ArrayList<>();
        for (Map<String, Object> row : mapper().selectComplexNameIndex(normType(type))) {
            built.add(new ComplexEntry(row));
        }
        List<ComplexEntry> fixed = java.util.Collections.unmodifiableList(built);
        cachedComplexIndexByType.put(type, fixed);
        complexIndexLoadedAtByType.put(type, Instant.now());
        log.info("단지 검색 색인 적재({}): {}개 ({}ms)", type, fixed.size(), System.currentTimeMillis() - started);
        return fixed;
    }

    public List<Map<String, Object>> getComplexes(
            String propertyType, String sggCd, String umdNm, String keyword, int limit) {
        String type = normType(propertyType);
        if ("villa".equals(type)) {
            boolean plain = (umdNm == null || umdNm.isBlank()) && (keyword == null || keyword.isBlank());
            java.util.function.Supplier<List<Map<String, Object>>> loader = () -> {
                List<Map<String, Object>> combined = new ArrayList<>();
                combined.addAll(mapper().selectComplexes("sh", sggCd, umdNm, keyword, Math.min(limit, 50)));
                combined.addAll(mapper().selectComplexes("rh", sggCd, umdNm, keyword, limit));
                combined.sort((a, b) -> Long.compare(asLong(b.get("deal_count")), asLong(a.get("deal_count"))));
                return combined.size() > limit ? new ArrayList<>(combined.subList(0, limit)) : combined;
            };
            return plain ? cachedSggRows("villa:cx:" + sggCd + ":" + limit, loader) : loader.get();
        }
        boolean plain = (umdNm == null || umdNm.isBlank()) && (keyword == null || keyword.isBlank());
        if (!plain) {
            return new ArrayList<>(mapper().selectComplexes(type, sggCd, umdNm, keyword, limit));
        }
        return cachedSggRows(type + ":cx:" + sggCd + ":" + limit,
                () -> mapper().selectComplexes(type, sggCd, null, null, limit));
    }

    public Map<String, Object> getComplexDetail(String propertyType, String aptSeq, String umdNm) {
        EstateMapper mapper = mapper();
        String type = resolveComplexType(propertyType, aptSeq);
        String sggCd = sggCdOf(aptSeq);
        Map<String, Object> summary = mapper.selectComplexSummary(type, sggCd, aptSeq, umdNm);
        boolean tradeAvailable = summary != null && !summary.isEmpty();
        if (!tradeAvailable) {
            summary = mapper.selectComplexRentSummary(type, sggCd, aptSeq, umdNm);
            if (summary == null || summary.isEmpty()) {
                return Map.of();
            }
        }
        Map<String, Object> result = new LinkedHashMap<>(summary);
        result.put("sgg_cd", sggCd);
        result.put("sgg_nm", sggNameOf(type, sggCd));
        result.put("trade_available", tradeAvailable);
        Object lon = null;
        Object lat = null;
        if (complexTableReady(type)) {
            try {
                Map<String, Object> point = mapper.selectComplexPoint(type, sggCd, aptSeq);
                if (point != null) {
                    lon = point.get("lon");
                    lat = point.get("lat");
                }
            } catch (RuntimeException e) {
                log.warn("단지 좌표 조회 실패({}): {}", aptSeq, e.getClass().getSimpleName());
            }
        }
        result.put("lon", lon);
        result.put("lat", lat);
        // 단지 기본 정보(K-apt, 2026-12-28) — 아파트만. 표가 없거나 비었거나 못 맞춘 단지는 null(화면이 그 칸을 숨긴다)
        Map<String, Object> kapt = null;
        boolean kaptReady = "apt".equals(type) && kaptReady();
        if (kaptReady) {
            try {
                kapt = mapper.selectComplexKapt(aptSeq);
            } catch (RuntimeException e) {
                log.warn("단지 기본 정보 조회 실패({}): {}", aptSeq, e.getClass().getSimpleName());
            }
        }
        result.put("kapt_ready", kaptReady);
        result.put("kapt", kapt);
        result.put(
                "areas",
                tradeAvailable
                        ? mapper.selectComplexAreas(type, sggCd, aptSeq, umdNm)
                        : mapper.selectComplexRentAreas(type, sggCd, aptSeq, umdNm));
        return result;
    }

    public List<Map<String, Object>> getComplexMonthly(
            String propertyType, String aptSeq, String umdNm, Integer pyeong, Integer fromYm, Integer toYm) {
        String type = resolveComplexType(propertyType, aptSeq);
        return new ArrayList<>(
                mapper().selectComplexMonthly(type, sggCdOf(aptSeq), aptSeq, umdNm, pyeong, fromYm, toYm));
    }

    public List<Map<String, Object>> getComplexRentMonthly(
            String propertyType, String aptSeq, String umdNm, Integer pyeong, Integer fromYm, Integer toYm) {
        String type = resolveComplexType(propertyType, aptSeq);
        return new ArrayList<>(
                mapper().selectComplexRentMonthly(type, sggCdOf(aptSeq), aptSeq, umdNm, pyeong, fromYm, toYm));
    }

    public List<Map<String, Object>> getComplexTrades(
            String propertyType, String aptSeq, String umdNm, Integer pyeong, int limit) {
        String type = resolveComplexType(propertyType, aptSeq);
        return new ArrayList<>(mapper().selectComplexTrades(type, sggCdOf(aptSeq), aptSeq, umdNm, pyeong, limit));
    }

    /** 단지(평형) 전월세 거래 목록. 매매 목록과 같은 모양으로 화면이 쓴다. */
    public List<Map<String, Object>> getComplexRentTrades(
            String propertyType, String aptSeq, String umdNm, Integer pyeong, int limit) {
        String type = resolveComplexType(propertyType, aptSeq);
        return new ArrayList<>(mapper().selectComplexRentTrades(type, sggCdOf(aptSeq), aptSeq, umdNm, pyeong, limit));
    }

    /** 지역별 평균 매매가 순위. 시도를 주면 그 시도 안에서만 순위를 낸다. */
    public List<Map<String, Object>> getTradeRanking(
            String propertyType, String sidoCd, Integer fromYm, Integer toYm, int limit) {
        return new ArrayList<>(mapper().selectTradeRanking(normType(propertyType), sidoCd, fromYm, toYm, limit));
    }

    /** DB 접속 설정이 없을 때. 컨트롤러가 503 + NOT_CONFIGURED 로 바꿔 답한다. */
    public static class EstateNotConfiguredException extends RuntimeException {
        public EstateNotConfiguredException() {
            super("부동산 데이터 접속 설정이 없습니다(ESTATE_DB_URL). 관리자에게 문의하세요.");
        }
    }
}
