package com.codingshuttle.distributed_lovable.api_gateway.filter;

import com.codingshuttle.distributed_lovable.api_gateway.error.ApiError;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.net.InetSocketAddress;
import java.util.Deque;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;

/**
 * Lightweight per-IP sliding-window rate limiter on high-cost public routes
 * (signup, AI streaming, preview deployment) to protect API & cluster quotas.
 */
@Component
@Slf4j
public class RateLimitFilter implements GlobalFilter, Ordered {

    private static final long WINDOW_MS = 60L * 60L * 1000L; // 1 hour
    private static final int MAX_SIGNUPS_PER_HOUR = 10;
    private static final int MAX_CHAT_PER_HOUR = 60;
    private static final int MAX_DEPLOYS_PER_HOUR = 30;
    private static final int MAX_TRACKED_KEYS = 5000;

    private final ConcurrentHashMap<String, Deque<Long>> requestWindows = new ConcurrentHashMap<>();
    private final ObjectMapper objectMapper = new ObjectMapper().registerModule(new JavaTimeModule());

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        ServerHttpRequest request = exchange.getRequest();
        if (request.getMethod() != HttpMethod.POST) {
            return chain.filter(exchange);
        }

        String path = request.getURI().getPath();
        String bucket = null;
        int limit = 0;

        if (path.equals("/api/v1/account/auth/signup")) {
            bucket = "signup";
            limit = MAX_SIGNUPS_PER_HOUR;
        } else if (path.equals("/api/v1/intelligence/chat/stream")) {
            bucket = "chat";
            limit = MAX_CHAT_PER_HOUR;
        } else if (path.startsWith("/api/v1/workspace/projects/") && path.endsWith("/deploy")) {
            bucket = "deploy";
            limit = MAX_DEPLOYS_PER_HOUR;
        }

        if (bucket == null) {
            return chain.filter(exchange);
        }

        String clientIp = extractClientIp(request);
        if (!allowRequest(bucket + ":" + clientIp, limit)) {
            log.warn("Rate limit exceeded for IP={} on path={}", clientIp, path);
            return sendRateLimitResponse(exchange);
        }

        return chain.filter(exchange);
    }

    private boolean allowRequest(String key, int maxRequests) {
        long now = System.currentTimeMillis();
        long cutoff = now - WINDOW_MS;

        if (requestWindows.size() > MAX_TRACKED_KEYS) {
            requestWindows.entrySet().removeIf(e -> {
                Deque<Long> q = e.getValue();
                while (!q.isEmpty() && q.peekFirst() < cutoff) {
                    q.pollFirst();
                }
                return q.isEmpty();
            });
        }

        Deque<Long> timestamps = requestWindows.computeIfAbsent(key, k -> new ConcurrentLinkedDeque<>());
        synchronized (timestamps) {
            while (!timestamps.isEmpty() && timestamps.peekFirst() < cutoff) {
                timestamps.pollFirst();
            }
            if (timestamps.size() >= maxRequests) {
                return false;
            }
            timestamps.addLast(now);
            return true;
        }
    }

    private String extractClientIp(ServerHttpRequest request) {
        String forwarded = request.getHeaders().getFirst("X-Forwarded-For");
        if (forwarded != null && !forwarded.isBlank()) {
            return forwarded.split(",")[0].trim();
        }
        InetSocketAddress remote = request.getRemoteAddress();
        return remote != null && remote.getAddress() != null ? remote.getAddress().getHostAddress() : "unknown";
    }

    private Mono<Void> sendRateLimitResponse(ServerWebExchange exchange) {
        exchange.getResponse().setStatusCode(HttpStatus.TOO_MANY_REQUESTS);
        exchange.getResponse().getHeaders().add("Content-Type", "application/json");
        ApiError apiError = new ApiError(HttpStatus.TOO_MANY_REQUESTS, "Too many requests. Please try again later.");
        try {
            byte[] bytes = objectMapper.writeValueAsBytes(apiError);
            DataBuffer buffer = exchange.getResponse().bufferFactory().wrap(bytes);
            return exchange.getResponse().writeWith(Mono.just(buffer));
        } catch (Exception e) {
            return exchange.getResponse().setComplete();
        }
    }

    @Override
    public int getOrder() {
        return -2;
    }
}
