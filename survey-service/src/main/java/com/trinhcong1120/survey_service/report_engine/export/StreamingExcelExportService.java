package com.trinhcong1120.survey_service.report_engine.export;

import com.trinhcong1120.survey_service.entity.Question;
import com.trinhcong1120.survey_service.report_engine.cache.ReportAggregateCacheService;
import com.trinhcong1120.survey_service.report_engine.compiler.ComputedFieldCompiler;
import com.trinhcong1120.survey_service.report_engine.compiler.ComputedFieldCompiler.CompiledComputedExpr;
import com.trinhcong1120.survey_service.report_engine.compiler.FilterTreeCompiler;
import com.trinhcong1120.survey_service.report_engine.compiler.SafeSqlCompiler;
import com.trinhcong1120.survey_service.report_engine.dto.AggregateWidgetRequest;
import com.trinhcong1120.survey_service.report_engine.dto.AggregateWidgetResponse;
import com.trinhcong1120.survey_service.report_engine.dto.AggregateWidgetResponse.PivotMatrixDto;
import com.trinhcong1120.survey_service.report_engine.dto.AggregateWidgetResponse.ResultCellDto;
import com.trinhcong1120.survey_service.report_engine.dto.AggregateWidgetResponse.ResultRowDto;
import com.trinhcong1120.survey_service.report_engine.dto.ComputedFieldDto;
import com.trinhcong1120.survey_service.dto.report.SurveyDatasetResponse.AnswerValue;
import com.trinhcong1120.survey_service.report_engine.dto.ServerExportRequest;
import com.trinhcong1120.survey_service.report_engine.dto.ServerExportRequest.ExportWidgetItem;
import com.trinhcong1120.survey_service.report_engine.metadata.FieldMeta;
import com.trinhcong1120.survey_service.report_engine.metadata.FieldMetadataRegistry;
import com.trinhcong1120.survey_service.report_engine.metrics.ReportEngineMetrics;
import com.trinhcong1120.survey_service.report_engine.planner.DependencyResolver;
import com.trinhcong1120.survey_service.report_engine.planner.ReportQueryPlanner;
import com.trinhcong1120.survey_service.report_engine.planner.ReportQueryPlanner.PlannedAggregateQuery;
import com.trinhcong1120.survey_service.repository.QuestionRepository;
import com.trinhcong1120.survey_service.service.PiiDetectionService;
import com.trinhcong1120.survey_service.service.PiiDetectionService.PiiKind;
import java.io.IOException;
import java.io.OutputStream;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellStyle;
import org.apache.poi.ss.usermodel.FillPatternType;
import org.apache.poi.ss.usermodel.Font;
import org.apache.poi.ss.usermodel.IndexedColors;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.streaming.SXSSFSheet;
import org.apache.poi.xssf.streaming.SXSSFWorkbook;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * Phase 7 Streaming Excel Export using Apache POI SXSSFWorkbook (windowSize=100)
 * and Keyset Cursor Batching (2000 rows/batch) across 3 sheets:
 * Tong_quan, Tong_hop_cac_khoi, Du_lieu_chi_tiet.
 */
@Service
public class StreamingExcelExportService {

  private static final int STREAM_WINDOW_SIZE = 100;
  private static final int BATCH_SIZE = 2000;
  private static final DateTimeFormatter VN_FMT =
      DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm:ss").withZone(ZoneId.of("Asia/Ho_Chi_Minh"));

  private final NamedParameterJdbcTemplate namedJdbc;
  private final QuestionRepository questionRepository;
  private final FieldMetadataRegistry metadataRegistry;
  private final DependencyResolver dependencyResolver;
  private final FilterTreeCompiler filterTreeCompiler;
  private final ComputedFieldCompiler computedFieldCompiler;
  private final ReportQueryPlanner queryPlanner;
  private final SafeSqlCompiler sqlCompiler;
  private final ReportAggregateCacheService cacheService;
  private final PiiDetectionService piiDetectionService;
  private final ReportEngineMetrics metrics;

  public StreamingExcelExportService(
      NamedParameterJdbcTemplate namedJdbc,
      QuestionRepository questionRepository,
      FieldMetadataRegistry metadataRegistry,
      DependencyResolver dependencyResolver,
      FilterTreeCompiler filterTreeCompiler,
      ComputedFieldCompiler computedFieldCompiler,
      ReportQueryPlanner queryPlanner,
      SafeSqlCompiler sqlCompiler,
      ReportAggregateCacheService cacheService,
      PiiDetectionService piiDetectionService,
      ReportEngineMetrics metrics) {
    this.namedJdbc = namedJdbc;
    this.questionRepository = questionRepository;
    this.metadataRegistry = metadataRegistry;
    this.dependencyResolver = dependencyResolver;
    this.filterTreeCompiler = filterTreeCompiler;
    this.computedFieldCompiler = computedFieldCompiler;
    this.queryPlanner = queryPlanner;
    this.sqlCompiler = sqlCompiler;
    this.cacheService = cacheService;
    this.piiDetectionService = piiDetectionService;
    this.metrics = metrics;
  }

  public void streamExcel(
      UUID surveyId,
      String permScope,
      ServerExportRequest request,
      OutputStream outputStream) throws IOException {
    long startNs = System.nanoTime();
    boolean includePii = request != null && Boolean.TRUE.equals(request.includePii());
    boolean wantOverview = request == null || request.includeSheets() == null || !Boolean.FALSE.equals(request.includeSheets().overview());
    boolean wantSummary = request == null || request.includeSheets() == null || !Boolean.FALSE.equals(request.includeSheets().summary());
    boolean wantDetails = request == null || request.includeSheets() == null || !Boolean.FALSE.equals(request.includeSheets().details());

    List<Question> questions = questionRepository.findByPage_Survey_Id(surveyId);
    List<ComputedFieldDto> computedFields = request != null && request.computedFields() != null
        ? request.computedFields() : Collections.emptyList();

    // Build global filter SQL once
    Set<String> filterRefs = new LinkedHashSet<>();
    if (request != null && request.globalFilterTree() != null) {
      collectFilterFields(request.globalFilterTree(), filterRefs);
    }
    dependencyResolver.expandComputedDependencies(filterRefs, computedFields, questions);
    Map<String, FieldMeta> filterMetas = metadataRegistry.resolveAll(surveyId, filterRefs);

    MapSqlParameterSource filterParams = new MapSqlParameterSource().addValue("surveyId", surveyId);
    AtomicInteger paramSeq = new AtomicInteger(0);
    Map<String, CompiledComputedExpr> computedExprs = computedFieldCompiler.compileAll(
        computedFields, filterMetas, questions, filterParams, paramSeq);
    String globalPred = request != null && request.globalFilterTree() != null
        ? filterTreeCompiler.compile(request.globalFilterTree(), filterMetas, filterParams, paramSeq, computedExprs)
        : "TRUE";
    String whereSql = "r.survey_id = :surveyId AND (" + globalPred + ")";

    Long totalOriginObj = namedJdbc.queryForObject(
        "SELECT COUNT(*) FROM responses WHERE survey_id = :surveyId",
        new MapSqlParameterSource("surveyId", surveyId), Long.class);
    long totalOrigin = totalOriginObj != null ? totalOriginObj : 0L;

    Long totalFilteredObj = namedJdbc.queryForObject(
        "SELECT COUNT(*) FROM responses r WHERE " + whereSql,
        filterParams, Long.class);
    long totalFiltered = totalFilteredObj != null ? totalFilteredObj : 0L;

    SXSSFWorkbook wb = new SXSSFWorkbook(STREAM_WINDOW_SIZE);
    wb.setCompressTempFiles(true);

    try {
      CellStyle headerStyle = createHeaderStyle(wb);
      CellStyle boldStyle = createBoldStyle(wb);
      CellStyle bestStyle = createHighlightStyle(wb, IndexedColors.LIGHT_GREEN.getIndex());
      CellStyle worstStyle = createHighlightStyle(wb, IndexedColors.ROSE.getIndex());

      if (wantOverview) {
        writeOverviewSheet(wb, headerStyle, boldStyle, request, totalOrigin, totalFiltered, includePii, computedFields);
      }
      if (wantSummary) {
        writeSummarySheet(wb, headerStyle, boldStyle, bestStyle, worstStyle, surveyId, permScope, request);
      }
      if (wantDetails) {
        writeDetailsSheet(wb, headerStyle, surveyId, whereSql, filterParams, questions, request, includePii);
      }

      wb.write(outputStream);
      outputStream.flush();
      long wallMs = Math.round((System.nanoTime() - startNs) / 1_000_000.0);
      if (metrics != null) {
        metrics.recordQueryExecution("export", surveyId, null, wallMs, totalFiltered, 0, false, false, "success");
      }
    } finally {
      wb.dispose();
      wb.close();
    }
  }

  private void writeOverviewSheet(
      SXSSFWorkbook wb,
      CellStyle headerStyle,
      CellStyle boldStyle,
      ServerExportRequest request,
      long totalOrigin,
      long totalFiltered,
      boolean includePii,
      List<ComputedFieldDto> computedFields) {
    SXSSFSheet ws = wb.createSheet("Tong_quan");
    ws.setColumnWidth(0, 36 * 256);
    ws.setColumnWidth(1, 72 * 256);

    Row h = ws.createRow(0);
    setCell(h, 0, "Mục thông tin", headerStyle);
    setCell(h, 1, "Giá trị / Chi tiết", headerStyle);

    String surveyTitle = request != null && request.surveyTitle() != null ? request.surveyTitle() : "Khảo sát";
    String reportName = request != null && request.reportName() != null ? request.reportName() : "Báo cáo tổng hợp động";
    String formulaDesc = computedFields.isEmpty()
        ? "Không có cột tự tạo"
        : String.join("; ", computedFields.stream().map(c -> c.name() + " (" + c.kind() + ")").toList());

    String[][] rows = new String[][]{
        {"Tên khảo sát", surveyTitle},
        {"Tên báo cáo", reportName},
        {"Thời gian xuất", VN_FMT.format(Instant.now())},
        {"Trạng thái dữ liệu nhạy cảm (PII)", includePii ? "Đã mở khóa (có quyền EXPORT_DATA)" : "Đang che mặc định (Masked)"},
        {"Tổng số phản hồi gốc", String.valueOf(totalOrigin)},
        {"Số phản hồi khớp bộ lọc", String.valueOf(totalFiltered)},
        {"Cột tự tạo / Công thức", formulaDesc},
        {"Động cơ xử lý", "Server-side Streaming Engine 3.1 (SXSSFWorkbook)"}
    };

    for (int i = 0; i < rows.length; i++) {
      Row r = ws.createRow(i + 1);
      setCell(r, 0, rows[i][0], boldStyle);
      setCell(r, 1, rows[i][1], null);
    }
  }

  private void writeSummarySheet(
      SXSSFWorkbook wb,
      CellStyle headerStyle,
      CellStyle boldStyle,
      CellStyle bestStyle,
      CellStyle worstStyle,
      UUID surveyId,
      String permScope,
      ServerExportRequest request) {
    SXSSFSheet ws = wb.createSheet("Tong_hop_cac_khoi");
    int rowIdx = 0;

    List<ExportWidgetItem> widgets = request != null && request.widgets() != null
        ? request.widgets() : Collections.emptyList();

    for (ExportWidgetItem item : widgets) {
      if (item == null || item.query() == null) continue;
      AggregateWidgetRequest q = new AggregateWidgetRequest(
          item.query().widgetId(),
          item.query().chartType(),
          item.query().groupBy(),
          item.query().measures(),
          item.query().filterTree(),
          request.globalFilterTree() != null ? request.globalFilterTree() : item.query().globalFilterTree(),
          item.query().ignoreGlobalFilter(),
          item.query().viewOptions(),
          request.computedFields() != null ? request.computedFields() : item.query().computedFields(),
          false
      );

      AggregateWidgetResponse res = cacheService.executeWithCacheAndSingleFlight(
          surveyId, permScope, q, () -> {
            PlannedAggregateQuery plan = queryPlanner.plan(surveyId, q);
            return sqlCompiler.execute(plan);
          });

      Row titleRow = ws.createRow(rowIdx++);
      setCell(titleRow, 0, item.title() != null ? item.title() : "Khối báo cáo", boldStyle);

      if (!"success".equals(res.status())) {
        Row errRow = ws.createRow(rowIdx++);
        setCell(errRow, 0, "[" + res.errorCode() + "] " + res.errorMessage(), null);
        rowIdx++;
        continue;
      }

      PivotMatrixDto pm = res.pivotMatrix();
      if (pm != null && pm.rowKeys() != null && !pm.rowKeys().isEmpty()) {
        Row hdr = ws.createRow(rowIdx++);
        setCell(hdr, 0, pm.rowFieldLabel() + " \\ " + pm.colFieldLabel(), headerStyle);
        for (int c = 0; c < pm.colKeys().size(); c++) {
          setCell(hdr, c + 1, pm.colKeys().get(c), headerStyle);
        }
        setCell(hdr, pm.colKeys().size() + 1, "Tổng dòng", headerStyle);

        for (String rk : pm.rowKeys()) {
          Row r = ws.createRow(rowIdx++);
          setCell(r, 0, rk, boldStyle);
          Map<String, ResultCellDto> rowMap = pm.cells().getOrDefault(rk, Map.of());
          for (int c = 0; c < pm.colKeys().size(); c++) {
            String ck = pm.colKeys().get(c);
            ResultCellDto cell = rowMap.get(ck);
            writeResultCell(r, c + 1, cell, bestStyle, worstStyle);
          }
          ResultCellDto rt = pm.rowTotals() != null ? pm.rowTotals().get(rk) : null;
          writeResultCell(r, pm.colKeys().size() + 1, rt, null, null);
        }
        if (pm.colTotals() != null && !pm.colTotals().isEmpty()) {
          Row ctr = ws.createRow(rowIdx++);
          setCell(ctr, 0, "Tổng cột / Chung", boldStyle);
          for (int c = 0; c < pm.colKeys().size(); c++) {
            writeResultCell(ctr, c + 1, pm.colTotals().get(pm.colKeys().get(c)), boldStyle, boldStyle);
          }
          writeResultCell(ctr, pm.colKeys().size() + 1, pm.grandTotal(), boldStyle, boldStyle);
        }
      } else if (res.rows() != null && !res.rows().isEmpty()) {
        int dimCount = q.groupBy() != null ? q.groupBy().size() : 0;
        int mCount = q.measures() != null ? q.measures().size() : 0;
        Row hdr = ws.createRow(rowIdx++);
        for (int d = 0; d < dimCount; d++) {
          setCell(hdr, d, q.groupBy().get(d).label() != null ? q.groupBy().get(d).label() : "Nhóm " + (d + 1), headerStyle);
        }
        for (int m = 0; m < mCount; m++) {
          setCell(hdr, dimCount + m, q.measures().get(m).label() != null ? q.measures().get(m).label() : q.measures().get(m).agg(), headerStyle);
        }

        for (ResultRowDto rr : res.rows()) {
          Row r = ws.createRow(rowIdx++);
          for (int d = 0; d < dimCount; d++) {
            String val = d < rr.groupValues().size() ? rr.groupValues().get(d) : "";
            setCell(r, d, val, null);
          }
          for (int m = 0; m < mCount; m++) {
            ResultCellDto cell = rr.cells().get(q.measures().get(m).id());
            writeResultCell(r, dimCount + m, cell, bestStyle, worstStyle);
          }
        }
        if (res.grandTotalRow() != null && dimCount > 0) {
          Row gtr = ws.createRow(rowIdx++);
          setCell(gtr, 0, "Tổng cộng / Chung", boldStyle);
          for (int m = 0; m < mCount; m++) {
            writeResultCell(gtr, dimCount + m, res.grandTotalRow().cells().get(q.measures().get(m).id()), boldStyle, boldStyle);
          }
        }
      }
      rowIdx++;
    }
  }

  private void writeDetailsSheet(
      SXSSFWorkbook wb,
      CellStyle headerStyle,
      UUID surveyId,
      String whereSql,
      MapSqlParameterSource baseParams,
      List<Question> questions,
      ServerExportRequest request,
      boolean includePii) {
    SXSSFSheet ws = wb.createSheet("Du_lieu_chi_tiet");

    Map<UUID, PiiKind> piiMap = piiDetectionService != null
        ? piiDetectionService.detectPiiQuestions(surveyId, questions)
        : Collections.emptyMap();
    Set<String> explicitMasked = request != null && request.maskedFieldRefs() != null
        ? new HashSet<>(request.maskedFieldRefs()) : Set.of();

    List<Question> exportQuestions = resolveExportQuestions(questions, request);
    Set<UUID> allowedQIds = new LinkedHashSet<>();
    for (Question q : exportQuestions) {
      if (q.getId() != null) allowedQIds.add(q.getId());
    }

    Row hdr = ws.createRow(0);
    setCell(hdr, 0, "STT", headerStyle);
    setCell(hdr, 1, "Mã phản hồi", headerStyle);
    setCell(hdr, 2, "Thời gian nộp", headerStyle);
    for (int i = 0; i < exportQuestions.size(); i++) {
      setCell(hdr, 3 + i, exportQuestions.get(i).getQuestionText(), headerStyle);
    }

    Instant cursorTime = null;
    UUID cursorId = null;
    int excelRowIdx = 1;

    while (true) {
      MapSqlParameterSource p = new MapSqlParameterSource(baseParams.getValues());
      p.addValue("batchLimit", BATCH_SIZE);
      String cursorClause = "";
      if (cursorTime != null && cursorId != null) {
        p.addValue("cursorTime", Timestamp.from(cursorTime));
        p.addValue("cursorId", cursorId);
        cursorClause = " AND (r.submitted_at, r.id) < (:cursorTime, :cursorId)";
      }

      String pageSql = """
          SELECT r.id, r.request_id, r.submitted_at
          FROM responses r
          WHERE %s %s
          ORDER BY r.submitted_at DESC, r.id DESC
          LIMIT :batchLimit
          """.formatted(whereSql, cursorClause);

      List<Map<String, Object>> batchRows = namedJdbc.queryForList(pageSql, p);
      if (batchRows.isEmpty()) break;

      List<UUID> respIds = new ArrayList<>(batchRows.size());
      for (Map<String, Object> r : batchRows) {
        respIds.add((UUID) r.get("id"));
      }

      Map<UUID, Map<UUID, String>> answersByResp = batchLoadAnswers(respIds, allowedQIds, piiMap, explicitMasked, includePii);

      for (Map<String, Object> r : batchRows) {
        UUID rid = (UUID) r.get("id");
        String reqId = r.get("request_id") != null ? String.valueOf(r.get("request_id")) : rid.toString();
        Timestamp ts = (Timestamp) r.get("submitted_at");
        Instant subAt = ts != null ? ts.toInstant() : Instant.EPOCH;

        Row row = ws.createRow(excelRowIdx);
        row.createCell(0).setCellValue(excelRowIdx);
        row.createCell(1).setCellValue(reqId);
        row.createCell(2).setCellValue(VN_FMT.format(subAt));

        Map<UUID, String> ansMap = answersByResp.getOrDefault(rid, Map.of());
        for (int i = 0; i < exportQuestions.size(); i++) {
          String val = ansMap.getOrDefault(exportQuestions.get(i).getId(), "");
          row.createCell(3 + i).setCellValue(val);
        }

        excelRowIdx++;
        cursorTime = subAt;
        cursorId = rid;
      }

      if (batchRows.size() < BATCH_SIZE) break;
    }
  }

  private Map<UUID, Map<UUID, String>> batchLoadAnswers(
      List<UUID> respIds,
      Set<UUID> allowedQIds,
      Map<UUID, PiiKind> piiMap,
      Set<String> explicitMasked,
      boolean includePii) {
    if (respIds.isEmpty() || allowedQIds.isEmpty()) return Map.of();

    MapSqlParameterSource p = new MapSqlParameterSource()
        .addValue("respIds", respIds)
        .addValue("qIds", allowedQIds);

    String sql = """
        SELECT a.response_id, a.question_id,
               COALESCE(
                 NULLIF(STRING_AGG(o.option_text, ', ' ORDER BY o.option_text), ''),
                 NULLIF(TRIM(a.answer_text), ''),
                 a.answer_number::text,
                 a.answer_date::text,
                 NULLIF(CONCAT_WS(', ', NULLIF(TRIM(a.address_detail), ''), NULLIF(TRIM(a.ward), ''), NULLIF(TRIM(a.province), '')), ''),
                 NULLIF(TRIM(a.matrix_data), '')
               ) AS display_val
        FROM answers a
        LEFT JOIN answer_options ao ON ao.answer_id = a.id
        LEFT JOIN options o ON o.id = ao.option_id
        WHERE a.response_id IN (:respIds) AND a.question_id IN (:qIds)
        GROUP BY a.id, a.response_id, a.question_id, a.answer_text, a.answer_number, a.answer_date, a.address_detail, a.ward, a.province, a.matrix_data
        """;

    List<Map<String, Object>> rows = namedJdbc.queryForList(sql, p);
    Map<UUID, Map<UUID, String>> out = new HashMap<>(respIds.size());
    for (Map<String, Object> r : rows) {
      UUID respId = (UUID) r.get("response_id");
      UUID qId = (UUID) r.get("question_id");
      String val = r.get("display_val") != null ? String.valueOf(r.get("display_val")) : "";
      PiiKind pii = piiMap.get(qId);
      boolean forceMask = explicitMasked.contains("question:" + qId);
      if ((!includePii && pii != null) || forceMask) {
        if (pii != null && piiDetectionService != null) {
          AnswerValue av = new AnswerValue();
          av.setText(val);
          av.setFormatted(val);
          piiDetectionService.maskAnswerValue(pii, av);
          val = av.getFormatted() != null ? av.getFormatted() : "***";
        } else {
          val = val.isEmpty() ? "" : "***";
        }
      }
      out.computeIfAbsent(respId, k -> new HashMap<>()).put(qId, val);
    }
    return out;
  }

  private List<Question> resolveExportQuestions(List<Question> all, ServerExportRequest req) {
    if (req == null || req.detailFieldRefs() == null || req.detailFieldRefs().isEmpty()) {
      return all;
    }
    Map<UUID, Question> byId = new LinkedHashMap<>();
    for (Question q : all) {
      if (q.getId() != null) byId.put(q.getId(), q);
    }
    List<Question> selected = new ArrayList<>();
    for (String ref : req.detailFieldRefs()) {
      if (ref != null && ref.startsWith("question:")) {
        String rawId = ref.substring("question:".length());
        int colon = rawId.indexOf(':');
        if (colon > 0) rawId = rawId.substring(0, colon);
        try {
          Question q = byId.get(UUID.fromString(rawId));
          if (q != null && !selected.contains(q)) selected.add(q);
        } catch (IllegalArgumentException ignored) {}
      }
    }
    return selected.isEmpty() ? all : selected;
  }

  private void writeResultCell(Row row, int col, ResultCellDto cell, CellStyle bestStyle, CellStyle worstStyle) {
    Cell c = row.createCell(col);
    if (cell == null) {
      c.setCellValue("—");
      return;
    }
    if (cell.value() != null && Double.isFinite(cell.value())) {
      c.setCellValue(cell.value());
    } else {
      c.setCellValue(cell.displayValue() != null ? cell.displayValue() : "—");
    }
    if (Boolean.TRUE.equals(cell.isBest()) && bestStyle != null) {
      c.setCellStyle(bestStyle);
    } else if (Boolean.TRUE.equals(cell.isWorst()) && worstStyle != null) {
      c.setCellStyle(worstStyle);
    }
  }

  private static void setCell(Row r, int col, String val, CellStyle style) {
    Cell c = r.createCell(col);
    c.setCellValue(val != null ? val : "");
    if (style != null) c.setCellStyle(style);
  }

  private static CellStyle createHeaderStyle(SXSSFWorkbook wb) {
    CellStyle s = wb.createCellStyle();
    s.setFillForegroundColor(IndexedColors.DARK_BLUE.getIndex());
    s.setFillPattern(FillPatternType.SOLID_FOREGROUND);
    Font f = wb.createFont();
    f.setBold(true);
    f.setColor(IndexedColors.WHITE.getIndex());
    s.setFont(f);
    return s;
  }

  private static CellStyle createBoldStyle(SXSSFWorkbook wb) {
    CellStyle s = wb.createCellStyle();
    Font f = wb.createFont();
    f.setBold(true);
    s.setFont(f);
    return s;
  }

  private static CellStyle createHighlightStyle(SXSSFWorkbook wb, short bg) {
    CellStyle s = wb.createCellStyle();
    s.setFillForegroundColor(bg);
    s.setFillPattern(FillPatternType.SOLID_FOREGROUND);
    return s;
  }

  @SuppressWarnings("unchecked")
  private void collectFilterFields(Map<String, Object> node, Set<String> out) {
    if (node == null) return;
    if ("rule".equals(node.get("kind")) && node.get("field") != null) {
      out.add(String.valueOf(node.get("field")));
      return;
    }
    if (node.get("children") instanceof List<?> children) {
      for (Object c : children) {
        if (c instanceof Map<?, ?> m) collectFilterFields((Map<String, Object>) m, out);
      }
    }
  }
}

