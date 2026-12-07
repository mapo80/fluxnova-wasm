/*
 * Copyright 2026 The fluxnova-wasm authors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.github.mapo80.fluxnovawasm;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JsonTest {
    @Test
    void parsesObjectsArraysAndScalars() {
        Object v = Json.parse("{\"a\":1,\"b\":[true,false,null],\"c\":\"x\\ny\",\"d\":-2.5,\"e\":{}}");
        Map<?, ?> m = (Map<?, ?>) v;
        assertEquals(1L, m.get("a"));
        assertEquals(Arrays.asList(true, false, null), m.get("b"));
        assertEquals("x\ny", m.get("c"));
        assertEquals(-2.5, m.get("d"));
        assertEquals(Map.of(), m.get("e"));
    }

    @Test
    void decodesEscapesAndUnicode() {
        assertEquals("\"\\/\b\f\n\r\t\u00e8", Json.parse("\"\\\"\\\\\\/\\b\\f\\n\\r\\t\\u00e8\""));
    }

    @Test
    void largeIntegersFallBackToDouble() {
        assertEquals(1e20, Json.parse("100000000000000000000"));
    }

    @Test
    void rejectsMalformedInputWithPosition() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> Json.parse("{\"a\":}"));
        assertTrue(e.getMessage().contains("position"), e.getMessage());
        assertThrows(IllegalArgumentException.class, () -> Json.parse("[1,2"));
        assertThrows(IllegalArgumentException.class, () -> Json.parse("{} extra"));
        assertThrows(IllegalArgumentException.class, () -> Json.parse("\"unterminated"));
        assertThrows(IllegalArgumentException.class, () -> Json.parseObject("[]"));
    }

    @Test
    void writesRoundTrip() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("text", "line\nbreak \"quoted\"");
        m.put("n", 3L);
        m.put("d", 1.5);
        m.put("whole", 2.0);
        m.put("list", List.of(1L, "two", false));
        m.put("none", null);
        String json = Json.write(m);
        assertEquals("{\"text\":\"line\\nbreak \\\"quoted\\\"\",\"n\":3,\"d\":1.5,\"whole\":2,\"list\":[1,\"two\",false],\"none\":null}", json);
        assertEquals(m.get("list"), ((Map<?, ?>) Json.parse(json)).get("list"));
    }

    @Test
    void escapesControlCharacters() {
        assertEquals("\"\\u0001\"", Json.write("\u0001"));
    }
}
