package com.trinhcong1120.survey_service.report_engine.planner;

import com.trinhcong1120.survey_service.entity.Question;
import com.trinhcong1120.survey_service.report_engine.compiler.ComputedFieldCompiler;
import com.trinhcong1120.survey_service.report_engine.dto.AggregateWidgetRequest;
import com.trinhcong1120.survey_service.report_engine.dto.AggregateWidgetRequest.GroupByItem;
import com.trinhcong1120.survey_service.report_engine.dto.AggregateWidgetRequest.MeasureItem;
import com.trinhcong1120.survey_service.report_engine.dto.ComputedFieldDto;
import com.trinhcong1120.survey_service.report_engine.formula.FormulaAst;
import com.trinhcong1120.survey_service.report_engine.formula.FormulaAst.BinaryOp;
import com.trinhcong1120.survey_service.report_engine.formula.FormulaAst.Call;
import com.trinhcong1120.survey_service.report_engine.formula.FormulaAst.Ref;
import com.trinhcong1120.survey_service.report_engine.formula.FormulaAst.UnaryOp;
import com.trinhcong1120.survey_service.report_engine.formula.FormulaParser;
import com.trinhcong1120.survey_service.report_engine.planner.MinimalQueryPlanner.UnsupportedSliceException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Component;

/**
 * Extracts and deduplicates all FieldRefs required by a widget query
 * across filters, groupBy dimensions, measures, coalesceFields, and computedFields.
 */
@Component
public class DependencyResolver {

  private static final int MAX_FILTER_DEPTH = 6;

  public Set<String> resolveRequiredFields(AggregateWidgetRequest request) {
    return resolveRequiredFields(request, List.of());
  }

  public Set<String> resolveRequiredFields(
      AggregateWidgetRequest request,
      List<Question> surveyQuestions) {
    Set<String> refs = new LinkedHashSet<>();

    if (!Boolean.TRUE.equals(request.ignoreGlobalFilter())) {
      collectFilterFields(request.globalFilterTree(), refs, 0);
    }
    collectFilterFields(request.filterTree(), refs, 0);

    if (request.groupBy() != null) {
      for (GroupByItem g : request.groupBy()) {
        if (g.coalesceFields() != null) {
          for (String cf : g.coalesceFields()) {
            addFieldRef(refs, cf);
          }
        }
        addFieldRef(refs, g.field());
      }
    }

    if (request.measures() != null) {
      for (MeasureItem m : request.measures()) {
        if (m.coalesceFields() != null) {
          for (String cf : m.coalesceFields()) {
            addFieldRef(refs, cf);
          }
        }
        addFieldRef(refs, m.field());
      }
    }

    expandComputedDependencies(refs, request.computedFields(), surveyQuestions);
    return refs;
  }

  public void expandComputedDependencies(
      Set<String> refs,
      List<ComputedFieldDto> computedFields,
      List<Question> surveyQuestions) {
    Map<String, ComputedFieldDto> byId = ComputedFieldCompiler.indexComputedFields(computedFields);
    if (refs.stream().noneMatch(r -> r.startsWith("computed:"))) {
      return;
    }

    Map<String, String> questionIdByLabel = new HashMap<>();
    if (surveyQuestions != null) {
      for (Question q : surveyQuestions) {
        if (q.getId() != null && q.getQuestionText() != null && !q.getQuestionText().isBlank()) {
          questionIdByLabel.putIfAbsent(q.getQuestionText().trim().toLowerCase(Locale.ROOT), q.getId().toString());
        }
      }
    }

    Set<String> visited = new HashSet<>();
    Set<String> visiting = new HashSet<>();
    List<String> initial = List.copyOf(refs);
    for (String ref : initial) {
      if (ref.startsWith("computed:")) {
        collectComputedDeps(ref, byId, questionIdByLabel, refs, visited, visiting);
      }
    }
  }

  private void collectComputedDeps(
      String computedRef,
      Map<String, ComputedFieldDto> byId,
      Map<String, String> questionIdByLabel,
      Set<String> refs,
      Set<String> visited,
      Set<String> visiting) {
    String rawId = computedRef.startsWith("computed:")
        ? computedRef.substring("computed:".length())
        : computedRef;
    if (visited.contains(rawId)) return;
    if (!visiting.add(rawId)) {
      throw new UnsupportedSliceException(
          "FORMULA_CIRCULAR_DEPENDENCY",
          "Phát hiện vòng lặp phụ thuộc giữa các cột tự tạo tại: " + rawId);
    }

    ComputedFieldDto dto = byId.get(rawId);
    if (dto == null) {
      visiting.remove(rawId);
      throw new UnsupportedSliceException(
          "COMPUTED_FIELD_NOT_FOUND",
          "Không tìm thấy định nghĩa cột tự tạo: computed:" + rawId);
    }

    String kind = dto.kind() != null ? dto.kind() : "formula";
    if ("formula".equals(kind)) {
      FormulaAst ast = FormulaParser.parse(dto.expression());
      Set<String> directRefs = new LinkedHashSet<>();
      collectAstRefs(ast, questionIdByLabel, directRefs);
      for (String dep : directRefs) {
        refs.add(dep);
        if (dep.startsWith("computed:")) {
          collectComputedDeps(dep, byId, questionIdByLabel, refs, visited, visiting);
        }
      }
    } else if (dto.sourceField() != null && !dto.sourceField().isBlank()) {
      refs.add(dto.sourceField());
      if (dto.sourceField().startsWith("computed:")) {
        collectComputedDeps(dto.sourceField(), byId, questionIdByLabel, refs, visited, visiting);
      }
    }

    visiting.remove(rawId);
    visited.add(rawId);
  }

  private void collectAstRefs(FormulaAst node, Map<String, String> questionIdByLabel, Set<String> out) {
    if (node instanceof Ref r) {
      out.add(ComputedFieldCompiler.resolveAstRef(r, Map.of(), questionIdByLabel));
    } else if (node instanceof UnaryOp u) {
      collectAstRefs(u.operand(), questionIdByLabel, out);
    } else if (node instanceof BinaryOp b) {
      collectAstRefs(b.left(), questionIdByLabel, out);
      collectAstRefs(b.right(), questionIdByLabel, out);
    } else if (node instanceof Call c) {
      for (FormulaAst arg : c.args()) {
        collectAstRefs(arg, questionIdByLabel, out);
      }
    }
  }

  private void collectFilterFields(Map<String, Object> node, Set<String> refs, int depth) {
    if (node == null || node.isEmpty()) return;
    if (depth > MAX_FILTER_DEPTH) {
      throw new UnsupportedSliceException("FILTER_TOO_DEEP",
          "Độ sâu bộ lọc vượt quá giới hạn cho phép (" + MAX_FILTER_DEPTH + ")");
    }
    Object kindObj = node.get("kind");
    String kind = kindObj != null ? String.valueOf(kindObj) : "";
    if ("rule".equals(kind)) {
      Object fieldObj = node.get("field");
      if (fieldObj != null) {
        addFieldRef(refs, String.valueOf(fieldObj));
      }
      return;
    }
    Object childrenObj = node.get("children");
    if (childrenObj instanceof List<?> children) {
      for (Object child : children) {
        if (child instanceof Map<?, ?> childMap) {
          @SuppressWarnings("unchecked")
          Map<String, Object> typedMap = (Map<String, Object>) childMap;
          collectFilterFields(typedMap, refs, depth + 1);
        }
      }
    }
  }

  private void addFieldRef(Set<String> refs, String field) {
    if (field == null || field.isBlank() || "responses".equals(field)) {
      return;
    }
    refs.add(field);
  }
}
