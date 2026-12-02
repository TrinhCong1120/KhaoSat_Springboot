package com.trinhcong1120.survey_service.report_engine.formula;

import com.trinhcong1120.survey_service.report_engine.formula.FormulaAst.BinaryOp;
import com.trinhcong1120.survey_service.report_engine.formula.FormulaAst.Call;
import com.trinhcong1120.survey_service.report_engine.formula.FormulaAst.Literal;
import com.trinhcong1120.survey_service.report_engine.formula.FormulaAst.Ref;
import com.trinhcong1120.survey_service.report_engine.formula.FormulaAst.UnaryOp;
import com.trinhcong1120.survey_service.report_engine.formula.FormulaAst.ValueKind;
import com.trinhcong1120.survey_service.report_engine.planner.MinimalQueryPlanner.UnsupportedSliceException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Recursive-descent parser & lexer for formula expressions, matching frontend lexer.ts + parser.ts.
 */
public final class FormulaParser {

  private static final int MAX_AST_DEPTH = 50;
  private static final int MAX_AST_NODES = 500;

  private enum TokType {
    NUMBER, STRING, BOOLEAN, REF, IDENT, OP, LPAREN, RPAREN, COMMA, EOF
  }

  private record Tok(TokType type, String text, String matrixRow, int pos) {}

  private FormulaParser() {}

  public static FormulaAst parse(String expression) {
    String cleaned = expression == null ? "" : expression.trim();
    String normalized = cleaned.startsWith("=") ? cleaned.substring(1).trim() : cleaned;
    if (normalized.isEmpty()) {
      throw new UnsupportedSliceException("FORMULA_SYNTAX_ERROR", "Công thức không được để trống");
    }
    List<Tok> tokens = tokenize(normalized);
    ParserCursor cursor = new ParserCursor(tokens);
    FormulaAst ast = cursor.parseExpression(1);
    if (cursor.peek().type() != TokType.EOF) {
      throw new UnsupportedSliceException(
          "FORMULA_SYNTAX_ERROR",
          "Cú pháp thừa tại vị trí " + cursor.peek().pos() + ": " + cursor.peek().text());
    }
    return ast;
  }

  private static List<Tok> tokenize(String src) {
    List<Tok> tokens = new ArrayList<>();
    int i = 0;
    int n = src.length();
    while (i < n) {
      char ch = src.charAt(i);
      if (Character.isWhitespace(ch)) {
        i++;
        continue;
      }
      if (ch == '(') {
        tokens.add(new Tok(TokType.LPAREN, "(", null, i++));
        continue;
      }
      if (ch == ')') {
        tokens.add(new Tok(TokType.RPAREN, ")", null, i++));
        continue;
      }
      if (ch == ',' || ch == ';') {
        tokens.add(new Tok(TokType.COMMA, String.valueOf(ch), null, i++));
        continue;
      }
      if (ch == '[') {
        int start = i++;
        StringBuilder refBody = new StringBuilder();
        boolean closed = false;
        while (i < n) {
          if (src.charAt(i) == ']') {
            closed = true;
            i++;
            break;
          }
          refBody.append(src.charAt(i++));
        }
        String rawRef = refBody.toString().trim();
        if (!closed || rawRef.isEmpty()) {
          throw new UnsupportedSliceException("FORMULA_SYNTAX_ERROR", "Tham chiếu [...] chưa đóng hoặc rỗng");
        }
        String matrixRow = null;
        if (i + 1 < n && src.charAt(i) == '.' && src.charAt(i + 1) == '[') {
          i += 2;
          StringBuilder rowBody = new StringBuilder();
          boolean rowClosed = false;
          while (i < n) {
            if (src.charAt(i) == ']') {
              rowClosed = true;
              i++;
              break;
            }
            rowBody.append(src.charAt(i++));
          }
          String rowStr = rowBody.toString().trim();
          if (!rowClosed || rowStr.isEmpty()) {
            throw new UnsupportedSliceException("FORMULA_SYNTAX_ERROR", "Tham chiếu hàng ma trận .[Row] chưa đóng");
          }
          matrixRow = rowStr;
        }
        tokens.add(new Tok(TokType.REF, rawRef, matrixRow, start));
        continue;
      }
      if (ch == '"' || ch == '\'') {
        int start = i;
        char quote = ch;
        i++;
        StringBuilder sb = new StringBuilder();
        boolean closed = false;
        while (i < n) {
          char c = src.charAt(i++);
          if (c == '\\' && i < n) {
            sb.append(src.charAt(i++));
          } else if (c == quote) {
            closed = true;
            break;
          } else {
            sb.append(c);
          }
        }
        if (!closed) {
          throw new UnsupportedSliceException("FORMULA_SYNTAX_ERROR", "Chuỗi ký tự chưa đóng dấu nháy");
        }
        tokens.add(new Tok(TokType.STRING, sb.toString(), null, start));
        continue;
      }
      if (i + 1 < n) {
        String two = src.substring(i, i + 2);
        if ("||".equals(two) || "&&".equals(two) || "==".equals(two) || "!=".equals(two)
            || "<>".equals(two) || ">=".equals(two) || "<=".equals(two)) {
          tokens.add(new Tok(TokType.OP, two, null, i));
          i += 2;
          continue;
        }
      }
      if ("+-*/^=><&!".indexOf(ch) >= 0) {
        tokens.add(new Tok(TokType.OP, String.valueOf(ch), null, i++));
        continue;
      }
      if (Character.isDigit(ch) || (ch == '.' && i + 1 < n && Character.isDigit(src.charAt(i + 1)))) {
        int start = i;
        boolean seenDot = false;
        while (i < n) {
          char c = src.charAt(i);
          if (Character.isDigit(c)) {
            i++;
          } else if (c == '.' && !seenDot) {
            seenDot = true;
            i++;
          } else {
            break;
          }
        }
        tokens.add(new Tok(TokType.NUMBER, src.substring(start, i), null, start));
        continue;
      }
      if (Character.isLetter(ch) || ch == '_') {
        int start = i;
        while (i < n && (Character.isLetterOrDigit(src.charAt(i)) || src.charAt(i) == '_')) {
          i++;
        }
        String ident = src.substring(start, i);
        String upper = ident.toUpperCase(Locale.ROOT);
        if ("TRUE".equals(upper) || "FALSE".equals(upper)) {
          tokens.add(new Tok(TokType.BOOLEAN, upper, null, start));
        } else {
          tokens.add(new Tok(TokType.IDENT, upper, null, start));
        }
        continue;
      }
      throw new UnsupportedSliceException(
          "FORMULA_SYNTAX_ERROR",
          "Ký tự không hợp lệ trong công thức tại vị trí " + i + ": '" + ch + "'");
    }
    tokens.add(new Tok(TokType.EOF, "", null, n));
    return tokens;
  }

  private static final class ParserCursor {
    private final List<Tok> tokens;
    private int idx = 0;
    private int nodeCount = 0;

    ParserCursor(List<Tok> tokens) {
      this.tokens = tokens;
    }

    Tok peek() {
      return idx < tokens.size() ? tokens.get(idx) : tokens.get(tokens.size() - 1);
    }

    Tok consume() {
      Tok t = peek();
      idx++;
      return t;
    }

    private void tick(int depth) {
      if (depth > MAX_AST_DEPTH) {
        throw new UnsupportedSliceException("FORMULA_SYNTAX_ERROR", "Biểu thức lồng nhau vượt quá 50 cấp");
      }
      if (++nodeCount > MAX_AST_NODES) {
        throw new UnsupportedSliceException("FORMULA_SYNTAX_ERROR", "Công thức vượt quá giới hạn 500 node");
      }
    }

    FormulaAst parseExpression(int depth) {
      tick(depth);
      return parseOr(depth + 1);
    }

    private FormulaAst parseOr(int depth) {
      tick(depth);
      FormulaAst left = parseAnd(depth + 1);
      while (peek().type() == TokType.OP && "||".equals(peek().text())) {
        String op = consume().text();
        left = new BinaryOp(op, left, parseAnd(depth + 1));
      }
      return left;
    }

    private FormulaAst parseAnd(int depth) {
      tick(depth);
      FormulaAst left = parseEquality(depth + 1);
      while (peek().type() == TokType.OP && "&&".equals(peek().text())) {
        String op = consume().text();
        left = new BinaryOp(op, left, parseEquality(depth + 1));
      }
      return left;
    }

    private FormulaAst parseEquality(int depth) {
      tick(depth);
      FormulaAst left = parseComparison(depth + 1);
      while (peek().type() == TokType.OP && ("=".equals(peek().text()) || "==".equals(peek().text())
          || "!=".equals(peek().text()) || "<>".equals(peek().text()))) {
        String op = consume().text();
        left = new BinaryOp(op, left, parseComparison(depth + 1));
      }
      return left;
    }

    private FormulaAst parseComparison(int depth) {
      tick(depth);
      FormulaAst left = parseConcat(depth + 1);
      while (peek().type() == TokType.OP && (">".equals(peek().text()) || ">=".equals(peek().text())
          || "<".equals(peek().text()) || "<=".equals(peek().text()))) {
        String op = consume().text();
        left = new BinaryOp(op, left, parseConcat(depth + 1));
      }
      return left;
    }

    private FormulaAst parseConcat(int depth) {
      tick(depth);
      FormulaAst left = parseAdditive(depth + 1);
      while (peek().type() == TokType.OP && "&".equals(peek().text())) {
        String op = consume().text();
        left = new BinaryOp(op, left, parseAdditive(depth + 1));
      }
      return left;
    }

    private FormulaAst parseAdditive(int depth) {
      tick(depth);
      FormulaAst left = parseMultiplicative(depth + 1);
      while (peek().type() == TokType.OP && ("+".equals(peek().text()) || "-".equals(peek().text()))) {
        String op = consume().text();
        left = new BinaryOp(op, left, parseMultiplicative(depth + 1));
      }
      return left;
    }

    private FormulaAst parseMultiplicative(int depth) {
      tick(depth);
      FormulaAst left = parsePower(depth + 1);
      while (peek().type() == TokType.OP && ("*".equals(peek().text()) || "/".equals(peek().text()))) {
        String op = consume().text();
        left = new BinaryOp(op, left, parsePower(depth + 1));
      }
      return left;
    }

    private FormulaAst parsePower(int depth) {
      tick(depth);
      FormulaAst left = parseUnary(depth + 1);
      if (peek().type() == TokType.OP && "^".equals(peek().text())) {
        String op = consume().text();
        return new BinaryOp(op, left, parsePower(depth + 1));
      }
      return left;
    }

    private FormulaAst parseUnary(int depth) {
      tick(depth);
      if (peek().type() == TokType.OP && ("-".equals(peek().text()) || "!".equals(peek().text()))) {
        String op = consume().text();
        return new UnaryOp(op, parseUnary(depth + 1));
      }
      return parsePrimary(depth + 1);
    }

    private FormulaAst parsePrimary(int depth) {
      tick(depth);
      Tok t = peek();
      switch (t.type()) {
        case NUMBER -> {
          consume();
          return new Literal(ValueKind.NUMBER, Double.parseDouble(t.text()));
        }
        case STRING -> {
          consume();
          return new Literal(ValueKind.STRING, t.text());
        }
        case BOOLEAN -> {
          consume();
          return new Literal(ValueKind.BOOLEAN, "TRUE".equals(t.text()));
        }
        case REF -> {
          consume();
          return new Ref(t.text(), t.matrixRow());
        }
        case IDENT -> {
          consume();
          if (peek().type() != TokType.LPAREN) {
            throw new UnsupportedSliceException(
                "FORMULA_SYNTAX_ERROR",
                "Tên hàm '" + t.text() + "' thiếu dấu ngoặc mở '('");
          }
          consume(); // '('
          List<FormulaAst> args = new ArrayList<>();
          if (peek().type() != TokType.RPAREN) {
            args.add(parseExpression(depth + 1));
            while (peek().type() == TokType.COMMA) {
              consume();
              args.add(parseExpression(depth + 1));
            }
          }
          if (peek().type() != TokType.RPAREN) {
            throw new UnsupportedSliceException(
                "FORMULA_SYNTAX_ERROR",
                "Hàm " + t.text() + " thiếu dấu ngoặc đóng ')'");
          }
          consume();
          return new Call(t.text(), args);
        }
        case LPAREN -> {
          consume();
          FormulaAst inner = parseExpression(depth + 1);
          if (peek().type() != TokType.RPAREN) {
            throw new UnsupportedSliceException("FORMULA_SYNTAX_ERROR", "Thiếu dấu ngoặc đóng ')'");
          }
          consume();
          return inner;
        }
        default -> throw new UnsupportedSliceException(
            "FORMULA_SYNTAX_ERROR",
            "Không mong đợi token '" + t.text() + "' tại vị trí " + t.pos());
      }
    }
  }
}

