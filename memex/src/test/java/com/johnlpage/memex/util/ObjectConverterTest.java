package com.johnlpage.memex.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import org.bson.types.Decimal128;
import org.junit.jupiter.api.Test;

class ObjectConverterTest {

    @Test
    void integerStaysInt32() {
        assertEquals(3, ObjectConverter.convertObject(3));
        assertInstanceOf(Integer.class, ObjectConverter.convertObject(3));
    }

    @Test
    void longStaysInt64() {
        Object v = ObjectConverter.convertObject(3_000_000_000L);
        assertInstanceOf(Long.class, v);
        assertEquals(3_000_000_000L, v);
    }

    @Test
    void doubleAndFloatBecomeDouble() {
        assertInstanceOf(Double.class, ObjectConverter.convertObject(1.5d));
        assertInstanceOf(Double.class, ObjectConverter.convertObject(1.5f));
    }

    @Test
    void bigIntegerThatFitsBecomesLong() {
        Object v = ObjectConverter.convertObject(new BigInteger("9223372036854775807"));
        assertInstanceOf(Long.class, v);
        assertEquals(Long.MAX_VALUE, v);
    }

    @Test
    void bigIntegerBeyondLongBecomesDecimal128() {
        Object v = ObjectConverter.convertObject(new BigInteger("18446744073709551616"));
        assertInstanceOf(Decimal128.class, v);
        assertEquals(new Decimal128(new BigDecimal("18446744073709551616")), v);
    }

    @Test
    void bigDecimalBecomesDecimal128() {
        Object v = ObjectConverter.convertObject(new BigDecimal("12.345"));
        assertEquals(new Decimal128(new BigDecimal("12.345")), v);
    }

    @Test
    void nestedMapsAndListsAreConvertedRecursively() {
        Map<String, Object> in = Map.of("n", 7, "list", List.of(1, 2.5d));
        Map<?, ?> out = (Map<?, ?>) ObjectConverter.convertObject(in);
        assertInstanceOf(Integer.class, out.get("n"));
        List<?> list = (List<?>) out.get("list");
        assertInstanceOf(Integer.class, list.get(0));
        assertInstanceOf(Double.class, list.get(1));
    }

    /** Pins what Jackson's untyped parsing produces for each JSON number shape. */
    @Test
    void jacksonUntypedParsingTypesMatchExpectations() throws Exception {
        Map<?, ?> parsed = new ObjectMapper().readValue(
                "{\"small\":3,\"big\":3000000000,\"huge\":18446744073709551616,\"dec\":1.5}",
                Map.class);
        assertInstanceOf(Integer.class, parsed.get("small"));
        assertInstanceOf(Long.class, parsed.get("big"));
        assertInstanceOf(BigInteger.class, parsed.get("huge"));
        assertInstanceOf(Double.class, parsed.get("dec"));
    }
}
