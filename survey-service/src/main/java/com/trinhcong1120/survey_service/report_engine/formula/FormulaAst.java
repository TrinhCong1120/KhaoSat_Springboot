package com.trinhcong1120.survey_service.report_engine.formula;

import java.util.List;

/** AST node hierarchy matching frontend formula/parser.ts. */
public sealed interface FormulaAst permits
    FormulaAst.Literal,
    FormulaAst.Ref,
    FormulaAst.UnaryOp,
    FormulaAst.BinaryOp,
    FormulaAst.Call {

  enum ValueKind {
    STRING, NUMBER, BOOLEAN
  }

  record Literal(ValueKind kind, Object value) implements FormulaAst {}

  record Ref(String raw, String matrixRow) implements FormulaAst {}

  record UnaryOp(String op, FormulaAst operand) implements FormulaAst {}

  record BinaryOp(String op, FormulaAst left, FormulaAst right) implements FormulaAst {}

  record Call(String name, List<FormulaAst> args) implements FormulaAst {}
}

