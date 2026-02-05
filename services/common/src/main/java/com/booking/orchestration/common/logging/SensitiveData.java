package com.booking.orchestration.common.logging;

import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Masks what must not reach the logs: email addresses, phone numbers in international form and card
 * numbers (PCI-DSS 3.4: at most the last four digits). It looks at every log message, and in JSON
 * logs at every value, so a value is masked however it got there. Masking is a safety net: code
 * should not log these in the first place.
 */
public final class SensitiveData {

  /**
   * The local part goes, the domain (at least one dot) stays: enough to tell providers apart in an
   * incident. No nested or backtracking quantifiers, so no input can make it slow; the dot in the
   * domain is checked in code.
   */
  private static final Pattern EMAIL = Pattern.compile("[A-Za-z0-9._%+-]++@[A-Za-z0-9.-]++");

  /** 13 to 19 digits, maybe grouped by spaces or dashes; masked only if the Luhn check passes. */
  private static final Pattern CARD =
      Pattern.compile("(?<![\\w-])\\d(?:[ -]?\\d){12,18}(?![\\w-])");

  /** International form only (+ and 8 to 15 digits), so that ids and timestamps are left alone. */
  private static final Pattern PHONE =
      Pattern.compile("(?<![\\w+])\\+\\d(?:[ .()-]{0,2}\\d){7,14}(?!\\w)");

  private SensitiveData() {}

  /** The text with every email address, card number and phone number in it masked. */
  public static String mask(String text) {
    if (text == null || text.isEmpty()) {
      return text;
    }
    var masked = text;
    if (masked.indexOf('@') >= 0) {
      masked = replace(EMAIL, masked, SensitiveData::maskEmail);
    }
    masked = replace(CARD, masked, SensitiveData::maskCard);
    if (masked.indexOf('+') >= 0) {
      masked = replace(PHONE, masked, SensitiveData::maskPhone);
    }
    return masked;
  }

  private static String maskEmail(String match) {
    var domain = match.substring(match.indexOf('@') + 1);
    var dot = domain.indexOf('.');
    return dot > 0 && dot < domain.length() - 1 ? "***@" + domain : match;
  }

  private static String maskCard(String match) {
    var digits = match.replaceAll("[ -]", "");
    return luhn(digits) ? "****" + digits.substring(digits.length() - 4) : match;
  }

  private static String maskPhone(String match) {
    var digits = match.replaceAll("\\D", "");
    return "+***" + digits.substring(digits.length() - 2);
  }

  private static String replace(Pattern pattern, String text, UnaryOperator<String> masker) {
    Matcher matcher = pattern.matcher(text);
    if (!matcher.find()) {
      return text;
    }
    var out = new StringBuilder();
    do {
      matcher.appendReplacement(out, Matcher.quoteReplacement(masker.apply(matcher.group())));
    } while (matcher.find());
    matcher.appendTail(out);
    return out.toString();
  }

  static boolean luhn(String digits) {
    var sum = 0;
    var doubled = false;
    for (var i = digits.length() - 1; i >= 0; i--) {
      var digit = digits.charAt(i) - '0';
      if (doubled) {
        digit *= 2;
        if (digit > 9) {
          digit -= 9;
        }
      }
      sum += digit;
      doubled = !doubled;
    }
    return sum % 10 == 0;
  }
}
