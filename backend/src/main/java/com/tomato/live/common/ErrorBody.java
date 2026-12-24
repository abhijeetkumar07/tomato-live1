package com.tomato.live.common;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.MDC;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** The one error format: {"error": {"code", "message", "details", "request_id"}}. */
public final class ErrorBody {
    private ErrorBody() {}

    public static Map<String, Object> of(String code, String message, Object details) {
        Map<String, Object> err = new LinkedHashMap<>();
        err.put("code", code);
        err.put("message", message);
        err.put("details", details == null ? List.of() : details);
        err.put("request_id", MDC.get(RequestIdFilter.MDC_KEY));
        return Map.of("error", err);
    }

    /** Used by filters and security handlers that run outside Spring MVC. */
    public static void write(HttpServletResponse response, ObjectMapper mapper, int status,
                             String code, String message) throws IOException {
        if (response.isCommitted()) return;
        response.setStatus(status);
        response.setContentType("application/json");
        response.setCharacterEncoding("UTF-8");
        mapper.writeValue(response.getOutputStream(), of(code, message, List.of()));
    }
}
