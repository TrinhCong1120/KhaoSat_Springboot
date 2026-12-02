package com.trinhcong1120.survey_service.report_engine.compiler;

import com.trinhcong1120.survey_service.exception.BadRequestException;
import com.trinhcong1120.survey_service.report_engine.compiler.ComputedFieldCompiler.CompiledComputedExpr;
import com.trinhcong1120.survey_service.report_engine.metadata.FieldMeta;
import com.trinhcong1120.survey_service.report_engine.metadata.FieldMeta.DataType;
import com.trinhcong1120.survey_service.report_engine.metadata.FieldMeta.StorageMapping;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.stereotype.Component;

/**
 * Compiles nested AND/OR FilterTrees and all 16 FilterOperators into
 * safe, parameterized PostgreSQL predicates on responses alias `r`.
 */
@Component
public class FilterTreeCompiler {

  private static final int MAX_IN_LIST = 500;
  private static final int MAX_REGEX_LEN = 200;

  public String compile(
      Map<String, Object> filterTree,
      Map<String, FieldMeta> fieldMetas,
      MapSqlParameterSource params,
      AtomicInteger paramSeq) {
    return compile(filterTree, fieldMetas, params, paramSeq, Map.of());
  }

  public String compile(
      Map<String, Object> filterTree,
      Map<String, FieldMeta> fieldMetas,
      MapSqlParameterSource params,
      AtomicInteger paramSeq,
      Map<String, CompiledComputedExpr> computedExprs) {
    if (filterTree == null || filterTree.isEmpty()) {
      return "TRUE";
    }
    return compileNode(filterTree, fieldMetas, params, paramSeq, computedExprs != null ? computedExprs : Map.of());
  }

  @SuppressWarnings("unchecked")
  private String compileNode(
      Map<String, Object> node,
      Map<String, FieldMeta> fieldMetas,
      MapSqlParameterSource params,
      AtomicInteger paramSeq,
      Map<String, CompiledComputedExpr> computedExprs) {
    if (node == null || node.isEmpty()) {
      return "TRUE";
    }
    String kind = String.valueOf(node.getOrDefault("kind", ""));
    if ("rule".equals(kind)) {
      return compileRule(node, fieldMetas, params, paramSeq, computedExprs);
    }

    String logic = "OR".equalsIgnoreCase(String.valueOf(node.get("logic"))) ? "OR" : "AND";
    Object childrenObj = node.get("children");
    if (!(childrenObj instanceof List<?> children) || children.isEmpty()) {
      return "TRUE";
    }

    List<String> parts = new ArrayList<>();
    for (Object childObj : children) {
      if (!(childObj instanceof Map<?, ?> childMap)) continue;
      Map<String, Object> child = (Map<String, Object>) childMap;
      if (!isNodeComplete(child)) continue;
      String compiled = compileNode(child, fieldMetas, params, paramSeq, computedExprs);
      if (!"TRUE".equals(compiled)) {
        parts.add("(" + compiled + ")");
      }
    }

    if (parts.isEmpty()) {
      return "TRUE";
    }
    return String.join(" " + logic + " ", parts);
  }

  @SuppressWarnings("unchecked")
  private boolean isNodeComplete(Map<String, Object> node) {
    String kind = String.valueOf(node.getOrDefault("kind", ""));
    if ("group".equals(kind)) {
      Object ch = node.get("children");
      if (!(ch instanceof List<?> list)) return false;
      for (Object item : list) {
        if (item instanceof Map<?, ?> m && isNodeComplete((Map<String, Object>) m)) {
          return true;
        }
      }
      return false;
    }
    if (!"rule".equals(kind)) return false;
    Object field = node.get("field");
    Object op = node.get("operator");
    if (field == null || op == null || String.valueOf(field).isBlank()) return false;
    String opStr = String.valueOf(op);
    if ("isEmpty".equals(opStr) || "isNotEmpty".equals(opStr)) return true;
    Object val = node.get("value");
    if ("in".equals(opStr) || "notIn".equals(opStr)) {
      if (val instanceof List<?> l) return !l.isEmpty();
      return val != null && !String.valueOf(val).trim().isEmpty();
    }
    if ("between".equals(opStr)) {
      Object valTo = node.get("valueTo");
      return val != null && !String.valueOf(val).trim().isEmpty()
          && valTo != null && !String.valueOf(valTo).trim().isEmpty();
    }
    return val != null && !String.valueOf(val).trim().isEmpty();
  }

  private String compileRule(
      Map<String, Object> rule,
      Map<String, FieldMeta> fieldMetas,
      MapSqlParameterSource params,
      AtomicInteger paramSeq,
      Map<String, CompiledComputedExpr> computedExprs) {
    String fieldRef = String.valueOf(rule.get("field"));
    String op = String.valueOf(rule.get("operator"));
    Object rawVal = rule.get("value");
    Object rawValTo = rule.get("valueTo");

    FieldMeta meta = fieldMetas.get(fieldRef);
    if (meta == null) {
      throw new BadRequestException("Không tìm thấy metadata cho trường lọc: " + fieldRef);
    }

    if (meta.storageMapping() == StorageMapping.COMPUTED_EXPRESSION) {
      CompiledComputedExpr ce = computedExprs.get(fieldRef);
      if (ce == null) {
        throw new BadRequestException("Không tìm thấy biểu thức đã biên dịch cho: " + fieldRef);
      }
      return compileComputedRule(ce, op, rawVal, rawValTo, params, paramSeq);
    }

    if (meta.storageMapping() == StorageMapping.RESPONSES_TABLE) {
      return compileSystemFieldRule(meta, op, rawVal, rawValTo, params, paramSeq);
    }

    String qParam = "fp_" + paramSeq.getAndIncrement();
    params.addValue(qParam, meta.questionId());

    if ("isEmpty".equals(op)) {
      return buildEmptyCheck(meta, qParam, true);
    }
    if ("isNotEmpty".equals(op)) {
      return buildEmptyCheck(meta, qParam, false);
    }

    if (meta.storageMapping() == StorageMapping.ANSWER_OPTIONS_TABLE) {
      return compileChoiceRule(qParam, op, rawVal, params, paramSeq);
    }

    if (meta.storageMapping() == StorageMapping.MATRIX_DATA_JSON) {
      return compileMatrixRule(meta, qParam, op, rawVal, rawValTo, params, paramSeq);
    }

    return compileAnswerScalarRule(meta, qParam, op, rawVal, rawValTo, params, paramSeq);
  }

  private String buildEmptyCheck(FieldMeta meta, String qParam, boolean wantEmpty) {
    String existsNonEmpty;
    if (meta.storageMapping() == StorageMapping.ANSWER_OPTIONS_TABLE) {
      existsNonEmpty = """
          EXISTS (
            SELECT 1 FROM answers a
            WHERE a.response_id = r.id AND a.question_id = :%s
              AND (
                EXISTS (SELECT 1 FROM answer_options ao WHERE ao.answer_id = a.id)
                OR NULLIF(TRIM(a.answer_text), '') IS NOT NULL
              )
          )""".formatted(qParam);
    } else if (meta.storageMapping() == StorageMapping.MATRIX_DATA_JSON) {
      existsNonEmpty = """
          EXISTS (
            SELECT 1 FROM answers a
            WHERE a.response_id = r.id AND a.question_id = :%s
              AND NULLIF(TRIM(a.matrix_data), '') IS NOT NULL
          )""".formatted(qParam);
    } else {
      existsNonEmpty = """
          EXISTS (
            SELECT 1 FROM answers a
            WHERE a.response_id = r.id AND a.question_id = :%s
              AND (
                NULLIF(TRIM(a.answer_text), '') IS NOT NULL
                OR a.answer_number IS NOT NULL
                OR a.answer_date IS NOT NULL
                OR NULLIF(TRIM(a.province), '') IS NOT NULL
              )
          )""".formatted(qParam);
    }
    return wantEmpty ? "NOT " + existsNonEmpty : existsNonEmpty;
  }

  private String compileChoiceRule(
      String qParam,
      String op,
      Object rawVal,
      MapSqlParameterSource params,
      AtomicInteger paramSeq) {
    boolean negated = "notEquals".equals(op) || "notContains".equals(op) || "notIn".equals(op);
    String baseOp = switch (op) {
      case "notEquals" -> "equals";
      case "notContains" -> "contains";
      case "notIn" -> "in";
      default -> op;
    };

    String predicate = buildTextPredicate("o.option_text", baseOp, rawVal, params, paramSeq);
    String matchExists = """
        EXISTS (
          SELECT 1 FROM answers a
          JOIN answer_options ao ON ao.answer_id = a.id
          JOIN options o ON o.id = ao.option_id
          WHERE a.response_id = r.id AND a.question_id = :%s AND (%s)
        )""".formatted(qParam, predicate);

    if (!negated) {
      return matchExists;
    }
    String hasAny = """
        EXISTS (
          SELECT 1 FROM answers a
          JOIN answer_options ao ON ao.answer_id = a.id
          WHERE a.response_id = r.id AND a.question_id = :%s
        )""".formatted(qParam);
    return "(" + hasAny + " AND NOT " + matchExists + ")";
  }

  private String compileMatrixRule(
      FieldMeta meta,
      String qParam,
      String op,
      Object rawVal,
      Object rawValTo,
      MapSqlParameterSource params,
      AtomicInteger paramSeq) {
    String rowKeyParam = "fp_" + paramSeq.getAndIncrement();
    params.addValue(rowKeyParam, meta.matrixRowKey() != null ? meta.matrixRowKey() : "");
    String expr = "(a.matrix_data::jsonb ->> :" + rowKeyParam + ")";
    boolean negated = "notEquals".equals(op) || "notContains".equals(op) || "notIn".equals(op);
    String baseOp = switch (op) {
      case "notEquals" -> "equals";
      case "notContains" -> "contains";
      case "notIn" -> "in";
      default -> op;
    };
    String pred = buildTextPredicate(expr, baseOp, rawVal, params, paramSeq);
    String match = """
        EXISTS (
          SELECT 1 FROM answers a
          WHERE a.response_id = r.id AND a.question_id = :%s
            AND NULLIF(TRIM(a.matrix_data), '') IS NOT NULL
            AND NULLIF(TRIM(%s), '') IS NOT NULL
            AND (%s)
        )""".formatted(qParam, expr, pred);
    if (!negated) return match;
    String hasVal = """
        EXISTS (
          SELECT 1 FROM answers a
          WHERE a.response_id = r.id AND a.question_id = :%s
            AND NULLIF(TRIM(%s), '') IS NOT NULL
        )""".formatted(qParam, expr);
    return "(" + hasVal + " AND NOT " + match + ")";
  }

  private String compileAnswerScalarRule(
      FieldMeta meta,
      String qParam,
      String op,
      Object rawVal,
      Object rawValTo,
      MapSqlParameterSource params,
      AtomicInteger paramSeq) {
    boolean negated = "notEquals".equals(op) || "notContains".equals(op) || "notIn".equals(op);
    String baseOp = switch (op) {
      case "notEquals" -> "equals";
      case "notContains" -> "contains";
      case "notIn" -> "in";
      default -> op;
    };

    String predicate;
    if (meta.dataType() == DataType.DATE) {
      String dateExpr = "COALESCE(a.answer_date::date, NULLIF(TRIM(a.answer_text), '')::date)";
      predicate = buildDatePredicate(dateExpr, baseOp, rawVal, rawValTo, params, paramSeq);
    } else if (meta.dataType() == DataType.NUMBER || isNumericComparison(baseOp, rawVal)) {
      String numExpr = "COALESCE(a.answer_number, CASE WHEN TRIM(a.answer_text) ~ '^-?[0-9]+(\\.[0-9]+)?$' THEN TRIM(a.answer_text)::numeric END)";
      if ("gt".equals(baseOp) || "gte".equals(baseOp) || "lt".equals(baseOp) || "lte".equals(baseOp)
          || "between".equals(baseOp) || ("equals".equals(baseOp) && parseNumber(rawVal) != null)) {
        predicate = buildNumericPredicate(numExpr, baseOp, rawVal, rawValTo, params, paramSeq);
      } else {
        String txtExpr = "COALESCE(NULLIF(TRIM(a.answer_text), ''), a.answer_number::text)";
        predicate = buildTextPredicate(txtExpr, baseOp, rawVal, params, paramSeq);
      }
    } else if (meta.dataType() == DataType.ADDRESS) {
      String addrExpr = "CONCAT_WS(', ', NULLIF(TRIM(a.address_detail), ''), NULLIF(TRIM(a.ward), ''), NULLIF(TRIM(a.province), ''))";
      predicate = buildTextPredicate(addrExpr, baseOp, rawVal, params, paramSeq);
    } else {
      String txtExpr = "COALESCE(NULLIF(TRIM(a.answer_text), ''), a.answer_number::text)";
      predicate = buildTextPredicate(txtExpr, baseOp, rawVal, params, paramSeq);
    }

    String matchExists = """
        EXISTS (
          SELECT 1 FROM answers a
          WHERE a.response_id = r.id AND a.question_id = :%s AND (%s)
        )""".formatted(qParam, predicate);

    if (!negated) return matchExists;
    String hasAny = buildEmptyCheck(meta, qParam, false);
    return "(" + hasAny + " AND NOT " + matchExists + ")";
  }

  private String compileSystemFieldRule(
      FieldMeta meta,
      String op,
      Object rawVal,
      Object rawValTo,
      MapSqlParameterSource params,
      AtomicInteger paramSeq) {
    if ("system:submittedAt".equals(meta.fieldRef())) {
      if ("isEmpty".equals(op)) return "r.submitted_at IS NULL";
      if ("isNotEmpty".equals(op)) return "r.submitted_at IS NOT NULL";
      String expr = "(r.submitted_at AT TIME ZONE 'Asia/Ho_Chi_Minh')::date";
      if ("notEquals".equals(op)) {
        return "(r.submitted_at IS NOT NULL AND NOT (" + buildDatePredicate(expr, "equals", rawVal, rawValTo, params, paramSeq) + "))";
      }
      return buildDatePredicate(expr, op, rawVal, rawValTo, params, paramSeq);
    }

    String col = "system:answeredQuestionCount".equals(meta.fieldRef())
        ? "r.answered_question_count"
        : "r.applicable_question_count";
    if ("isEmpty".equals(op)) return col + " IS NULL";
    if ("isNotEmpty".equals(op)) return col + " IS NOT NULL";
    if ("notEquals".equals(op)) {
      return "(" + col + " IS NOT NULL AND NOT (" + buildNumericPredicate(col, "equals", rawVal, rawValTo, params, paramSeq) + "))";
    }
    return buildNumericPredicate(col, op, rawVal, rawValTo, params, paramSeq);
  }

  private String buildNumericPredicate(
      String expr,
      String op,
      Object rawVal,
      Object rawValTo,
      MapSqlParameterSource params,
      AtomicInteger paramSeq) {
    BigDecimal v1 = parseNumber(rawVal);
    if (v1 == null && !"in".equals(op) && !"notIn".equals(op)) {
      throw new BadRequestException("Giá trị lọc số không hợp lệ: " + rawVal);
    }
    String p1 = "fp_" + paramSeq.getAndIncrement();
    return switch (op) {
      case "equals" -> {
        params.addValue(p1, v1);
        yield "(" + expr + " IS NOT NULL AND ABS(" + expr + " - :" + p1 + ") < 0.000001)";
      }
      case "gt" -> {
        params.addValue(p1, v1);
        yield "(" + expr + " > :" + p1 + ")";
      }
      case "gte" -> {
        params.addValue(p1, v1);
        yield "(" + expr + " >= :" + p1 + ")";
      }
      case "lt" -> {
        params.addValue(p1, v1);
        yield "(" + expr + " < :" + p1 + ")";
      }
      case "lte" -> {
        params.addValue(p1, v1);
        yield "(" + expr + " <= :" + p1 + ")";
      }
      case "between" -> {
        BigDecimal v2 = parseNumber(rawValTo);
        if (v2 == null) throw new BadRequestException("Giá trị kết thúc between không hợp lệ: " + rawValTo);
        BigDecimal lo = v1.min(v2);
        BigDecimal hi = v1.max(v2);
        String p2 = "fp_" + paramSeq.getAndIncrement();
        params.addValue(p1, lo);
        params.addValue(p2, hi);
        yield "(" + expr + " >= :" + p1 + " AND " + expr + " <= :" + p2 + ")";
      }
      default -> buildTextPredicate(expr + "::text", op, rawVal, params, paramSeq);
    };
  }

  private String buildDatePredicate(
      String expr,
      String op,
      Object rawVal,
      Object rawValTo,
      MapSqlParameterSource params,
      AtomicInteger paramSeq) {
    LocalDate d1 = parseDate(rawVal);
    if (d1 == null) {
      throw new BadRequestException("Giá trị ngày lọc không hợp lệ (cần YYYY-MM-DD): " + rawVal);
    }
    String p1 = "fp_" + paramSeq.getAndIncrement();
    params.addValue(p1, d1);
    return switch (op) {
      case "equals" -> "(" + expr + " = :" + p1 + ")";
      case "gt" -> "(" + expr + " > :" + p1 + ")";
      case "gte" -> "(" + expr + " >= :" + p1 + ")";
      case "lt" -> "(" + expr + " < :" + p1 + ")";
      case "lte" -> "(" + expr + " <= :" + p1 + ")";
      case "between" -> {
        LocalDate d2 = parseDate(rawValTo);
        if (d2 == null) throw new BadRequestException("Ngày kết thúc between không hợp lệ: " + rawValTo);
        LocalDate lo = d1.isBefore(d2) ? d1 : d2;
        LocalDate hi = d1.isAfter(d2) ? d1 : d2;
        String p2 = "fp_" + paramSeq.getAndIncrement();
        params.addValue(p1, lo);
        params.addValue(p2, hi);
        yield "(" + expr + " >= :" + p1 + " AND " + expr + " <= :" + p2 + ")";
      }
      default -> throw new BadRequestException("Toán tử ngày chưa hỗ trợ: " + op);
    };
  }

  private String buildTextPredicate(
      String expr,
      String op,
      Object rawVal,
      MapSqlParameterSource params,
      AtomicInteger paramSeq) {
    String p1 = "fp_" + paramSeq.getAndIncrement();
    String str = rawVal != null ? String.valueOf(rawVal).trim() : "";

    return switch (op) {
      case "equals" -> {
        params.addValue(p1, str);
        yield "(LOWER(TRIM(" + expr + ")) = LOWER(:" + p1 + "))";
      }
      case "contains" -> {
        params.addValue(p1, "%" + escapeLike(str) + "%");
        yield "(" + expr + " ILIKE :" + p1 + " ESCAPE '\\')";
      }
      case "startsWith" -> {
        params.addValue(p1, escapeLike(str) + "%");
        yield "(" + expr + " ILIKE :" + p1 + " ESCAPE '\\')";
      }
      case "endsWith" -> {
        params.addValue(p1, "%" + escapeLike(str));
        yield "(" + expr + " ILIKE :" + p1 + " ESCAPE '\\')";
      }
      case "regex" -> {
        if (str.length() > MAX_REGEX_LEN) {
          throw new BadRequestException("Biểu thức Regex vượt quá " + MAX_REGEX_LEN + " ký tự");
        }
        try {
          Pattern.compile(str);
        } catch (PatternSyntaxException ex) {
          throw new BadRequestException("Biểu thức Regex không hợp lệ: " + ex.getMessage());
        }
        params.addValue(p1, str);
        yield "(" + expr + " ~* :" + p1 + ")";
      }
      case "in" -> {
        List<String> items = parseInList(rawVal);
        if (items.size() > MAX_IN_LIST) {
          throw new BadRequestException("Danh sách IN vượt quá giới hạn " + MAX_IN_LIST + " giá trị");
        }
        params.addValue(p1, items);
        yield "(LOWER(TRIM(" + expr + ")) IN (:" + p1 + "))";
      }
      default -> throw new BadRequestException("Toán tử lọc chưa hỗ trợ: " + op);
    };
  }

  private List<String> parseInList(Object rawVal) {
    List<String> out = new ArrayList<>();
    if (rawVal instanceof List<?> list) {
      for (Object o : list) {
        if (o != null && !String.valueOf(o).trim().isEmpty()) {
          out.add(String.valueOf(o).trim().toLowerCase());
        }
      }
    } else if (rawVal != null) {
      for (String part : String.valueOf(rawVal).split(",")) {
        if (!part.trim().isEmpty()) {
          out.add(part.trim().toLowerCase());
        }
      }
    }
    if (out.isEmpty()) {
      out.add("__never_match__");
    }
    return out;
  }

  private String escapeLike(String input) {
    return input.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
  }

  private boolean isNumericComparison(String op, Object rawVal) {
    return "gt".equals(op) || "gte".equals(op) || "lt".equals(op)
        || "lte".equals(op) || "between".equals(op)
        || ("equals".equals(op) && parseNumber(rawVal) != null);
  }

  private BigDecimal parseNumber(Object raw) {
    if (raw == null) return null;
    if (raw instanceof Number n) {
      return new BigDecimal(n.toString());
    }
    String s = String.valueOf(raw).trim().replace(',', '.');
    if (s.isEmpty()) return null;
    try {
      return new BigDecimal(s);
    } catch (NumberFormatException ex) {
      return null;
    }
  }

  private LocalDate parseDate(Object raw) {
    if (raw == null) return null;
    String s = String.valueOf(raw).trim();
    if (s.length() >= 10) {
      s = s.substring(0, 10);
    }
    try {
      return LocalDate.parse(s);
    } catch (Exception ex) {
      return null;
    }
  }

  private String compileComputedRule(
      CompiledComputedExpr ce,
      String op,
      Object rawVal,
      Object rawValTo,
      MapSqlParameterSource params,
      AtomicInteger paramSeq) {
    String txtExpr = ce.textExpr("r");
    String numExpr = ce.numExpr("r");
    if ("isEmpty".equals(op)) {
      return "(NULLIF(TRIM((" + txtExpr + ")::text), '') IS NULL)";
    }
    if ("isNotEmpty".equals(op)) {
      return "(NULLIF(TRIM((" + txtExpr + ")::text), '') IS NOT NULL)";
    }
    boolean negated = "notEquals".equals(op) || "notContains".equals(op) || "notIn".equals(op);
    String baseOp = switch (op) {
      case "notEquals" -> "equals";
      case "notContains" -> "contains";
      case "notIn" -> "in";
      default -> op;
    };
    String pred;
    if (ce.inferredType() == DataType.NUMBER || isNumericComparison(baseOp, rawVal)) {
      if ("gt".equals(baseOp) || "gte".equals(baseOp) || "lt".equals(baseOp) || "lte".equals(baseOp)
          || "between".equals(baseOp) || ("equals".equals(baseOp) && parseNumber(rawVal) != null)) {
        pred = buildNumericPredicate(numExpr, baseOp, rawVal, rawValTo, params, paramSeq);
      } else {
        pred = buildTextPredicate(txtExpr, baseOp, rawVal, params, paramSeq);
      }
    } else {
      pred = buildTextPredicate(txtExpr, baseOp, rawVal, params, paramSeq);
    }
    return negated ? "(NOT (" + pred + "))" : pred;
  }
}

