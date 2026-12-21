package io.github.bubbletea007.ji.ai;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class JsonCodecContractTest {

    @Test
    void writePreservesInsertionOrderAndWriteCanonicalSortsNestedJsonTrees() {
        Map<String, Object> nested = new LinkedHashMap<>();
        nested.put("z", 2);
        nested.put("y", List.of(1, 2));
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("b", 3);
        root.put("a", nested);

        assertThat(JsonCodec.write(root)).isEqualTo("{\"b\":3,\"a\":{\"z\":2,\"y\":[1,2]}}");
        assertThat(JsonCodec.writeCanonical(root)).isEqualTo("{\"a\":{\"y\":[1,2],\"z\":2},\"b\":3}");
        assertThat(JsonCodec.writeCanonical(root)).isEqualTo(JsonCodec.writeCanonical(root));
    }

    @Test
    void writePreservesListOrder() {
        assertThat(JsonCodec.write(Map.of("list", List.of("b", "a")))).isEqualTo("{\"list\":[\"b\",\"a\"]}");
    }
}
