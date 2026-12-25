package io.floci.core.json;

import org.junit.jupiter.api.Test;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigInteger;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class CoreJacksonTest {

    @Test
    void jackson2sNestingLimitApplies() {
        JsonMapper mapper = CoreJackson.jsonMapper();

        assertDoesNotThrow(() -> mapper.readTree(nested(999)));
        assertThrows(JacksonException.class, () -> mapper.readTree(nested(1001)));
    }

    @Test
    void theLargePayloadLimitIsTheConfiguredOne() {
        String body = "{\"data\":\"" + "x".repeat(2_000) + "\"}";

        assertThrows(JacksonException.class, () -> CoreJackson.largePayloadMapperBuilder(1_000).build().readTree(body));
        JsonNode read = CoreJackson.largePayloadMapperBuilder(5_000).build().readTree(body);
        assertEquals(2_000, read.get("data").asString().length());
    }

    @Test
    void theStringLimitDefaultsToOneHundredMegabytes() {
        assertEquals(CoreJackson.DEFAULT_MAX_STRING_LENGTH, CoreJackson.maxStringLength());
        assertEquals(100_000_000, CoreJackson.largePayloadMapperBuilder().build().tokenStreamFactory()
                .streamReadConstraints().getMaxStringLength());
    }

    @Test
    void propertiesKeepTheirDeclaredOrderAndIsoDatesAreStrings() {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("zeta", 1);
        value.put("alpha", Instant.parse("2026-12-07T00:00:00Z"));

        assertEquals("{\"zeta\":1,\"alpha\":\"2026-12-07T00:00:00Z\"}", CoreJackson.isoDateMapper().writeValueAsString(value));
    }

    @Test
    void cborReadsWhatItWrites() {
        byte[] bytes = CoreJackson.cborMapperBuilder().build().writeValueAsBytes(Map.of("k", "v"));

        assertEquals("v", CoreJackson.cborMapperBuilder().build().readTree(bytes).get("k").asString());
    }

    @Test
    void jsonBuildersKeepLegacyAccessorNamesAndIgnoreVoidProperties() {
        for (JsonMapper mapper : List.of(CoreJackson.jsonMapper(), CoreJackson.isoDateMapper(),
                CoreJackson.largePayloadMapperBuilder(5_000).build())) {
            assertEquals("{\"etag\":\"legacy\"}", mapper.writeValueAsString(new LegacyBean()));
            assertEquals("read", mapper.readValue("{\"etag\":\"read\"}", LegacyBean.class).getETag());
        }
    }

    @Test
    void anActiveViewStillIncludesUnannotatedProperties() {
        assertEquals("{\"etag\":\"legacy\"}",
                CoreJackson.jsonMapper().writerWithView(AView.class).writeValueAsString(new LegacyBean()));
    }

    @Test
    void theQuarkusCustomizerUsesTheSameLegacyPolicy() {
        JsonMapper.Builder builder = JsonMapper.builder();
        new QuarkusJacksonCustomizers.MapperCustomizer().customize(builder);

        assertEquals("{\"etag\":\"legacy\"}",
                builder.build().writerWithView(AView.class).writeValueAsString(new LegacyBean()));
    }

    @Test
    void orderedMapsRejectKeysThatDoNotImplementComparable() {
        Map<Object, String> mixed = new LinkedHashMap<>();
        mixed.put(new Object(), "first");
        mixed.put(new Object(), "second");
        JsonMapper mapper = CoreJackson.jsonMapperBuilder().enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
                .build();

        assertThrows(JacksonException.class, () -> mapper.writeValueAsString(mixed));
    }

    @Test
    void cborReadsLegacyNegativeBigIntegerBytes() {
        byte[] legacy = HexFormat.of().parseHex("c349010000000000000001");

        assertEquals(new BigInteger("-18446744073709551617"),
                CoreJackson.cborMapperBuilder().build().readValue(legacy, BigInteger.class));
    }

    @Test
    void cborWritesLegacyNegativeBigIntegerBytes() {
        byte[] legacy = HexFormat.of().parseHex("c349010000000000000001");

        assertArrayEquals(legacy, CoreJackson.cborMapperBuilder().build()
                .writeValueAsBytes(new BigInteger("-18446744073709551617")));
    }

    @Test
    void cborSimpleValuesKeepTheirLegacyIntegerRepresentation() {
        assertEquals(16, CoreJackson.cborMapperBuilder().build().readValue(new byte[] {(byte) 0xf0}, Object.class));
        assertEquals(32, CoreJackson.cborMapperBuilder().build()
                .readValue(new byte[] {(byte) 0xf8, 32}, Object.class));
    }

    @Test
    void cborUndefinedRemainsNull() {
        assertNull(CoreJackson.cborMapperBuilder().build().readValue(new byte[] {(byte) 0xf7}, Object.class));
    }

    public static class AView {
    }

    public static class LegacyBean {
        private String eTag = "legacy";

        public String getETag() {
            return eTag;
        }

        public void setETag(String eTag) {
            this.eTag = eTag;
        }

        public Void getNothing() {
            return null;
        }
    }

    private static String nested(int depth) {
        return "[".repeat(depth) + "]".repeat(depth);
    }
}
