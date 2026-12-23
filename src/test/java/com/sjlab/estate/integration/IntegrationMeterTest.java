package com.sjlab.estate.integration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.SocketTimeoutException;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class IntegrationMeterTest {

    static class CodedError extends RuntimeException implements IntegrationMeter.Coded {
        private final String code;

        CodedError(String code) {
            this.code = code;
        }

        @Override
        public String code() {
            return code;
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> provider(IntegrationMeter meter, String id) {
        for (Map<String, Object> p : (List<Map<String, Object>>) meter.snapshot().get("providers")) {
            if (id.equals(p.get("id"))) return p;
        }
        throw new AssertionError("없음: " + id);
    }

    @Test
    void countsOkFailAndSkips() {
        IntegrationMeter meter = new IntegrationMeter("sj-lab-estate");
        meter.register("x", "X", "vendor", "purpose", () -> true, 900);

        assertEquals("a", meter.track("x", () -> "a"));
        // 상대가 정상으로 답한 "길 없음" 은 성공으로 센다
        assertThrows(CodedError.class, () -> meter.track("x", () -> { throw new CodedError("NO_ROUTE"); }));
        assertThrows(CodedError.class, () -> meter.track("x", () -> { throw new CodedError("KEY_REJECTED"); }));
        // 우리 한도에 걸린 것은 부르지 않은 것이라 세지 않는다
        assertThrows(CodedError.class, () -> meter.track("x", () -> { throw new CodedError("DAILY_LIMIT"); }));

        Map<String, Object> p = provider(meter, "x");
        assertEquals(3, p.get("calls_today"));
        assertEquals(2, p.get("ok_today"));
        assertEquals(1, p.get("fail_today"));
        assertEquals("KEY_REJECTED", p.get("last_error_code"));
        assertEquals(Map.of("KEY_REJECTED", 1), p.get("errors_today"));
        assertEquals(900, p.get("daily_cap"));
        assertTrue((Boolean) p.get("configured"));
        assertNotNull(p.get("last_ok_ms"));
        assertNotNull(p.get("last_error_ms"));
    }

    @Test
    void classifiesHttpStatusAndExceptions() {
        assertEquals("KEY_REJECTED", IntegrationMeter.codeOfStatus(401));
        assertEquals("KEY_REJECTED", IntegrationMeter.codeOfStatus(403));
        assertEquals("QUOTA_EXCEEDED", IntegrationMeter.codeOfStatus(429));
        assertEquals("UPSTREAM_ERROR", IntegrationMeter.codeOfStatus(502));
        assertNull(IntegrationMeter.codeOfStatus(400));
        assertEquals("TIMEOUT", IntegrationMeter.codeOf(new RuntimeException(new SocketTimeoutException("x"))));
        assertEquals("NETWORK_ERROR", IntegrationMeter.codeOf(new RuntimeException(new java.net.ConnectException("x"))));
        assertEquals("UPSTREAM_ERROR", IntegrationMeter.codeOf(new IllegalStateException("x")));
    }

    @Test
    void unknownIdIsIgnoredAndBlockShows() {
        IntegrationMeter meter = new IntegrationMeter("svc");
        meter.ok("nobody", IntegrationMeter.start());
        meter.register("y", "Y", "v", "p", () -> false, null);
        meter.block("y", System.currentTimeMillis() + 60_000, "KEY_REJECTED");
        Map<String, Object> p = provider(meter, "y");
        assertFalse((Boolean) p.get("configured"));
        assertEquals("KEY_REJECTED", p.get("blocked_code"));
        assertNotNull(p.get("blocked_until_ms"));
        assertEquals(0, p.get("calls_today"));
        assertEquals(1, meter.snapshot().get("format"));
    }

    @Test
    void snapshotHasNoSecretsShape() {
        IntegrationMeter meter = new IntegrationMeter("svc");
        meter.register("z", "Z", "v", "p", () -> true, null);
        meter.failStatus("z", IntegrationMeter.start(), 403);
        Map<String, Object> p = provider(meter, "z");
        assertEquals(403, p.get("last_http_status"));
        // 정해 둔 칸만 — 주소 · 본문 · 키 칸은 없다
        assertFalse(p.containsKey("url"));
        assertFalse(p.containsKey("message"));
    }
}
