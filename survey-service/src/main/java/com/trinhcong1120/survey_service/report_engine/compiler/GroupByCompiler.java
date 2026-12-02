package com.trinhcong1120.survey_service.report_engine.compiler;

import com.trinhcong1120.survey_service.report_engine.compiler.ComputedFieldCompiler.CompiledComputedExpr;
import com.trinhcong1120.survey_service.report_engine.dto.AggregateWidgetRequest.BinningConfig;
import com.trinhcong1120.survey_service.report_engine.dto.AggregateWidgetRequest.GroupByItem;
import com.trinhcong1120.survey_service.report_engine.metadata.FieldMeta;
import com.trinhcong1120.survey_service.report_engine.metadata.FieldMeta.DataType;
import com.trinhcong1120.survey_service.report_engine.metadata.FieldMeta.StorageMapping;
import java.util.Map;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.stereotype.Component;

/**
 * Compiles 1–3 GroupBy dimensions (exact, text transforms, binning, date parts,
 * multiChoiceSplit/Join, matrix row, computed fields, coalesceFields) into safe SQL JOINs and SELECT expressions.
 */
@Component
public class GroupByCompiler {

  public record CompiledDimension(
      int index,
      String alias,
      String joinSql,
      String groupExprSql,
      boolean isContinuousNumericBin,
      BinningConfig binningConfig
  ) {}

  public CompiledDimension compile(
      int index,
      GroupByItem spec,
      FieldMeta meta,
      MapSqlParameterSource params) {
    return compile(index, spec, meta, params, Map.of());
  }

  public CompiledDimension compile(
      int index,
      GroupByItem spec,
      FieldMeta meta,
      MapSqlParameterSource params,
      Map<String, CompiledComputedExpr> computedExprs) {
    String prefix = "g" + index;
    String transform = spec.transform() == null || spec.transform().isBlank()
        ? "exact"
        : spec.transform();

    if (spec.coalesceFields() != null && !spec.coalesceFields().isEmpty()) {
      CompiledComputedExpr coal = computedExprs.get("coalesce:gb:" + index);
      if (coal != null) {
        return compileComputedDimension(index, prefix, spec, coal, transform, params);
      }
    }

    if (meta != null && meta.storageMapping() == StorageMapping.COMPUTED_EXPRESSION) {
      CompiledComputedExpr ce = computedExprs.get(meta.fieldRef());
      if (ce != null) {
        return compileComputedDimension(index, prefix, spec, ce, transform, params);
      }
    }

    String aAlias = "a_" + prefix;
    String aoAlias = "ao_" + prefix;
    String oAlias = "o_" + prefix;
    String qParam = prefix + "_qid";
    if (meta.questionId() != null) {
      params.addValue(qParam, meta.questionId());
    }

    if (meta.storageMapping() == StorageMapping.RESPONSES_TABLE) {
      String expr = compileSystemGroupExpr(meta, transform, params, prefix);
      return new CompiledDimension(index, prefix, "", expr, false, spec.binning());
    }

    if (meta.storageMapping() == StorageMapping.ANSWER_OPTIONS_TABLE) {
      if ("multiChoiceJoin".equals(transform)) {
        String join = "LEFT JOIN answers " + aAlias
            + " ON " + aAlias + ".response_id = fr.id AND " + aAlias + ".question_id = :" + qParam;
        String expr = """
            COALESCE(
              (SELECT NULLIF(STRING_AGG(o_j.option_text, ', ' ORDER BY o_j.option_text), '')
               FROM answer_options ao_j
               JOIN options o_j ON o_j.id = ao_j.option_id
               WHERE ao_j.answer_id = %s.id),
              NULLIF(TRIM(%s.answer_text), ''),
              :emptyLabel
            )""".formatted(aAlias, aAlias);
        return new CompiledDimension(index, prefix, join, expr, false, spec.binning());
      }

      String join = """
          LEFT JOIN answers %s ON %s.response_id = fr.id AND %s.question_id = :%s
          LEFT JOIN answer_options %s ON %s.answer_id = %s.id
          LEFT JOIN options %s ON %s.id = %s.option_id""".formatted(
          aAlias, aAlias, aAlias, qParam,
          aoAlias, aoAlias, aAlias,
          oAlias, oAlias, aoAlias);
      String rawChoiceExpr = "COALESCE(NULLIF(TRIM(" + oAlias + ".option_text), ''), NULLIF(TRIM(" + aAlias + ".answer_text), ''))";
      String expr = applyTextTransform(rawChoiceExpr, transform);
      return new CompiledDimension(index, prefix, join, expr, false, spec.binning());
    }

    if (meta.storageMapping() == StorageMapping.MATRIX_DATA_JSON) {
      String rowKeyParam = prefix + "_rowKey";
      params.addValue(rowKeyParam, meta.matrixRowKey() != null ? meta.matrixRowKey() : "");
      String join = "LEFT JOIN answers " + aAlias
          + " ON " + aAlias + ".response_id = fr.id AND " + aAlias + ".question_id = :" + qParam;
      String rawExpr = "NULLIF(TRIM(" + aAlias + ".matrix_data::jsonb ->> :" + rowKeyParam + "), '')";
      String expr = applyTextTransform(rawExpr, transform);
      return new CompiledDimension(index, prefix, join, expr, false, spec.binning());
    }

    // ANSWERS_TABLE (Text, Number, Date, Address)
    String join = "LEFT JOIN answers " + aAlias
        + " ON " + aAlias + ".response_id = fr.id AND " + aAlias + ".question_id = :" + qParam;

    if (meta.dataType() == DataType.NUMBER && isNumericBinning(spec, transform)) {
      String numExpr = "COALESCE(" + aAlias + ".answer_number, CASE WHEN TRIM(" + aAlias
          + ".answer_text) ~ '^-?[0-9]+(\\.[0-9]+)?$' THEN TRIM(" + aAlias + ".answer_text)::numeric END)";
      String binExpr = compileNumericBinExpr(numExpr, spec, params, prefix);
      boolean continuous = spec.binning() != null && !"none".equals(spec.binning().mode());
      return new CompiledDimension(index, prefix, join, binExpr, continuous, spec.binning());
    }

    if (meta.dataType() == DataType.DATE || transform.startsWith("date")) {
      String dateExpr = "COALESCE(" + aAlias + ".answer_date, CASE WHEN TRIM(" + aAlias
          + ".answer_text) ~ '^[0-9]{4}-[0-9]{2}-[0-9]{2}' THEN SUBSTRING(TRIM(" + aAlias + ".answer_text), 1, 10)::timestamp END)";
      String expr = compileDateTransform(dateExpr, transform);
      return new CompiledDimension(index, prefix, join, expr, false, spec.binning());
    }

    if ("province".equals(transform)) {
      String expr = "COALESCE(NULLIF(TRIM(" + aAlias + ".province), ''), :emptyLabel)";
      return new CompiledDimension(index, prefix, join, expr, false, spec.binning());
    }
    if ("ward".equals(transform)) {
      String expr = "COALESCE(NULLIF(TRIM(" + aAlias + ".ward), ''), :emptyLabel)";
      return new CompiledDimension(index, prefix, join, expr, false, spec.binning());
    }

    String scalarText = "COALESCE(NULLIF(TRIM(" + aAlias + ".answer_text), ''), " + aAlias + ".answer_number::text)";
    String expr = applyTextTransform(scalarText, transform);
    return new CompiledDimension(index, prefix, join, expr, false, spec.binning());
  }

  private String compileSystemGroupExpr(
      FieldMeta meta,
      String transform,
      MapSqlParameterSource params,
      String prefix) {
    if ("system:submittedAt".equals(meta.fieldRef())) {
      String tzExpr = "(fr.submitted_at AT TIME ZONE 'Asia/Ho_Chi_Minh')";
      return compileDateTransform(tzExpr, transform.startsWith("date") ? transform : "dateDay");
    }
    String col = "system:answeredQuestionCount".equals(meta.fieldRef())
        ? "fr.answered_question_count"
        : "fr.applicable_question_count";
    return "COALESCE(" + col + "::text, :emptyLabel)";
  }

  private boolean isNumericBinning(GroupByItem spec, String transform) {
    if ("numberBin".equals(transform)) return true;
    return spec.binning() != null && !"none".equals(spec.binning().mode());
  }

  private String compileNumericBinExpr(
      String numExpr,
      GroupByItem spec,
      MapSqlParameterSource params,
      String prefix) {
    double step = 1.0;
    String mode = "floor_step";
    int decimals = 1;
    if (spec.binning() != null && !"none".equals(spec.binning().mode())) {
      step = spec.binning().stepSize() != null && spec.binning().stepSize() > 0
          ? spec.binning().stepSize()
          : 0.5;
      mode = "floor_step".equals(spec.binning().mode()) ? "floor_step" : "round_step";
      if (spec.binning().decimalPlaces() != null) {
        decimals = Math.max(0, Math.min(4, spec.binning().decimalPlaces()));
      } else {
        decimals = step < 1.0 ? 1 : 0;
      }
    } else if (spec.binStep() != null && spec.binStep() > 0) {
      step = spec.binStep();
      decimals = step < 1.0 ? 1 : 0;
    }

    String stepParam = prefix + "_step";
    params.addValue(stepParam, step);
    String snapped = "floor_step".equals(mode)
        ? "(FLOOR(" + numExpr + " / :" + stepParam + ") * :" + stepParam + ")"
        : "(ROUND(" + numExpr + " / :" + stepParam + ") * :" + stepParam + ")";

    String fmt = decimals == 0 ? "FM999999990" : "FM999999990." + "0".repeat(decimals);
    return "CASE WHEN " + numExpr + " IS NULL THEN :emptyLabel ELSE TO_CHAR(" + snapped + ", '" + fmt + "') END";
  }

  private String compileDateTransform(String dateExpr, String transform) {
    String inner = switch (transform) {
      case "dateMonth" -> "TO_CHAR(" + dateExpr + ", 'YYYY-MM')";
      case "dateQuarter" -> "TO_CHAR(" + dateExpr + ", 'YYYY') || '-Q' || TO_CHAR(" + dateExpr + ", 'Q')";
      case "dateYear" -> "TO_CHAR(" + dateExpr + ", 'YYYY')";
      case "dateHour" -> "TO_CHAR(" + dateExpr + ", 'HH24') || 'h'";
      case "dateWeekday" -> """
          CASE EXTRACT(ISODOW FROM %s)
            WHEN 1 THEN 'Thứ 2'
            WHEN 2 THEN 'Thứ 3'
            WHEN 3 THEN 'Thứ 4'
            WHEN 4 THEN 'Thứ 5'
            WHEN 5 THEN 'Thứ 6'
            WHEN 6 THEN 'Thứ 7'
            ELSE 'Chủ nhật'
          END""".formatted(dateExpr);
      default -> "TO_CHAR(" + dateExpr + ", 'YYYY-MM-DD')";
    };
    return "CASE WHEN " + dateExpr + " IS NULL THEN :emptyLabel ELSE " + inner + " END";
  }

  private String applyTextTransform(String rawExpr, String transform) {
    return switch (transform) {
      case "firstLetter" -> "COALESCE(NULLIF(UPPER(LEFT(TRIM(" + rawExpr + "), 1)), ''), :emptyLabel)";
      case "firstWord" -> "COALESCE(NULLIF(SPLIT_PART(TRIM(" + rawExpr + "), ' ', 1), ''), :emptyLabel)";
      case "beforeDash" -> "COALESCE(NULLIF(TRIM(SPLIT_PART(" + rawExpr + ", '-', 1)), ''), :emptyLabel)";
      case "afterDash" -> """
          COALESCE(
            NULLIF(TRIM(CASE WHEN POSITION('-' IN %s) > 0 THEN SUBSTRING(%s FROM POSITION('-' IN %s) + 1) ELSE %s END), ''),
            :emptyLabel
          )""".formatted(rawExpr, rawExpr, rawExpr, rawExpr);
      default -> "COALESCE(NULLIF(TRIM(" + rawExpr + "), ''), :emptyLabel)";
    };
  }

  private CompiledDimension compileComputedDimension(
      int index,
      String prefix,
      GroupByItem spec,
      CompiledComputedExpr ce,
      String transform,
      MapSqlParameterSource params) {
    boolean hasBinningConfig = spec.binning() != null && !"none".equals(spec.binning().mode());
    if ("bin".equals(transform) || hasBinningConfig) {
      String expr = compileNumericBinExpr(ce.numExpr("fr"), spec, params, prefix);
      return new CompiledDimension(index, prefix, "", expr, true, spec.binning());
    }
    if (transform.startsWith("date")) {
      String dateExpr = "(CASE WHEN TRIM((" + ce.textExpr("fr") + ")::text) ~ '^\\d{4}-\\d{2}-\\d{2}' "
          + "THEN SUBSTRING(TRIM((" + ce.textExpr("fr") + ")::text) FROM 1 FOR 10)::date ELSE NULL END)";
      return new CompiledDimension(index, prefix, "", compileDateTransform(dateExpr, transform), false, spec.binning());
    }
    String expr = applyTextTransform(ce.textExpr("fr"), transform);
    return new CompiledDimension(index, prefix, "", expr, false, spec.binning());
  }
}

