package com.tomato.live.dispatch;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.live.common.AppProperties;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Queue consumer. Claims due jobs with FOR UPDATE SKIP LOCKED, so any number of app instances can run
 * workers without two of them taking the same job. A claimed job carries a 30 s lease (locked_until);
 * if a worker dies mid-job, the lease expires and another worker retries it. Handlers are idempotent.
 */
@Component
public class JobWorker {
    private static final Logger log = LoggerFactory.getLogger(JobWorker.class);
    private static final int MAX_ATTEMPTS = 6;

    private final JdbcClient db;
    private final ObjectMapper mapper;
    private final DispatchService dispatch;
    private final int batch;
    private final ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();

    public final AtomicLong processed = new AtomicLong();
    public final AtomicLong failed = new AtomicLong();

    private final boolean enabled;

    public JobWorker(JdbcClient db, ObjectMapper mapper, DispatchService dispatch, AppProperties props,
                     @org.springframework.beans.factory.annotation.Value("${app.dispatch.worker-enabled:true}") boolean enabled) {
        this.enabled = enabled;
        this.db = db;
        this.mapper = mapper;
        this.dispatch = dispatch;
        this.batch = props.dispatch().workerBatch();
    }

    record Job(long id, String type, String payload, int attempts) {}

    @Scheduled(fixedDelayString = "${app.dispatch.worker-poll-ms:100}", initialDelay = 1000)
    public void poll() {
        if (!enabled) return;
        drain();
    }

    /** Claims and runs one batch of due jobs. Returns how many were claimed. */
    public int drain() {
        List<Job> claimed;
        try {
            claimed = db.sql("""
                    UPDATE jobs SET status = 'RUNNING', locked_until = now() + interval '30 seconds', attempts = attempts + 1
                    WHERE id IN (
                        SELECT id FROM jobs
                        WHERE (status = 'QUEUED' AND run_at <= now()) OR (status = 'RUNNING' AND locked_until < now())
                        ORDER BY run_at
                        LIMIT :n
                        FOR UPDATE SKIP LOCKED)
                    RETURNING id, type, payload::text AS payload, attempts""")
                    .param("n", batch)
                    .query((rs, n) -> new Job(rs.getLong("id"), rs.getString("type"), rs.getString("payload"), rs.getInt("attempts")))
                    .list();
        } catch (Exception e) {
            log.warn("job claim failed: {}", e.toString());
            return 0;
        }
        if (claimed.isEmpty()) return 0;

        // Offer timeouts first, so freed riders are visible to the dispatches in the same batch.
        List<Callable<Void>> timeouts = new ArrayList<>();
        List<Callable<Void>> others = new ArrayList<>();
        for (Job j : claimed) {
            Callable<Void> task = () -> { run(j); return null; };
            if (JobQueue.OFFER_TIMEOUT.equals(j.type())) timeouts.add(task);
            else others.add(task);
        }
        try {
            if (!timeouts.isEmpty()) pool.invokeAll(timeouts);
            if (!others.isEmpty()) pool.invokeAll(others);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return claimed.size();
    }

    private void run(Job j) {
        try {
            JsonNode p = mapper.readTree(j.payload());
            switch (j.type()) {
                case JobQueue.DISPATCH_ORDER -> dispatch.dispatch(UUID.fromString(p.get("order_id").asText()));
                case JobQueue.OFFER_TIMEOUT -> dispatch.expire(UUID.fromString(p.get("offer_id").asText()));
                default -> log.warn("Unknown job type {}", j.type());
            }
            db.sql("DELETE FROM jobs WHERE id = :id").param("id", j.id()).update();
            processed.incrementAndGet();
        } catch (Exception e) {
            failed.incrementAndGet();
            boolean dead = j.attempts() >= MAX_ATTEMPTS;
            log.warn("Job {} {} failed (attempt {}): {}", j.id(), j.type(), j.attempts(), e.toString());
            db.sql("""
                    UPDATE jobs SET status = :s, run_at = now() + make_interval(secs => :backoff),
                           locked_until = NULL, last_error = :err WHERE id = :id""")
                    .param("s", dead ? "DEAD" : "QUEUED")
                    .param("backoff", Math.min(30, (1 << Math.min(j.attempts(), 5)) / 2.0))
                    .param("err", e.toString().substring(0, Math.min(500, e.toString().length())))
                    .param("id", j.id())
                    .update();
        }
    }

    @PreDestroy
    void stop() {
        pool.shutdown();
    }
}
