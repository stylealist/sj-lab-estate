package com.sjlab.estate.integration;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.net.http.HttpTimeoutException;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 외부 연동 호출 기록(2026-12-23, 관리자 후보 3번 "외부 연동 상태").
 *
 * <p>TMAP · 카카오 · 공공데이터포털처럼 <b>키를 들고 밖을 부르는 곳</b>마다 오늘 몇 번 불렀고 몇 번
 * 실패했는지, 마지막으로 성공 · 실패한 때와 그 이유를 <b>서버 메모리</b>에 센다. 관리자 서버가
 * {@code GET <context>/internal/integrations} 로 서버마다 받아 합친다.
 *
 * <ul>
 *   <li><b>키 · 주소 · 응답 본문은 담지 않는다.</b> 이유는 정해 둔 코드({@code KEY_REJECTED} 등)와
 *       HTTP 상태 숫자뿐이다 — 주소나 오류 글에는 키가 섞일 수 있다.</li>
 *   <li>날짜는 한국 시간 자정에 넘어간다. 서버를 다시 띄우면 0 부터 다시 센다(받아들인 한계).</li>
 *   <li>모르는 이름으로 기록하면 조용히 버린다 — 시험에서 이 클래스 없이 만든 서비스도 그대로 돈다.</li>
 * </ul>
 *
 * <p><b>같은 클래스가 sj-lab-estate · sj-lab-authserver · mapservice-rest 에 복사돼 있다</b>(패키지만 다르다).
 * 응답 모양을 바꾸면 세 곳과 관리자 서버의 {@code IntegrationStatusService} 를 함께 고칠 것.
 */
@Component
public class IntegrationMeter {

    /** 응답 모양의 판. 관리자 서버가 모르는 판이면 그 서버만 건너뛴다. */
    public static final int FORMAT = 1;

    private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");

    /** 실패로 세는 이유 — 키 · 한도 · 설정 · 상대 서버 문제. */
    static final Set<String> FAIL_CODES =
            Set.of("KEY_REJECTED", "QUOTA_EXCEEDED", "CONFIG_ERROR", "UPSTREAM_ERROR", "TIMEOUT", "NETWORK_ERROR");

    /** 부르지 않은 것 — 우리 쪽 한도 · 설정 없음 · 범위 밖. 세지 않는다. */
    static final Set<String> SKIP_CODES =
            Set.of("DAILY_LIMIT", "USER_LIMIT", "NOT_CONFIGURED", "OUT_OF_AREA", "TOO_CLOSE");

    /** 이유 코드를 들고 다니는 예외. {@link #track} 이 이 코드로 성공 · 실패를 가른다. */
    public interface Coded {
        String code();
    }

    private final String service;
    private final long startedAt = System.currentTimeMillis();
    private final Map<String, Entry> entries = new ConcurrentHashMap<>();
    private final AtomicInteger order = new AtomicInteger();

    public IntegrationMeter(@Value("${spring.application.name:unknown}") String service) {
        this.service = service;
    }

    /** 스프링 밖(시험)에서 만든 서비스가 쓰는 빈 기록기. 등록하지 않았으니 기록은 모두 버려진다. */
    public static IntegrationMeter detached() {
        return new IntegrationMeter("detached");
    }

    /**
     * 연동 하나를 알린다. 같은 이름을 두 번 알리면 처음 것을 남긴다.
     *
     * @param dailyCap 우리 서버가 스스로 멈추는 하루 호출 수(없으면 null). 상대 서비스의 무료 한도가 아니다.
     */
    public void register(String id, String label, String vendor, String purpose,
            BooleanSupplier configured, Integer dailyCap) {
        entries.putIfAbsent(id, new Entry(id, label, vendor, purpose, configured, dailyCap, order.getAndIncrement()));
    }

    public static long start() {
        return System.nanoTime();
    }

    public void ok(String id, long startNanos) {
        record(id, startNanos, null, 0);
    }

    /**
     * 호출 한 번의 결과. {@code code} 가 null 이거나 실패 · 건너뜀 목록에 없으면(결과 없음 · 길 없음 ·
     * 아이디 틀림처럼 상대가 정상으로 답한 것) 성공으로 센다. 키가 살아 있는지 보려는 기록이기 때문이다.
     */
    public void record(String id, long startNanos, String code, int httpStatus) {
        Entry entry = entries.get(id);
        if (entry == null || (code != null && SKIP_CODES.contains(code))) {
            return;
        }
        long ms = Math.max(0, (System.nanoTime() - startNanos) / 1_000_000L);
        entry.add(code != null && FAIL_CODES.contains(code) ? code : null, httpStatus, ms);
    }

    /** 실패 한 번. HTTP 상태로 이유를 정한다(401 · 403 키, 429 한도, 5xx 상대 서버). */
    public void failStatus(String id, long startNanos, int httpStatus) {
        String code = codeOfStatus(httpStatus);
        record(id, startNanos, code == null ? "UPSTREAM_ERROR" : code, httpStatus);
    }

    /** 실패 한 번. 예외 종류로 이유를 정한다(시간 초과 · 연결 실패). */
    public void failException(String id, long startNanos, Throwable error) {
        record(id, startNanos, codeOf(error), 0);
    }

    /** 부르고 결과를 센다. 예외는 그대로 던진다. */
    public <T> T track(String id, Supplier<T> call) {
        long t0 = start();
        try {
            T result = call.get();
            ok(id, t0);
            return result;
        } catch (RuntimeException e) {
            record(id, t0, codeOf(e), 0);
            throw e;
        }
    }

    /** 키가 막혀 · 한도를 넘어 {@code untilMs} 까지 이 연동을 부르지 않기로 했다. */
    public void block(String id, long untilMs, String code) {
        Entry entry = entries.get(id);
        if (entry != null) {
            entry.block(untilMs, code);
        }
    }

    /** 오늘 자정(한국 시간) 다음 순간. 한도를 넘어 그날 쉬게 할 때 쓴다. */
    public static long nextMidnightMs() {
        return ZonedDateTime.now(SEOUL).toLocalDate().plusDays(1).atStartOfDay(SEOUL).toInstant().toEpochMilli();
    }

    public static String codeOfStatus(int status) {
        if (status == 401 || status == 403) return "KEY_REJECTED";
        if (status == 429) return "QUOTA_EXCEEDED";
        if (status >= 500) return "UPSTREAM_ERROR";
        return null;
    }

    public static String codeOf(Throwable error) {
        if (error instanceof Coded coded && coded.code() != null) {
            return coded.code();
        }
        for (Throwable t = error; t != null; t = t.getCause()) {
            if (t instanceof SocketTimeoutException || t instanceof HttpTimeoutException) return "TIMEOUT";
        }
        for (Throwable t = error; t != null; t = t.getCause()) {
            if (t instanceof IOException) return "NETWORK_ERROR";
        }
        return "UPSTREAM_ERROR";
    }

    /** 관리자 서버가 읽는 모양. 시각은 epoch ms(없으면 null)다. */
    public Map<String, Object> snapshot() {
        LocalDate today = LocalDate.now(SEOUL);
        long now = System.currentTimeMillis();
        List<Entry> list = new ArrayList<>(entries.values());
        list.sort(Comparator.comparingInt(e -> e.order));
        List<Map<String, Object>> providers = new ArrayList<>();
        for (Entry entry : list) {
            providers.add(entry.view(today, now));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("format", FORMAT);
        out.put("service", service);
        out.put("started_ms", startedAt);
        out.put("now_ms", now);
        out.put("day", today.toString());
        out.put("providers", providers);
        return out;
    }

    private static final class Entry {
        final String id;
        final String label;
        final String vendor;
        final String purpose;
        final BooleanSupplier configured;
        final Integer dailyCap;
        final int order;

        LocalDate day = LocalDate.now(SEOUL);
        int calls;
        int ok;
        int fail;
        long sumMs;
        final Map<String, Integer> errors = new TreeMap<>();
        long callsTotal;
        long failTotal;
        long lastCallAt;
        long lastOkAt;
        long lastErrorAt;
        String lastErrorCode;
        int lastHttpStatus;
        long blockedUntil;
        String blockedCode;

        Entry(String id, String label, String vendor, String purpose, BooleanSupplier configured,
                Integer dailyCap, int order) {
            this.id = id;
            this.label = label;
            this.vendor = vendor;
            this.purpose = purpose;
            this.configured = configured;
            this.dailyCap = dailyCap;
            this.order = order;
        }

        private void roll(LocalDate today) {
            if (!today.equals(day)) {
                day = today;
                calls = 0;
                ok = 0;
                fail = 0;
                sumMs = 0;
                errors.clear();
            }
        }

        synchronized void add(String failCode, int httpStatus, long ms) {
            roll(LocalDate.now(SEOUL));
            long now = System.currentTimeMillis();
            calls++;
            callsTotal++;
            sumMs += ms;
            lastCallAt = now;
            if (failCode == null) {
                ok++;
                lastOkAt = now;
            } else {
                fail++;
                failTotal++;
                lastErrorAt = now;
                lastErrorCode = failCode;
                lastHttpStatus = httpStatus;
                errors.merge(failCode, 1, Integer::sum);
            }
        }

        synchronized void block(long untilMs, String code) {
            if (untilMs > blockedUntil) {
                blockedUntil = untilMs;
                blockedCode = code;
            }
        }

        synchronized Map<String, Object> view(LocalDate today, long now) {
            roll(today);
            boolean on;
            try {
                on = configured == null || configured.getAsBoolean();
            } catch (RuntimeException e) {
                on = false;
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id);
            m.put("label", label);
            m.put("vendor", vendor);
            m.put("purpose", purpose);
            m.put("configured", on);
            m.put("daily_cap", dailyCap);
            m.put("calls_today", calls);
            m.put("ok_today", ok);
            m.put("fail_today", fail);
            m.put("sum_ms_today", sumMs);
            m.put("errors_today", new LinkedHashMap<>(errors));
            m.put("calls_total", callsTotal);
            m.put("fail_total", failTotal);
            m.put("last_call_ms", lastCallAt == 0 ? null : lastCallAt);
            m.put("last_ok_ms", lastOkAt == 0 ? null : lastOkAt);
            m.put("last_error_ms", lastErrorAt == 0 ? null : lastErrorAt);
            m.put("last_error_code", lastErrorCode);
            m.put("last_http_status", lastHttpStatus == 0 ? null : lastHttpStatus);
            boolean blocked = blockedUntil > now;
            m.put("blocked_until_ms", blocked ? blockedUntil : null);
            m.put("blocked_code", blocked ? blockedCode : null);
            return m;
        }
    }
}
