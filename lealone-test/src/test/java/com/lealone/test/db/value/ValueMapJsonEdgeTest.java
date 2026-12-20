/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.db.value;

import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.Test;

import com.lealone.db.value.ValueMap;
import com.lealone.test.TestBase;

public class ValueMapJsonEdgeTest extends TestBase {

    @Test
    public void testNullKeyDoesNotThrow() {
        Map<Object, Object> map = new LinkedHashMap<>();
        map.put(null, "v");
        String json = ValueMap.get(map).getJson();
        assertTrue("null key should become a string key: " + json, json.contains("\"null\":\"v\""));
    }

    @Test
    public void testNonFiniteNumbersBecomeNull() {
        Map<Object, Object> map = new LinkedHashMap<>();
        map.put("nan", Double.NaN);
        map.put("posInf", Double.POSITIVE_INFINITY);
        map.put("negInf", Double.NEGATIVE_INFINITY);
        map.put("floatNan", Float.NaN);
        String json = ValueMap.get(map).getJson();
        assertFalse("NaN is not valid JSON: " + json, json.contains("NaN"));
        assertFalse("Infinity is not valid JSON: " + json, json.contains("Infinity"));
        assertTrue(json.contains("\"nan\":null"));
        assertTrue(json.contains("\"posInf\":null"));
        assertTrue(json.contains("\"negInf\":null"));
        assertTrue(json.contains("\"floatNan\":null"));
    }
}
