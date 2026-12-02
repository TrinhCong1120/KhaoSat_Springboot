package com.trinhcong1120.survey_service.report_engine.cache;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.trinhcong1120.survey_service.report_engine.dto.AggregateWidgetRequest;
import com.trinhcong1120.survey_service.report_engine.dto.AggregateWidgetResponse;
import com.trinhcong1120.survey_service.report_engine.metrics.ReportEngineMetrics;
import com.trinhcong1120.survey_service.report_engine.planner.MinimalQueryPlanner.UnsupportedSliceException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * Phase 5 L1 Caffeine Cache + Single-flight Request Coalescing + Concurrency Semaphore
 * with automatic dataVersion invalidation on new survey responses.
 */
@Service
public class ReportAggregateCacheService {

  private static final int MAX_CONCURRENT_QUERIES = 8;
  private static final long SEMAPHORE_WAIT_SECONDS = 10L;

  private final NamedParameterJdbcTemplate namedJdbc;
  private final ObjectMapper objectMapper;
  private final ReportEngineMetrics metrics;
  private final Cache<String, AggregateWidgetResponse> l1Cache;
  private final Cache<UUID, String> dataVersionShortCache;
  private final ConcurrentHashMap<String, CompletableFuture<AggregateWidgetResponse>> inFlight =
      new ConcurrentHashMap<>();
  private final Semaphore concurrencyLimiter = new Semaphore(MAX_CONCURRENT_QUERIES);

  public ReportAggregateCacheService(
      NamedParameterJdbcTemplate namedJdbc,
      ObjectMapper objectMapper) {
    this(namedJdbc, objectMapper, null);
  }

  @Autowired
  public ReportAggregateCacheService(
      NamedParameterJdbcTemplate namedJdbc,
      ObjectMapper objectMapper,
      ReportEngineMetrics metrics) {
    this.namedJdbc = namedJdbc;
    this.objectMapper = objectMapper;
    this.metrics = metrics;
    this.l1Cache = Caffeine.newBuilder()
        .maximumSize(1000)
        .expireAfterWrite(Duration.ofMinutes(5))
        .build();
    this.dataVersionShortCache = Caffeine.newBuilder()
        .maximumSize(500)
        .expireAfterWrite(Duration.ofSeconds(3))
        .build();
  }

  public AggregateWidgetResponse executeWithCacheAndSingleFlight(
      UUID surveyId,
      String permScope,
      AggregateWidgetRequest request,
      Supplier<AggregateWidgetResponse> loader) {
    String dataVersion = resolveDataVersion(surveyId);
    String key = buildCacheKey(surveyId, dataVersion, permScope, request);

    AggregateWidgetResponse cached = l1Cache.getIfPresent(key);
    if (cached != null) {
      if (metrics != null) metrics.recordCacheHit();
      return cached.withCacheHit(true);
    }

    CompletableFuture<AggregateWidgetResponse> created = new CompletableFuture<>();
    CompletableFuture<AggregateWidgetResponse> existing = inFlight.putIfAbsent(key, created);
    if (existing != null) {
      try {
        AggregateWidgetResponse shared = existing.join();
        if (metrics != null) metrics.recordSingleFlightCoalesced();
        return shared.withCacheHit(true);
      } catch (CompletionException ex) {
        if (ex.getCause() instanceof RuntimeException re) throw re;
        throw new RuntimeException(ex.getCause());
      }
    }

    if (metrics != null) metrics.recordCacheMiss();

    boolean acquired = false;
    try {
      acquired = concurrencyLimiter.tryAcquire(SEMAPHORE_WAIT_SECONDS, TimeUnit.SECONDS);
      if (!acquired) {
        throw new UnsupportedSliceException(
            "ENGINE_BUSY",
            "Hệ thống phân tích đang quá tải, vui lòng thử lại sau vài giây");
      }
      AggregateWidgetResponse fresh = loader.get();
      if (fresh != null && "success".equals(fresh.status())) {
        l1Cache.put(key, fresh);
      }
      created.complete(fresh);
      return fresh;
    } catch (InterruptedException ex) {
      Thread.currentThread().interrupt();
      created.completeExceptionally(ex);
      throw new UnsupportedSliceException("QUERY_CANCELLED", "Truy vấn đã bị hủy");
    } catch (Throwable t) {
      created.completeExceptionally(t);
      if (t instanceof RuntimeException re) throw re;
      throw new RuntimeException(t);
    } finally {
      if (acquired) {
        concurrencyLimiter.release();
      }
      inFlight.remove(key, created);
    }
  }

  public String resolveDataVersion(UUID surveyId) {
    if (surveyId == null) return "0:0";
    String cached = dataVersionShortCache.getIfPresent(surveyId);
    if (cached != null) return cached;

    try {
      Map<String, Object> row = namedJdbc.queryForMap(
          "SELECT COUNT(*) AS cnt, COALESCE(EXTRACT(EPOCH FROM MAX(submitted_at))::bigint, 0) AS max_ts FROM responses WHERE survey_id = :surveyId",
          new MapSqlParameterSource("surveyId", surveyId));
      String ver = row.get("cnt") + ":" + row.get("max_ts");
      dataVersionShortCache.put(surveyId, ver);
      return ver;
    } catch (Exception ex) {
      return "fallback";
    }
  }

  public Long resolveTotalResponses(UUID surveyId) {
    String ver = resolveDataVersion(surveyId);
    if (ver == null || !ver.contains(":")) return null;
    try {
      return Long.parseLong(ver.substring(0, ver.indexOf(':')));
    } catch (NumberFormatException ex) {
      return null;
    }
  }

  public void invalidateSurvey(UUID surveyId) {
    if (surveyId != null) {
      dataVersionShortCache.invalidate(surveyId);
    }
  }

  public void clearAll() {
    l1Cache.invalidateAll();
    dataVersionShortCache.invalidateAll();
  }

  public int getInFlightCount() {
    return inFlight.size();
  }

  public int getAvailablePermits() {
    return concurrencyLimiter.availablePermits();
  }

  public long getCacheEstimatedSize() {
    return l1Cache.estimatedSize();
  }

  String buildCacheKey(
      UUID surveyId,
      String dataVersion,
      String permScope,
      AggregateWidgetRequest request) {
    try {
      String json = objectMapper.writeValueAsString(request);
      MessageDigest md = MessageDigest.getInstance("SHA-256");
      byte[] digest = md.digest(json.getBytes(StandardCharsets.UTF_8));
      String reqHash = HexFormat.of().formatHex(digest);
      return surveyId + "|" + dataVersion + "|" + (permScope != null ? permScope : "anon") + "|" + reqHash;
    } catch (Exception ex) {
      return surveyId + "|" + dataVersion + "|" + System.identityHashCode(request);
    }
  }
}

