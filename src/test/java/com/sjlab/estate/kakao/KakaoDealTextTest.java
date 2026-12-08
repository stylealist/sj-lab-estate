package com.sjlab.estate.kakao;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 새 거래 카카오톡 쪽지의 <b>본문</b> 검사(2026-12-08).
 *
 * <p>이 글은 사람이 받는 유일한 결과물인데 <b>보내 봐야만 보인다</b> — 카카오톡은 한 번 가면
 * 취소할 수 없어 "일단 보내 보고 고치기" 가 안 된다. 그래서 글 만드는 부분만 따로 검사한다.
 */
class KakaoDealTextTest {

    private static Map<String, Object> row(
            String aptNm, long tradeYmd, long tradeAmount, long tradePyeong,
            long rentYmd, long rentAmount, long rentPyeong, long rentMonthly) {
        return Map.of(
                "apt_nm", aptNm,
                "apt_seq", "11680-0000",
                "trade_ymd", tradeYmd,
                "trade_amount", tradeAmount,
                "trade_pyeong", tradePyeong,
                "rent_ymd", rentYmd,
                "rent_amount", rentAmount,
                "rent_pyeong", rentPyeong,
                "rent_monthly", rentMonthly);
    }

    @Test
    @DisplayName("매매가 더 최근이면 매매로 적는다")
    void tradeWins() {
        String text = KakaoNotifyService.dealText(
                List.of(row("은마", 20261120L, 340000L, 34L, 20261009L, 20000L, 31L, 165L)), 1);

        assertThat(text).contains("은마 34평 매매 34억 · 2026-11-20");
        assertThat(text).doesNotContain("전세");
        assertThat(text).doesNotContain("외 ");
    }

    @Test
    @DisplayName("전월세가 더 최근이면 전세·월세를 가려 적는다")
    void rentWins() {
        String jeonse = KakaoNotifyService.dealText(
                List.of(row("도곡렉슬", 20261113L, 307000L, 24L, 20261128L, 180000L, 34L, 0L)), 1);
        assertThat(jeonse).contains("도곡렉슬 34평 전세 18억 · 2026-11-28");

        // **월세는 "보증금/월세" 로 붙여 적는다** — 보증금만 적으면 월세 거래가 싸 보인다.
        String wolse = KakaoNotifyService.dealText(
                List.of(row("삼성동힐스테이트", 20261002L, 340000L, 34L, 20261202L, 3000L, 34L, 196L)), 1);
        assertThat(wolse).contains("삼성동힐스테이트 34평 월세 3,000만/196만 · 2026-12-02");
    }

    @Test
    @DisplayName("담지 못한 단지는 '외 N곳' 으로 밝힌다")
    void showsRest() {
        String text = KakaoNotifyService.dealText(
                List.of(row("반포자이", 20261107L, 353000L, 24L, 0L, 0L, 0L, 0L)), 4);

        // 조용히 자르면 "분명 더 있었는데" 가 된다.
        assertThat(text).contains("외 3곳");
    }

    @Test
    @DisplayName("이름이 비면 단지 키라도 적는다(빈 줄을 보내지 않는다)")
    void fallsBackToKey() {
        String text = KakaoNotifyService.dealText(
                List.of(row("", 20261107L, 353000L, 0L, 0L, 0L, 0L, 0L)), 1);

        assertThat(text).contains("11680-0000");
    }
}
