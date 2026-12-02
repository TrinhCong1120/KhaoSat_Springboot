package com.trinhcong1120.survey_service.report_engine.controller;

import com.trinhcong1120.survey_service.report_engine.cache.ReportAggregateCacheService;
import com.trinhcong1120.survey_service.report_engine.compiler.RowsQueryExecutor;
import com.trinhcong1120.survey_service.report_engine.compiler.SafeSqlCompiler;
import com.trinhcong1120.survey_service.report_engine.dto.AggregateWidgetRequest;
import com.trinhcong1120.survey_service.report_engine.dto.AggregateWidgetRequest.GroupByItem;
import com.trinhcong1120.survey_service.report_engine.dto.AggregateWidgetRequest.MeasureItem;
import com.trinhcong1120.survey_service.report_engine.dto.AggregateWidgetResponse;
import com.trinhcong1120.survey_service.report_engine.dto.DrillDownRequest;
import com.trinhcong1120.survey_service.report_engine.dto.RowsQueryRequest;
import com.trinhcong1120.survey_service.report_engine.dto.RowsQueryResponse;
import com.trinhcong1120.survey_service.report_engine.dto.ServerExportRequest;
import com.trinhcong1120.survey_service.report_engine.export.StreamingExcelExportService;
import com.trinhcong1120.survey_service.report_engine.flags.ReportFeatureFlagService;
import com.trinhcong1120.survey_service.report_engine.metrics.ReportEngineMetrics;
import com.trinhcong1120.survey_service.report_engine.planner.DrillDownPlanner;
import com.trinhcong1120.survey_service.report_engine.planner.MinimalQueryPlanner.UnsupportedSliceException;
import com.trinhcong1120.survey_service.report_engine.planner.ReportQueryPlanner;
import com.trinhcong1120.survey_service.report_engine.planner.ReportQueryPlanner.PlannedAggregateQuery;
import com.trinhcong1120.survey_service.security.SurveyAccessGuard;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Custom Report Engine 3.1 Controller (Server-side Analytics).
 * Preserves /api/Reports/survey/{surveyId} prefix for seamless Gateway & Next.js proxy routing.
 */
@RestController
@RequestMapping("/api/Reports/survey/{surveyId}")
public class ReportV3Controller {

  private static final Logger log = LoggerFactory.getLogger(ReportV3Controller.class);

  private final SurveyAccessGuard accessGuard;
  private final ReportFeatureFlagService flagService;
  private final ReportQueryPlanner queryPlanner;
  private final SafeSqlCompiler sqlCompiler;
  private final ReportAggregateCacheService cacheService;
  private final RowsQueryExecutor rowsQueryExecutor;
  private final DrillDownPlanner drillDownPlanner;
  private final StreamingExcelExportService streamingExcelExportService;
  private final ReportEngineMetrics metrics;

  public ReportV3Controller(
      SurveyAccessGuard accessGuard,
      ReportFeatureFlagService flagService,
      ReportQueryPlanner queryPlanner,
      SafeSqlCompiler sqlCompiler,
      ReportAggregateCacheService cacheService,
      RowsQueryExecutor rowsQueryExecutor,
      DrillDownPlanner drillDownPlanner,
      StreamingExcelExportService streamingExcelExportService,
      ReportEngineMetrics metrics) {
    this.accessGuard = accessGuard;
    this.flagService = flagService;
    this.queryPlanner = queryPlanner;
    this.sqlCompiler = sqlCompiler;
    this.cacheService = cacheService;
    this.rowsQueryExecutor = rowsQueryExecutor;
    this.drillDownPlanner = drillDownPlanner;
    this.streamingExcelExportService = streamingExcelExportService;
    this.metrics = metrics;
  }

  @GetMapping("/engine-flags")
  public ResponseEntity<Map<String, Boolean>> getEngineFlags(@PathVariable UUID surveyId) {
    accessGuard.viewResponses(surveyId);
    UUID userId = accessGuard.userId();
    return ResponseEntity.ok(flagService.resolveFlags(surveyId, userId));
  }

  @PostMapping("/aggregate")
  public ResponseEntity<AggregateWidgetResponse> aggregateWidget(
      @PathVariable UUID surveyId,
      @RequestBody AggregateWidgetRequest request) {
    accessGuard.viewResponses(surveyId);
    UUID userId = accessGuard.userId();
    long startNs = System.nanoTime();
    try {
      if (usesFormulaOrCoalesce(request)) {
        Map<String, Boolean> flags = flagService.resolveFlags(surveyId, userId);
        if (!Boolean.TRUE.equals(flags.get("server_formula_enabled"))) {
          metrics.recordError("SERVER_FORMULA_DISABLED");
          return ResponseEntity.ok(
              AggregateWidgetResponse.unsupported(
                  request != null ? request.widgetId() : null,
                  "SERVER_FORMULA_DISABLED",
                  "Tính năng biên dịch công thức trên Server (server_formula_enabled) đang tắt cho khảo sát này"
              )
          );
        }
      }
      String permScope = userId != null ? userId.toString() : "anon";
      AggregateWidgetResponse res = cacheService.executeWithCacheAndSingleFlight(
          surveyId,
          permScope,
          request,
          () -> {
            PlannedAggregateQuery plan = queryPlanner.plan(surveyId, request);
            return sqlCompiler.execute(plan);
          }
      );
      long wallMs = Math.round((System.nanoTime() - startNs) / 1_000_000.0);
      boolean cacheHit = res.meta() != null && Boolean.TRUE.equals(res.meta().cacheHit());
      boolean approx = res.meta() != null && Boolean.TRUE.equals(res.meta().isApproximate());
      int groupCount = res.meta() != null ? res.meta().groupCount() : 0;
      metrics.recordQueryExecution(
          "aggregate",
          surveyId,
          request != null ? request.widgetId() : null,
          wallMs,
          res.totalFilteredRecords(),
          groupCount,
          cacheHit,
          approx,
          res.status()
      );
      return ResponseEntity.ok(res);
    } catch (UnsupportedSliceException ex) {
      metrics.recordError(ex.getCode());
      return ResponseEntity.ok(
          AggregateWidgetResponse.unsupported(
              request != null ? request.widgetId() : null,
              ex.getCode(),
              ex.getMessage()
          )
      );
    } catch (RuntimeException ex) {
      metrics.recordError("INTERNAL_ERROR");
      log.error("aggregateWidget unexpected error for survey {} widget {}",
          surveyId, request != null ? request.widgetId() : null, ex);
      throw ex;
    }
  }

  @PostMapping("/rows/query")
  public ResponseEntity<RowsQueryResponse> queryRows(
      @PathVariable UUID surveyId,
      @RequestBody(required = false) RowsQueryRequest request) {
    accessGuard.viewResponses(surveyId);
    boolean includePii = request != null && Boolean.TRUE.equals(request.includePii());
    long startNs = System.nanoTime();
    RowsQueryResponse res = rowsQueryExecutor.executeRowsQuery(surveyId, request, includePii);
    long wallMs = Math.round((System.nanoTime() - startNs) / 1_000_000.0);
    metrics.recordQueryExecution("rows/query", surveyId, null, wallMs, res.totalCount(), res.items().size(), false, false, "success");
    return ResponseEntity.ok(res);
  }

  @PostMapping("/drill-down")
  public ResponseEntity<RowsQueryResponse> drillDown(
      @PathVariable UUID surveyId,
      @RequestBody DrillDownRequest request) {
    accessGuard.viewResponses(surveyId);
    boolean includePii = request != null && Boolean.TRUE.equals(request.includePii());
    long startNs = System.nanoTime();
    RowsQueryResponse res = drillDownPlanner.executeDrillDown(surveyId, request, includePii);
    long wallMs = Math.round((System.nanoTime() - startNs) / 1_000_000.0);
    metrics.recordQueryExecution("drill-down", surveyId, request != null ? request.widgetId() : null, wallMs, res.totalCount(), res.items().size(), false, false, "success");
    return ResponseEntity.ok(res);
  }

  @PostMapping("/export")
  public void exportExcelStream(
      @PathVariable UUID surveyId,
      @RequestBody(required = false) ServerExportRequest request,
      HttpServletResponse response) throws IOException {
    accessGuard.exportData(surveyId);
    UUID userId = accessGuard.userId();
    String permScope = userId != null ? userId.toString() : "anon";

    response.setStatus(HttpServletResponse.SC_OK);
    response.setContentType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");
    response.setHeader(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"bao-cao-khao-sat.xlsx\"");
    streamingExcelExportService.streamExcel(surveyId, permScope, request, response.getOutputStream());
  }

  private boolean usesFormulaOrCoalesce(AggregateWidgetRequest req) {
    if (req == null) return false;
    if (req.computedFields() != null && !req.computedFields().isEmpty()) return true;
    if (req.groupBy() != null) {
      for (GroupByItem g : req.groupBy()) {
        if ((g.field() != null && g.field().startsWith("computed:"))
            || (g.coalesceFields() != null && !g.coalesceFields().isEmpty())) {
          return true;
        }
      }
    }
    if (req.measures() != null) {
      for (MeasureItem m : req.measures()) {
        if ((m.field() != null && m.field().startsWith("computed:"))
            || (m.coalesceFields() != null && !m.coalesceFields().isEmpty())) {
          return true;
        }
      }
    }
    return treeContainsComputed(req.filterTree()) || treeContainsComputed(req.globalFilterTree());
  }

  private boolean treeContainsComputed(Map<String, Object> node) {
    if (node == null || node.isEmpty()) return false;
    Object field = node.get("field");
    if (field != null && String.valueOf(field).startsWith("computed:")) return true;
    Object children = node.get("children");
    if (children instanceof List<?> list) {
      for (Object item : list) {
        if (item instanceof Map<?, ?> m) {
          @SuppressWarnings("unchecked")
          Map<String, Object> typed = (Map<String, Object>) m;
          if (treeContainsComputed(typed)) return true;
        }
      }
    }
    return false;
  }
}

