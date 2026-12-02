package com.trinhcong1120.survey_service.report_engine.formula;

import com.trinhcong1120.survey_service.report_engine.planner.MinimalQueryPlanner.UnsupportedSliceException;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Validates regex patterns before compiling to PostgreSQL POSIX regex (~ / substring).
 * Rejects JS-only constructs (lookbehind, named groups, excessive length, nested quantifiers).
 */
public final class SafeRegexValidator {

  private static final int MAX_REGEX_LEN = 200;

  private SafeRegexValidator() {}

  public static void validatePostgresPosixRegex(String pattern, String contextName) {
    if (pattern == null || pattern.isEmpty()) {
      throw new UnsupportedSliceException(
          "UNSUPPORTED_FORMULA_REGEX",
          contextName + ": regex pattern không được để trống");
    }
    if (pattern.length() > MAX_REGEX_LEN) {
      throw new UnsupportedSliceException(
          "UNSUPPORTED_FORMULA_REGEX",
          contextName + ": regex pattern vượt quá " + MAX_REGEX_LEN + " ký tự");
    }
    if (pattern.contains("(?<=") || pattern.contains("(?<!")) {
      throw new UnsupportedSliceException(
          "UNSUPPORTED_FORMULA_REGEX",
          contextName + ": PostgreSQL POSIX regex không hỗ trợ lookbehind (?<= / ?<!)");
    }
    if (pattern.contains("(?<")) {
      throw new UnsupportedSliceException(
          "UNSUPPORTED_FORMULA_REGEX",
          contextName + ": PostgreSQL POSIX regex không hỗ trợ named group (?<name>...)");
    }
    if (pattern.contains("(?i)") || pattern.contains("(?m)") || pattern.contains("(?s)")) {
      throw new UnsupportedSliceException(
          "UNSUPPORTED_FORMULA_REGEX",
          contextName + ": inline regex flag chưa được hỗ trợ trên SQL compiler");
    }
    // Guard against obvious catastrophic backtracking nested quantifiers like (a+)+ or (.*)*
    if (pattern.matches(".*\\([^)]*[+*][^)]*\\)[+*?].*")) {
      throw new UnsupportedSliceException(
          "UNSUPPORTED_FORMULA_REGEX",
          contextName + ": regex chứa nested quantifier có nguy cơ ReDoS");
    }
    try {
      Pattern.compile(pattern);
    } catch (PatternSyntaxException ex) {
      throw new UnsupportedSliceException(
          "UNSUPPORTED_FORMULA_REGEX",
          contextName + ": regex không hợp lệ: " + ex.getDescription());
    }
  }
}

