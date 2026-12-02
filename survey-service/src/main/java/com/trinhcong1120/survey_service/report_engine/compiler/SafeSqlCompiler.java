package com.trinhcong1120.survey_service.report_engine.compiler;

import com.trinhcong1120.survey_service.report_engine.cache.ReportAggregateCacheService;
import com.trinhcong1120.survey_service.report_engine.compiler.ComputedFieldCompiler.CompiledComputedExpr;
import com.trinhcong1120.survey_service.report_engine.compiler.GroupByCompiler.CompiledDimension;
import com.trinhcong1120.survey_service.report_engine.config.ReportEngineProperties;
import com.trinhcong1120.survey_service.report_engine.dto.AggregateWidgetRequest.GroupByItem;
import com.trinhcong1120.survey_service.report_engine.dto.AggregateWidgetRequest.MeasureItem;
import com.trinhcong1120.survey_service.report_engine.dto.AggregateWidgetResponse;
import com.trinhcong1120.survey_service.report_engine.dto.AggregateWidgetResponse.PivotMatrixDto;
import com.trinhcong1120.survey_service.report_engine.dto.AggregateWidgetResponse.ResultCellDto;
import com.trinhcong1120.survey_service.report_engine.dto.AggregateWidgetResponse.ResultRowDto;
import com.trinhcong1120.survey_service.report_engine.dto.AggregateWidgetResponse.SeriesItem;
import com.trinhcong1120.survey_service.report_engine.dto.ComputedFieldDto;
import com.trinhcong1120.survey_service.report_engine.metadata.FieldMeta;
import com.trinhcong1120.survey_service.report_engine.metadata.FieldMeta.DataType;
import com.trinhcong1120.survey_service.report_engine.metadata.FieldMeta.StorageMapping;
import com.trinhcong1120.survey_service.report_engine.planner.MinimalQueryPlanner.PlannedBarCountQuery;
import com.trinhcong1120.survey_service.report_engine.planner.ReportQueryPlanner.PlannedAggregateQuery;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Safe Parameterized SQL Compiler & Executor for Phase 1 & Phase 2.
 * Supports FilterTree, 0..3 GroupBy dims, 10 Metrics, Top N + Other,
 * Grand Total, Highlight Best/Worst, and 2D PivotMatrix.
 */
@Service
public class SafeSqlCompiler {

  private static final String EMPTY_GROUP_LABEL = "(Chưa trả lời)";
  private static final String OTHER_GROUP_LABEL = "Khác";

  private final NamedParameterJdbcTemplate namedJdbc;
  private final ReportEngineProperties properties;
  private final FilterTreeCompiler filterTreeCompiler;
  private final GroupByCompiler groupByCompiler;
  private final ComputedFieldCompiler computedFieldCompiler;

  @Autowired(required = false)
  private ReportAggregateCacheService cacheService;

  @Autowired
  public SafeSqlCompiler(
      NamedParameterJdbcTemplate namedJdbc,
      ReportEngineProperties properties,
      FilterTreeCompiler filterTreeCompiler,
      GroupByCompiler groupByCompiler,
      ComputedFieldCompiler computedFieldCompiler) {
    this.namedJdbc = namedJdbc;
    this.properties = properties;
    this.filterTreeCompiler = filterTreeCompiler;
    this.groupByCompiler = groupByCompiler;
    this.computedFieldCompiler = computedFieldCompiler;
  }

  public SafeSqlCompiler(
      NamedParameterJdbcTemplate namedJdbc,
      ReportEngineProperties properties) {
    this(namedJdbc, properties, new FilterTreeCompiler(), new GroupByCompiler(), new ComputedFieldCompiler());
  }

  @Transactional(readOnly = true)
  public AggregateWidgetResponse executeBarCount(PlannedBarCountQuery plan) {
    GroupByItem gb = new GroupByItem("g1", plan.groupField().fieldRef(), plan.groupField().questionText(), "exact");
    MeasureItem m = new MeasureItem("m1", "responses", "count", plan.metricLabel());
    PlannedAggregateQuery phase2Plan = new PlannedAggregateQuery(
        plan.surveyId(),
        plan.widgetId(),
        "groupedBar",
        List.of(gb),
        List.of(m),
        null,
        null,
        false,
        plan.showEmptyGroups(),
        plan.sortBy(),
        plan.sortDir(),
        plan.maxGroups(),
        null,
        false,
        false,
        false,
        Map.of(plan.groupField().fieldRef(), plan.groupField())
    );
    return execute(phase2Plan);
  }

  @Transactional(readOnly = true)
  public AggregateWidgetResponse execute(PlannedAggregateQuery plan) {
    long startNs = System.nanoTime();

    int timeoutSec = Math.max(1, properties.getQueryTimeoutSeconds());
    namedJdbc.getJdbcTemplate().execute("SET LOCAL statement_timeout = '" + timeoutSec + "s'");

    MapSqlParameterSource params = new MapSqlParameterSource()
        .addValue("surveyId", plan.surveyId())
        .addValue("emptyLabel", EMPTY_GROUP_LABEL)
        .addValue("otherLabel", OTHER_GROUP_LABEL);

    AtomicInteger paramSeq = new AtomicInteger(0);

    Map<String, ComputedFieldDto> computedById = ComputedFieldCompiler.indexComputedFields(plan.computedFields());
    Map<String, CompiledComputedExpr> computedExprs = computedFieldCompiler.compileAll(
        plan.computedFields(), plan.fieldMetas(), plan.surveyQuestions(), params, paramSeq);
    for (int i = 0; i < plan.groupBy().size(); i++) {
      GroupByItem gb = plan.groupBy().get(i);
      if (gb.coalesceFields() != null && !gb.coalesceFields().isEmpty()) {
        computedExprs.put("coalesce:gb:" + i,
            computedFieldCompiler.compileCoalesce(gb.coalesceFields(), computedById, computedExprs, plan.fieldMetas(), Map.of(), params, paramSeq));
      }
    }
    for (int i = 0; i < plan.measures().size(); i++) {
      MeasureItem m = plan.measures().get(i);
      if (m.coalesceFields() != null && !m.coalesceFields().isEmpty()) {
        computedExprs.put("coalesce:m:" + i,
            computedFieldCompiler.compileCoalesce(m.coalesceFields(), computedById, computedExprs, plan.fieldMetas(), Map.of(), params, paramSeq));
      }
    }

    String globalPred = plan.ignoreGlobalFilter()
        ? "TRUE"
        : filterTreeCompiler.compile(plan.globalFilterTree(), plan.fieldMetas(), params, paramSeq, computedExprs);
    String widgetPred = filterTreeCompiler.compile(plan.filterTree(), plan.fieldMetas(), params, paramSeq, computedExprs);

    String combinedFilterWhere = "r.survey_id = :surveyId AND (" + globalPred + ") AND (" + widgetPred + ")";

    Long totalRespObj = cacheService != null ? cacheService.resolveTotalResponses(plan.surveyId()) : null;
    if (totalRespObj == null) {
      totalRespObj = namedJdbc.queryForObject(
          "SELECT COUNT(*) FROM responses WHERE survey_id = :surveyId",
          params,
          Long.class
      );
    }
    long totalResponses = totalRespObj != null ? totalRespObj : 0L;

    long totalFiltered;
    if ("TRUE".equals(globalPred) && "TRUE".equals(widgetPred)) {
      totalFiltered = totalResponses;
    } else {
      Long totalFilteredObj = namedJdbc.queryForObject(
          "SELECT COUNT(*) FROM responses r WHERE " + combinedFilterWhere,
          params,
          Long.class
      );
      totalFiltered = totalFilteredObj != null ? totalFilteredObj : 0L;
    }

    if (totalFiltered == 0L) {
      long elapsedMs = Math.round((System.nanoTime() - startNs) / 1_000_000.0);
      return AggregateWidgetResponse.success(
          plan.widgetId(), totalResponses, 0L,
          Collections.emptyList(), Collections.emptyList(),
          Collections.emptyList(), null, null, elapsedMs
      );
    }

    boolean isApproximate = plan.previewMode() && totalFiltered > 50_000L;
    String sampleFilterWhere = isApproximate
        ? combinedFilterWhere + " AND abs(hashtext(r.id::text)) % 10 = 0"
        : combinedFilterWhere;

    params.addValue("filteredTotal", totalFiltered);

    // Compile dimensions
    List<CompiledDimension> dims = new ArrayList<>();
    for (int i = 0; i < plan.groupBy().size(); i++) {
      GroupByItem gb = plan.groupBy().get(i);
      FieldMeta meta = plan.fieldMetas().get(gb.field());
      dims.add(groupByCompiler.compile(i, gb, meta, params, computedExprs));
    }

    // Compile measures JOINs and SELECT aggregates
    List<String> measureJoins = new ArrayList<>();
    List<String> measureSelectExprs = new ArrayList<>();
    List<String> measureAliases = new ArrayList<>();
    for (int i = 0; i < plan.measures().size(); i++) {
      MeasureItem m = plan.measures().get(i);
      String alias = "m_" + i;
      measureAliases.add(alias);
      CompiledMeasure cm = compileMeasure(i, alias, m, plan, computedExprs, params, paramSeq);
      if (cm.joinSql != null && !cm.joinSql.isBlank()) {
        measureJoins.add(cm.joinSql);
      }
      measureSelectExprs.add(cm.aggSql + " AS " + alias);
    }

    StringBuilder fromJoins = new StringBuilder("FROM filtered_responses fr\n");
    for (CompiledDimension d : dims) {
      if (!d.joinSql().isBlank()) {
        fromJoins.append(d.joinSql()).append("\n");
      }
    }
    for (String mj : measureJoins) {
      fromJoins.append(mj).append("\n");
    }

    // Build main query
    int effectiveLimit = plan.topN() != null ? Math.min(plan.topN(), plan.maxGroups()) : plan.maxGroups();
    boolean isPivot2D = dims.size() == 2 && (plan.pivot() || "stackedBar".equals(plan.chartType()) || "line".equals(plan.chartType()));
    int sqlLimit = isPivot2D && !plan.includeOther()
        ? Math.min(2000, Math.max(effectiveLimit, effectiveLimit * 50))
        : effectiveLimit;
    params.addValue("limitN", sqlLimit);

    List<ResultRowDto> rows;
    if (dims.isEmpty()) {
      rows = executeZeroDimQuery(sampleFilterWhere, fromJoins.toString(), measureSelectExprs, plan, params);
    } else {
      rows = executeGroupedQuery(sampleFilterWhere, fromJoins.toString(), dims, measureSelectExprs, plan, params, effectiveLimit);
    }

    // Apply highlightBest / highlightWorst
    applyBestWorstHighlights(rows, plan.measures());

    // Grand Total row
    ResultRowDto grandTotalRow = null;
    if (plan.includeGrandTotal() && !dims.isEmpty()) {
      List<ResultRowDto> gtList = executeZeroDimQuery(sampleFilterWhere, fromJoins.toString(), measureSelectExprs, plan, params);
      if (!gtList.isEmpty()) {
        ResultRowDto rawGt = gtList.get(0);
        grandTotalRow = new ResultRowDto("GRAND_TOTAL", List.of("Tổng cộng / Chung"), rawGt.groupRecordIds(), rawGt.cells());
      }
    }

    // Build PivotMatrix when 2 dimensions & pivot requested
    PivotMatrixDto pivotMatrix = null;
    if (isPivot2D) {
      pivotMatrix = buildPivotMatrix(plan, dims, rows, grandTotalRow, effectiveLimit);
    }

    // Backward-compatible categories & series for ECharts
    List<String> categories = new ArrayList<>(rows.size());
    for (ResultRowDto r : rows) {
      categories.add(r.groupValues().isEmpty() ? "Tổng" : String.join(" / ", r.groupValues()));
    }
    List<SeriesItem> series = new ArrayList<>(plan.measures().size());
    for (MeasureItem m : plan.measures()) {
      List<Number> vals = new ArrayList<>(rows.size());
      for (ResultRowDto r : rows) {
        ResultCellDto cell = r.cells().get(m.id());
        vals.add(cell != null && cell.value() != null ? cell.value() : 0);
      }
      String label = m.label() != null && !m.label().isBlank() ? m.label() : m.agg();
      series.add(new SeriesItem(label, vals));
    }

    long elapsedMs = Math.round((System.nanoTime() - startNs) / 1_000_000.0);
    return AggregateWidgetResponse.success(
        plan.widgetId(),
        totalResponses,
        totalFiltered,
        categories,
        series,
        rows,
        grandTotalRow,
        pivotMatrix,
        elapsedMs,
        false,
        isApproximate
    );
  }

  private List<ResultRowDto> executeZeroDimQuery(
      String combinedFilterWhere,
      String fromJoins,
      List<String> measureSelectExprs,
      PlannedAggregateQuery plan,
      MapSqlParameterSource params) {
    String sql = """
        WITH filtered_responses AS (
          SELECT r.id, r.submitted_at, r.answered_question_count, r.applicable_question_count
          FROM responses r
          WHERE %s
        )
        SELECT %s
        %s
        """.formatted(combinedFilterWhere, String.join(", ", measureSelectExprs), fromJoins);

    List<Map<String, Object>> resultRows = namedJdbc.queryForList(sql, params);
    if (resultRows.isEmpty()) return Collections.emptyList();

    Map<String, Object> dbRow = resultRows.get(0);
    Map<String, ResultCellDto> cells = mapMeasureCells(dbRow, plan.measures());
    return List.of(new ResultRowDto("ALL", Collections.emptyList(), Collections.emptyList(), cells));
  }

  private List<ResultRowDto> executeGroupedQuery(
      String combinedFilterWhere,
      String fromJoins,
      List<CompiledDimension> dims,
      List<String> measureSelectExprs,
      PlannedAggregateQuery plan,
      MapSqlParameterSource params,
      int effectiveLimit) {

    List<String> dimSelects = new ArrayList<>();
    List<String> dimCols = new ArrayList<>();
    List<String> emptyFilters = new ArrayList<>();
    for (CompiledDimension d : dims) {
      dimSelects.add(d.groupExprSql() + " AS " + d.alias());
      dimCols.add(d.alias());
      if (!plan.showEmptyGroups()) {
        emptyFilters.add(d.alias() + " <> :emptyLabel");
      }
    }

    String dimColsJoined = String.join(", ", dimCols);
    String emptyWhere = emptyFilters.isEmpty() ? "" : "WHERE " + String.join(" AND ", emptyFilters);

    // Determine sort expression over grouped columns
    String orderBySql = buildOrderBySql(plan, dimCols, dims);

    // Check if we need Top N + Other
    boolean needOther = plan.includeOther();
    String finalSql;
    if (needOther) {
      // Exact SQL computation of "Khác" over remaining rows!
      List<String> otherSelects = new ArrayList<>();
      for (int i = 0; i < dims.size(); i++) {
        otherSelects.add((i == 0 ? ":otherLabel" : "''") + " AS " + dims.get(i).alias());
      }
      String joinCond = dims.stream()
          .map(d -> "b." + d.alias() + " = tg." + d.alias())
          .reduce((a, b) -> a + " AND " + b)
          .orElse("TRUE");

      finalSql = """
          WITH filtered_responses AS (
            SELECT r.id, r.submitted_at, r.answered_question_count, r.applicable_question_count
            FROM responses r
            WHERE %s
          ),
          base_rows AS (
            SELECT fr.id AS response_id,
                   %s,
                   %s
            %s
          ),
          filtered_base AS (
            SELECT * FROM base_rows %s
          ),
          grouped AS (
            SELECT %s,
                   %s
            FROM filtered_base
            GROUP BY %s
          ),
          ranked AS (
            SELECT *, ROW_NUMBER() OVER (ORDER BY %s) AS rn
            FROM grouped
          ),
          top_groups AS (
            SELECT %s, %s FROM ranked WHERE rn <= :limitN
          ),
          other_group AS (
            SELECT %s,
                   %s
            FROM filtered_base b
            WHERE NOT EXISTS (SELECT 1 FROM top_groups tg WHERE %s)
            HAVING COUNT(DISTINCT b.response_id) > 0
          )
          SELECT *, 0 AS is_other FROM top_groups
          UNION ALL
          SELECT *, 1 AS is_other FROM other_group
          ORDER BY is_other ASC
          """.formatted(
          combinedFilterWhere,
          String.join(", ", dimSelects),
          buildBaseRawSelects(plan, params), // wait - simpler: compute directly from filtered_responses!
          fromJoins,
          emptyWhere,
          dimColsJoined,
          String.join(", ", measureSelectExprs),
          dimColsJoined,
          orderBySql,
          dimColsJoined, buildMeasureAliasList(plan.measures()),
          String.join(", ", otherSelects),
          String.join(", ", measureSelectExprs),
          joinCond
      );
      // Wait: measureSelectExprs reference aliases inside fromJoins (a_m0, etc.), not base_rows!
      // Let's write a cleaner two-step or CTE that keeps raw values in base_rows so measureSelectExprs work identically on grouped & other_group!
      finalSql = buildTopNWithOtherSql(combinedFilterWhere, fromJoins, dims, plan, params, emptyWhere, orderBySql);
    } else {
      finalSql = """
          WITH filtered_responses AS (
            SELECT r.id, r.submitted_at, r.answered_question_count, r.applicable_question_count
            FROM responses r
            WHERE %s
          ),
          grouped AS (
            SELECT %s,
                   %s
            %s
            GROUP BY %s
          )
          SELECT * FROM grouped
          %s
          ORDER BY %s
          LIMIT :limitN
          """.formatted(
          combinedFilterWhere,
          String.join(", ", dimSelects),
          String.join(", ", measureSelectExprs),
          fromJoins,
          dimColsJoined,
          emptyWhere,
          orderBySql
      );
    }

    List<Map<String, Object>> dbRows = namedJdbc.queryForList(finalSql, params);
    List<ResultRowDto> out = new ArrayList<>(dbRows.size());
    for (Map<String, Object> dbRow : dbRows) {
      List<String> groupVals = new ArrayList<>(dims.size());
      for (CompiledDimension d : dims) {
        Object val = dbRow.get(d.alias());
        groupVals.add(val != null ? String.valueOf(val) : EMPTY_GROUP_LABEL);
      }
      String rowKey = String.join(" | ", groupVals);
      Map<String, ResultCellDto> cells = mapMeasureCells(dbRow, plan.measures());
      out.add(new ResultRowDto(rowKey, groupVals, Collections.emptyList(), cells));
    }
    return out;
  }

  private String buildTopNWithOtherSql(
      String combinedFilterWhere,
      String fromJoins,
      List<CompiledDimension> dims,
      PlannedAggregateQuery plan,
      MapSqlParameterSource params,
      String emptyWhere,
      String orderBySql) {
    // Re-express base_rows with clean numeric/option columns so both grouped & other_group use identical aggregate SQL
    List<String> dimSelects = new ArrayList<>();
    List<String> dimCols = new ArrayList<>();
    for (CompiledDimension d : dims) {
      dimSelects.add(d.groupExprSql() + " AS " + d.alias());
      dimCols.add(d.alias());
    }
    String dimColsJoined = String.join(", ", dimCols);

    List<String> baseRawExprs = new ArrayList<>();
    List<String> baseAggExprs = new ArrayList<>();
    List<String> measureAliases = new ArrayList<>();
    List<String> measureJoins = new ArrayList<>();

    for (int i = 0; i < plan.measures().size(); i++) {
      MeasureItem m = plan.measures().get(i);
      String alias = "m_" + i;
      measureAliases.add(alias);
      CompiledMeasure cm = compileMeasure(i, alias, m, plan, params, new AtomicInteger(500 + i * 10));
      if (cm.joinSql != null && !cm.joinSql.isBlank()) {
        measureJoins.add(cm.joinSql);
      }
      baseRawExprs.add(cm.rawValSql + " AS raw_m_" + i);
      baseAggExprs.add(cm.baseAggSql("raw_m_" + i) + " AS " + alias);
    }

    StringBuilder joins = new StringBuilder("FROM filtered_responses fr\n");
    for (CompiledDimension d : dims) {
      if (!d.joinSql().isBlank()) joins.append(d.joinSql()).append("\n");
    }
    for (String mj : measureJoins) {
      joins.append(mj).append("\n");
    }

    List<String> otherSelects = new ArrayList<>();
    for (int i = 0; i < dims.size(); i++) {
      otherSelects.add((i == 0 ? ":otherLabel" : "''") + " AS " + dims.get(i).alias());
    }
    String joinCond = dims.stream()
        .map(d -> "b." + d.alias() + " = tg." + d.alias())
        .reduce((a, b) -> a + " AND " + b)
        .orElse("TRUE");

    return """
        WITH filtered_responses AS (
          SELECT r.id, r.submitted_at, r.answered_question_count, r.applicable_question_count
          FROM responses r
          WHERE %s
        ),
        base_rows AS (
          SELECT fr.id AS response_id,
                 %s,
                 %s
          %s
        ),
        filtered_base AS (
          SELECT * FROM base_rows %s
        ),
        grouped AS (
          SELECT %s,
                 %s
          FROM filtered_base
          GROUP BY %s
        ),
        ranked AS (
          SELECT *, ROW_NUMBER() OVER (ORDER BY %s) AS rn
          FROM grouped
        ),
        top_groups AS (
          SELECT %s, %s FROM ranked WHERE rn <= :limitN
        ),
        other_group AS (
          SELECT %s,
                 %s
          FROM filtered_base b
          WHERE NOT EXISTS (SELECT 1 FROM top_groups tg WHERE %s)
          HAVING COUNT(DISTINCT b.response_id) > 0
        )
        SELECT %s, %s, 0 AS is_other FROM top_groups
        UNION ALL
        SELECT %s, %s, 1 AS is_other FROM other_group
        ORDER BY is_other ASC
        """.formatted(
        combinedFilterWhere,
        String.join(", ", dimSelects),
        String.join(", ", baseRawExprs),
        joins.toString(),
        emptyWhere,
        dimColsJoined,
        String.join(", ", baseAggExprs),
        dimColsJoined,
        orderBySql,
        dimColsJoined, String.join(", ", measureAliases),
        String.join(", ", otherSelects),
        String.join(", ", baseAggExprs),
        joinCond,
        dimColsJoined, String.join(", ", measureAliases),
        dimColsJoined, String.join(", ", measureAliases)
    );
  }

  private String buildBaseRawSelects(PlannedAggregateQuery plan, MapSqlParameterSource params) {
    return "1";
  }

  private String buildMeasureAliasList(List<MeasureItem> measures) {
    List<String> list = new ArrayList<>();
    for (int i = 0; i < measures.size(); i++) list.add("m_" + i);
    return String.join(", ", list);
  }

  private String buildOrderBySql(PlannedAggregateQuery plan, List<String> dimCols, List<CompiledDimension> dims) {
    if (!dims.isEmpty() && dims.get(0).isContinuousNumericBin() && !"group".equalsIgnoreCase(plan.sortBy())) {
      return "(CASE WHEN " + dimCols.get(0) + " ~ '^-?[0-9]+(\\.[0-9]+)?$' THEN " + dimCols.get(0) + "::numeric ELSE 999999999 END) ASC";
    }
    if ("group".equalsIgnoreCase(plan.sortBy())) {
      if (!dims.isEmpty() && dims.get(0).isContinuousNumericBin()) {
        return "(CASE WHEN " + dimCols.get(0) + " ~ '^-?[0-9]+(\\.[0-9]+)?$' THEN " + dimCols.get(0) + "::numeric ELSE 999999999 END) " + plan.sortDir();
      }
      return dimCols.get(0) + " " + plan.sortDir();
    }
    int sortMeasureIdx = 0;
    for (int i = 0; i < plan.measures().size(); i++) {
      if (plan.measures().get(i).id().equals(plan.sortBy())) {
        sortMeasureIdx = i;
        break;
      }
    }
    return "m_" + sortMeasureIdx + " " + plan.sortDir() + " NULLS LAST, " + dimCols.get(0) + " ASC";
  }

  private record CompiledMeasure(
      String joinSql,
      String aggSql,
      String rawValSql,
      String aggType,
      String percentageScope
  ) {
    String baseAggSql(String rawCol) {
      return switch (aggType) {
        case "count" -> "COUNT(DISTINCT response_id)";
        case "percentOfTotal" -> {
          if ("TOTAL_SELECTIONS".equalsIgnoreCase(percentageScope)) {
            yield "ROUND((COUNT(DISTINCT response_id) * 100.0 / NULLIF(SUM(COUNT(DISTINCT response_id)) OVER (), 0))::numeric, 2)";
          }
          yield "ROUND((COUNT(DISTINCT response_id) * 100.0 / NULLIF(:filteredTotal, 0))::numeric, 2)";
        }
        case "percentOfOption" -> "ROUND((COUNT(DISTINCT CASE WHEN " + rawCol + " = 1 THEN response_id END) * 100.0 / NULLIF(COUNT(DISTINCT response_id), 0))::numeric, 2)";
        case "sum" -> "ROUND(SUM(" + rawCol + ")::numeric, 4)";
        case "avg" -> "ROUND(AVG(" + rawCol + ")::numeric, 4)";
        case "min" -> "ROUND(MIN(" + rawCol + ")::numeric, 4)";
        case "max" -> "ROUND(MAX(" + rawCol + ")::numeric, 4)";
        case "median" -> "ROUND((PERCENTILE_CONT(0.50) WITHIN GROUP (ORDER BY " + rawCol + "))::numeric, 4)";
        case "p90" -> "ROUND((PERCENTILE_CONT(0.90) WITHIN GROUP (ORDER BY " + rawCol + "))::numeric, 4)";
        case "stddev" -> "ROUND(COALESCE(STDDEV_SAMP(" + rawCol + "), 0)::numeric, 4)";
        default -> "COUNT(DISTINCT response_id)";
      };
    }
  }

  private CompiledMeasure compileMeasure(
      int index,
      String alias,
      MeasureItem m,
      PlannedAggregateQuery plan,
      MapSqlParameterSource params,
      AtomicInteger paramSeq) {
    return compileMeasure(index, alias, m, plan, Map.of(), params, paramSeq);
  }

  private CompiledMeasure compileMeasure(
      int index,
      String alias,
      MeasureItem m,
      PlannedAggregateQuery plan,
      Map<String, CompiledComputedExpr> computedExprs,
      MapSqlParameterSource params,
      AtomicInteger paramSeq) {
    String agg = m.agg().toLowerCase();
    if ("count".equals(agg)) {
      return new CompiledMeasure("", "COUNT(DISTINCT fr.id)", "1", "count", m.percentageScope());
    }
    if ("percentoftotal".equals(agg)) {
      String scope = m.percentageScope() != null ? m.percentageScope() : "FILTERED_RESPONSES";
      String sql;
      if ("TOTAL_SELECTIONS".equalsIgnoreCase(scope)) {
        sql = "ROUND((COUNT(DISTINCT fr.id) * 100.0 / NULLIF(SUM(COUNT(DISTINCT fr.id)) OVER (), 0))::numeric, 2)";
      } else if ("PARENT_GROUP".equalsIgnoreCase(scope) && plan.groupBy().size() >= 2) {
        sql = "ROUND((COUNT(DISTINCT fr.id) * 100.0 / NULLIF(SUM(COUNT(DISTINCT fr.id)) OVER (PARTITION BY g0), 0))::numeric, 2)";
      } else {
        sql = "ROUND((COUNT(DISTINCT fr.id) * 100.0 / NULLIF(:filteredTotal, 0))::numeric, 2)";
      }
      return new CompiledMeasure("", sql, "1", "percentOfTotal", scope);
    }

    FieldMeta meta = plan.fieldMetas().get(m.field());
    if ((meta == null && (m.coalesceFields() == null || m.coalesceFields().isEmpty()))) {
      return new CompiledMeasure("", "NULL::numeric", "NULL::numeric", agg, m.percentageScope());
    }

    if ("percentofoption".equals(agg) && meta != null && meta.questionId() != null) {
      String aAlias = "a_m" + index;
      String qParam = "m" + index + "_qid";
      params.addValue(qParam, meta.questionId());
      String targetTextParam = "m" + index + "_optText";
      params.addValue(targetTextParam, m.targetOptionText() != null ? m.targetOptionText().trim().toLowerCase() : "");

      String join = """
          LEFT JOIN answers %s ON %s.response_id = fr.id AND %s.question_id = :%s
          LEFT JOIN answer_options ao_m%d ON ao_m%d.answer_id = %s.id
          LEFT JOIN options o_m%d ON o_m%d.id = ao_m%d.option_id""".formatted(
          aAlias, aAlias, aAlias, qParam, index, index, aAlias, index, index, index);
      String cond = "(LOWER(TRIM(COALESCE(o_m" + index + ".option_text, " + aAlias + ".answer_text, ''))) = :" + targetTextParam + ")";
      String sql = "ROUND((COUNT(DISTINCT CASE WHEN " + cond + " THEN fr.id END) * 100.0 / NULLIF(COUNT(DISTINCT fr.id), 0))::numeric, 2)";
      String rawSql = "CASE WHEN " + cond + " THEN 1 ELSE 0 END";
      return new CompiledMeasure(join, sql, rawSql, "percentOfOption", m.percentageScope());
    }

    String join = "";
    String numExpr;
    if (m.coalesceFields() != null && !m.coalesceFields().isEmpty()) {
      CompiledComputedExpr coal = computedExprs.get("coalesce:m:" + index);
      numExpr = coal != null ? coal.numExpr("fr") : "NULL::numeric";
    } else if (meta != null && meta.storageMapping() == StorageMapping.COMPUTED_EXPRESSION) {
      CompiledComputedExpr ce = computedExprs.get(meta.fieldRef());
      numExpr = ce != null ? ce.numExpr("fr") : "NULL::numeric";
    } else if (meta != null && meta.storageMapping() == StorageMapping.RESPONSES_TABLE) {
      numExpr = "system:answeredQuestionCount".equals(meta.fieldRef())
          ? "fr.answered_question_count::numeric"
          : "fr.applicable_question_count::numeric";
    } else if (meta.storageMapping() == StorageMapping.MATRIX_DATA_JSON) {
      String aAlias = "a_m" + index;
      String qParam = "m" + index + "_qid";
      String rkParam = "m" + index + "_rk";
      params.addValue(qParam, meta.questionId());
      params.addValue(rkParam, meta.matrixRowKey() != null ? meta.matrixRowKey() : "");
      join = "LEFT JOIN answers " + aAlias + " ON " + aAlias + ".response_id = fr.id AND " + aAlias + ".question_id = :" + qParam;
      String raw = "(" + aAlias + ".matrix_data::jsonb ->> :" + rkParam + ")";
      numExpr = "CASE WHEN TRIM(" + raw + ") ~ '^-?[0-9]+(\\.[0-9]+)?$' THEN TRIM(" + raw + ")::numeric END";
    } else {
      String aAlias = "a_m" + index;
      String qParam = "m" + index + "_qid";
      params.addValue(qParam, meta.questionId());
      join = "LEFT JOIN answers " + aAlias + " ON " + aAlias + ".response_id = fr.id AND " + aAlias + ".question_id = :" + qParam;
      numExpr = "COALESCE(" + aAlias + ".answer_number, CASE WHEN TRIM(" + aAlias
          + ".answer_text) ~ '^-?[0-9]+(\\.[0-9]+)?$' THEN TRIM(" + aAlias + ".answer_text)::numeric END)";
    }

    String aggSql = switch (agg) {
      case "sum" -> "ROUND(SUM(" + numExpr + ")::numeric, 4)";
      case "avg" -> "ROUND(AVG(" + numExpr + ")::numeric, 4)";
      case "min" -> "ROUND(MIN(" + numExpr + ")::numeric, 4)";
      case "max" -> "ROUND(MAX(" + numExpr + ")::numeric, 4)";
      case "median" -> "ROUND((PERCENTILE_CONT(0.50) WITHIN GROUP (ORDER BY " + numExpr + "))::numeric, 4)";
      case "p90" -> "ROUND((PERCENTILE_CONT(0.90) WITHIN GROUP (ORDER BY " + numExpr + "))::numeric, 4)";
      case "stddev" -> "ROUND(COALESCE(STDDEV_SAMP(" + numExpr + "), 0)::numeric, 4)";
      default -> "NULL::numeric";
    };

    return new CompiledMeasure(join, aggSql, numExpr, agg, m.percentageScope());
  }

  private Map<String, ResultCellDto> mapMeasureCells(Map<String, Object> dbRow, List<MeasureItem> measures) {
    Map<String, ResultCellDto> cells = new LinkedHashMap<>();
    for (int i = 0; i < measures.size(); i++) {
      MeasureItem m = measures.get(i);
      Object raw = dbRow.get("m_" + i);
      Double val = raw instanceof Number n ? n.doubleValue() : null;
      String display = formatDisplay(val, m.agg());
      cells.put(m.id(), new ResultCellDto(val, display, Collections.emptyList(), false, false));
    }
    return cells;
  }

  private String formatDisplay(Double val, String agg) {
    if (val == null || !Double.isFinite(val)) return "—";
    if ("count".equalsIgnoreCase(agg)) return String.valueOf(Math.round(val));
    if ("percentOfTotal".equalsIgnoreCase(agg) || "percentOfOption".equalsIgnoreCase(agg)) {
      return String.format(java.util.Locale.US, "%.1f%%", val);
    }
    if (Math.abs(val - Math.rint(val)) < 1e-9) {
      return String.valueOf(Math.round(val));
    }
    return String.format(java.util.Locale.US, "%.2f", val).replaceAll("\\.?0+$", "");
  }

  private void applyBestWorstHighlights(List<ResultRowDto> rows, List<MeasureItem> measures) {
    if (rows.size() < 2) return;
    for (MeasureItem m : measures) {
      boolean best = Boolean.TRUE.equals(m.highlightBest());
      boolean worst = Boolean.TRUE.equals(m.highlightWorst());
      if (!best && !worst) continue;

      double minVal = Double.POSITIVE_INFINITY;
      double maxVal = Double.NEGATIVE_INFINITY;
      int validCount = 0;
      for (ResultRowDto r : rows) {
        ResultCellDto c = r.cells().get(m.id());
        if (c != null && c.value() != null && Double.isFinite(c.value())) {
          minVal = Math.min(minVal, c.value());
          maxVal = Math.max(maxVal, c.value());
          validCount++;
        }
      }
      if (validCount < 2 || Math.abs(maxVal - minVal) < 1e-9) continue;

      for (ResultRowDto r : rows) {
        ResultCellDto c = r.cells().get(m.id());
        if (c == null || c.value() == null) continue;
        boolean isB = best && Math.abs(c.value() - maxVal) < 1e-9;
        boolean isW = worst && Math.abs(c.value() - minVal) < 1e-9;
        if (isB || isW) {
          r.cells().put(m.id(), new ResultCellDto(c.value(), c.displayValue(), c.recordIds(), isB, isW));
        }
      }
    }
  }

  private PivotMatrixDto buildPivotMatrix(
      PlannedAggregateQuery plan,
      List<CompiledDimension> dims,
      List<ResultRowDto> rows,
      ResultRowDto grandTotalRow,
      int effectiveLimit) {
    MeasureItem primaryMeasure = plan.measures().get(0);
    String agg = primaryMeasure.agg() != null ? primaryMeasure.agg().toLowerCase() : "count";
    Set<String> rowKeysSet = new LinkedHashSet<>();
    Set<String> colKeysSet = new LinkedHashSet<>();
    Map<String, Map<String, ResultCellDto>> cells = new LinkedHashMap<>();

    for (ResultRowDto r : rows) {
      if (r.groupValues().size() < 2) continue;
      String rk = r.groupValues().get(0);
      String ck = r.groupValues().get(1);
      rowKeysSet.add(rk);
      colKeysSet.add(ck);
      ResultCellDto cell = r.cells().get(primaryMeasure.id());
      if (cell != null) {
        cells.computeIfAbsent(rk, k -> new LinkedHashMap<>()).put(ck, cell);
      }
    }

    CompiledDimension primaryDim = dims.get(0);
    if (primaryDim.isContinuousNumericBin() && primaryDim.binningConfig() != null) {
      var bc = primaryDim.binningConfig();
      if (Boolean.TRUE.equals(bc.fillEmptyTicks()) && bc.minTick() != null && bc.maxTick() != null) {
        double step = bc.stepSize() != null && bc.stepSize() > 0 ? bc.stepSize() : 1.0;
        int decimals = bc.decimalPlaces() != null
            ? Math.max(0, Math.min(4, bc.decimalPlaces()))
            : (step < 1.0 ? 1 : 0);
        String fmt = "%." + decimals + "f";
        for (int idx = 0; idx < 200; idx++) {
          double tick = bc.minTick() + idx * step;
          if (tick > bc.maxTick() + 1e-6) break;
          String label = String.format(java.util.Locale.US, fmt, tick);
          rowKeysSet.add(label);
        }
      }
    }

    List<String> rowKeys = new ArrayList<>(rowKeysSet);
    if (primaryDim.isContinuousNumericBin()) {
      rowKeys.sort((a, b) -> {
        Double da = parseDoubleOrNull(a);
        Double db = parseDoubleOrNull(b);
        if (da != null && db != null) return Double.compare(da, db);
        if (da != null) return -1;
        if (db != null) return 1;
        return a.compareTo(b);
      });
    }
    if (rowKeys.size() > effectiveLimit) {
      rowKeys = new ArrayList<>(rowKeys.subList(0, effectiveLimit));
    }

    List<String> colKeys = new ArrayList<>(colKeysSet);

    boolean isAdditive = "count".equals(agg) || "sum".equals(agg);
    ResultCellDto emptyCell = isAdditive
        ? new ResultCellDto(0.0, "0", Collections.emptyList(), false, false)
        : new ResultCellDto(null, "—", Collections.emptyList(), false, false);
    for (String rk : rowKeys) {
      Map<String, ResultCellDto> rowMap = cells.computeIfAbsent(rk, k -> new LinkedHashMap<>());
      for (String ck : colKeys) {
        rowMap.putIfAbsent(ck, emptyCell);
      }
    }

    Map<String, ResultCellDto> rowTotals = new LinkedHashMap<>();
    Map<String, ResultCellDto> colTotals = new LinkedHashMap<>();
    for (String rk : rowKeys) {
      double sum = 0.0;
      int cnt = 0;
      Map<String, ResultCellDto> rowMap = cells.get(rk);
      for (String ck : colKeys) {
        ResultCellDto c = rowMap != null ? rowMap.get(ck) : null;
        if (c != null && c.value() != null && Double.isFinite(c.value())) {
          sum += c.value();
          cnt++;
        }
      }
      Double totalVal = cnt == 0 ? null : (isAdditive ? sum : sum / cnt);
      rowTotals.put(rk, new ResultCellDto(totalVal, formatDisplay(totalVal, agg), Collections.emptyList(), false, false));
    }
    for (String ck : colKeys) {
      double sum = 0.0;
      int cnt = 0;
      for (String rk : rowKeys) {
        ResultCellDto c = cells.get(rk).get(ck);
        if (c != null && c.value() != null && Double.isFinite(c.value())) {
          sum += c.value();
          cnt++;
        }
      }
      Double totalVal = cnt == 0 ? null : (isAdditive ? sum : sum / cnt);
      colTotals.put(ck, new ResultCellDto(totalVal, formatDisplay(totalVal, agg), Collections.emptyList(), false, false));
    }

    ResultCellDto gtCell = grandTotalRow != null
        ? grandTotalRow.cells().getOrDefault(primaryMeasure.id(), emptyCell)
        : emptyCell;

    String rowLabel = plan.groupBy().get(0).label() != null ? plan.groupBy().get(0).label() : "Nhóm 1";
    String colLabel = plan.groupBy().get(1).label() != null ? plan.groupBy().get(1).label() : "Nhóm 2";
    String mLabel = primaryMeasure.label() != null ? primaryMeasure.label() : primaryMeasure.agg();

    return new PivotMatrixDto(
        rowLabel, colLabel, primaryMeasure.id(), mLabel,
        rowKeys, colKeys, cells, rowTotals, colTotals, gtCell, null
    );
  }

  private static Double parseDoubleOrNull(String s) {
    if (s == null) return null;
    try {
      return Double.parseDouble(s.trim());
    } catch (NumberFormatException ex) {
      return null;
    }
  }
}
