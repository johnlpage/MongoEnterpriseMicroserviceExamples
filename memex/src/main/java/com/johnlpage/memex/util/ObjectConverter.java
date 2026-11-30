package com.johnlpage.memex.util;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.bson.types.Decimal128;

public class ObjectConverter {

  // DateTimeFormatter is thread-safe!
  private static final List<DateTimeFormatter> DATE_FORMATTERS = new ArrayList<>();

  // Add esoteric like MM/dd/yyyy in here if needed

  static {
    DATE_FORMATTERS.add(DateTimeFormatter.ofPattern("yyyy-MM-dd"));
    DATE_FORMATTERS.add(DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss"));
    DATE_FORMATTERS.add(DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSX"));
    DATE_FORMATTERS.add(DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssX"));
  }

  /**
   * Converts a JSON number to the closest BSON type while keeping the Java type Jackson chose.
   * Integer -> int32, Long -> int64, Double/Float -> double, BigInteger -> int64 if it fits
   * otherwise Decimal128, BigDecimal -> Decimal128.
   */
  static Object convertNumber(Number number) {
    if (number instanceof Integer || number instanceof Short || number instanceof Byte) {
      return number.intValue();
    }
    if (number instanceof Long) {
      return number;
    }
    if (number instanceof Double || number instanceof Float) {
      return number.doubleValue();
    }
    if (number instanceof BigInteger big) {
      if (big.bitLength() < 64) {
        return big.longValue();
      }
      return new Decimal128(new BigDecimal(big));
    }
    if (number instanceof BigDecimal big) {
      return new Decimal128(big);
    }
    return number.doubleValue();
  }

  public static Object convertObject(Object input) {
    if (input instanceof Number) {
      return convertNumber((Number) input);
    }
    if (input instanceof String str) {
      if (str.length() >= 8 && Character.isDigit(str.charAt(0))) {
        for (DateTimeFormatter formatter : DATE_FORMATTERS) {
          try {
            // Try parsing as different date/time types
            if (str.contains("T")) {
              if (str.endsWith("Z") || str.matches(".*[+-]\\d{2}(:\\d{2})?$")) {
                return ZonedDateTime.parse(str, formatter).toInstant();
              } else {
                return LocalDateTime.parse(str, formatter).toInstant(ZoneOffset.UTC);
              }
            } else {
              return LocalDate.parse(str, formatter);
            }
          } catch (DateTimeParseException e) {
            // Continue to next formatter
          }
        }
      }
      return input;
    }
    if (input instanceof Map) {
      Map<String, Object> map = new HashMap<>();
      for (Map.Entry<?, ?> entry : ((Map<?, ?>) input).entrySet()) {
        map.put((String) entry.getKey(), convertObject(entry.getValue()));
      }
      return map;
    }
    if (input instanceof List) {
      List<Object> list = new ArrayList<>();
      for (Object item : (List<?>) input) {
        list.add(convertObject(item));
      }
      return list;
    }
    return input;
  }
}
