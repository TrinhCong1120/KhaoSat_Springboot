package com.trinhcong1120.survey_service.report_engine;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.trinhcong1120.survey_service.report_engine.cache.ReportAggregateCacheService;
import com.trinhcong1120.survey_service.report_engine.dto.AggregateWidgetRequest;
import com.trinhcong1120.survey_service.report_engine.dto.AggregateWidgetRequest.GroupByItem;
import com.trinhcong1120.survey_service.report_engine.dto.AggregateWidgetRequest.MeasureItem;
import com.trinhcong1120.survey_service.report_engine.dto.AggregateWidgetResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

class Phase5CacheAndSingleFlightTest {

  private static AggregateWidgetRequest sampleReq(String widgetId) {
    return new AggregateWidgetRequest(
        widgetId,
        "groupedBar",
        List.of(new GroupByItem("g1", "question:" + UUID.randomUUID(), "Lớp", "exact")),
        List.of(new MeasureItem("m1", "responses", "count", "N")),
        null, null, false, null
    );
  }

  @Test
  void shouldHitL1CacheAndInvalidateWhenDataVersionChanges() {
    NamedParameterJdbcTemplate jdbc = mock(NamedParameterJdbcTemplate.class);
    when(jdbc.queryForMap(anyString(), any(MapSqlParameterSource.class)))
        .thenReturn(Map.of("cnt", 100L, "max_ts", 1000L))
        .thenReturn(Map.of("cnt", 101L, "max_ts", 2000L));

    ReportAggregateCacheService cacheService = new ReportAggregateCacheService(jdbc, new ObjectMapper());
    UUID surveyId = UUID.randomUUID();
    AggregateWidgetRequest req = sampleReq("w1");
    AtomicInteger executions = new AtomicInteger(0);

    AggregateWidgetResponse first = cacheService.executeWithCacheAndSingleFlight(
        surveyId, "user1", req, () -> {
          executions.incrementAndGet();
          return AggregateWidgetResponse.success("w1", 100, 100, List.of("10A1"), List.of(), List.of(), null, null, 45);
        });
    assertFalse(Boolean.TRUE.equals(first.meta().cacheHit()));
    assertEquals(1, executions.get());

    AggregateWidgetResponse second = cacheService.executeWithCacheAndSingleFlight(
        surveyId, "user1", req, () -> {
          executions.incrementAndGet();
          return AggregateWidgetResponse.success("w1", 100, 100, List.of("10A1"), List.of(), List.of(), null, null, 45);
        });
    assertTrue(Boolean.TRUE.equals(second.meta().cacheHit()));
    assertEquals(1, executions.get());

    // Simulate new submission -> invalidate short dataVersion cache -> DB returns 101
    cacheService.invalidateSurvey(surveyId);
    AggregateWidgetResponse third = cacheService.executeWithCacheAndSingleFlight(
        surveyId, "user1", req, () -> {
          executions.incrementAndGet();
          return AggregateWidgetResponse.success("w1", 101, 101, List.of("10A1"), List.of(), List.of(), null, null, 40);
        });
    assertFalse(Boolean.TRUE.equals(third.meta().cacheHit()));
    assertEquals(101L, third.totalResponses());
    assertEquals(2, executions.get());
  }

  @Test
  void shouldCoalesceConcurrentSingleFlightRequests() throws Exception {
    NamedParameterJdbcTemplate jdbc = mock(NamedParameterJdbcTemplate.class);
    when(jdbc.queryForMap(anyString(), any(MapSqlParameterSource.class)))
        .thenReturn(Map.of("cnt", 100000L, "max_ts", 9999L));

    ReportAggregateCacheService cacheService = new ReportAggregateCacheService(jdbc, new ObjectMapper());
    UUID surveyId = UUID.randomUUID();
    AggregateWidgetRequest req = sampleReq("w_sf");
    AtomicInteger executions = new AtomicInteger(0);
    CountDownLatch startGate = new CountDownLatch(1);

    ExecutorService pool = Executors.newFixedThreadPool(5);
    List<Callable<AggregateWidgetResponse>> tasks = new ArrayList<>();
    for (int i = 0; i < 5; i++) {
      tasks.add(() -> {
        startGate.await();
        return cacheService.executeWithCacheAndSingleFlight(
            surveyId, "user1", req, () -> {
              executions.incrementAndGet();
              try {
                Thread.sleep(150);
              } catch (InterruptedException ignored) {}
              return AggregateWidgetResponse.success("w_sf", 100000, 100000, List.of("10A1"), List.of(), List.of(), null, null, 150);
            });
      });
    }

    List<Future<AggregateWidgetResponse>> futures = new ArrayList<>();
    for (Callable<AggregateWidgetResponse> t : tasks) {
      futures.add(pool.submit(t));
    }
    startGate.countDown();

    for (Future<AggregateWidgetResponse> f : futures) {
      assertEquals(100000L, f.get().totalResponses());
    }
    assertEquals(1, executions.get());
    pool.shutdown();
  }
}

