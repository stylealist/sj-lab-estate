package com.sjlab.estate.mapper;

import java.util.List;
import java.util.Map;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/**
 * 부동산 실거래 조회 매퍼. SQL 은 {@code resources/mapper/EstateMapper.xml} 에 모은다.
 *
 * <p>결과를 DTO 가 아니라 {@code Map} 으로 받는 이유: 응답 키가 <b>DB 컬럼명 그대로</b>여야
 * 한다(화면 코드가 {@code deal_count}, {@code avg_amount} 같은 이름을 그대로 읽는다).
 * DTO 로 받으면 Jackson 이 camelCase 로 바꿔 내보내 화면을 전부 고쳐야 한다.
 */
@Mapper
public interface EstateMapper {

    /** 표의 대략적인 건수(통계 기반 추정치). 정확히 세면 2,100만 행에서 30초가 걸린다. */
    Map<String, Object> selectRowEstimates(@Param("type") String type);

    /**
     * 조회가 실제로 되는지 확인하는 probe.
     *
     * <p><b>통계(pg_class)만 읽어서는 안 된다</b> — 그 카탈로그는 권한이 없는 계정도 읽을 수 있어
     * "정상"으로 보고된 뒤 실제 조회만 권한 오류로 실패한다(2026-10-13, estate 읽기 권한이 없는
     * 계정으로 바꾸며 확인). 그래서 실제 표에서 한 행을 읽어 본다.
     */
    Integer selectReadinessProbe();

    /** 그 표의 가장 이른(또는 늦은) 거래 월. 식으로 비교하지 않아 기간 인덱스를 그대로 쓴다. */
    Map<String, Object> selectPeriodBound(@Param("table") String table, @Param("desc") boolean desc);

    /** 마지막 적재 시각. 가장 최근 거래 월로 범위를 좁혀야 전건 스캔을 피한다. */
    Map<String, Object> selectLastLoad(
            @Param("table") String table,
            @Param("dealYear") int dealYear,
            @Param("dealMonth") int dealMonth);

    /** 거래가 있는 시군구 목록(코드 · 이름 · 건수). 시도 이름은 아래 조회로 따로 붙인다. */
    List<Map<String, Object>> selectRegions(@Param("type") String type);

    /** 시도 코드·이름(17행). 시군구 코드 앞 2자리로 이어 붙인다. */
    List<Map<String, Object>> selectSidoNames();

    /** 그 시군구 안에서 거래가 있는 읍면동 목록(이름 · 건수). */
    List<Map<String, Object>> selectEmdList(@Param("type") String type, @Param("sggCd") String sggCd);

    /** 매매 월별 추세 — 지역을 고르면 집계 뷰, 전국이면 원본에서 다시 합친다. */
    List<Map<String, Object>> selectTradeMonthlyBySgg(
            @Param("type") String type,
            @Param("sggCd") String sggCd, @Param("fromYm") Integer fromYm, @Param("toYm") Integer toYm);

    List<Map<String, Object>> selectTradeMonthlyNationwide(
            @Param("type") String type,
            @Param("fromYm") Integer fromYm, @Param("toYm") Integer toYm);

    /** 읍면동까지 좁힌 매매 추세(집계 뷰는 시군구 단위라 쓸 수 없다). */
    List<Map<String, Object>> selectTradeMonthlyByUmd(
            @Param("type") String type,
            @Param("sggCd") String sggCd,
            @Param("umdNm") String umdNm,
            @Param("fromYm") Integer fromYm,
            @Param("toYm") Integer toYm);

    /** 전월세 월별 추세(전세 = 월세가 0). */
    List<Map<String, Object>> selectRentMonthlyBySgg(
            @Param("type") String type,
            @Param("sggCd") String sggCd, @Param("fromYm") Integer fromYm, @Param("toYm") Integer toYm);

    List<Map<String, Object>> selectRentMonthlyNationwide(
            @Param("type") String type,
            @Param("fromYm") Integer fromYm, @Param("toYm") Integer toYm);

    /** 읍면동까지 좁힌 전월세 추세. */
    List<Map<String, Object>> selectRentMonthlyByUmd(
            @Param("type") String type,
            @Param("sggCd") String sggCd,
            @Param("umdNm") String umdNm,
            @Param("fromYm") Integer fromYm,
            @Param("toYm") Integer toYm);

    /** 매매 거래 목록(최근 계약일 순). */
    List<Map<String, Object>> selectTrades(
            @Param("type") String type,
            @Param("sggCd") String sggCd,
            @Param("umdNm") String umdNm,
            @Param("fromYm") Integer fromYm,
            @Param("toYm") Integer toYm,
            @Param("aptNm") String aptNm,
            @Param("limit") int limit);

    // ── 지도용 지역 집계(GeoJSON 텍스트) ────────────────────────────────
    // 좌표가 없어도 되는 지도다 — 행정구역 경계는 이미 DB 에 있다.
    // 경계를 그대로 내보내면 전국 시군구가 37MB 라 반드시 단순화(tolerance)해서 쓴다.

    /** 시군구 경계(코드·이름·geometry). **기간과 무관하다** — 서비스가 캐시한다. */
    /** 시도 경계(17개). */
    List<Map<String, Object>> selectBoundarySido(@Param("tolerance") double tolerance);

    List<Map<String, Object>> selectBoundarySgg(
            @Param("sidoCd") String sidoCd, @Param("tolerance") double tolerance);

    /** 한 시군구 안의 읍면동 경계. */
    List<Map<String, Object>> selectBoundaryEmd(
            @Param("sggCd") String sggCd, @Param("tolerance") double tolerance);

    /** 시군구별 평균가(기간 조건). */
    List<Map<String, Object>> selectRegionStatsSgg(
            @Param("type") String type,
            @Param("sidoCd") String sidoCd, @Param("fromYm") Integer fromYm, @Param("toYm") Integer toYm);

    /** 시도별 평균가(기간 조건). 전국 전건을 읽어 느리다 — 서비스가 캐시한다. */
    List<Map<String, Object>> selectRegionStatsSido(
            @Param("type") String type,
            @Param("fromYm") Integer fromYm, @Param("toYm") Integer toYm);

    /** 읍면동별 평균가(기간 조건). */
    List<Map<String, Object>> selectRegionStatsEmd(
            @Param("type") String type,
            @Param("sggCd") String sggCd, @Param("fromYm") Integer fromYm, @Param("toYm") Integer toYm);

    // ── 지도 단지 핀 ─────────────────────────────────────────────────────

    /** 단지 마스터 표가 있는지(없으면 null). DDL 은 담당자가 실행하므로 없을 수 있다. */
    String existsComplexTable(@Param("type") String type);

    /** 좌표 수집 진행률(전체·받은 수·실패). */
    Map<String, Object> selectComplexGeocodeStats(@Param("type") String type);

    /** 테두리 컬럼이 있는지(없으면 null). 좌표 표보다 나중에 더해진 컬럼이다. */
    String existsComplexBoundaryColumn(@Param("type") String type);

    /** 지도 데이터(map 스키마)를 읽을 권한이 있는지. 없으면 편의시설 줄을 숨긴다. */
    String existsFacilityGrant();

    /**
     * <b>나중에 생긴 표</b>(학교 · 공원 · 어린이집 · 도서관 · 전통시장)가 있고 읽을 수 있는지.
     * 종류마다 따로 본다 — 한 표 때문에 주변시설이 통째로 꺼지지 않게.
     *
     * @param table `map.school` 처럼 스키마를 붙인 표 이름. <b>서비스가 미리 정해 둔 목록에서만</b>
     *              고른다(화면이 보낸 값을 그대로 넣지 말 것)
     */
    String existsKindGrant(@Param("table") String table);

    /**
     * 그 표에 <b>행이 하나라도 있는지</b> — 있으면 {@code "y"}, 비어 있으면 {@code null}.
     *
     * <p>표만 있고 비어 있으면 화면에 <b>켜도 점이 없는 단추</b>가 생긴다(2026-12-14 어린이집에서
     * 실제 발생). 사용자가 겪는 일이 "표가 없는 것" 과 같으므로 함께 본다.
     *
     * <p><b>표가 있는 것을 확인한 뒤에만 부를 것</b> — 없는 표를 물으면 오류다.
     *
     * @param kind `school`·`park`·`daycare`·`library`·`market`. 질의는 이 값으로 <b>가지만 고르고</b>
     *             표 이름은 XML 에 박혀 있다(이름을 글자로 끼워 넣지 않는다)
     */
    String existsKindRow(@Param("kind") String kind);

    /**
     * 단지 반경 안의 <b>생활 편의시설 수와 가장 가까운 거리</b>.
     *
     * <p>지도 서비스가 모아 둔 `map` 스키마를 <b>읽기만</b> 한다 — 같은 DB 안에 이미 있는
     * 자료라 새로 수집하지 않는다.
     *
     * <p><b>사각형으로 먼저 추리고 거리를 잰다.</b> 거리 조건만 쓰면 GiST 인덱스를 타지 못해
     * 버스정류장 20.6만 행을 전부 훑는다(실측에서 같은 결과가 나오는 것을 확인).
     */
    List<Map<String, Object>> selectNearbyFacilities(
            @Param("type") String type,
            @Param("sggCd") String sggCd,
            @Param("aptSeq") String aptSeq,
            @Param("radius") int radius,
            @Param("optional") java.util.List<String> optional);

    /**
     * 단지에서 <b>가장 가까운 시설 하나</b>를 종류마다 — 이름과 거리까지.
     *
     * <p>개수만으로는 "초등학교를 품은 아파트" 인지 알 수 없다. 거리에는 상한을 두지 않는다 —
     * 800m 떨어진 초등학교도 "가장 가까운 초등학교" 로서 알 값어치가 있고, 반경을 두면
     * 외곽 단지는 줄이 통째로 비어 버린다.
     *
     * <p><b>KNN 정렬(`geom &lt;-&gt; 점`)로 인덱스를 탄다</b> — 거리를 재서 정렬하면 표를
     * 전부 훑는다. 정렬은 3857(빠름)로 하고, <b>돌려주는 거리는 지구 거리(m)</b>로 다시 잰다
     * (3857 거리는 위도 37도에서 25% 가량 부풀려진다).
     *
     * <p>좌표가 없는 단지는 <b>행이 0개</b>다(각 줄에 좌표 존재 조건을 함께 건다) — 조건이
     * 없으면 비교 대상이 null 이 되어 아무 시설이나 한 곳이 딸려 나온다.
     */
    List<Map<String, Object>> selectNearestFacilities(
            @Param("type") String type,
            @Param("sggCd") String sggCd,
            @Param("aptSeq") String aptSeq,
            @Param("optional") java.util.List<String> optional);

    /**
     * 화면 영역 안의 생활 편의시설 — <b>지도 레이어용</b>. 종류마다 따로 상한을 둔다.
     * 돌려주는 값은 {@code [{kind,name,lon,lat}, …]} JSON 문자열이다.
     */
    String selectFacilityPins(
            @Param("minX") double minX,
            @Param("minY") double minY,
            @Param("maxX") double maxX,
            @Param("maxY") double maxY,
            @Param("kinds") List<String> kinds,
            @Param("perKind") int perKind);

    /**
     * 단지 기본 정보(K-apt) — 세대수 · 동수 · 주차 · 난방 · 시공사(2026-12-28).
     * 한 실거래 단지에 K-apt 단지가 둘 이상 붙으면 세대수 · 동수 · 주차는 더하고 나머지는 큰 단지 것을 쓴다.
     * 붙은 것이 없으면 null.
     */
    Map<String, Object> selectComplexKapt(@Param("aptSeq") String aptSeq);

    /** K-apt 표에 실거래 단지와 맞춘 행이 하나라도 있는지. 없으면 단지 정보 칸을 켜지 않는다. */
    String existsKaptRow();

    /** 단지 한 곳의 좌표(WGS84). 지오코딩 전이면 null. 단지까지 길찾기의 도착점이다. */
    Map<String, Object> selectComplexPoint(
            @Param("type") String type,
            @Param("sggCd") String sggCd, @Param("aptSeq") String aptSeq);

    /** 고른 단지 하나의 테두리(연속지적도 필지, EPSG:4326 GeoJSON). */
    Map<String, Object> selectComplexBoundary(
            @Param("type") String type,
            @Param("sggCd") String sggCd, @Param("aptSeq") String aptSeq);

    /**
     * 화면 영역(EPSG:3857) 안의 단지 핀 + 기간 평균가.
     *
     * <p><b>한 행에 두 칸</b>을 돌려준다 — {@code features}(Feature 배열 JSON 문자열)와
     * {@code picked_count}(상한을 걸어 고른 단지 수). 행 목록을 Map 으로 옮기는 것만으로 단지
     * 381개에 400ms 가 들어 배열은 DB 가 조립한다(2026-10-28) — 한 행이라 이 비용은 없다.
     *
     * <p>{@code picked_count} 는 <b>상한에 잘렸는지</b>를 알려 주려고 함께 센다(2026-12-09).
     * 응답 개수로는 알 수 없다 — 고른 뒤 "그 기간에 거래가 있는 단지만" 남기므로 잘렸는데도
     * 결과가 상한보다 적을 수 있다(실측: 상한 300 · 고른 300 · 내보낸 295).
     */
    java.util.Map<String, Object> selectComplexPins(
            @Param("type") String type,
            @Param("minX") double minX,
            @Param("minY") double minY,
            @Param("maxX") double maxX,
            @Param("maxY") double maxY,
            @Param("fromYm") Integer fromYm,
            @Param("toYm") Integer toYm,
            @Param("limit") int limit,
            /** 내가 담아 둔 단지. {@code onlyKeys} 일 때만 쓰인다. */
            @Param("keys") java.util.List<String> keys,
            /** true 면 bbox 대신 <b>이 단지들만</b> 고른다(보충 조회). */
            @Param("onlyKeys") boolean onlyKeys);

    // ── 단지(아파트) 단위 ────────────────────────────────────────────────
    // 단지 키는 apt_seq 이고 앞 5자리가 시군구 코드다. **인덱스가 없어 sgg_cd 를 반드시 함께**
    // 넘긴다(없으면 990만 건 전수 조회). 읍면동(umdNm)을 주면 더 좁아진다.

    /**
     * 전국 단지 이름 색인 — 검색창이 쓰는 원본. **전부 한 번에 읽는다.**
     *
     * <p>거래 표가 아니라 단지 표(`estate.apt_complex`, 44,616행)를 읽는다. 거래 표는 990만 행이고
     * `apt_seq` 에 인덱스가 없어 전국 이름 검색이 불가능하다. 단지 표는 좌표까지 들고 있어(98.8%)
     * 고른 단지로 지도를 바로 옮길 수 있다.
     *
     * <p>이름 부분검색은 인덱스를 못 타 전수 조회가 된다(실측 944ms). 그래서 키를 쳐 넣을 때마다
     * DB 를 때리지 않고 서비스가 메모리에 색인을 두고 찾는다(6시간 캐시).
     */
    List<Map<String, Object>> selectComplexNameIndex(@Param("type") String type);
    /** 지역 안의 단지 목록(거래 많은 순). 단지명 일부로 찾을 수 있다. */
    List<Map<String, Object>> selectComplexes(
            @Param("type") String type,
            @Param("sggCd") String sggCd,
            @Param("umdNm") String umdNm,
            @Param("keyword") String keyword,
            @Param("limit") int limit);

    /** 단지 기본 정보(이름·주소·준공연도·거래 기간). */
    Map<String, Object> selectComplexSummary(
            @Param("type") String type,
            @Param("sggCd") String sggCd, @Param("aptSeq") String aptSeq, @Param("umdNm") String umdNm);

    /** 평형별 요약(건수·평균·면적 범위 + 그 평형의 가장 최근 거래). 평형은 **전용면적** 기준. */
    List<Map<String, Object>> selectComplexAreas(
            @Param("type") String type,
            @Param("sggCd") String sggCd, @Param("aptSeq") String aptSeq, @Param("umdNm") String umdNm);

    /**
     * 매매 거래가 없는 단지의 기본 정보(전월세 표에서).
     *
     * <p>단지 표(44,616개) 중 3,053개는 전월세만 있다(2026-11-17 실측). 매매 표만 보면 그
     * 단지는 "없는 단지"가 되어 상세가 404 였다 — 전국 검색에서 고를 수 있게 되며 드러났다.
     */
    Map<String, Object> selectComplexRentSummary(
            @Param("type") String type,
            @Param("sggCd") String sggCd, @Param("aptSeq") String aptSeq, @Param("umdNm") String umdNm);

    /** 매매 거래가 없는 단지의 평형 목록(전월세 표에서). 키는 {@link #selectComplexAreas} 와 맞춘다. */
    List<Map<String, Object>> selectComplexRentAreas(
            @Param("type") String type,
            @Param("sggCd") String sggCd, @Param("aptSeq") String aptSeq, @Param("umdNm") String umdNm);

    /** 단지(평형) 월별 매매 추세. */
    List<Map<String, Object>> selectComplexMonthly(
            @Param("type") String type,
            @Param("sggCd") String sggCd,
            @Param("aptSeq") String aptSeq,
            @Param("umdNm") String umdNm,
            @Param("pyeong") Integer pyeong,
            @Param("fromYm") Integer fromYm,
            @Param("toYm") Integer toYm);

    /** 단지(평형) 월별 전월세. */
    List<Map<String, Object>> selectComplexRentMonthly(
            @Param("type") String type,
            @Param("sggCd") String sggCd,
            @Param("aptSeq") String aptSeq,
            @Param("umdNm") String umdNm,
            @Param("pyeong") Integer pyeong,
            @Param("fromYm") Integer fromYm,
            @Param("toYm") Integer toYm);

    /** 단지(평형) 최근 거래 목록. */
    List<Map<String, Object>> selectComplexTrades(
            @Param("type") String type,
            @Param("sggCd") String sggCd,
            @Param("aptSeq") String aptSeq,
            @Param("umdNm") String umdNm,
            @Param("pyeong") Integer pyeong,
            @Param("limit") int limit);

    /** 단지(평형) 전월세 거래 목록. */
    List<Map<String, Object>> selectComplexRentTrades(
            @Param("type") String type,
            @Param("sggCd") String sggCd,
            @Param("aptSeq") String aptSeq,
            @Param("umdNm") String umdNm,
            @Param("pyeong") Integer pyeong,
            @Param("limit") int limit);

    /** 지역별 평균 매매가 순위(거래 10건 이상인 지역만). */
    List<Map<String, Object>> selectTradeRanking(
            @Param("type") String type,
            @Param("sidoCd") String sidoCd,
            @Param("fromYm") Integer fromYm,
            @Param("toYm") Integer toYm,
            @Param("limit") int limit);
}
