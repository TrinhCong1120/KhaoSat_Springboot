package com.trinhcong1120.survey_service.report_engine.planner;

import com.trinhcong1120.survey_service.entity.Question;
import com.trinhcong1120.survey_service.exception.BadRequestException;
import com.trinhcong1120.survey_service.report_engine.compiler.ComputedFieldCompiler;
import com.trinhcong1120.survey_service.report_engine.compiler.ComputedFieldCompiler.CompiledComputedExpr;
import com.trinhcong1120.survey_service.report_engine.compiler.FilterTreeCompiler;
import com.trinhcong1120.survey_service.report_engine.compiler.GroupByCompiler;
import com.trinhcong1120.survey_service.report_engine.compiler.GroupByCompiler.CompiledDimension;
import com.trinhcong1120.survey_service.report_engine.compiler.RowsQueryExecutor;
import com.trinhcong1120.survey_service.report_engine.dto.AggregateWidgetRequest.GroupByItem;
import com.trinhcong1120.survey_service.report_engine.dto.ComputedFieldDto;
import com.trinhcong1120.survey_service.report_engine.dto.DrillDownRequest;
import com.trinhcong1120.survey_service.report_engine.dto.RowsQueryResponse;
import com.trinhcong1120.survey_service.report_engine.metadata.FieldMeta;
import com.trinhcong1120.survey_service.report_engine.metadata.FieldMetadataRegistry;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.stereotype.Service;

/**
 * Validates Drill-down requests against Widget Definition &
 * FieldMetadataRegistry,
 * compiles group selection conditions safely, and delegates to
 * RowsQueryExecutor.
 */
@Service
public class DrillDownPlanner {

  private static final String EMPTY_GROUP_LABEL = "(Chưa trả lời)";

  private final FieldMetadataRegistry metadataRegistry;
  private final DependencyResolver dependencyResolver;
  private final FilterTreeCompiler filterTreeCompiler;
  private final GroupByCompiler groupByCompiler;
  private final ComputedFieldCompiler computedFieldCompiler;
  private final RowsQueryExecutor rowsQueryExecutor;

  @Autowired
  public DrillDownPlanner(
      FieldMetadataRegistry metadataRegistry,
      DependencyResolver dependencyResolver,
      FilterTreeCompiler filterTreeCompiler,
      GroupByCompiler groupByCompiler,
      ComputedFieldCompiler computedFieldCompiler,
      RowsQueryExecutor rowsQueryExecutor) {
    this.metadataRegistry = metadataRegistry;
    this.dependencyResolver = dependencyResolver;
    this.filterTreeCompiler = filterTreeCompiler;
    this.groupByCompiler = groupByCompiler;
    this.computedFieldCompiler = computedFieldCompiler;
    this.rowsQueryExecutor = rowsQueryExecutor;
  }

  public DrillDownPlanner(
      FieldMetadataRegistry metadataRegistry,
      FilterTreeCompiler filterTreeCompiler,
      GroupByCompiler groupByCompiler,
      RowsQueryExecutor rowsQueryExecutor) {
    this(metadataRegistry, new DependencyResolver(), filterTreeCompiler, groupByCompiler,
        new ComputedFieldCompiler(), rowsQueryExecutor);
  }

  public RowsQueryResponse executeDrillDown(UUID surveyId, DrillDownRequest request, boolean includePii) {
    if (request == null) {
      throw new BadRequestException("Thiếu DrillDownRequest");
    }

    Set<String> requiredRefs = new LinkedHashSet<>();
    if (!Boolean.TRUE.equals(request.ignoreGlobalFilter())) {
      collectFilterFields(request.globalFilterTree(), requiredRefs);
    }
    collectFilterFields(request.filterTree(), requiredRefs);
    if (request.groupBy() != null) {
      for (GroupByItem g : request.groupBy()) {
        if (g.coalesceFields() != null) {
          for (String cf : g.coalesceFields()) {
            if (cf != null && !cf.isBlank())
              requiredRefs.add(cf);
          }
        }
        if (g.field() != null && !g.field().isBlank()) {
          requiredRefs.add(g.field());
        }
      }
    }

    List<ComputedFieldDto> computedFields = request.computedFields() != null ? request.computedFields()
        : Collections.emptyList();
    List<Question> surveyQuestions = !computedFields.isEmpty() ? metadataRegistry.findQuestionsBySurvey(surveyId)
        : Collections.emptyList();
    dependencyResolver.expandComputedDependencies(requiredRefs, computedFields, surveyQuestions);

    Map<String, FieldMeta> fieldMetas = metadataRegistry.resolveAll(surveyId, requiredRefs);

    MapSqlParameterSource params = new MapSqlParameterSource()
        .addValue("surveyId", surveyId)
        .addValue("emptyLabel", EMPTY_GROUP_LABEL);
    AtomicInteger paramSeq = new AtomicInteger(0);

    Map<String, ComputedFieldDto> computedById = ComputedFieldCompiler.indexComputedFields(computedFields);
    Map<String, CompiledComputedExpr> computedExprs = computedFieldCompiler.compileAll(
        computedFields, fieldMetas, surveyQuestions, params, paramSeq);
    if (request.groupBy() != null) {
      for (int i = 0; i < request.groupBy().size(); i++) {
        GroupByItem gb = request.groupBy().get(i);
        if (gb.coalesceFields() != null && !gb.coalesceFields().isEmpty()) {
          computedExprs.put("coalesce:gb:" + i,
              computedFieldCompiler.compileCoalesce(gb.coalesceFields(), computedById, computedExprs, fieldMetas,
                  Map.of(), params, paramSeq));
        }
      }
    }

    String globalPred = Boolean.TRUE.equals(request.ignoreGlobalFilter())
        ? "TRUE"
        : filterTreeCompiler.compile(request.globalFilterTree(), fieldMetas, params, paramSeq, computedExprs);
    String widgetPred = filterTreeCompiler.compile(request.filterTree(), fieldMetas, params, paramSeq, computedExprs);

    StringBuilder joins = new StringBuilder();
    List<String> groupPreds = new ArrayList<>();

    List<GroupByItem> groupBy = request.groupBy() != null ? request.groupBy() : List.of();
    List<String> selectedValues = request.selectedGroupValues() != null ? request.selectedGroupValues() : List.of();

    int pairs = Math.min(groupBy.size(), selectedValues.size());
    for (int i = 0; i < pairs; i++) {
      GroupByItem gb = groupBy.get(i);
      String selectedVal = selectedValues.get(i);
      if (selectedVal == null)
        continue;

      FieldMeta meta = fieldMetas.get(gb.field());
      if (meta == null && (gb.coalesceFields() == null || gb.coalesceFields().isEmpty()))
        continue;

      // GroupByCompiler references `fr.id` as the response alias; alias `r` in outer
      // query -> replace `fr.` with `r.`
      CompiledDimension dim = groupByCompiler.compile(i, gb, meta, params, computedExprs);
      if (!dim.joinSql().isBlank()) {
        joins.append(dim.joinSql().replace("fr.id", "r.id")).append("\n");
      }
      String exprOnR = dim.groupExprSql().replace("fr.", "r.");
      String valParam = "dd_val_" + i;
      params.addValue(valParam, selectedVal);
      groupPreds.add("(" + exprOnR + " = :" + valParam + ")");
    }

    String whereSql = "r.survey_id = :surveyId AND (" + globalPred + ") AND (" + widgetPred + ")";
    if (!groupPreds.isEmpty()) {
      whereSql += " AND " + String.join(" AND ", groupPreds);
    }

    int limit = rowsQueryExecutor.clampLimit(request.page() != null ? request.page().limit() : null);
    String cursor = request.page() != null ? request.page().cursor() : null;

    return rowsQueryExecutor.executePaged(
        surveyId,
        whereSql,
        joins.toString(),
        params,
        request.fields(),
        false,
        limit,
        cursor,
        includePii);
  }

  @SuppressWarnings("unchecked")
  private void collectFilterFields(Map<String, Object> node, Set<String> out) {
    if (node == null)
      return;
    if ("rule".equals(node.get("kind")) && node.get("field") != null) {
      out.add(String.valueOf(node.get("field")));
      return;
    }
    if (node.get("children") instanceof List<?> children) {
      for (Object c : children) {
        if (c instanceof Map<?, ?> m)
          collectFilterFields((Map<String, Object>) m, out);
      }
    }
  }
}
