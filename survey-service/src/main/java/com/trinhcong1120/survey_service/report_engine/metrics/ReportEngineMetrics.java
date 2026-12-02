package com.trinhcong1120.survey_service.report_engine.metrics;

import com.trinhcong1120.survey_service.report_engine.config.ReportEngineProperties;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Phase 6 Observability: Micrometer metrics + PII-safe Slow Query Logging + HikariCP pool stats.
 * Never logs raw filter values or answer text.
 */
@Component
public class ReportEngineMetrics {

  private static final Logger log = LoggerFactory.getLogger(ReportEngineMetrics.class);
  private static final int MAX_SLOW_QUERY_HISTORY = 20;

  public record SlowQueryRecord(
      String timestamp,
      String endpoint,
      String surveyId,
      String widgetId,
      long durationMs,
      long totalFiltered,
      int groupCount,
      boolean previewMode
  ) {}

  public record EngineMetricsSnapshot(
      long totalRequests,
      long cacheHits,
      long cacheMisses,
      long coalescedHits,
      double cacheHitRate,
      long errorCount,
      long slowQueryCount,
      long slowQueryThresholdMs,
      int activeInFlight,
      int availableConcurrencySlots,
      long cacheEstimatedSize,
      int hikariActiveConnections,
      int hikariIdleConnections,
      int hikariTotalConnections,
      int hikariThreadsAwaiting,
      List<SlowQueryRecord> recentSlowQueries
  ) {}

  private final MeterRegistry meterRegistry;
  private final ReportEngineProperties properties;
  private final DataSource dataSource;

  private final AtomicLong cacheHits = new AtomicLong(0);
  private final AtomicLong cacheMisses = new AtomicLong(0);
  private final AtomicLong coalescedHits = new AtomicLong(0);
  private final AtomicLong errorCount = new AtomicLong(0);
  private final AtomicLong slowQueryCount = new AtomicLong(0);
  private final ConcurrentLinkedDeque<SlowQueryRecord> recentSlowQueries = new ConcurrentLinkedDeque<>();

  @Autowired
  public ReportEngineMetrics(
      @Autowired(required = false) MeterRegistry meterRegistry,
      ReportEngineProperties properties,
      @Autowired(required = false) DataSource dataSource) {
    this.meterRegistry = meterRegistry != null ? meterRegistry : new SimpleMeterRegistry();
    this.properties = properties != null ? properties : new ReportEngineProperties();
    this.dataSource = dataSource;
  }

  public void recordCacheHit() {
    cacheHits.incrementAndGet();
    Counter.builder("report_engine_cache_requests")
        .tag("result", "hit")
        .register(meterRegistry)
        .increment();
  }

  public void recordCacheMiss() {
    cacheMisses.incrementAndGet();
    Counter.builder("report_engine_cache_requests")
        .tag("result", "miss")
        .register(meterRegistry)
        .increment();
  }

  public void recordSingleFlightCoalesced() {
    coalescedHits.incrementAndGet();
    Counter.builder("report_engine_cache_requests")
        .tag("result", "coalesced")
        .register(meterRegistry)
        .increment();
  }

  public void recordError(String errorCode) {
    errorCount.incrementAndGet();
    Counter.builder("report_engine_query_errors")
        .tag("error_code", errorCode != null ? errorCode : "UNKNOWN")
        .register(meterRegistry)
        .increment();
  }

  public void recordQueryExecution(
      String endpoint,
      UUID surveyId,
      String widgetId,
      long durationMs,
      long totalFiltered,
      int groupCount,
      boolean cacheHit,
      boolean previewMode,
      String status) {
    Timer.builder("report_engine_query_duration")
        .tag("endpoint", endpoint != null ? endpoint : "unknown")
        .tag("cache_hit", String.valueOf(cacheHit))
        .tag("preview_mode", String.valueOf(previewMode))
        .tag("status", status != null ? status : "success")
        .register(meterRegistry)
        .record(Math.max(0L, durationMs), TimeUnit.MILLISECONDS);

    long threshold = Math.max(1L, properties.getSlowQueryThresholdMs());
    if (!cacheHit && durationMs >= threshold) {
      slowQueryCount.incrementAndGet();
      SlowQueryRecord rec = new SlowQueryRecord(
          Instant.now().toString(),
          endpoint,
          surveyId != null ? surveyId.toString() : null,
          widgetId,
          durationMs,
          totalFiltered,
          groupCount,
          previewMode
      );
      recentSlowQueries.addFirst(rec);
      while (recentSlowQueries.size() > MAX_SLOW_QUERY_HISTORY) {
        recentSlowQueries.pollLast();
      }
      log.warn(
          "SLOW_REPORT_QUERY endpoint={} surveyId={} widgetId={} durationMs={} totalFiltered={} groupCount={} previewMode={}",
          endpoint, surveyId, widgetId, durationMs, totalFiltered, groupCount, previewMode
      );
    }
  }

  public EngineMetricsSnapshot snapshot(
      int activeInFlight,
      int availableConcurrencySlots,
      long cacheEstimatedSize) {
    long hits = cacheHits.get();
    long misses = cacheMisses.get();
    long coalesced = coalescedHits.get();
    long total = hits + misses + coalesced;
    double hitRate = total > 0 ? Math.round(((hits + coalesced) * 10000.0) / total) / 100.0 : 0.0;

    int activeConn = 0;
    int idleConn = 0;
    int totalConn = 0;
    int awaiting = 0;
    if (dataSource instanceof HikariDataSource hikari) {
      HikariPoolMXBean pool = hikari.getHikariPoolMXBean();
      if (pool != null) {
        activeConn = pool.getActiveConnections();
        idleConn = pool.getIdleConnections();
        totalConn = pool.getTotalConnections();
        awaiting = pool.getThreadsAwaitingConnection();
      }
    }

    return new EngineMetricsSnapshot(
        total,
        hits,
        misses,
        coalesced,
        hitRate,
        errorCount.get(),
        slowQueryCount.get(),
        properties.getSlowQueryThresholdMs(),
        activeInFlight,
        availableConcurrencySlots,
        cacheEstimatedSize,
        activeConn,
        idleConn,
        totalConn,
        awaiting,
        new ArrayList<>(recentSlowQueries)
    );
  }
}

