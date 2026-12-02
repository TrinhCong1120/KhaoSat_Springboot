package com.trinhcong1120.survey_service.report_engine.compiler;

import com.trinhcong1120.survey_service.entity.Question;
import com.trinhcong1120.survey_service.report_engine.dto.ComputedFieldDto;
import com.trinhcong1120.survey_service.report_engine.dto.ComputedFieldDto.CustomBinRangeDto;
import com.trinhcong1120.survey_service.report_engine.formula.FormulaAst;
import com.trinhcong1120.survey_service.report_engine.formula.FormulaAst.BinaryOp;
import com.trinhcong1120.survey_service.report_engine.formula.FormulaAst.Call;
import com.trinhcong1120.survey_service.report_engine.formula.FormulaAst.Literal;
import com.trinhcong1120.survey_service.report_engine.formula.FormulaAst.Ref;
import com.trinhcong1120.survey_service.report_engine.formula.FormulaAst.UnaryOp;
import com.trinhcong1120.survey_service.report_engine.formula.FormulaAst.ValueKind;
import com.trinhcong1120.survey_service.report_engine.formula.FormulaParser;
import com.trinhcong1120.survey_service.report_engine.formula.SafeRegexValidator;
import com.trinhcong1120.survey_service.report_engine.metadata.FieldMeta;
import com.trinhcong1120.survey_service.report_engine.metadata.FieldMeta.DataType;
import com.trinhcong1120.survey_service.report_engine.metadata.FieldMeta.StorageMapping;
import com.trinhcong1120.survey_service.report_engine.planner.MinimalQueryPlanner.UnsupportedSliceException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.stereotype.Component;

/**
 * Compiles Phase 4 ComputedFields (formula AST, extract, bin, datePart) and coalesceFields
 * into safe, parameterized PostgreSQL scalar expressions using a `{r}` response-alias placeholder.
 */
@Component
public class ComputedFieldCompiler {

  public record CompiledComputedExpr(
      String textExprTemplate,
      String numExprTemplate,
      DataType inferredType
  ) {
    public String textExpr(String responseAlias) {
      return textExprTemplate.replace("{r}", responseAlias);
    }

    public String numExpr(String responseAlias) {
      return numExprTemplate.replace("{r}", responseAlias);
    }
  }

  private enum SqlValType {
    TEXT, NUMBER, BOOLEAN, DATE, UNKNOWN
  }

  private record SqlExpr(String sql, SqlValType type) {}

  public Map<String, CompiledComputedExpr> compileAll(
      List<ComputedFieldDto> computedFields,
      Map<String, FieldMeta> fieldMetas,
      List<Question> surveyQuestions,
      MapSqlParameterSource params,
      AtomicInteger paramSeq) {
    Map<String, ComputedFieldDto> byId = indexComputedFields(computedFields);
    Map<String, CompiledComputedExpr> compiled = new LinkedHashMap<>();
    if (byId.isEmpty()) {
      return compiled;
    }

    Map<String, String> questionIdByLabel = new HashMap<>();
    if (surveyQuestions != null) {
      for (Question q : surveyQuestions) {
        if (q.getId() != null && q.getQuestionText() != null && !q.getQuestionText().isBlank()) {
          questionIdByLabel.putIfAbsent(q.getQuestionText().trim().toLowerCase(Locale.ROOT), q.getId().toString());
        }
      }
    }

    Set<String> visiting = new HashSet<>();
    for (String id : byId.keySet()) {
      if (!fieldMetas.containsKey("computed:" + id)) {
        continue;
      }
      compileSingle(id, byId, compiled, visiting, fieldMetas, questionIdByLabel, params, paramSeq);
    }
    return compiled;
  }

  public static Map<String, ComputedFieldDto> indexComputedFields(List<ComputedFieldDto> computedFields) {
    Map<String, ComputedFieldDto> byId = new LinkedHashMap<>();
    if (computedFields == null) return byId;
    for (ComputedFieldDto cf : computedFields) {
      if (cf != null && cf.id() != null && !cf.id().isBlank()) {
        byId.put(cf.id(), cf);
      }
    }
    return byId;
  }

  public CompiledComputedExpr compileSingle(
      String id,
      Map<String, ComputedFieldDto> byId,
      Map<String, CompiledComputedExpr> cache,
      Set<String> visiting,
      Map<String, FieldMeta> fieldMetas,
      Map<String, String> questionIdByLabel,
      MapSqlParameterSource params,
      AtomicInteger paramSeq) {
    String fieldRef = id.startsWith("computed:") ? id : "computed:" + id;
    String rawId = id.startsWith("computed:") ? id.substring("computed:".length()) : id;

    if (cache.containsKey(fieldRef)) {
      return cache.get(fieldRef);
    }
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
          "Không tìm thấy định nghĩa cột tự tạo: " + fieldRef);
    }

    String kind = dto.kind() != null ? dto.kind() : "formula";
    CompiledComputedExpr result = switch (kind) {
      case "formula" -> compileFormulaField(dto, byId, cache, visiting, fieldMetas, questionIdByLabel, params, paramSeq);
      case "extract" -> compileExtractField(dto, byId, cache, visiting, fieldMetas, questionIdByLabel, params, paramSeq);
      case "bin" -> compileBinField(dto, byId, cache, visiting, fieldMetas, questionIdByLabel, params, paramSeq);
      case "datePart" -> compileDatePartField(dto, byId, cache, visiting, fieldMetas, questionIdByLabel, params, paramSeq);
      default -> throw new UnsupportedSliceException("UNSUPPORTED_COMPUTED_KIND", "Loại cột tự tạo chưa hỗ trợ: " + kind);
    };

    visiting.remove(rawId);
    cache.put(fieldRef, result);
    return result;
  }

  public CompiledComputedExpr compileCoalesce(
      List<String> fields,
      Map<String, ComputedFieldDto> byId,
      Map<String, CompiledComputedExpr> cache,
      Map<String, FieldMeta> fieldMetas,
      Map<String, String> questionIdByLabel,
      MapSqlParameterSource params,
      AtomicInteger paramSeq) {
    List<String> textParts = new ArrayList<>();
    List<String> numParts = new ArrayList<>();
    Set<String> visiting = new HashSet<>();
    for (String f : fields) {
      if (f == null || f.isBlank()) continue;
      if (f.startsWith("computed:")) {
        CompiledComputedExpr ce = compileSingle(f, byId, cache, visiting, fieldMetas, questionIdByLabel, params, paramSeq);
        textParts.add("NULLIF(TRIM(" + ce.textExprTemplate() + "), '')");
        numParts.add(ce.numExprTemplate());
      } else {
        FieldMeta meta = fieldMetas.get(f);
        if (meta != null) {
          SqlExpr se = buildScalarFieldExpr(meta, params, paramSeq);
          textParts.add("NULLIF(TRIM((" + se.sql() + ")::text), '')");
          numParts.add(toNumericSql(se));
        }
      }
    }
    if (textParts.isEmpty()) {
      return new CompiledComputedExpr("NULL::text", "NULL::numeric", DataType.TEXT);
    }
    String textTpl = "COALESCE(" + String.join(", ", textParts) + ")";
    String numTpl = "COALESCE(" + String.join(", ", numParts) + ")";
    return new CompiledComputedExpr(textTpl, numTpl, DataType.TEXT);
  }

  private CompiledComputedExpr compileFormulaField(
      ComputedFieldDto dto,
      Map<String, ComputedFieldDto> byId,
      Map<String, CompiledComputedExpr> cache,
      Set<String> visiting,
      Map<String, FieldMeta> fieldMetas,
      Map<String, String> questionIdByLabel,
      MapSqlParameterSource params,
      AtomicInteger paramSeq) {
    FormulaAst ast = FormulaParser.parse(dto.expression());
    SqlExpr expr = compileAst(ast, byId, cache, visiting, fieldMetas, questionIdByLabel, params, paramSeq);
    String textTpl = toTextSql(expr);
    String numTpl = toNumericSql(expr);
    DataType outType = "number".equalsIgnoreCase(dto.outputType()) || expr.type() == SqlValType.NUMBER
        ? DataType.NUMBER
        : DataType.TEXT;
    return new CompiledComputedExpr(textTpl, numTpl, outType);
  }

  private CompiledComputedExpr compileExtractField(
      ComputedFieldDto dto,
      Map<String, ComputedFieldDto> byId,
      Map<String, CompiledComputedExpr> cache,
      Set<String> visiting,
      Map<String, FieldMeta> fieldMetas,
      Map<String, String> questionIdByLabel,
      MapSqlParameterSource params,
      AtomicInteger paramSeq) {
    String srcText = resolveSourceTextSql(dto.sourceField(), byId, cache, visiting, fieldMetas, questionIdByLabel, params, paramSeq);
    String trimmed = "NULLIF(TRIM(" + srcText + "), '')";
    String extractType = dto.extractType() != null ? dto.extractType() : "";
    String sql = switch (extractType) {
      case "firstLetter" -> "UPPER(LEFT(" + trimmed + ", 1))";
      case "firstWord" -> "SPLIT_PART(" + trimmed + ", ' ', 1)";
      case "beforeDash" -> "NULLIF(TRIM(SPLIT_PART(" + trimmed + ", '-', 1)), '')";
      case "afterDash" -> "CASE WHEN POSITION('-' IN " + trimmed + ") > 0 THEN NULLIF(TRIM(SUBSTRING(" + trimmed + " FROM POSITION('-' IN " + trimmed + ") + 1)), '') ELSE " + trimmed + " END";
      case "regexGroup" -> {
        SafeRegexValidator.validatePostgresPosixRegex(dto.pattern(), "extract.regexGroup");
        String pName = nextParam(params, paramSeq, dto.pattern());
        yield "NULLIF(TRIM(SUBSTRING(" + trimmed + " FROM :" + pName + ")), '')";
      }
      case "province", "ward" -> trimmed;
      default -> trimmed;
    };
    return new CompiledComputedExpr(sql, toNumericSql(new SqlExpr(sql, SqlValType.TEXT)), DataType.TEXT);
  }

  private CompiledComputedExpr compileBinField(
      ComputedFieldDto dto,
      Map<String, ComputedFieldDto> byId,
      Map<String, CompiledComputedExpr> cache,
      Set<String> visiting,
      Map<String, FieldMeta> fieldMetas,
      Map<String, String> questionIdByLabel,
      MapSqlParameterSource params,
      AtomicInteger paramSeq) {
    String srcNum = resolveSourceNumSql(dto.sourceField(), byId, cache, visiting, fieldMetas, questionIdByLabel, params, paramSeq);
    if ("customEdges".equalsIgnoreCase(dto.method()) && dto.customRanges() != null && !dto.customRanges().isEmpty()) {
      StringBuilder sb = new StringBuilder("CASE ");
      for (CustomBinRangeDto r : dto.customRanges()) {
        if (r == null || r.label() == null) continue;
        String lblParam = nextParam(params, paramSeq, r.label());
        List<String> conds = new ArrayList<>();
        if (r.min() != null) {
          String minP = nextParam(params, paramSeq, r.min());
          conds.add("(" + srcNum + ") >= :" + minP);
        }
        if (r.max() != null) {
          String maxP = nextParam(params, paramSeq, r.max());
          conds.add("(" + srcNum + ") < :" + maxP);
        }
        if (!conds.isEmpty()) {
          sb.append("WHEN ").append(String.join(" AND ", conds)).append(" THEN :").append(lblParam).append(" ");
        }
      }
      sb.append("ELSE NULL END");
      String sql = sb.toString();
      return new CompiledComputedExpr(sql, "NULL::numeric", DataType.TEXT);
    }
    double step = dto.step() != null && dto.step() > 0 ? dto.step() : 1.0;
    String stepP = nextParam(params, paramSeq, step);
    String floorExpr = "FLOOR((" + srcNum + ") / :" + stepP + ") * :" + stepP;
    String sql = "CASE WHEN (" + srcNum + ") IS NULL THEN NULL ELSE "
        + "TRIM(TO_CHAR(" + floorExpr + ", 'FM999999990.##')) || ' - ' || "
        + "TRIM(TO_CHAR((" + floorExpr + ") + :" + stepP + ", 'FM999999990.##')) END";
    return new CompiledComputedExpr(sql, "NULL::numeric", DataType.TEXT);
  }

  private CompiledComputedExpr compileDatePartField(
      ComputedFieldDto dto,
      Map<String, ComputedFieldDto> byId,
      Map<String, CompiledComputedExpr> cache,
      Set<String> visiting,
      Map<String, FieldMeta> fieldMetas,
      Map<String, String> questionIdByLabel,
      MapSqlParameterSource params,
      AtomicInteger paramSeq) {
    String srcText = resolveSourceTextSql(dto.sourceField(), byId, cache, visiting, fieldMetas, questionIdByLabel, params, paramSeq);
    String dateCast = toDateSql(new SqlExpr(srcText, SqlValType.TEXT));
    String part = dto.part() != null ? dto.part() : "day";
    String sql = switch (part) {
      case "day" -> "TO_CHAR(" + dateCast + ", 'YYYY-MM-DD')";
      case "month" -> "TO_CHAR(" + dateCast + ", 'YYYY-MM')";
      case "quarter" -> "'Q' || EXTRACT(QUARTER FROM " + dateCast + ")::int || '/' || EXTRACT(YEAR FROM " + dateCast + ")::int";
      case "year" -> "EXTRACT(YEAR FROM " + dateCast + ")::int::text";
      case "weekday" -> """
          (ARRAY['Thứ 2','Thứ 3','Thứ 4','Thứ 5','Thứ 6','Thứ 7','CN'])[EXTRACT(ISODOW FROM %s)::int]
          """.formatted(dateCast).trim();
      case "hour" -> "TO_CHAR(" + dateCast + "::timestamp, 'HH24') || ':00'";
      default -> "TO_CHAR(" + dateCast + ", 'YYYY-MM-DD')";
    };
    return new CompiledComputedExpr(sql, "NULL::numeric", DataType.TEXT);
  }

  private SqlExpr compileAst(
      FormulaAst node,
      Map<String, ComputedFieldDto> byId,
      Map<String, CompiledComputedExpr> cache,
      Set<String> visiting,
      Map<String, FieldMeta> fieldMetas,
      Map<String, String> questionIdByLabel,
      MapSqlParameterSource params,
      AtomicInteger paramSeq) {
    if (node instanceof Literal lit) {
      if (lit.kind() == ValueKind.NUMBER) {
        String p = nextParam(params, paramSeq, ((Number) lit.value()).doubleValue());
        return new SqlExpr("CAST(:" + p + " AS numeric)", SqlValType.NUMBER);
      }
      if (lit.kind() == ValueKind.BOOLEAN) {
        String p = nextParam(params, paramSeq, lit.value());
        return new SqlExpr("CAST(:" + p + " AS boolean)", SqlValType.BOOLEAN);
      }
      String p = nextParam(params, paramSeq, String.valueOf(lit.value()));
      return new SqlExpr("CAST(:" + p + " AS text)", SqlValType.TEXT);
    }

    if (node instanceof Ref ref) {
      String fieldRef = resolveAstRef(ref, fieldMetas, questionIdByLabel);
      if (fieldRef.startsWith("computed:")) {
        CompiledComputedExpr ce = compileSingle(fieldRef, byId, cache, visiting, fieldMetas, questionIdByLabel, params, paramSeq);
        return ce.inferredType() == DataType.NUMBER
            ? new SqlExpr(ce.numExprTemplate(), SqlValType.NUMBER)
            : new SqlExpr(ce.textExprTemplate(), SqlValType.TEXT);
      }
      FieldMeta meta = fieldMetas.get(fieldRef);
      if (meta == null) {
        throw new UnsupportedSliceException("FIELD_NOT_FOUND", "Không tìm thấy trường tham chiếu trong công thức: " + ref.raw());
      }
      return buildScalarFieldExpr(meta, params, paramSeq);
    }

    if (node instanceof UnaryOp u) {
      SqlExpr inner = compileAst(u.operand(), byId, cache, visiting, fieldMetas, questionIdByLabel, params, paramSeq);
      if ("!".equals(u.op())) {
        return new SqlExpr("(NOT COALESCE(" + toBoolSql(inner) + ", FALSE))", SqlValType.BOOLEAN);
      }
      return new SqlExpr("(-(" + toNumericSql(inner) + "))", SqlValType.NUMBER);
    }

    if (node instanceof BinaryOp b) {
      SqlExpr left = compileAst(b.left(), byId, cache, visiting, fieldMetas, questionIdByLabel, params, paramSeq);
      SqlExpr right = compileAst(b.right(), byId, cache, visiting, fieldMetas, questionIdByLabel, params, paramSeq);
      return switch (b.op()) {
        case "&&" -> new SqlExpr("(COALESCE(" + toBoolSql(left) + ", FALSE) AND COALESCE(" + toBoolSql(right) + ", FALSE))", SqlValType.BOOLEAN);
        case "||" -> new SqlExpr("(COALESCE(" + toBoolSql(left) + ", FALSE) OR COALESCE(" + toBoolSql(right) + ", FALSE))", SqlValType.BOOLEAN);
        case "&" -> new SqlExpr("(COALESCE(" + toTextSql(left) + ", '') || COALESCE(" + toTextSql(right) + ", ''))", SqlValType.TEXT);
        case "=", "==" -> compileEquality(left, right, true);
        case "!=", "<>" -> compileEquality(left, right, false);
        case ">", ">=", "<", "<=" -> compileComparison(left, right, b.op());
        case "+" -> new SqlExpr("(COALESCE(" + toNumericSql(left) + ", 0) + COALESCE(" + toNumericSql(right) + ", 0))", SqlValType.NUMBER);
        case "-" -> new SqlExpr("(COALESCE(" + toNumericSql(left) + ", 0) - COALESCE(" + toNumericSql(right) + ", 0))", SqlValType.NUMBER);
        case "*" -> new SqlExpr("(COALESCE(" + toNumericSql(left) + ", 0) * COALESCE(" + toNumericSql(right) + ", 0))", SqlValType.NUMBER);
        case "/" -> new SqlExpr("(COALESCE(" + toNumericSql(left) + ", 0) / NULLIF(" + toNumericSql(right) + ", 0))", SqlValType.NUMBER);
        case "^" -> new SqlExpr("POWER(COALESCE(" + toNumericSql(left) + ", 0), COALESCE(" + toNumericSql(right) + ", 0))", SqlValType.NUMBER);
        default -> throw new UnsupportedSliceException("UNSUPPORTED_FORMULA_OP", "Toán tử chưa hỗ trợ: " + b.op());
      };
    }

    if (node instanceof Call c) {
      return compileFunctionCall(c, byId, cache, visiting, fieldMetas, questionIdByLabel, params, paramSeq);
    }

    throw new UnsupportedSliceException("UNSUPPORTED_FORMULA_AST", "AST node không được hỗ trợ");
  }

  private SqlExpr compileFunctionCall(
      Call c,
      Map<String, ComputedFieldDto> byId,
      Map<String, CompiledComputedExpr> cache,
      Set<String> visiting,
      Map<String, FieldMeta> fieldMetas,
      Map<String, String> questionIdByLabel,
      MapSqlParameterSource params,
      AtomicInteger paramSeq) {
    String fn = c.name().toUpperCase(Locale.ROOT);
    List<SqlExpr> args = new ArrayList<>(c.args().size());
    for (FormulaAst arg : c.args()) {
      args.add(compileAst(arg, byId, cache, visiting, fieldMetas, questionIdByLabel, params, paramSeq));
    }

    return switch (fn) {
      case "IF" -> {
        expectArgs(fn, args, 2, 3);
        String cond = "COALESCE(" + toBoolSql(args.get(0)) + ", FALSE)";
        SqlExpr tExpr = args.get(1);
        SqlExpr fExpr = args.size() == 3 ? args.get(2) : new SqlExpr("NULL", SqlValType.UNKNOWN);
        yield unifyCaseBranches(List.of(cond), List.of(tExpr), fExpr);
      }
      case "IFS" -> {
        if (args.size() < 2 || args.size() % 2 != 0) {
          throw new UnsupportedSliceException("FORMULA_SYNTAX_ERROR", "Hàm IFS yêu cầu số tham số chẵn (đk1, kq1, ...)");
        }
        List<String> conds = new ArrayList<>();
        List<SqlExpr> vals = new ArrayList<>();
        for (int i = 0; i < args.size(); i += 2) {
          conds.add("COALESCE(" + toBoolSql(args.get(i)) + ", FALSE)");
          vals.add(args.get(i + 1));
        }
        yield unifyCaseBranches(conds, vals, new SqlExpr("NULL", SqlValType.UNKNOWN));
      }
      case "AND" -> {
        expectArgs(fn, args, 1, 20);
        List<String> parts = args.stream().map(a -> "COALESCE(" + toBoolSql(a) + ", FALSE)").toList();
        yield new SqlExpr("(" + String.join(" AND ", parts) + ")", SqlValType.BOOLEAN);
      }
      case "OR" -> {
        expectArgs(fn, args, 1, 20);
        List<String> parts = args.stream().map(a -> "COALESCE(" + toBoolSql(a) + ", FALSE)").toList();
        yield new SqlExpr("(" + String.join(" OR ", parts) + ")", SqlValType.BOOLEAN);
      }
      case "NOT" -> {
        expectArgs(fn, args, 1, 1);
        yield new SqlExpr("(NOT COALESCE(" + toBoolSql(args.get(0)) + ", FALSE))", SqlValType.BOOLEAN);
      }
      case "COALESCE" -> {
        expectArgs(fn, args, 1, 20);
        List<String> parts = args.stream().map(a -> "NULLIF(TRIM(" + toTextSql(a) + "), '')").toList();
        yield new SqlExpr("COALESCE(" + String.join(", ", parts) + ")", SqlValType.TEXT);
      }
      case "SUM" -> {
        expectArgs(fn, args, 1, 30);
        List<String> parts = args.stream().map(a -> "COALESCE(" + toNumericSql(a) + ", 0)").toList();
        yield new SqlExpr("(" + String.join(" + ", parts) + ")", SqlValType.NUMBER);
      }
      case "AVG" -> {
        expectArgs(fn, args, 1, 30);
        List<String> sumParts = args.stream().map(a -> "COALESCE(" + toNumericSql(a) + ", 0)").toList();
        List<String> cntParts = args.stream().map(a -> "CASE WHEN (" + toNumericSql(a) + ") IS NOT NULL THEN 1 ELSE 0 END").toList();
        yield new SqlExpr("((" + String.join(" + ", sumParts) + ") / NULLIF((" + String.join(" + ", cntParts) + "), 0))", SqlValType.NUMBER);
      }
      case "MIN" -> {
        expectArgs(fn, args, 1, 30);
        List<String> parts = args.stream().map(this::toNumericSql).toList();
        yield new SqlExpr("LEAST(" + String.join(", ", parts) + ")", SqlValType.NUMBER);
      }
      case "MAX" -> {
        expectArgs(fn, args, 1, 30);
        List<String> parts = args.stream().map(this::toNumericSql).toList();
        yield new SqlExpr("GREATEST(" + String.join(", ", parts) + ")", SqlValType.NUMBER);
      }
      case "COUNT" -> {
        expectArgs(fn, args, 1, 30);
        List<String> parts = args.stream().map(a -> "CASE WHEN NULLIF(TRIM(" + toTextSql(a) + "), '') IS NOT NULL THEN 1 ELSE 0 END").toList();
        yield new SqlExpr("(" + String.join(" + ", parts) + ")", SqlValType.NUMBER);
      }
      case "ROUND" -> {
        expectArgs(fn, args, 1, 2);
        String digits = args.size() == 2 ? "COALESCE((" + toNumericSql(args.get(1)) + ")::int, 0)" : "0";
        yield new SqlExpr("ROUND((" + toNumericSql(args.get(0)) + ")::numeric, " + digits + ")", SqlValType.NUMBER);
      }
      case "ABS" -> {
        expectArgs(fn, args, 1, 1);
        yield new SqlExpr("ABS(" + toNumericSql(args.get(0)) + ")", SqlValType.NUMBER);
      }
      case "FLOOR" -> {
        expectArgs(fn, args, 1, 1);
        yield new SqlExpr("FLOOR(" + toNumericSql(args.get(0)) + ")", SqlValType.NUMBER);
      }
      case "CEIL" -> {
        expectArgs(fn, args, 1, 1);
        yield new SqlExpr("CEIL(" + toNumericSql(args.get(0)) + ")", SqlValType.NUMBER);
      }
      case "CONCAT" -> {
        expectArgs(fn, args, 1, 30);
        List<String> parts = args.stream().map(a -> "COALESCE(" + toTextSql(a) + ", '')").toList();
        yield new SqlExpr("(" + String.join(" || ", parts) + ")", SqlValType.TEXT);
      }
      case "LEFT" -> {
        expectArgs(fn, args, 2, 2);
        yield new SqlExpr("LEFT(COALESCE(" + toTextSql(args.get(0)) + ", ''), GREATEST(0, COALESCE((" + toNumericSql(args.get(1)) + ")::int, 0)))", SqlValType.TEXT);
      }
      case "RIGHT" -> {
        expectArgs(fn, args, 2, 2);
        yield new SqlExpr("RIGHT(COALESCE(" + toTextSql(args.get(0)) + ", ''), GREATEST(0, COALESCE((" + toNumericSql(args.get(1)) + ")::int, 0)))", SqlValType.TEXT);
      }
      case "MID" -> {
        expectArgs(fn, args, 3, 3);
        yield new SqlExpr("SUBSTRING(COALESCE(" + toTextSql(args.get(0)) + ", '') FROM GREATEST(1, COALESCE((" + toNumericSql(args.get(1)) + ")::int, 1)) FOR GREATEST(0, COALESCE((" + toNumericSql(args.get(2)) + ")::int, 0)))", SqlValType.TEXT);
      }
      case "LEN" -> {
        expectArgs(fn, args, 1, 1);
        yield new SqlExpr("CHAR_LENGTH(COALESCE(" + toTextSql(args.get(0)) + ", ''))", SqlValType.NUMBER);
      }
      case "LOWER" -> {
        expectArgs(fn, args, 1, 1);
        yield new SqlExpr("LOWER(COALESCE(" + toTextSql(args.get(0)) + ", ''))", SqlValType.TEXT);
      }
      case "UPPER" -> {
        expectArgs(fn, args, 1, 1);
        yield new SqlExpr("UPPER(COALESCE(" + toTextSql(args.get(0)) + ", ''))", SqlValType.TEXT);
      }
      case "TRIM" -> {
        expectArgs(fn, args, 1, 1);
        yield new SqlExpr("TRIM(COALESCE(" + toTextSql(args.get(0)) + ", ''))", SqlValType.TEXT);
      }
      case "CONTAINS" -> {
        expectArgs(fn, args, 2, 2);
        yield new SqlExpr("(POSITION(LOWER(COALESCE(" + toTextSql(args.get(1)) + ", '')) IN LOWER(COALESCE(" + toTextSql(args.get(0)) + ", ''))) > 0)", SqlValType.BOOLEAN);
      }
      case "REGEXMATCH" -> {
        expectArgs(fn, args, 2, 2);
        String pat = extractLiteralString(c.args().get(1), fn);
        SafeRegexValidator.validatePostgresPosixRegex(pat, fn);
        String p = nextParam(params, paramSeq, pat);
        yield new SqlExpr("(COALESCE(" + toTextSql(args.get(0)) + ", '') ~ :" + p + ")", SqlValType.BOOLEAN);
      }
      case "REGEXEXTRACT", "REGEX_EXTRACT" -> {
        expectArgs(fn, args, 2, 2);
        String pat = extractLiteralString(c.args().get(1), fn);
        SafeRegexValidator.validatePostgresPosixRegex(pat, fn);
        String p = nextParam(params, paramSeq, pat);
        yield new SqlExpr("SUBSTRING(COALESCE(" + toTextSql(args.get(0)) + ", '') FROM :" + p + ")", SqlValType.TEXT);
      }
      case "VALUE" -> {
        expectArgs(fn, args, 1, 1);
        yield new SqlExpr(toNumericSql(args.get(0)), SqlValType.NUMBER);
      }
      case "TEXT" -> {
        expectArgs(fn, args, 1, 1);
        yield new SqlExpr(toTextSql(args.get(0)), SqlValType.TEXT);
      }
      case "YEAR" -> {
        expectArgs(fn, args, 1, 1);
        yield new SqlExpr("EXTRACT(YEAR FROM " + toDateSql(args.get(0)) + ")::int", SqlValType.NUMBER);
      }
      case "MONTH" -> {
        expectArgs(fn, args, 1, 1);
        yield new SqlExpr("EXTRACT(MONTH FROM " + toDateSql(args.get(0)) + ")::int", SqlValType.NUMBER);
      }
      case "DAY" -> {
        expectArgs(fn, args, 1, 1);
        yield new SqlExpr("EXTRACT(DAY FROM " + toDateSql(args.get(0)) + ")::int", SqlValType.NUMBER);
      }
      case "WEEKDAY" -> {
        expectArgs(fn, args, 1, 1);
        yield new SqlExpr("EXTRACT(ISODOW FROM " + toDateSql(args.get(0)) + ")::int", SqlValType.NUMBER);
      }
      case "DATEDIF" -> {
        expectArgs(fn, args, 3, 3);
        String unit = extractLiteralString(c.args().get(2), fn).toUpperCase(Locale.ROOT);
        String d1 = toDateSql(args.get(0));
        String d2 = toDateSql(args.get(1));
        String diffSql = switch (unit) {
          case "D" -> "(" + d2 + " - " + d1 + ")";
          case "M" -> "((EXTRACT(YEAR FROM AGE(" + d2 + ", " + d1 + ")) * 12) + EXTRACT(MONTH FROM AGE(" + d2 + ", " + d1 + ")))::int";
          case "Y" -> "EXTRACT(YEAR FROM AGE(" + d2 + ", " + d1 + "))::int";
          default -> throw new UnsupportedSliceException("UNSUPPORTED_FORMULA_ARG", "DATEDIF chỉ hỗ trợ đơn vị D, M, Y");
        };
        yield new SqlExpr(diffSql, SqlValType.NUMBER);
      }
      default -> throw new UnsupportedSliceException(
          "UNSUPPORTED_FORMULA_FUNCTION",
          "Hàm '" + fn + "' chưa được hỗ trợ trên SQL compiler");
    };
  }

  private SqlExpr unifyCaseBranches(List<String> conds, List<SqlExpr> vals, SqlExpr elseExpr) {
    boolean allNum = vals.stream().allMatch(v -> v.type() == SqlValType.NUMBER)
        && (elseExpr.type() == SqlValType.NUMBER || elseExpr.type() == SqlValType.UNKNOWN);
    boolean allBool = vals.stream().allMatch(v -> v.type() == SqlValType.BOOLEAN)
        && (elseExpr.type() == SqlValType.BOOLEAN || elseExpr.type() == SqlValType.UNKNOWN);

    StringBuilder sb = new StringBuilder("CASE ");
    for (int i = 0; i < conds.size(); i++) {
      String valSql = allNum ? toNumericSql(vals.get(i)) : allBool ? toBoolSql(vals.get(i)) : toTextSql(vals.get(i));
      sb.append("WHEN ").append(conds.get(i)).append(" THEN ").append(valSql).append(" ");
    }
    String elseSql = elseExpr.type() == SqlValType.UNKNOWN
        ? (allNum ? "NULL::numeric" : allBool ? "NULL::boolean" : "NULL::text")
        : (allNum ? toNumericSql(elseExpr) : allBool ? toBoolSql(elseExpr) : toTextSql(elseExpr));
    sb.append("ELSE ").append(elseSql).append(" END");
    return new SqlExpr(sb.toString(), allNum ? SqlValType.NUMBER : allBool ? SqlValType.BOOLEAN : SqlValType.TEXT);
  }

  private SqlExpr compileEquality(SqlExpr left, SqlExpr right, boolean eq) {
    String op = eq ? "=" : "<>";
    if (left.type() == SqlValType.NUMBER && right.type() == SqlValType.NUMBER) {
      return new SqlExpr("((" + left.sql() + ") " + op + " (" + right.sql() + "))", SqlValType.BOOLEAN);
    }
    if (left.type() == SqlValType.BOOLEAN && right.type() == SqlValType.BOOLEAN) {
      return new SqlExpr("((" + left.sql() + ") " + op + " (" + right.sql() + "))", SqlValType.BOOLEAN);
    }
    String l = "LOWER(TRIM(COALESCE(" + toTextSql(left) + ", '')))";
    String r = "LOWER(TRIM(COALESCE(" + toTextSql(right) + ", '')))";
    return new SqlExpr("(" + l + " " + op + " " + r + ")", SqlValType.BOOLEAN);
  }

  private SqlExpr compileComparison(SqlExpr left, SqlExpr right, String op) {
    return new SqlExpr("((" + toNumericSql(left) + ") " + op + " (" + toNumericSql(right) + "))", SqlValType.BOOLEAN);
  }

  private String resolveSourceTextSql(
      String sourceField,
      Map<String, ComputedFieldDto> byId,
      Map<String, CompiledComputedExpr> cache,
      Set<String> visiting,
      Map<String, FieldMeta> fieldMetas,
      Map<String, String> questionIdByLabel,
      MapSqlParameterSource params,
      AtomicInteger paramSeq) {
    if (sourceField == null || sourceField.isBlank()) {
      return "NULL::text";
    }
    if (sourceField.startsWith("computed:")) {
      return compileSingle(sourceField, byId, cache, visiting, fieldMetas, questionIdByLabel, params, paramSeq).textExprTemplate();
    }
    FieldMeta meta = fieldMetas.get(sourceField);
    if (meta == null) {
      throw new UnsupportedSliceException("FIELD_NOT_FOUND", "Không tìm thấy trường nguồn: " + sourceField);
    }
    return toTextSql(buildScalarFieldExpr(meta, params, paramSeq));
  }

  private String resolveSourceNumSql(
      String sourceField,
      Map<String, ComputedFieldDto> byId,
      Map<String, CompiledComputedExpr> cache,
      Set<String> visiting,
      Map<String, FieldMeta> fieldMetas,
      Map<String, String> questionIdByLabel,
      MapSqlParameterSource params,
      AtomicInteger paramSeq) {
    if (sourceField == null || sourceField.isBlank()) {
      return "NULL::numeric";
    }
    if (sourceField.startsWith("computed:")) {
      return compileSingle(sourceField, byId, cache, visiting, fieldMetas, questionIdByLabel, params, paramSeq).numExprTemplate();
    }
    FieldMeta meta = fieldMetas.get(sourceField);
    if (meta == null) {
      throw new UnsupportedSliceException("FIELD_NOT_FOUND", "Không tìm thấy trường nguồn: " + sourceField);
    }
    return toNumericSql(buildScalarFieldExpr(meta, params, paramSeq));
  }

  private SqlExpr buildScalarFieldExpr(FieldMeta meta, MapSqlParameterSource params, AtomicInteger paramSeq) {
    if (meta.storageMapping() == StorageMapping.RESPONSES_TABLE) {
      return switch (meta.fieldRef()) {
        case "system:submittedAt" -> new SqlExpr("{r}.submitted_at", SqlValType.DATE);
        case "system:answeredQuestionCount" -> new SqlExpr("{r}.answered_question_count::numeric", SqlValType.NUMBER);
        case "system:applicableQuestionCount" -> new SqlExpr("{r}.applicable_question_count::numeric", SqlValType.NUMBER);
        default -> new SqlExpr("NULL::text", SqlValType.TEXT);
      };
    }

    String qParam = nextParam(params, paramSeq, meta.questionId());
    if (meta.storageMapping() == StorageMapping.ANSWER_OPTIONS_TABLE) {
      String sql = """
          (SELECT COALESCE(
            (SELECT NULLIF(STRING_AGG(o_cf.option_text, ', ' ORDER BY o_cf.option_text), '')
             FROM answer_options ao_cf
             JOIN options o_cf ON o_cf.id = ao_cf.option_id
             WHERE ao_cf.answer_id = a_cf.id),
            NULLIF(TRIM(a_cf.answer_text), ''),
            a_cf.answer_number::text
          ) FROM answers a_cf WHERE a_cf.response_id = {r}.id AND a_cf.question_id = :%s LIMIT 1)
          """.formatted(qParam).trim();
      return new SqlExpr(sql, SqlValType.TEXT);
    }

    if (meta.storageMapping() == StorageMapping.MATRIX_DATA_JSON) {
      String rowKey = meta.matrixRowKey() != null ? meta.matrixRowKey() : "";
      String rkParam = nextParam(params, paramSeq, rowKey);
      String sql = """
          (SELECT NULLIF(TRIM(a_cf.matrix_data::jsonb ->> :%s), '')
           FROM answers a_cf
           WHERE a_cf.response_id = {r}.id AND a_cf.question_id = :%s
             AND NULLIF(TRIM(a_cf.matrix_data), '') IS NOT NULL
           LIMIT 1)
          """.formatted(rkParam, qParam).trim();
      return new SqlExpr(sql, SqlValType.TEXT);
    }

    if (meta.dataType() == DataType.NUMBER) {
      String sql = """
          (SELECT COALESCE(a_cf.answer_number,
            CASE WHEN TRIM(a_cf.answer_text) ~ '^-?[0-9]+(\\.[0-9]+)?$' THEN TRIM(a_cf.answer_text)::numeric END)
           FROM answers a_cf WHERE a_cf.response_id = {r}.id AND a_cf.question_id = :%s LIMIT 1)
          """.formatted(qParam).trim();
      return new SqlExpr(sql, SqlValType.NUMBER);
    }

    if (meta.dataType() == DataType.DATE) {
      String sql = """
          (SELECT COALESCE(a_cf.answer_date::date,
            CASE WHEN TRIM(a_cf.answer_text) ~ '^\\d{4}-\\d{2}-\\d{2}' THEN SUBSTRING(TRIM(a_cf.answer_text) FROM 1 FOR 10)::date END)
           FROM answers a_cf WHERE a_cf.response_id = {r}.id AND a_cf.question_id = :%s LIMIT 1)
          """.formatted(qParam).trim();
      return new SqlExpr(sql, SqlValType.DATE);
    }

    String sql = """
        (SELECT COALESCE(NULLIF(TRIM(a_cf.answer_text), ''), a_cf.answer_number::text, a_cf.answer_date::text)
         FROM answers a_cf WHERE a_cf.response_id = {r}.id AND a_cf.question_id = :%s LIMIT 1)
        """.formatted(qParam).trim();
    return new SqlExpr(sql, SqlValType.TEXT);
  }

  public static String resolveAstRef(
      Ref ref,
      Map<String, FieldMeta> fieldMetas,
      Map<String, String> questionIdByLabel) {
    String raw = ref.raw().trim();
    if (raw.startsWith("question:") || raw.startsWith("system:") || raw.startsWith("computed:")) {
      return ref.matrixRow() != null && raw.indexOf(':', "question:".length()) < 0
          ? raw + ":" + ref.matrixRow()
          : raw;
    }
    if (raw.startsWith("#")) {
      String key = raw.substring(1).trim();
      // Check UUID or exact label
      if (isUuid(key)) {
        return ref.matrixRow() != null ? "question:" + key + ":" + ref.matrixRow() : "question:" + key;
      }
      if ("submittedAt".equalsIgnoreCase(key)) return "system:submittedAt";
      if ("durationMs".equalsIgnoreCase(key)) return "system:durationMs";
      if ("totalScore".equalsIgnoreCase(key)) return "system:totalScore";
      if (questionIdByLabel != null) {
        String qid = questionIdByLabel.get(key.toLowerCase(Locale.ROOT));
        if (qid != null) {
          return ref.matrixRow() != null ? "question:" + qid + ":" + ref.matrixRow() : "question:" + qid;
        }
      }
      return "question:" + key;
    }
    if (questionIdByLabel != null) {
      String qid = questionIdByLabel.get(raw.toLowerCase(Locale.ROOT));
      if (qid != null) {
        return ref.matrixRow() != null ? "question:" + qid + ":" + ref.matrixRow() : "question:" + qid;
      }
    }
    throw new UnsupportedSliceException("FIELD_NOT_FOUND", "Không tìm thấy câu hỏi tham chiếu: [" + raw + "]");
  }

  private static boolean isUuid(String s) {
    try {
      UUID.fromString(s);
      return true;
    } catch (Exception ex) {
      return false;
    }
  }

  private String toTextSql(SqlExpr expr) {
    return switch (expr.type()) {
      case TEXT -> expr.sql();
      case NUMBER -> "TRIM(TO_CHAR((" + expr.sql() + "), 'FM999999990.######'))";
      case BOOLEAN -> "CASE WHEN (" + expr.sql() + ") THEN 'true' ELSE 'false' END";
      case DATE -> "TO_CHAR((" + expr.sql() + ")::timestamp, 'YYYY-MM-DD')";
      case UNKNOWN -> "(" + expr.sql() + ")::text";
    };
  }

  private String toNumericSql(SqlExpr expr) {
    return switch (expr.type()) {
      case NUMBER -> expr.sql();
      case BOOLEAN -> "CASE WHEN (" + expr.sql() + ") THEN 1::numeric ELSE 0::numeric END";
      case DATE -> "EXTRACT(EPOCH FROM (" + expr.sql() + ")::timestamp)::numeric";
      case TEXT, UNKNOWN -> """
          CASE WHEN TRIM(REPLACE((%s)::text, ',', '.')) ~ '^-?[0-9]+(\\.[0-9]+)?$'
               THEN TRIM(REPLACE((%s)::text, ',', '.'))::numeric
               ELSE NULL END
          """.formatted(expr.sql(), expr.sql()).trim();
    };
  }

  private String toBoolSql(SqlExpr expr) {
    return switch (expr.type()) {
      case BOOLEAN -> expr.sql();
      case NUMBER -> "(COALESCE(" + expr.sql() + ", 0) <> 0)";
      case DATE -> "((" + expr.sql() + ") IS NOT NULL)";
      case TEXT, UNKNOWN -> "(NULLIF(LOWER(TRIM((" + expr.sql() + ")::text)), '') NOT IN ('false', '0'))";
    };
  }

  private String toDateSql(SqlExpr expr) {
    if (expr.type() == SqlValType.DATE) {
      return "(" + expr.sql() + ")::date";
    }
    return """
        CASE WHEN TRIM((%s)::text) ~ '^\\d{4}-\\d{2}-\\d{2}'
             THEN SUBSTRING(TRIM((%s)::text) FROM 1 FOR 10)::date
             ELSE NULL END
        """.formatted(expr.sql(), expr.sql()).trim();
  }

  private String extractLiteralString(FormulaAst node, String fnName) {
    if (node instanceof Literal lit && lit.kind() == ValueKind.STRING) {
      return String.valueOf(lit.value());
    }
    throw new UnsupportedSliceException(
        "UNSUPPORTED_FORMULA_ARG",
        "Hàm " + fnName + " yêu cầu tham số chuỗi cố định (literal)");
  }

  private void expectArgs(String fn, List<SqlExpr> args, int min, int max) {
    if (args.size() < min || args.size() > max) {
      throw new UnsupportedSliceException(
          "FORMULA_SYNTAX_ERROR",
          "Hàm " + fn + " yêu cầu " + (min == max ? min : min + "-" + max) + " tham số");
    }
  }

  private String nextParam(MapSqlParameterSource params, AtomicInteger paramSeq, Object val) {
    String name = "cf_p_" + paramSeq.getAndIncrement();
    params.addValue(name, val);
    return name;
  }
}
