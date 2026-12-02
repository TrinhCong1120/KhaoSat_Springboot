package com.trinhcong1120.survey_service.report_engine.planner;

import com.trinhcong1120.survey_service.entity.Question;
import com.trinhcong1120.survey_service.report_engine.config.ReportEngineProperties;
import com.trinhcong1120.survey_service.report_engine.dto.AggregateWidgetRequest;
import com.trinhcong1120.survey_service.report_engine.dto.AggregateWidgetRequest.GroupByItem;
import com.trinhcong1120.survey_service.report_engine.dto.AggregateWidgetRequest.MeasureItem;
import com.trinhcong1120.survey_service.report_engine.dto.AggregateWidgetRequest.ViewOptionsItem;
import com.trinhcong1120.survey_service.report_engine.dto.ComputedFieldDto;
import com.trinhcong1120.survey_service.report_engine.metadata.FieldMeta;
import com.trinhcong1120.survey_service.report_engine.metadata.FieldMetadataRegistry;
import com.trinhcong1120.survey_service.report_engine.planner.MinimalQueryPlanner.UnsupportedSliceException;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Service;

/**
 * Full Phase 2 Report Query Planner supporting:
 * - 0..3 GroupBy dimensions (KPI, 1D, 2D Pivot, 3D)
 * - Nested AND/OR globalFilterTree + per-widget filterTree
 * - 1..10 Measures (count, sum, avg, min, max, median, p90, stddev, percentOfTotal, percentOfOption)
 * - Top N + Other & High Cardinality Protection
 */
@Service
public class ReportQueryPlanner {

  private static final int MAX_GROUP_DIMENSIONS = 3;
  private static final int MAX_MEASURES = 10;
  private static final Set<String> SUPPORTED_AGGS = Set.of(
      "count", "sum", "avg", "min", "max", "median", "p90", "stddev", "percentOfTotal", "percentOfOption"
  );

  private final DependencyResolver dependencyResolver;
  private final FieldMetadataRegistry metadataRegistry;
  private final ReportEngineProperties properties;

  public ReportQueryPlanner(
      DependencyResolver dependencyResolver,
      FieldMetadataRegistry metadataRegistry,
      ReportEngineProperties properties) {
    this.dependencyResolver = dependencyResolver;
    this.metadataRegistry = metadataRegistry;
    this.properties = properties;
  }

  public record PlannedAggregateQuery(
      UUID surveyId,
      String widgetId,
      String chartType,
      List<GroupByItem> groupBy,
      List<MeasureItem> measures,
      Map<String, Object> globalFilterTree,
      Map<String, Object> filterTree,
      boolean ignoreGlobalFilter,
      boolean showEmptyGroups,
      String sortBy,
      String sortDir,
      int maxGroups,
      Integer topN,
      boolean includeOther,
      boolean includeGrandTotal,
      boolean pivot,
      Map<String, FieldMeta> fieldMetas,
      List<ComputedFieldDto> computedFields,
      List<Question> surveyQuestions,
      boolean previewMode
  ) {
    public PlannedAggregateQuery(
        UUID surveyId,
        String widgetId,
        String chartType,
        List<GroupByItem> groupBy,
        List<MeasureItem> measures,
        Map<String, Object> globalFilterTree,
        Map<String, Object> filterTree,
        boolean ignoreGlobalFilter,
        boolean showEmptyGroups,
        String sortBy,
        String sortDir,
        int maxGroups,
        Integer topN,
        boolean includeOther,
        boolean includeGrandTotal,
        boolean pivot,
        Map<String, FieldMeta> fieldMetas,
        List<ComputedFieldDto> computedFields,
        List<Question> surveyQuestions) {
      this(surveyId, widgetId, chartType, groupBy, measures, globalFilterTree, filterTree,
          ignoreGlobalFilter, showEmptyGroups, sortBy, sortDir, maxGroups, topN,
          includeOther, includeGrandTotal, pivot, fieldMetas, computedFields, surveyQuestions, false);
    }

    public PlannedAggregateQuery(
        UUID surveyId,
        String widgetId,
        String chartType,
        List<GroupByItem> groupBy,
        List<MeasureItem> measures,
        Map<String, Object> globalFilterTree,
        Map<String, Object> filterTree,
        boolean ignoreGlobalFilter,
        boolean showEmptyGroups,
        String sortBy,
        String sortDir,
        int maxGroups,
        Integer topN,
        boolean includeOther,
        boolean includeGrandTotal,
        boolean pivot,
        Map<String, FieldMeta> fieldMetas) {
      this(surveyId, widgetId, chartType, groupBy, measures, globalFilterTree, filterTree,
          ignoreGlobalFilter, showEmptyGroups, sortBy, sortDir, maxGroups, topN,
          includeOther, includeGrandTotal, pivot, fieldMetas, List.of(), List.of(), false);
    }
  }

  public PlannedAggregateQuery plan(UUID surveyId, AggregateWidgetRequest request) {
    if (request == null || request.widgetId() == null || request.widgetId().isBlank()) {
      throw new UnsupportedSliceException("INVALID_REQUEST", "Thiếu widgetId");
    }

    List<GroupByItem> groupBy = request.groupBy() != null ? request.groupBy() : Collections.emptyList();
    if (groupBy.size() > MAX_GROUP_DIMENSIONS) {
      throw new UnsupportedSliceException("GROUP_BY_TOO_DEEP",
          "Tối đa " + MAX_GROUP_DIMENSIONS + " chiều gom nhóm được hỗ trợ");
    }

    List<MeasureItem> measures = request.measures() != null ? request.measures() : Collections.emptyList();
    if (measures.isEmpty() || measures.size() > MAX_MEASURES) {
      throw new UnsupportedSliceException("MEASURE_CARDINALITY",
          "Số lượng chỉ số đo lường phải từ 1 đến " + MAX_MEASURES);
    }

    for (MeasureItem m : measures) {
      if (m.agg() == null || !SUPPORTED_AGGS.contains(m.agg())) {
        throw new UnsupportedSliceException("MEASURE_AGG_NOT_SUPPORTED",
            "Phép đo chưa hỗ trợ: " + m.agg());
      }
    }

    List<Question> surveyQuestions = (request.computedFields() != null && !request.computedFields().isEmpty())
        ? metadataRegistry.findQuestionsBySurvey(surveyId)
        : Collections.emptyList();
    Set<String> requiredRefs = dependencyResolver.resolveRequiredFields(request, surveyQuestions);
    Map<String, FieldMeta> fieldMetas = metadataRegistry.resolveAll(surveyId, requiredRefs);

    ViewOptionsItem vo = request.viewOptions();
    boolean showEmpty = vo != null && Boolean.TRUE.equals(vo.showEmptyGroups());
    String sortBy = vo != null && vo.sortBy() != null && !vo.sortBy().isBlank() ? vo.sortBy() : "metric";
    String sortDir = vo != null && "asc".equalsIgnoreCase(vo.sortDir()) ? "ASC" : "DESC";

    int hardMax = Math.max(1, properties.getMaxGroups());
    int requestedMax = vo != null && vo.maxGroups() != null ? vo.maxGroups() : hardMax;
    int maxGroups = Math.max(1, Math.min(requestedMax, hardMax));

    Integer topN = vo != null && vo.topN() != null && vo.topN() > 0
        ? Math.min(vo.topN(), hardMax)
        : null;
    boolean includeOther = vo != null && vo.includeOther() != null
        ? vo.includeOther()
        : (topN != null);

    boolean includeGrandTotal = vo == null || vo.includeGrandTotal() == null || vo.includeGrandTotal();
    boolean pivot = vo != null && Boolean.TRUE.equals(vo.pivot());

    return new PlannedAggregateQuery(
        surveyId,
        request.widgetId(),
        request.chartType(),
        groupBy,
        measures,
        request.globalFilterTree(),
        request.filterTree(),
        Boolean.TRUE.equals(request.ignoreGlobalFilter()),
        showEmpty,
        sortBy,
        sortDir,
        maxGroups,
        topN,
        includeOther,
        includeGrandTotal,
        pivot,
        fieldMetas,
        request.computedFields() != null ? request.computedFields() : Collections.emptyList(),
        surveyQuestions,
        Boolean.TRUE.equals(request.previewMode())
    );
  }
}

