package com.sjlab.estate.integration;

import java.util.Map;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/**
 * 외부 연동 호출 기록을 관리자 서버에 넘긴다(2026-12-23).
 *
 * <p><b>관리자 서버만 부른다.</b> 관리자 서버는 Eureka 로 이 서버를 직접 찾아 부른다. 밖에서 닿지 않게 두 겹으로 막는다.
 * <ol>
 *   <li>게이트웨이가 {@code /&#42;/internal/**} 를 맨 앞 라우트에서 404 로 막는다.</li>
 *   <li>게이트웨이를 거쳐 온 요청이면 여기서도 404 다. 게이트웨이는 모든 요청에 {@code X-Sj-Lab-Gateway} 를 붙인다
 *       ({@code default-filters}). {@code /estate/./internal/...} 처럼 게이트웨이 경로 규칙을 비껴간 주소를 톰캣이
 *       정리해 이리로 보내는 경우를 막는다. {@code X-Forwarded-*} 로 가리지 않는 까닭은 이 서버의
 *       {@code forward-headers-strategy: framework} 가 그 헤더를 컨트롤러에 닿기 전에 지우기 때문이다(2026-12-23 확인).</li>
 * </ol>
 * 키 · 주소 · 사람 정보는 들어 있지 않다.
 *
 * <p>같은 클래스가 sj-lab-estate · sj-lab-authserver · mapservice-rest 에 복사돼 있다(패키지만 다르다).
 */
@RestController
public class IntegrationController {

    private final IntegrationMeter meter;

    public IntegrationController(IntegrationMeter meter) {
        this.meter = meter;
    }

    @GetMapping("/internal/integrations")
    public ResponseEntity<Map<String, Object>> integrations(@RequestHeader HttpHeaders headers) {
        if (cameThroughProxy(headers)) {
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(meter.snapshot());
    }

    /** 게이트웨이가 모든 요청에 붙이는 표식(sj-lab-apigateway application.yml 의 default-filters). */
    static final String GATEWAY_HEADER = "X-Sj-Lab-Gateway";

    static boolean cameThroughProxy(HttpHeaders headers) {
        return headers.containsKey(GATEWAY_HEADER);
    }
}
