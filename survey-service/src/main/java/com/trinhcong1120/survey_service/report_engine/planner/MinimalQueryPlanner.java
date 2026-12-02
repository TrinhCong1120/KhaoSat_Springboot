package com.trinhcong1120.survey_service.report_engine.planner;

import com.trinhcong1120.survey_service.report_engine.config.ReportEngineProperties;
import com.trinhcong1120.survey_service.report_engine.dto.AggregateWidgetRequest;
import com.trinhcong1120.survey_service.report_engine.dto.AggregateWidgetRequest.GroupByItem;
import com.trinhcong1120.survey_service.report_engine.dto.AggregateWidgetRequest.MeasureItem;
import com.trinhcong1120.survey_service.report_engine.metadata.FieldMeta;
import com.trinhcong1120.survey_service.report_engine.metadata.FieldMetadataRegistry;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Service;

/**
 * Minimal Query Planner for Phase 1 Vertical Slice:
 * Bar Chart + Group By 1 Field (exact) + Count.
 */
@Service
public class MinimalQueryPlanner {

  private final FieldMetadataRegistry metadataRegistry;
  private final ReportEngineProperties properties;

  public MinimalQueryPlanner(
      FieldMetadataRegistry metadataRegistry,
      ReportEngineProperties properties) {
    this.metadataRegistry = metadataRegistry;
    this.properties = properties;
  }

  public record PlannedBarCountQuery(
      UUID surveyId,
      String widgetId,
      FieldMeta groupField,
      String metricLabel,
      boolean showEmptyGroups,
      String sortBy,
      String sortDir,
      int maxGroups
  ) {}

  public PlannedBarCountQuery plan(UUID surveyId, AggregateWidgetRequest request) {
    if (request == null || request.widgetId() == null || request.widgetId().isBlank()) {
      throw new UnsupportedSliceException("INVALID_REQUEST", "Thiếu widgetId");
    }

    if (hasFilterRules(request.filterTree()) ||
        (!Boolean.TRUE.equals(request.ignoreGlobalFilter()) && hasFilterRules(request.globalFilterTree()))) {
      throw new UnsupportedSliceException("FILTER_NOT_SUPPORTED_IN_PHASE1",
          "Phase 1 chưa hỗ trợ filterTree; vui lòng dùng fallback hoặc đợi Phase 2");
    }

    if (request.groupBy() == null || request.groupBy().size() != 1) {
      throw new UnsupportedSliceException("GROUP_BY_CARDINALITY",
          "Phase 1 chỉ hỗ trợ Group By đúng 1 trường");
    }

    GroupByItem gb = request.groupBy().get(0);
    String transform = gb.transform() == null || gb.transform().isBlank() ? "exact" : gb.transform();
    if (!"exact".equals(transform)) {
      throw new UnsupportedSliceException("TRANSFORM_NOT_SUPPORTED",
          "Phase 1 chỉ hỗ trợ transform=exact, nhận được: " + transform);
    }

    if (request.measures() == null || request.measures().size() != 1) {
      throw new UnsupportedSliceException("MEASURE_CARDINALITY",
          "Phase 1 chỉ hỗ trợ đúng 1 measure");
    }

    MeasureItem measure = request.measures().get(0);
    if (!"count".equalsIgnoreCase(measure.agg())) {
      throw new UnsupportedSliceException("MEASURE_AGG_NOT_SUPPORTED",
          "Phase 1 chỉ hỗ trợ agg=count, nhận được: " + measure.agg());
    }

    FieldMeta groupMeta = metadataRegistry.resolveRequired(surveyId, gb.field());
    if (!groupMeta.groupable()) {
      throw new UnsupportedSliceException("FIELD_NOT_GROUPABLE",
          "Trường không hỗ trợ gom nhóm: " + gb.field());
    }

    boolean showEmpty = request.viewOptions() != null
        && Boolean.TRUE.equals(request.viewOptions().showEmptyGroups());
    String sortBy = request.viewOptions() != null && request.viewOptions().sortBy() != null
        ? request.viewOptions().sortBy()
        : "metric";
    String sortDir = request.viewOptions() != null && "asc".equalsIgnoreCase(request.viewOptions().sortDir())
        ? "ASC"
        : "DESC";
    int requestedMax = request.viewOptions() != null && request.viewOptions().maxGroups() != null
        ? request.viewOptions().maxGroups()
        : properties.getMaxGroups();
    int maxGroups = Math.max(1, Math.min(requestedMax, Math.max(1, properties.getMaxGroups())));

    String metricLabel = measure.label() != null && !measure.label().isBlank()
        ? measure.label()
        : "Số phiếu (N)";

    return new PlannedBarCountQuery(
        surveyId,
        request.widgetId(),
        groupMeta,
        metricLabel,
        showEmpty,
        sortBy,
        sortDir,
        maxGroups
    );
  }

  private boolean hasFilterRules(Map<String, Object> tree) {
    if (tree == null || tree.isEmpty()) return false;
    Object children = tree.get("children");
    return children instanceof List<?> list && !list.isEmpty();
  }

  public static class UnsupportedSliceException extends RuntimeException {
    private final String code;

    public UnsupportedSliceException(String code, String message) {
      super(message);
      this.code = code;
    }

    public String getCode() {
      return code;
    }
  }
}

