package com.tomato.live.ratelimit;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.live.auth.Principal;
import com.tomato.live.common.AppProperties;
import com.tomato.live.common.ErrorBody;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.time.Duration;

/**
 * Bonus: fixed-window rate limits in Redis (shared across instances), keyed by the authenticated actor.
 * Eval hooks and the payment webhook are never limited.
 */
@Configuration
public class RateLimitInterceptor implements HandlerInterceptor, WebMvcConfigurer {
    private final StringRedisTemplate redis;
    private final AppProperties.RateLimit cfg;
    private final ObjectMapper mapper;

    public RateLimitInterceptor(StringRedisTemplate redis, AppProperties props, ObjectMapper mapper) {
        this.redis = redis;
        this.cfg = props.ratelimit();
        this.mapper = mapper;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(this).addPathPatterns("/api/**")
                .excludePathPatterns("/api/eval/**", "/api/payments/webhook");
    }

    @Override
    public boolean preHandle(HttpServletRequest req, HttpServletResponse res, Object handler) throws Exception {
        if (!cfg.enabled() || req.getDispatcherType() != jakarta.servlet.DispatcherType.REQUEST) return true;
        String path = req.getRequestURI();
        String method = req.getMethod();
        String bucket;
        int limit;
        if ("POST".equals(method) && path.equals("/api/orders")) {
            bucket = "orders"; limit = cfg.ordersPerMinute();
        } else if ("POST".equals(method) && path.equals("/api/support/ask")) {
            bucket = "support"; limit = cfg.supportPerMinute();
        } else if ("POST".equals(method) && path.endsWith("/location")) {
            bucket = "location"; limit = cfg.locationPerMinute();
        } else {
            return true;
        }
        Principal p = Principal.currentOrNull();
        String who = p != null ? p.id().toString() : req.getRemoteAddr();
        long window = System.currentTimeMillis() / 60_000;
        String key = "rl:" + bucket + ":" + who + ":" + window;
        Long n = redis.opsForValue().increment(key);
        if (n != null && n == 1) redis.expire(key, Duration.ofSeconds(70));
        long remaining = Math.max(0, limit - (n == null ? 0 : n));
        res.setHeader("X-RateLimit-Limit", Integer.toString(limit));
        res.setHeader("X-RateLimit-Remaining", Long.toString(remaining));
        if (n != null && n > limit) {
            long retry = 60 - (System.currentTimeMillis() / 1000) % 60;
            res.setHeader("Retry-After", Long.toString(retry));
            ErrorBody.write(res, mapper, 429, "RATE_LIMITED", "Too many requests; retry in " + retry + " s");
            return false;
        }
        return true;
    }
}
