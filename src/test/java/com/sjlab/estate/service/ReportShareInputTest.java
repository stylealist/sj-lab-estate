package com.sjlab.estate.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.sjlab.estate.controller.EstateController;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** 보고서 공유(2026-12-30)가 화면이 보낸 단지 목록 · 제목을 어떻게 받는지. */
class ReportShareInputTest {

    @Test
    void 같은_단지는_한_번만_담고_머리말_글만_남긴다() {
        List<Map<String, Object>> items = ReportShareService.readItems(Map.of("items", List.of(
                Map.of("apt_seq", "11680-218", "apt_nm", "은마", "umd_nm", "대치동", "secret", "x"),
                Map.of("apt_seq", "11680-218", "apt_nm", "은마"),
                Map.of("apt_seq", "11680-4370", "apt_nm", "래미안대치팰리스", "build_year", 2015))));
        assertEquals(2, items.size());
        assertEquals("은마", items.get(0).get("apt_nm"));
        assertFalse(items.get(0).containsKey("secret"));
        assertEquals("2015", items.get(1).get("build_year"));
    }

    @Test
    void 단지가_없거나_다섯_곳이면_거절한다() {
        assertThrows(EstateController.BadRequestException.class,
                () -> ReportShareService.readItems(Map.of("items", List.of())));
        assertThrows(EstateController.BadRequestException.class,
                () -> ReportShareService.readItems(Map.of()));
        assertThrows(EstateController.BadRequestException.class,
                () -> ReportShareService.readItems(Map.of("items", List.of(
                        Map.of("apt_seq", "11680-1"), Map.of("apt_seq", "11680-2"), Map.of("apt_seq", "11680-3"),
                        Map.of("apt_seq", "11680-4"), Map.of("apt_seq", "11680-5")))));
    }

    @Test
    void 단지_키가_이상하면_거절한다() {
        assertThrows(EstateController.BadRequestException.class,
                () -> ReportShareService.readItems(Map.of("items", List.of(Map.of("apt_seq", "../../x")))));
    }

    @Test
    void 제목은_비우면_없음이고_길면_거절한다() {
        assertNull(ReportShareService.readTitle(Map.of("title", "  ")));
        assertEquals("주말 임장", ReportShareService.readTitle(Map.of("title", " 주말 임장 ")));
        assertThrows(EstateController.BadRequestException.class,
                () -> ReportShareService.readTitle(Map.of("title", "가".repeat(101))));
    }
}
