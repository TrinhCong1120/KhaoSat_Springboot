package com.trinhcong1120.survey_service.report_engine.controller;

import com.trinhcong1120.survey_service.report_engine.cache.ReportAggregateCacheService;
import com.trinhcong1120.survey_service.report_engine.metrics.ReportEngineMetrics;
import com.trinhcong1120.survey_service.report_engine.metrics.ReportEngineMetrics.EngineMetricsSnapshot;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Phase 6 Observability endpoint exposing Report Engine cache, latency, HikariCP & slow queries. */
@RestController
@RequestMapping("/api/Reports/engine-metrics")
public class ReportMetricsController {

  private final ReportEngineMetrics metrics;
  private final ReportAggregateCacheService cacheService;

  public ReportMetricsController(
      ReportEngineMetrics metrics,
      ReportAggregateCacheService cacheService) {
    this.metrics = metrics;
    this.cacheService = cacheService;
  }

  @GetMapping
  public ResponseEntity<EngineMetricsSnapshot> getEngineMetrics() {
    return ResponseEntity.ok(
        metrics.snapshot(
            cacheService.getInFlightCount(),
            cacheService.getAvailablePermits(),
            cacheService.getCacheEstimatedSize()
        )
    );
  }
}

