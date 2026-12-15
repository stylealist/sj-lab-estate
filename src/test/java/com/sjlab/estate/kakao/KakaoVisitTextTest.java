package com.sjlab.estate.kakao;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 임장 날 카카오톡 쪽지의 본문 검사.
 *
 * <p>이 글은 사람이 받는 유일한 결과물인데 보내 봐야만 보인다. 카카오톡은 한 번 가면
 * 취소할 수 없어 글 만드는 부분만 따로 검사한다.
 */
class KakaoVisitTextTest {

    @Test
    @DisplayName("단지 이름, 시각, 가서 볼 것을 적는다")
    void withTimeAndMemo() {
        String text = KakaoNotifyService.visitText(
                List.of(Map.of(
                        "apt_nm", "은마",
                        "apt_seq", "11680-218",
                        "plan_time", "14:30",
                        "memo", "관리사무소에 주차 물어보기")),
                1);

        assertThat(text).startsWith("📅 오늘 임장");
        assertThat(text).contains("은마 14:30");
        assertThat(text).contains("관리사무소에 주차 물어보기");
    }

    @Test
    @DisplayName("시각이 없으면 이름만 적는다")
    void withoutTime() {
        String text = KakaoNotifyService.visitText(
                List.of(Map.of("apt_nm", "은마", "apt_seq", "11680-218")),
                1);

        assertThat(text).contains("은마");
        assertThat(text).doesNotContain("14:");
        assertThat(text).doesNotContain("null");
    }

    @Test
    @DisplayName("이름이 없으면 단지 키를 적고, 넘친 곳은 외 N곳으로 적는다")
    void missingNameAndRest() {
        String text = KakaoNotifyService.visitText(
                List.of(Map.of("apt_seq", "11680-218")),
                3);

        assertThat(text).contains("11680-218");
        assertThat(text).contains("외 2곳");
    }

    @Test
    @DisplayName("가서 볼 것이 길면 80자에서 자른다")
    void longMemo() {
        String memo = "가".repeat(90);
        String text = KakaoNotifyService.visitText(
                List.of(Map.of("apt_nm", "은마", "apt_seq", "11680-218", "memo", memo)),
                1);

        assertThat(text).contains("…");
        assertThat(text).doesNotContain(memo);
    }
}
