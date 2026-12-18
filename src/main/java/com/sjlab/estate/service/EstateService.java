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

    /**
     * 매물 종류와 서비스 여부. 표를 만들고 수집을 붙이면 이 값을 바꾼다 — 화면
     * (sj-lab-estate-web)의 PROPERTY_TYPES 와 id 가 같아야 한다.
     */
    public static final List<Map<String, Object>> PROPERTY_TYPES = List.of(
            propertyType("apt", "아파트", true),
            propertyType("offi", "오피스텔", false),
            propertyType("villa", "빌라 · 다가구", false));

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

    private volatile List<Map<String, Object>> cachedRegions;
    private volatile Instant regionsLoadedAt;
    private volatile Map<String, Object> cachedMeta;
    private volatile Instant metaLoadedAt;
    private final java.util.concurrent.atomic.AtomicBoolean metaRefreshing =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    /** 갱신이 겹쳐 같은 무거운 조회를 여러 번 돌리지 않게 한다. */
    private final java.util.concurrent.atomic.AtomicBoolean regionsRefreshing =
            new java.util.concurrent.atomic.AtomicBoolean(false);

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

    /** 종류 정보. 모르는 종류면 빈 Map. */
    public Map<String, Object> findPropertyType(String id) {
        for (Map<String, Object> item : PROPERTY_TYPES) {
            if (item.get("id").equals(id)) {
                return item;
            }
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
    public Map<String, Object> getMeta() {
        Map<String, Object> cached = cachedMeta;
        Instant loadedAt = metaLoadedAt;
        if (cached != null && loadedAt != null && Instant.now().isBefore(loadedAt.plus(META_TTL))) {
            return cached;
        }
        /*
          **기한이 지나도 사용자를 기다리게 하지 않는다**(지역 목록과 같은 방식). 가진 값을
          바로 주고 갱신은 뒤에서 한다 — 그러지 않으면 10분마다 한 사람이 그 수백 ms 를
          혼자 물고, 하필 그 사람의 첫 화면에서 지도가 늦게 뜬다.
        */
        if (cached != null) {
            refreshMetaInBackground();
            return cached;
        }
        return storeMeta();
    }

    private Map<String, Object> storeMeta() {
        Map<String, Object> loaded = loadMeta();
        cachedMeta = loaded;
        metaLoadedAt = Instant.now();
        return loaded;
    }

    private void refreshMetaInBackground() {
        if (!metaRefreshing.compareAndSet(false, true)) {
            return;
        }
        Thread worker = new Thread(() -> {
            try {
                storeMeta();
            } catch (Exception e) {
                log.warn("적재 현황 갱신 실패 — 이전 값을 계속 사용한다: {}", e.getClass().getSimpleName());
            } finally {
                metaRefreshing.set(false);
            }
        }, "estate-meta-refresh");
        worker.setDaemon(true);
        worker.start();
    }

    private Map<String, Object> loadMeta() {
        EstateMapper mapper = mapper();
        Map<String, Object> meta = new LinkedHashMap<>(mapper.selectRowEstimates());

        Integer tradeFrom = periodBound(mapper, TRADE_TABLE, false);
        Integer tradeTo = periodBound(mapper, TRADE_TABLE, true);
        Integer rentFrom = periodBound(mapper, RENT_TABLE, false);
        Integer rentTo = periodBound(mapper, RENT_TABLE, true);

        meta.put("trade_last_load", lastLoad(mapper, TRADE_TABLE, tradeTo));
        meta.put("trade_from_ym", tradeFrom);
        meta.put("trade_to_ym", tradeTo);
        meta.put("rent_from_ym", rentFrom);
        meta.put("rent_to_ym", rentTo);
        meta.put("trade_sgg_count", null);
        meta.put("rows_estimated", true);
        return meta;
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
    public List<Map<String, Object>> getRegions() {
        List<Map<String, Object>> cached = cachedRegions;
        Instant loadedAt = regionsLoadedAt;
        boolean fresh = cached != null && loadedAt != null
                && Instant.now().isBefore(loadedAt.plus(REGIONS_TTL));
        if (fresh) {
            return cached;
        }
        if (cached != null) {
            refreshRegionsInBackground();
            return cached;
        }
        return loadRegions();
    }

    private void refreshRegionsInBackground() {
        if (!regionsRefreshing.compareAndSet(false, true)) {
            return;
        }
        Thread worker = new Thread(() -> {
            try {
                loadRegions();
            } catch (Exception e) {
                log.warn("지역 목록 갱신 실패 — 이전 값을 계속 사용한다: {}", e.getClass().getSimpleName());
            } finally {
                regionsRefreshing.set(false);
            }
        }, "estate-regions-refresh");
        worker.setDaemon(true);
        worker.start();
    }

    /** 시군구 건수 + 시도 이름을 합쳐 캐시에 넣는다. */
    private List<Map<String, Object>> loadRegions() {
        EstateMapper mapper = mapper();
        List<Map<String, Object>> rows = mapper.selectRegions();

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

        cachedRegions = merged;
        regionsLoadedAt = Instant.now();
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
            try {
                long started = System.currentTimeMillis();
                int count = complexIndex().size();
                log.info("단지 검색 색인 예열 완료: {}개 ({}ms)", count, System.currentTimeMillis() - started);
            } catch (Exception e) {
                log.info("단지 검색 색인 예열 건너뜀: {}", e.getClass().getSimpleName());
            }
        }, "estate-complex-index-warmup");
        worker.setDaemon(true);
        worker.start();
    }
    /**
     * 첫 화면 부근의 핀 조회를 기동 직후 한 번 돌려 둔다(2026-12-18 사용자 지적: "처음 들어가면
     * 핀이 뜨는 데 3~4초가 걸린다").
     *
     * <p>핀 캐시 키는 화면 크기에 따라 달라 <b>같은 키를 맞출 수는 없다.</b> 대신 그 지역 거래 표를
     * DB 가 한 번 읽어 두게 한다 — 실측: 처음 건드리는 지역 1.4~1.7초 → 한 번 읽은 뒤 옆 상자 0.35초.
     *
     * <p><b>지역 예열과 따로, 자기 스레드에서</b> 돈다(색인 예열과 같은 까닭). 지역 목록 예열 뒤에
     * 두었더니 그것이 27초를 먹어 기동 35초 뒤에야 준비됐다.
     */
    @EventListener(ApplicationReadyEvent.class)
    public void warmUpFirstScreenPins() {
        Thread worker = new Thread(() -> {
            try {
                int[] period = defaultPeriod();
                long started = System.currentTimeMillis();
                getMapComplexPins(DEFAULT_PIN_WARM_BBOX[0], DEFAULT_PIN_WARM_BBOX[1],
                        DEFAULT_PIN_WARM_BBOX[2], DEFAULT_PIN_WARM_BBOX[3],
                        period == null ? null : period[0], period == null ? null : period[1],
                        DEFAULT_PIN_LIMIT, java.util.List.of(), false);
                log.info("기본 지역 핀 예열 완료: ({}ms)", System.currentTimeMillis() - started);
            } catch (Exception e) {
                log.info("기본 지역 핀 예열 건너뜀: {}", e.getClass().getSimpleName());
            }
        }, "estate-pin-warmup");
        worker.setDaemon(true);
        worker.start();
    }

    @EventListener(ApplicationReadyEvent.class)
    public void warmUpRegions() {
        Thread worker = new Thread(() -> {
            try {
                // 적재 현황을 먼저 받아 둔다(2026-12-09) — 화면이 이 값으로 **기본 기간**을
                // 정하고 그제서야 지도가 핀을 부른다. 짧고(수백 ms) 지역 목록보다 먼저 쓰인다.
                long metaStarted = System.currentTimeMillis();
                getMeta();
                log.info("적재 현황 예열 완료: ({}ms)", System.currentTimeMillis() - metaStarted);

                long started = System.currentTimeMillis();
                int count = getRegions().size();
                log.info("지역 목록 예열 완료: {}개 ({}ms)", count, System.currentTimeMillis() - started);

                /*
                  지도 경계도 미리 깎아 둔다 — 첫 방문자가 8초를 기다리지 않도록.

                  **화면이 부르는 것과 똑같은 세 가지를, 똑같은 기간으로** 받아 둔다(2026-12-09).
                  종전에는 서울 시군구를 기간 없이(`null`) 한 번만 깨웠는데, 화면은 늘 기간을
                  붙여 부르므로 **캐시 키가 어긋나** 집계를 다시 읽었다(실측 2.7초). 시도 경계와
                  기본 지역 읍면동은 아예 예열 대상이 아니어서 각각 2.0초·2.3초였다.
                  (같은 함정이 2026-10-28 에 한 번 기록돼 있는데 서울만 고쳐져 있었다.)
                */
                int[] firstScreen = defaultPeriod();
                Integer firstFrom = firstScreen == null ? null : firstScreen[0];
                Integer firstTo = firstScreen == null ? null : firstScreen[1];
                long mapStarted = System.currentTimeMillis();
                getMapRegionsSido(firstFrom, firstTo, false);
                getMapRegionsSgg("11", firstFrom, firstTo);
                getMapRegionsEmd(DEFAULT_SGG_CD, firstFrom, firstTo);
                log.info("지도 경계 예열 완료: 첫 화면 3종 ({}ms)", System.currentTimeMillis() - mapStarted);

                /*
                  **화면 기본 지역(강남구)의 패널 자료도 받아 둔다**(2026-12-09). 첫 화면에서
                  읍면동 목록과 단지 목록을 바로 부르는데, 담아 두기 전에는 그 둘이 각각
                  0.2초·0.3초였다(처음 건드리는 시군구는 0.7초·1.3초). 기본값이 정해져 있으니
                  **누가 들어오든 같은 둘**이라 예열이 그대로 맞는다.

                  기본 지역을 화면과 서버 두 곳에 적어 두지 않으려고 상수 하나(DEFAULT_SGG_CD)로
                  둔다 — 화면 기본값을 바꾸면 여기만 같이 고치면 된다.
                */
                long panelStarted = System.currentTimeMillis();
                getEmdList(DEFAULT_SGG_CD);
                getComplexes(DEFAULT_SGG_CD, null, null, DEFAULT_COMPLEX_LIMIT);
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

    /**
     * 서울 말고 나머지 시도의 경계도 뒤에서 미리 깎아 둔다.
     *
     * <p>경계 단순화는 한 번만 하면 캐시에 남지만 <b>처음 한 번이 느리다</b>(경기도 12.7초 —
     * 2026-10-14 실측. 시군구가 많고 섬·해안선이 복잡한 시도가 특히 오래 걸린다). 다른 시도를
     * 처음 누른 사람이 그 시간을 혼자 부담하지 않도록 기동 후에 한 번씩 돌려 둔다.
     *
     * <p>한 번에 하나씩, 사이를 조금 띄워 돈다 — 기동 직후에 DB를 몰아치면 정작 화면 조회가
     * 밀린다. 실패한 시도는 건너뛰고 다음으로 간다(그 시도는 누를 때 받으면 된다).
     */
    private void warmUpRemainingSido() {
        List<String> sidoCodes = new ArrayList<>();
        for (Map<String, Object> region : getRegions()) {
            Object code = region.get("sido_cd");
            String sidoCd = code == null ? "" : String.valueOf(code);
            if (!sidoCd.isBlank() && !"11".equals(sidoCd) && !sidoCodes.contains(sidoCd)) {
                sidoCodes.add(sidoCd);
            }
        }

        // **화면이 쓰는 기간으로 예열한다**(2026-10-28). 기간 없이 예열하면 경계만 캐시에 남고
        // 화면이 부르는 키(기간 포함)는 비어 있어, 결국 사용자가 집계를 기다렸다.
        int[] period = defaultPeriod();
        Integer fromYm = period == null ? null : period[0];
        Integer toYm = period == null ? null : period[1];

        long started = System.currentTimeMillis();
        int done = 0;
        for (String sidoCd : sidoCodes) {
            try {
                getMapRegionsSgg(sidoCd, fromYm, toYm);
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

    /**
     * 화면 기본 기간(가장 최근 달부터 12개월). 프론트 {@code buildMonthOptions} 와 같은 규칙이라
     * 예열한 캐시가 실제 호출과 맞아떨어진다. 거래가 없으면 {@code null}.
     */
    private int[] defaultPeriod() {
        Integer latest = periodBound(mapper(), TRADE_TABLE, true);
        if (latest == null) {
            return null;
        }
        int toYm = latest;
        int year = toYm / 100;
        int month = toYm % 100;
        // 11개월 뒤로 — 최근 달을 포함해 12개월이 된다
        month -= 11;
        while (month <= 0) {
            month += 12;
            year -= 1;
        }
        return new int[] {year * 100 + month, toYm};
    }

    /**
     * 전국 시도 집계를 화면 기본 기간으로 미리 계산해 둔다.
     *
     * <p>화면 기본값은 "가장 최근 달부터 12개월"이다(프론트 `buildMonthOptions`). 그 조합을 미리
     * 계산해 두면 사용자가 지도를 끝까지 줌아웃해도 색이 바로 보인다. 다른 기간을 고르면
     * 그때는 경계만 먼저 나가고 집계가 뒤따라온다.
     */
    private void warmUpSidoStats() {
        try {
            int[] period = defaultPeriod();
            if (period == null) {
                return;
            }
            int fromYm = period[0];
            int toYm = period[1];
            long started = System.currentTimeMillis();
            sidoStatsCache.put("sido:" + fromYm + "-" + toYm,
                    mapper().selectRegionStatsSido(fromYm, toYm));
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

    private static final long SGG_LIST_TTL_MS = 6L * 60 * 60 * 1000;

    /** 시군구 251개 × 두 종류를 담고도 남는다(넘치면 통째로 비운다). */
    private static final int SGG_LIST_CACHE_MAX = 600;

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
        if (cached != null && cached.fresh()) {
            return new ArrayList<>(cached.rows);
        }
        List<Map<String, Object>> rows = loader.get();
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
    public List<Map<String, Object>> getEmdList(String sggCd) {
        return cachedSggRows("emd:" + sggCd, () -> mapper().selectEmdList(sggCd));
    }

    /**
     * 매매 월별 추세. 범위에 따라 읽는 곳이 다르다.
     *
     * <ul>
     *   <li>읍면동까지 고르면 원본에서 계산한다 — 집계 뷰는 시군구 단위로 묶여 있어 쓸 수 없다.</li>
     *   <li>시군구만 고르면 미리 집계된 뷰를 쓴다(가장 빠르다).</li>
     *   <li>전국이면 원본에서 월별로 다시 합친다(뷰를 그대로 평균하면 틀린다).</li>
     * </ul>
     */
    public List<Map<String, Object>> getTradeMonthly(String sggCd, String umdNm, Integer fromYm, Integer toYm) {
        EstateMapper mapper = mapper();
        boolean hasSgg = sggCd != null && !sggCd.isBlank();
        if (hasSgg && umdNm != null && !umdNm.isBlank()) {
            return mapper.selectTradeMonthlyByUmd(sggCd, umdNm, fromYm, toYm);
        }
        if (hasSgg) {
            return mapper.selectTradeMonthlyBySgg(sggCd, fromYm, toYm);
        }
        return mapper.selectTradeMonthlyNationwide(fromYm, toYm);
    }

    /** 전월세 월별 추세. 범위에 따라 읽는 곳이 다르다(매매와 같은 규칙). */
    public List<Map<String, Object>> getRentMonthly(String sggCd, String umdNm, Integer fromYm, Integer toYm) {
        EstateMapper mapper = mapper();
        boolean hasSgg = sggCd != null && !sggCd.isBlank();
        if (hasSgg && umdNm != null && !umdNm.isBlank()) {
            return mapper.selectRentMonthlyByUmd(sggCd, umdNm, fromYm, toYm);
        }
        if (hasSgg) {
            return mapper.selectRentMonthlyBySgg(sggCd, fromYm, toYm);
        }
        return mapper.selectRentMonthlyNationwide(fromYm, toYm);
    }

    public List<Map<String, Object>> getTrades(
            String sggCd, String umdNm, Integer fromYm, Integer toYm, String aptNm, int limit) {
        return new ArrayList<>(mapper().selectTrades(sggCd, umdNm, fromYm, toYm, aptNm, limit));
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
    public String getMapRegionsSido(Integer fromYm, Integer toYm, boolean withStats) {
        List<Map<String, Object>> boundaries = boundaryCache.computeIfAbsent(
                "sido:ALL", key -> mapper().selectBoundarySido(TOLERANCE_SIDO));
        if (!withStats) {
            return toFeatureCollection(boundaries, null, "sido", false);
        }
        String key = "sido:" + fromYm + "-" + toYm;
        List<Map<String, Object>> stats = sidoStatsCache.get(key);
        if (stats != null) {
            return toFeatureCollection(boundaries, stats, "sido", false);
        }
        loadSidoStatsInBackground(key, fromYm, toYm);
        return toFeatureCollection(boundaries, null, "sido", true);
    }

    private void loadSidoStatsInBackground(String key, Integer fromYm, Integer toYm) {
        if (!sidoStatsLoading.add(key)) {
            return;
        }
        Thread worker = new Thread(() -> {
            try {
                long started = System.currentTimeMillis();
                List<Map<String, Object>> stats = mapper().selectRegionStatsSido(fromYm, toYm);
                sidoStatsCache.put(key, stats);
                log.info("전국 시도 집계 완료: {} ({}ms)", key, System.currentTimeMillis() - started);
            } catch (RuntimeException e) {
                log.info("전국 시도 집계 실패: {}", e.getClass().getSimpleName());
            } finally {
                sidoStatsLoading.remove(key);
            }
        }, "estate-sido-stats");
        worker.setDaemon(true);
        worker.start();
    }

    /** 시군구 경계 + 평균가(GeoJSON). 시도를 주면 그 안만 — 전국은 경계가 크다. */
    public String getMapRegionsSgg(String sidoCd, Integer fromYm, Integer toYm) {
        boolean hasSido = sidoCd != null && !sidoCd.isBlank();
        String cacheKey = "sgg:" + (hasSido ? sidoCd : "ALL") + ":" + fromYm + "-" + toYm;
        CachedJson cached = mapJsonCache.get(cacheKey);
        if (cached != null && cached.fresh()) {
            return cached.json;
        }
        double tolerance = hasSido ? TOLERANCE_SGG_SIDO : TOLERANCE_SGG_ALL;
        List<Map<String, Object>> boundaries = boundaryCache.computeIfAbsent(
                "sgg:" + (hasSido ? sidoCd : "ALL"),
                key -> mapper().selectBoundarySgg(hasSido ? sidoCd : null, tolerance));
        List<Map<String, Object>> stats = mapper().selectRegionStatsSgg(hasSido ? sidoCd : null, fromYm, toYm);
        String json = toFeatureCollection(boundaries, stats, "sgg");
        mapJsonCache.put(cacheKey, new CachedJson(json));
        return json;
    }

    /** 한 시군구 안의 읍면동 경계 + 평균가(GeoJSON). */
    public String getMapRegionsEmd(String sggCd, Integer fromYm, Integer toYm) {
        String cacheKey = "emd:" + sggCd + ":" + fromYm + "-" + toYm;
        CachedJson cached = mapJsonCache.get(cacheKey);
        if (cached != null && cached.fresh()) {
            return cached.json;
        }
        List<Map<String, Object>> boundaries = boundaryCache.computeIfAbsent(
                "emd:" + sggCd, key -> mapper().selectBoundaryEmd(sggCd, TOLERANCE_EMD));
        List<Map<String, Object>> stats = mapper().selectRegionStatsEmd(sggCd, fromYm, toYm);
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
    private volatile long[] complexProgress = null;
    private volatile long complexProgressAt = 0L;
    private static final long PROGRESS_TTL_MS = 60_000L;

    /**
     * 핀 응답(GeoJSON 문자열) 캐시.
     *
     * <p>화면은 bbox 를 1km 격자로 끊어 묻기 때문에(프론트 {@code pinBboxKey}) 같은 영역을
     * 되돌아오면 <b>같은 요청</b>이 된다. 조립까지 끝낸 응답을 들고 있다가 그대로 내준다.
     * 좌표가 아직 준비 중인 응답은 담지 않는다 — 진행률이 굳어 "준비 중"이 멈춰 보인다.
     */
    private final java.util.Map<String, CachedJson> pinJsonCache =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** 핀 캐시 수명. 기간이 키에 들어가므로 짧게 둬도 같은 화면을 오가는 동안은 맞는다. */
    private static final long PIN_JSON_TTL_MS = 10L * 60 * 1000;

    /** 핀 캐시 항목 수 상한(응답이 100KB 대라 무한정 담을 수 없다). 넘으면 비우고 다시 쌓는다. */
    private static final int PIN_JSON_CACHE_MAX = 300;

    /**
     * 단지 마스터 표가 있는지. <b>없을 수 있다</b> — DDL 은 DB 담당자가 실행하는 규칙이라
     * 코드가 먼저 배포되는 상황이 정상이다. 없는데 조회하면 500 이 나므로 먼저 확인하고,
     * 결과를 들고 있다가 <b>60초마다 다시 본다</b>(표가 생기면 재기동 없이 반영되도록).
     */
    private volatile boolean complexTableExists = false;
    private volatile long complexTableCheckedAt = 0L;

    private boolean complexTableReady() {
        // **한 번 있다고 확인했으면 다시 묻지 않는다.** 표는 사라지지 않는데, 종전에는 매 호출마다
        // 다시 묻고 **오류가 나면 "없음"으로 뒤집었다** — DB 연결이 잠깐 끊기면 화면에 "단지 좌표
        // 표를 만들면 수집이 시작됩니다"가 뜨고 핀이 사라졌다(2026-10-22 실제 발생).
        if (complexTableExists) {
            return true;
        }
        long now = System.currentTimeMillis();
        if (now - complexTableCheckedAt > 60_000L) {
            try {
                complexTableExists = mapper().existsComplexTable() != null;
            } catch (RuntimeException e) {
                // 연결 문제와 "표 없음"은 구분할 수 없다 — 다음 확인 때 다시 본다(값은 그대로 false).
                log.info("단지 표 확인 실패: {}", e.getClass().getSimpleName());
            }
            complexTableCheckedAt = now;
        }
        return complexTableExists;
    }

    /**
     * 테두리 컬럼이 있는지. 좌표 표보다 <b>나중에 더해진 컬럼</b>이라 없을 수 있다 —
     * 표 확인과 같은 방식으로 60초마다 다시 본다(컬럼이 생기면 재기동 없이 반영된다).
     */
    private volatile boolean boundaryColumnExists = false;
    private volatile long boundaryColumnCheckedAt = 0L;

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
    public Map<String, Object> getNearbyFacilities(String aptSeq, int radius) {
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

        // 나중에 생긴 표(학교·공원·어린이집·도서관·전통시장)는 따로 본다 —
        // 없으면 그 줄만 빠지고 나머지는 그대로 나온다.
        List<String> optional = readyOptionalKinds();
        String sggCd = sggCdOf(aptSeq);
        List<Map<String, Object>> counts =
                mapper().selectNearbyFacilities(sggCd, aptSeq, capped, optional);
        List<Map<String, Object>> nearest =
                mapper().selectNearestFacilities(sggCd, aptSeq, optional);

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
            Map.entry("market", "전통시장"));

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
            "daycare", "library", "market");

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
            "market", "map.market");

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

    private boolean boundaryColumnReady() {
        if (!complexTableReady()) {
            return false;
        }
        // 표 확인과 같은 이유로 **한 번 확인하면 뒤집지 않는다**(컬럼도 사라지지 않는다).
        if (boundaryColumnExists) {
            return true;
        }
        long now = System.currentTimeMillis();
        if (now - boundaryColumnCheckedAt > 60_000L) {
            try {
                boundaryColumnExists = mapper().existsComplexBoundaryColumn() != null;
            } catch (RuntimeException e) {
                log.info("테두리 컬럼 확인 실패: {}", e.getClass().getSimpleName());
            }
            boundaryColumnCheckedAt = now;
        }
        return boundaryColumnExists;
    }

    /**
     * 고른 단지의 테두리(GeoJSON Feature).
     *
     * <p>아직 못 받았거나 컬럼이 없으면 <b>오류가 아니라 비어 있다고</b> 답한다 — 테두리가 없어도
     * 핀과 팝업은 그대로 동작해야 하고, 화면이 "없음"을 조용히 넘길 수 있어야 한다.
     */
    public String getComplexBoundary(String aptSeq, String umdNm) {
        if (!boundaryColumnReady()) {
            return "{\"available\":false,\"reason\":\"NOT_READY\",\"feature\":null}";
        }
        Map<String, Object> row = mapper().selectComplexBoundary(sggCdOf(aptSeq), aptSeq);
        Object geometry = row == null ? null : row.get("geometry");
        if (geometry == null) {
            return "{\"available\":false,\"reason\":\"NO_BOUNDARY\",\"feature\":null}";
        }
        // area_m2 는 이 테두리가 덮는 넓이다(화면에서 "단지 영역 약 N㎡"로 보여 준다).
        // 테두리 자체가 건물 외곽을 두르고 다듬은 값이라 **법정 대지면적이 아니라 추정치**다.
        return "{\"available\":true,\"feature\":{\"type\":\"Feature\",\"geometry\":" + geometry
                + ",\"properties\":{\"apt_seq\":\"" + escape(aptSeq) + "\""
                + ",\"area_m2\":" + numberOrNull(row, "area_m2") + "}}}";
    }

    /**
     * 화면 영역 안의 단지 핀(GeoJSON).
     *
     * <p>좌표가 아직 없으면 <b>빈 목록과 함께 그 사실을 응답에 담는다</b> — 화면이 "핀이 없는
     * 지도"와 "아직 좌표를 못 받은 지도"를 구분해 알려 줄 수 있어야 한다. 수집 진행률(전체/받은 수)도
     * 같이 내려 화면에 "44,581개 중 0개" 처럼 보여 준다.
     */
    public String getMapComplexPins(
            double minX, double minY, double maxX, double maxY, Integer fromYm, Integer toYm, int limit,
            java.util.List<String> keys, boolean onlyKeys) {
        int capped = Math.max(1, Math.min(limit, PIN_LIMIT_MAX));
        /*
          내 단지 목록은 **정리해서** 쓴다 — 중복을 지우고 개수를 막는다. 화면이 보내는 값이라
          길이를 믿을 수 없고, 질의의 `in (...)` 이 끝없이 길어지면 계획이 나빠진다.
        */
        java.util.List<String> marked = normalizeKeys(keys);
        if (!complexTableReady()) {
            return "{\"type\":\"FeatureCollection\",\"features\":[],\"coordinates_ready\":false,"
                    + "\"reason\":\"NO_TABLE\",\"message\":\"단지 좌표 표가 아직 만들어지지 않았습니다.\"}";
        }

        /*
          **무거운 조회(화면 영역)와 보충 조회(내 단지)를 다른 키로 담는다**(2026-12-09).

          종전에는 내 단지 목록을 화면 영역 조회에 섞어 보내 **캐시 키에 그 목록까지** 들어갔다.
          그러면 로그인한 사람은 저마다 자기 키를 쓰므로 **무거운 조회를 아무도 나눠 쓰지 못한다**
          (바로 그 조회가 0.5초짜리다). 지금은 화면 영역 조회에 목록이 끼지 않아 **모두가 같은
          것을 받고**, 사람마다 다른 부분만 가벼운 보충 조회로 받는다(기본키로 몇 개를 찾는다).

          bbox 는 화면이 1km 격자로 끊어 보내므로 그대로 키로 써도 같은 영역이 같은 키가 된다.
        */
        if (onlyKeys && marked.isEmpty()) {
            return "{\"type\":\"FeatureCollection\",\"coordinates_ready\":true,"
                    + "\"pins_truncated\":false,\"features\":[]}";
        }
        String cacheKey = onlyKeys
                ? "k:" + marked.hashCode() + ":" + fromYm + "-" + toYm
                : Math.round(minX) + "," + Math.round(minY) + "," + Math.round(maxX) + ","
                        + Math.round(maxY) + ":" + fromYm + "-" + toYm + ":" + capped;
        CachedJson cachedPins = pinJsonCache.get(cacheKey);
        if (cachedPins != null && cachedPins.fresh(PIN_JSON_TTL_MS)) {
            return cachedPins.json;
        }

        long[] progress = complexProgressCached();
        long total = progress[0];
        long geocoded = progress[1];

        // **Feature 배열은 DB 가 만들어 준다**(2026-10-28) — 행 목록을 Map 으로 옮기는 비용이
        // 단지 381개에 400ms 였다(DB 쿼리 자체는 62ms). 받은 문자열에 머리말만 붙인다.
        // 한 행·두 칸(features · picked_count)이라 그 비용은 없다.
        Map<String, Object> row = geocoded == 0
                ? null
                : mapper().selectComplexPins(minX, minY, maxX, maxY, fromYm, toYm,
                        onlyKeys ? Math.max(capped, marked.size()) : capped, marked, onlyKeys);
        String features = row == null ? null : (String) row.get("features");
        if (features == null || features.isBlank()) {
            features = "[]";
        }
        /*
          **상한에 잘렸는지 함께 알려 준다**(2026-12-09). 화면은 "내 단지를 먼저 골라 달라"는
          목록을 지도보다 늦게 받는데, 잘리지 않았으면 그 목록을 보내도 결과가 같다 — 같은
          화면을 한 번 더 받지 않게 하려고 이 값을 내려보낸다. **결과 개수로는 판정할 수
          없다**(고른 뒤 기간 조건으로 더 걸러내므로 잘려도 개수가 상한보다 적다).
        */
        boolean truncated = !onlyKeys && row != null && longOf(row.get("picked_count")) >= capped;

        String json = "{\"type\":\"FeatureCollection\",\"coordinates_ready\":" + (geocoded > 0)
                + ",\"complex_total\":" + total
                + ",\"complex_geocoded\":" + geocoded
                + ",\"pins_truncated\":" + truncated
                + ",\"features\":" + features + "}";

        // 준비 중인 응답은 담지 않는다 — 진행률이 굳어 화면 안내가 멈춘 것처럼 보인다.
        if (geocoded > 0) {
            if (pinJsonCache.size() >= PIN_JSON_CACHE_MAX) {
                pinJsonCache.clear();
            }
            pinJsonCache.put(cacheKey, new CachedJson(json));
        }
        return json;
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

    /** 좌표 진행률. 1분 안에 다시 물으면 들고 있던 값을 준다. */
    private long[] complexProgressCached() {
        long[] cached = complexProgress;
        if (cached != null && System.currentTimeMillis() - complexProgressAt < PROGRESS_TTL_MS) {
            return cached;
        }
        long[] fresh = cached == null ? new long[] {0, 0} : cached;
        try {
            Map<String, Object> progress = mapper().selectComplexGeocodeStats();
            if (progress != null) {
                fresh = new long[] {asLong(progress.get("total")), asLong(progress.get("geocoded"))};
            }
        } catch (RuntimeException e) {
            log.info("좌표 진행률을 읽지 못했다: {}", e.getClass().getSimpleName());
        }
        complexProgress = fresh;
        complexProgressAt = System.currentTimeMillis();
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
    private String sggNameOf(String sggCd) {
        List<Map<String, Object>> cached = cachedRegions;
        if (cached == null || sggCd == null) {
            return null;
        }
        for (Map<String, Object> row : cached) {
            if (sggCd.equals(String.valueOf(row.get("sgg_cd")))) {
                Object nm = row.get("sgg_nm");
                return nm == null ? null : String.valueOf(nm);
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

    private volatile List<ComplexEntry> cachedComplexIndex;
    private volatile Instant complexIndexLoadedAt;
    private final java.util.concurrent.atomic.AtomicBoolean complexIndexRefreshing =
            new java.util.concurrent.atomic.AtomicBoolean(false);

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
    public List<Map<String, Object>> searchComplexes(String keyword, int limit) {
        String q = normalizeName(keyword);
        if (q.length() < 2) {
            return List.of();
        }
        int size = Math.max(1, Math.min(limit, COMPLEX_SEARCH_MAX));

        List<ComplexEntry> index = complexIndex();
        List<ComplexEntry> hits = new ArrayList<>();
        for (ComplexEntry e : index) {
            if (matchRank(e, q) < NO_MATCH) {
                hits.add(e);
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
    private List<ComplexEntry> complexIndex() {
        List<ComplexEntry> cached = cachedComplexIndex;
        Instant loadedAt = complexIndexLoadedAt;
        boolean fresh = cached != null && loadedAt != null
                && Instant.now().isBefore(loadedAt.plus(COMPLEX_INDEX_TTL));
        if (fresh) {
            return cached;
        }
        if (cached != null) {
            refreshComplexIndexInBackground();
            return cached;
        }
        return loadComplexIndex();
    }

    private void refreshComplexIndexInBackground() {
        if (!complexIndexRefreshing.compareAndSet(false, true)) {
            return;
        }
        Thread worker = new Thread(() -> {
            try {
                loadComplexIndex();
            } catch (Exception e) {
                log.warn("단지 색인 갱신 실패 — 이전 값을 계속 사용한다: {}", e.getClass().getSimpleName());
            } finally {
                complexIndexRefreshing.set(false);
            }
        }, "estate-complex-index-refresh");
        worker.setDaemon(true);
        worker.start();
    }

    private synchronized List<ComplexEntry> loadComplexIndex() {
        List<ComplexEntry> cached = cachedComplexIndex;
        Instant loadedAt = complexIndexLoadedAt;
        if (cached != null && loadedAt != null
                && Instant.now().isBefore(loadedAt.plus(COMPLEX_INDEX_TTL))) {
            return cached;   // 기다리는 동안 다른 스레드가 이미 채웠다
        }
        long started = System.currentTimeMillis();
        List<ComplexEntry> built = new ArrayList<>();
        for (Map<String, Object> row : mapper().selectComplexNameIndex()) {
            built.add(new ComplexEntry(row));
        }
        List<ComplexEntry> fixed = java.util.Collections.unmodifiableList(built);
        cachedComplexIndex = fixed;
        complexIndexLoadedAt = Instant.now();
        log.info("단지 검색 색인 적재: {}개 ({}ms)", fixed.size(), System.currentTimeMillis() - started);
        return fixed;
    }
    public List<Map<String, Object>> getComplexes(String sggCd, String umdNm, String keyword, int limit) {
        /*
          **읍면동·검색어 없이 시군구만 고른 호출만 담아 둔다**(2026-12-09). 그 형태가 화면이
          지역을 고를 때마다 부르는 것이고(첫 화면 포함), 검색어까지 키로 삼으면 사람이 치는
          글자 수만큼 캐시가 불어난다. 검색어가 붙은 호출은 이미 좁아져 빠르다.
        */
        boolean plain = (umdNm == null || umdNm.isBlank()) && (keyword == null || keyword.isBlank());
        if (!plain) {
            return new ArrayList<>(mapper().selectComplexes(sggCd, umdNm, keyword, limit));
        }
        return cachedSggRows("cx:" + sggCd + ":" + limit,
                () -> mapper().selectComplexes(sggCd, null, null, limit));
    }

    /**
     * 단지 기본 정보 + 평형별 요약을 한 번에 돌려준다(화면이 둘을 함께 쓰기 때문).
     *
     * <p><b>매매가 없으면 전월세 표에서 만든다</b>(2026-11-17). 단지 표 44,616개 중
     * <b>3,053개(6.8%)는 전월세 거래만 있다</b>(실측). 매매 표만 보고 비면 그 단지는
     * "없는 단지"가 되어 상세가 <b>404</b> 였다 — 전국 검색으로 고를 수 있게 되자 바로 드러났다
     * (예: 서대문구 연희동 덕운포레스트힐 `11410-3674`, 전월세 65건·매매 0건).
     *
     * <p>응답은 **키를 똑같이** 맞추고 어느 쪽에서 만들었는지만 `trade_available` 로 알린다
     * (화면이 매매 탭을 먼저 펴지 않고 "매매 거래가 없다"고 적는 데 쓴다). 거래가 아예 없으면
     * 그때는 빈 값을 돌려주고 컨트롤러가 404 로 답한다.
     */
    public Map<String, Object> getComplexDetail(String aptSeq, String umdNm) {
        EstateMapper mapper = mapper();
        String sggCd = sggCdOf(aptSeq);
        Map<String, Object> summary = mapper.selectComplexSummary(sggCd, aptSeq, umdNm);
        boolean tradeAvailable = summary != null && !summary.isEmpty();
        if (!tradeAvailable) {
            summary = mapper.selectComplexRentSummary(sggCd, aptSeq, umdNm);
            if (summary == null || summary.isEmpty()) {
                return Map.of();
            }
        }
        Map<String, Object> result = new LinkedHashMap<>(summary);
        /*
          **시군구 이름을 함께 담는다**(2026-12-04). 상세 화면은 읍면동까지만 알고 있어
          임장 보고서에 "반포동 20-43" 처럼 **시군구가 빠진 주소**가 찍혔다. 질의를 늘리지
          않고 이미 메모리에 있는 지역 목록에서 찾아 붙인다(없으면 비워 둔다).
        */
        result.put("sgg_cd", sggCd);
        result.put("sgg_nm", sggNameOf(sggCd));
        result.put("trade_available", tradeAvailable);
        /*
          **단지 좌표를 함께 담는다**(2026-12-16, 단지까지 길찾기). 지도 핀이 아니라 목록 · 검색 ·
          내 단지에서 연 상세는 좌표를 모른다. 좌표 표가 없거나 아직 못 받은 단지는 null 이고,
          그때 화면은 길찾기 버튼을 그리지 않는다. 상세의 다른 값을 막지 않게 실패는 삼킨다.
        */
        Object lon = null;
        Object lat = null;
        if (complexTableReady()) {
            try {
                Map<String, Object> point = mapper.selectComplexPoint(sggCd, aptSeq);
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
        result.put(
                "areas",
                tradeAvailable
                        ? mapper.selectComplexAreas(sggCd, aptSeq, umdNm)
                        : mapper.selectComplexRentAreas(sggCd, aptSeq, umdNm));
        return result;
    }

    public List<Map<String, Object>> getComplexMonthly(
            String aptSeq, String umdNm, Integer pyeong, Integer fromYm, Integer toYm) {
        return new ArrayList<>(
                mapper().selectComplexMonthly(sggCdOf(aptSeq), aptSeq, umdNm, pyeong, fromYm, toYm));
    }

    public List<Map<String, Object>> getComplexRentMonthly(
            String aptSeq, String umdNm, Integer pyeong, Integer fromYm, Integer toYm) {
        return new ArrayList<>(
                mapper().selectComplexRentMonthly(sggCdOf(aptSeq), aptSeq, umdNm, pyeong, fromYm, toYm));
    }

    public List<Map<String, Object>> getComplexTrades(
            String aptSeq, String umdNm, Integer pyeong, int limit) {
        return new ArrayList<>(mapper().selectComplexTrades(sggCdOf(aptSeq), aptSeq, umdNm, pyeong, limit));
    }

    /** 단지(평형) 전월세 거래 목록. 매매 목록과 같은 모양으로 화면이 쓴다. */
    public List<Map<String, Object>> getComplexRentTrades(
            String aptSeq, String umdNm, Integer pyeong, int limit) {
        return new ArrayList<>(mapper().selectComplexRentTrades(sggCdOf(aptSeq), aptSeq, umdNm, pyeong, limit));
    }

    /** 지역별 평균 매매가 순위. 시도를 주면 그 시도 안에서만 순위를 낸다. */
    public List<Map<String, Object>> getTradeRanking(String sidoCd, Integer fromYm, Integer toYm, int limit) {
        return new ArrayList<>(mapper().selectTradeRanking(sidoCd, fromYm, toYm, limit));
    }

    /** DB 접속 설정이 없을 때. 컨트롤러가 503 + NOT_CONFIGURED 로 바꿔 답한다. */
    public static class EstateNotConfiguredException extends RuntimeException {
        public EstateNotConfiguredException() {
            super("부동산 데이터 접속 설정이 없습니다(ESTATE_DB_URL). 관리자에게 문의하세요.");
        }
    }
}
