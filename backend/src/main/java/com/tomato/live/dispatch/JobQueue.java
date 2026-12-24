package com.tomato.live.dispatch;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Map;

/**
 * Durable job queue in Postgres. enqueue() joins the caller's transaction, so a job exists
 * if and only if the state change that created it committed (transactional outbox).
 */
@Component
public class JobQueue {
    public static final String DISPATCH_ORDER = "DISPATCH_ORDER";
    public static final String OFFER_TIMEOUT = "OFFER_TIMEOUT";

    private final JdbcClient db;
    private final ObjectMapper mapper;

    public JobQueue(JdbcClient db, ObjectMapper mapper) {
        this.db = db;
        this.mapper = mapper;
    }

    public void enqueue(String type, Map<String, Object> payload, Instant runAt) {
        try {
            db.sql("INSERT INTO jobs(type, payload, run_at) VALUES (:t, CAST(:p AS jsonb), :r)")
                    .param("t", type)
                    .param("p", mapper.writeValueAsString(payload))
                    .param("r", Timestamp.from(runAt))
                    .update();
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    public void enqueueNow(String type, Map<String, Object> payload) {
        try {
            db.sql("INSERT INTO jobs(type, payload, run_at) VALUES (:t, CAST(:p AS jsonb), now())")
                    .param("t", type)
                    .param("p", mapper.writeValueAsString(payload))
                    .update();
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }
}
