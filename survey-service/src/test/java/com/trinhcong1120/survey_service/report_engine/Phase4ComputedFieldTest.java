package com.trinhcong1120.survey_service.report_engine;

import static org.junit.jupiter.api.Assertions.*;

import com.trinhcong1120.survey_service.entity.Question;
import com.trinhcong1120.survey_service.entity.QuestionType;
import com.trinhcong1120.survey_service.report_engine.compiler.ComputedFieldCompiler;
import com.trinhcong1120.survey_service.report_engine.compiler.ComputedFieldCompiler.CompiledComputedExpr;
import com.trinhcong1120.survey_service.report_engine.dto.ComputedFieldDto;
import com.trinhcong1120.survey_service.report_engine.dto.ComputedFieldDto.CustomBinRangeDto;
import com.trinhcong1120.survey_service.report_engine.formula.FormulaParser;
import com.trinhcong1120.survey_service.report_engine.formula.SafeRegexValidator;
import com.trinhcong1120.survey_service.report_engine.metadata.FieldMeta;
import com.trinhcong1120.survey_service.report_engine.metadata.FieldMeta.DataType;
import com.trinhcong1120.survey_service.report_engine.metadata.FieldMeta.StorageMapping;
import com.trinhcong1120.survey_service.report_engine.planner.MinimalQueryPlanner.UnsupportedSliceException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;

class Phase4ComputedFieldTest {

  private final ComputedFieldCompiler compiler = new ComputedFieldCompiler();

  private static ComputedFieldDto formula(String id, String expr, String outputType) {
    return new ComputedFieldDto(id, id, "formula", null, null, null, null, null, null, null, null, null, null, expr, outputType);
  }

  private static FieldMeta computedMeta(String id, DataType type) {
    return new FieldMeta("computed:" + id, null, null, id, "COMPUTED", type, StorageMapping.COMPUTED_EXPRESSION, true, true, Set.of());
  }

  @Test
  void shouldParseAndCompileIfAvgRoundAndRegexExtract() {
    UUID qToan = UUID.randomUUID();
    UUID qVan = UUID.randomUUID();
    UUID qLop = UUID.randomUUID();

    Map<String, FieldMeta> metas = Map.of(
        "question:" + qToan, new FieldMeta("question:" + qToan, qToan, null, "Toán", "NUMBER", DataType.NUMBER, StorageMapping.ANSWERS_TABLE, true, true, Set.of()),
        "question:" + qVan, new FieldMeta("question:" + qVan, qVan, null, "Văn", "NUMBER", DataType.NUMBER, StorageMapping.ANSWERS_TABLE, true, true, Set.of()),
        "question:" + qLop, new FieldMeta("question:" + qLop, qLop, null, "Lớp", "SHORT_TEXT", DataType.TEXT, StorageMapping.ANSWERS_TABLE, true, true, Set.of()),
        "computed:cf_avg", computedMeta("cf_avg", DataType.NUMBER),
        "computed:cf_rank", computedMeta("cf_rank", DataType.TEXT),
        "computed:cf_khoi", computedMeta("cf_khoi", DataType.TEXT)
    );

    Question q1 = new Question();
    q1.setId(qToan);
    q1.setQuestionText("Toán");
    q1.setQuestionType(new QuestionType());

    ComputedFieldDto cfAvg = formula("cf_avg", "ROUND(AVG([#Toán], [#" + qVan + "]), 2)", "number");
    ComputedFieldDto cfRank = formula("cf_rank", "IF([computed:cf_avg] >= 8, \"Giỏi\", \"Khá\")", "text");
    ComputedFieldDto cfKhoi = formula("cf_khoi", "REGEXEXTRACT([#" + qLop + "], \"^[0-9]+\") & \"-\" & UPPER(LEFT([#" + qLop + "], 1))", "text");

    MapSqlParameterSource params = new MapSqlParameterSource();
    AtomicInteger seq = new AtomicInteger(0);
    Map<String, CompiledComputedExpr> compiled = compiler.compileAll(
        List.of(cfAvg, cfRank, cfKhoi), metas, List.of(q1), params, seq);

    assertTrue(compiled.get("computed:cf_avg").numExpr("fr").contains("ROUND("));
    assertTrue(compiled.get("computed:cf_rank").textExpr("fr").contains("CASE WHEN"));
    assertTrue(compiled.get("computed:cf_khoi").textExpr("fr").contains("SUBSTRING("));
    assertEquals(DataType.NUMBER, compiled.get("computed:cf_avg").inferredType());
  }

  @Test
  void shouldProtectDivisionByZeroWithNullIf() {
    UUID qA = UUID.randomUUID();
    Map<String, FieldMeta> metas = Map.of(
        "question:" + qA, new FieldMeta("question:" + qA, qA, null, "A", "NUMBER", DataType.NUMBER, StorageMapping.ANSWERS_TABLE, true, true, Set.of()),
        "computed:cf_div", computedMeta("cf_div", DataType.NUMBER)
    );
    ComputedFieldDto cf = formula("cf_div", "[#" + qA + "] / 0", "number");
    Map<String, CompiledComputedExpr> compiled = compiler.compileAll(
        List.of(cf), metas, List.of(), new MapSqlParameterSource(), new AtomicInteger(0));
    assertTrue(compiled.get("computed:cf_div").numExpr("r").contains("NULLIF("));
  }

  @Test
  void shouldCompileExtractBinAndDatePart() {
    UUID qLop = UUID.randomUUID();
    UUID qScore = UUID.randomUUID();
    Map<String, FieldMeta> metas = Map.of(
        "question:" + qLop, new FieldMeta("question:" + qLop, qLop, null, "Lớp", "SHORT_TEXT", DataType.TEXT, StorageMapping.ANSWERS_TABLE, true, true, Set.of()),
        "question:" + qScore, new FieldMeta("question:" + qScore, qScore, null, "Điểm", "NUMBER", DataType.NUMBER, StorageMapping.ANSWERS_TABLE, true, true, Set.of()),
        "system:submittedAt", new FieldMeta("system:submittedAt", null, null, "Ngày nộp", "SYSTEM_DATE", DataType.DATE, StorageMapping.RESPONSES_TABLE, true, false, Set.of()),
        "computed:cf_ext", computedMeta("cf_ext", DataType.TEXT),
        "computed:cf_bin", computedMeta("cf_bin", DataType.TEXT),
        "computed:cf_date", computedMeta("cf_date", DataType.TEXT)
    );

    ComputedFieldDto cfExt = new ComputedFieldDto("cf_ext", "Chữ đầu", "extract", "question:" + qLop, "firstLetter", null, null, null, null, null, null, null, null, null, null);
    ComputedFieldDto cfBin = new ComputedFieldDto("cf_bin", "Khoảng", "bin", "question:" + qScore, null, null, "customEdges", null, null, null, null,
        List.of(new CustomBinRangeDto("Đạt", 5.0, 10.1)), null, null, null);
    ComputedFieldDto cfDate = new ComputedFieldDto("cf_date", "Tháng", "datePart", "system:submittedAt", null, null, null, null, null, null, null, null, "month", null, null);

    Map<String, CompiledComputedExpr> compiled = compiler.compileAll(
        List.of(cfExt, cfBin, cfDate), metas, List.of(), new MapSqlParameterSource(), new AtomicInteger(0));
    assertTrue(compiled.get("computed:cf_ext").textExpr("fr").contains("UPPER(LEFT("));
    assertTrue(compiled.get("computed:cf_bin").textExpr("fr").contains("CASE WHEN"));
    assertTrue(compiled.get("computed:cf_date").textExpr("fr").contains("TO_CHAR("));
  }

  @Test
  void shouldRejectJsLookbehindRegexWithStructuredError() {
    UnsupportedSliceException ex = assertThrows(UnsupportedSliceException.class,
        () -> SafeRegexValidator.validatePostgresPosixRegex("(?<=10)[A-Z]+", "REGEXEXTRACT"));
    assertEquals("UNSUPPORTED_FORMULA_REGEX", ex.getCode());
  }

  @Test
  void shouldRejectCircularComputedDependencies() {
    ComputedFieldDto a = formula("a", "[computed:b] + 1", "number");
    ComputedFieldDto b = formula("b", "[computed:a] + 1", "number");
    Map<String, FieldMeta> metas = Map.of(
        "computed:a", computedMeta("a", DataType.NUMBER),
        "computed:b", computedMeta("b", DataType.NUMBER)
    );
    UnsupportedSliceException ex = assertThrows(UnsupportedSliceException.class,
        () -> compiler.compileAll(List.of(a, b), metas, List.of(), new MapSqlParameterSource(), new AtomicInteger(0)));
    assertEquals("FORMULA_CIRCULAR_DEPENDENCY", ex.getCode());
  }

  @Test
  void shouldSkipUnreferencedComputedFieldsWithoutFieldNotFound() {
    UUID missingQ = UUID.randomUUID();
    ComputedFieldDto unused = new ComputedFieldDto(
        "cf_unused", "Khối", "extract", "question:" + missingQ,
        "regexGroup", "([0-9]+)", null, null, null, null, null, null, null, null, null);
    Map<String, CompiledComputedExpr> compiled = compiler.compileAll(
        List.of(unused), Map.of(), List.of(), new MapSqlParameterSource(), new AtomicInteger(0));
    assertTrue(compiled.isEmpty());
  }

  @Test
  void shouldRejectSyntaxErrorWithStructuredError() {
    UnsupportedSliceException ex = assertThrows(UnsupportedSliceException.class,
        () -> FormulaParser.parse("IF([#A] > 5, \"OK\""));
    assertEquals("FORMULA_SYNTAX_ERROR", ex.getCode());
  }
}

