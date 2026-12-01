package com.ekyc.api;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * Deployable #1 of 3 — the HTTP API.
 *
 * <p>Serves three audiences from one process:
 * <ul>
 *   <li>the bank, over the bank-facing API (task 4.x);</li>
 *   <li>the end customer, over the hosted customer-journey API (task 8.x);</li>
 *   <li>the bank's own staff, over the admin console API (task 9.x).</li>
 * </ul>
 *
 * <p>Anything asynchronous — outbox publishing, projections, notifications, webhook delivery —
 * belongs to {@code ekyc-worker}, not here. If you find yourself wanting to add a background
 * thread to this class, it belongs in the worker instead.
 */
@SpringBootApplication
public class EkycApiApplication {

    public static void main(String[] args) {
        SpringApplication.run(EkycApiApplication.class, args);
    }
}
