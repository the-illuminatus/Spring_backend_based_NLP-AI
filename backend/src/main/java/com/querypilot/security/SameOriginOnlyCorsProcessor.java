package com.querypilot.security;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.http.server.ServletServerHttpResponse;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsUtils;
import org.springframework.web.cors.DefaultCorsProcessor;

import java.io.IOException;
import java.util.Collection;
import java.util.List;

/**
 * CORS processor for QueryPilot's same-origin policy (see {@code docs/architecture/cors-policy.md}).
 * <p>
 * When no CORS configuration matches the request (the normal case: the API registers none), it
 * applies the behaviour Boot 3.2.4 had (Spring Framework 6.1 {@link DefaultCorsProcessor}):
 * <ul>
 *   <li>always adds {@code Vary: Origin, Access-Control-Request-Method,
 *       Access-Control-Request-Headers} (P2);</li>
 *   <li>rejects a cross-origin preflight with {@code 403 Invalid CORS request} (P3);</li>
 *   <li>lets every other request through unchanged and grants no {@code Access-Control-*}
 *       header (P1, P4, P5).</li>
 * </ul>
 * Spring Framework 7 changed {@code DefaultCorsProcessor} to skip all of this when no
 * configuration matches (no {@code Vary}, preflight not rejected), hence this class. If an explicit
 * allow-list mapping is ever registered, its requests get Spring's standard processing.
 */
public class SameOriginOnlyCorsProcessor extends DefaultCorsProcessor {

    private static final List<String> VARY_ON = List.of(HttpHeaders.ORIGIN,
            HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, HttpHeaders.ACCESS_CONTROL_REQUEST_HEADERS);

    @Override
    public boolean processRequest(CorsConfiguration config, HttpServletRequest request, HttpServletResponse response)
            throws IOException {
        if (config != null) {
            return super.processRequest(config, request, response);
        }
        Collection<String> vary = response.getHeaders(HttpHeaders.VARY);
        for (String header : VARY_ON) {
            if (!vary.contains(header)) {
                response.addHeader(HttpHeaders.VARY, header);
            }
        }
        if (!isCrossOrigin(request)) {
            return true;
        }
        if (CorsUtils.isPreFlightRequest(request)) {
            rejectRequest(new ServletServerHttpResponse(response));
            return false;
        }
        return true;
    }

    /** A malformed Origin is treated as cross-origin, so a preflight carrying it is rejected. */
    private static boolean isCrossOrigin(HttpServletRequest request) {
        try {
            return CorsUtils.isCorsRequest(request);
        } catch (IllegalArgumentException ex) {
            return true;
        }
    }
}
