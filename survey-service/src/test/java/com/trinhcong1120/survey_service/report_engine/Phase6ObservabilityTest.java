package com.trinhcong1120.survey_service.report_engine;

import static org.junit.jupiter.api.Assertions.*;

import com.trinhcong1120.survey_service.report_engine.config.ReportEngineProperties;
import com.trinhcong1120.survey_service.report_engine.metrics.ReportEngineMetrics;
import com.trinhcong1120.survey_service.report_engine.metrics.ReportEngineMetrics.EngineMetricsSnapshot;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class Phase6ObservabilityTest {

  @Test
  void shouldRecordCacheMetricsAndSlowQueriesSafelyWithoutPii() {
    ReportEngineProperties props = new ReportEngineProperties();
    props.setSlowQueryThresholdMs(500L);
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    ReportEngineMetrics metrics = new ReportEngineMetrics(registry, props, null);

    metrics.recordCacheMiss();
    metrics.recordCacheHit();
    metrics.recordSingleFlightCoalesced();
    metrics.recordError("ENGINE_BUSY");

    UUID surveyId = UUID.randomUUID();
    metrics.recordQueryExecution("aggregate", surveyId, "w_fast", 120L, 1000L, 5, false, false, "success");
    for (int i = 0; i < 25; i++) {
      metrics.recordQueryExecution("aggregate", surveyId, "w_slow_" + i, 800L + i, 100000L, 12, false, false, "success");
    }

    EngineMetricsSnapshot snap = metrics.snapshot(0, 16, 10);
    assertEquals(3L, snap.totalRequests());
    assertEquals(1L, snap.cacheHits());
    assertEquals(1L, snap.cacheMisses());
    assertEquals(1L, snap.coalescedHits());
    assertEquals(66.67, snap.cacheHitRate());
    assertEquals(1L, snap.errorCount());
    assertEquals(25L, snap.slowQueryCount());
    assertEquals(20, snap.recentSlowQueries().size());
    assertEquals("w_slow_24", snap.recentSlowQueries().get(0).widgetId());
    assertNotNull(registry.find("report_engine_query_duration").timer());
    assertEquals(1.0, registry.find("report_engine_query_errors").tag("error_code", "ENGINE_BUSY").counter().count());
  }
}

