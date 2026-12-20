/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.db.value;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.Test;

import com.lealone.db.value.ValueMap;
import com.lealone.test.TestBase;

public class AuditValueMapBooleanJsonTest extends TestBase {

    @Test
    public void testBooleanJsonIsLowercase() {
        Map<Object, Object> map = new LinkedHashMap<>();
        map.put("t", Boolean.TRUE);
        map.put("f", Boolean.FALSE);
        map.put("nested", Arrays.asList(Boolean.TRUE, Boolean.FALSE));
        String json = ValueMap.get(map).getJson();
        assertTrue(json, json.contains("\"t\":true"));
        assertTrue(json, json.contains("\"f\":false"));
        assertTrue(json, json.contains("\"nested\":[true,false]"));
        assertFalse(json, json.contains("TRUE"));
        assertFalse(json, json.contains("FALSE"));
    }
}
