package com.tomato.live.common;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.function.Supplier;

/** Explicit transactions with a small retry on deadlock / lock failure. */
@Component
public class Tx {
    private static final Logger log = LoggerFactory.getLogger(Tx.class);
    private final TransactionTemplate template;

    public Tx(PlatformTransactionManager tm) {
        this.template = new TransactionTemplate(tm);
    }

    public <T> T run(Supplier<T> work) {
        int attempt = 0;
        while (true) {
            try {
                return template.execute(status -> work.get());
            } catch (PessimisticLockingFailureException e) {
                if (++attempt >= 4) throw e;
                log.warn("Retrying transaction after lock failure (attempt {}): {}", attempt, e.getMessage());
                sleep(15L * attempt);
            }
        }
    }

    public void runVoid(Runnable work) {
        run(() -> { work.run(); return null; });
    }

    /** Run after the current transaction commits (or immediately when there is none). */
    public static void afterCommit(Runnable r) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void afterCommit() { safe(r); }
            });
        } else {
            safe(r);
        }
    }

    private static void safe(Runnable r) {
        try { r.run(); } catch (Exception e) { log.warn("after-commit hook failed: {}", e.toString()); }
    }

    private static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
    }
}
