package io.floci.core.json;

import io.floci.core.identity.EmulatorIdentities;
import org.eclipse.microprofile.config.ConfigProvider;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.StreamWriteConstraints;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.cfg.DateTimeFeature;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.dataformat.cbor.CBORFactory;
import tools.jackson.dataformat.cbor.CBORMapper;

/**
 * Every Jackson mapper an emulator builds for requests and responses.
 *
 * <p>Jackson 3 changed many defaults (property order, enum names through {@code toString()}, failing on trailing
 * tokens and on null primitives, ISO dates). Each emulator reproduces wire contracts that were written and tested
 * against the Jackson 2 behaviour, so every mapper starts from Jackson's own {@code configureForJackson2()} settings and
 * differs from them only where the call site says so.
 */
public final class CoreJackson {

    /**
     * {@code jackson.max-string-length} when unset: 100 MB for large-payload request mappers.
     * AWS keeps its own ordinary mapper builders with a 20 MB limit.
     */
    public static final int DEFAULT_MAX_STRING_LENGTH = 100_000_000;

    /**
     * Jackson 2's read and write nesting limit. Jackson 3 lowered both defaults to 500, and its
     * {@code builderWithJackson2Defaults()} / {@code configureForJackson2()} leave them at 500.
     */
    public static final int JACKSON2_MAX_NESTING_DEPTH = 1000;

    private CoreJackson() {
    }

    /**
     * A JSON mapper builder with Jackson 2 defaults, including Jackson 2's nesting limit. The string limit is Jackson
     * 3's, 100 MB; Jackson 2's was 20 MB.
     */
    public static JsonMapper.Builder jsonMapperBuilder() {
        JsonFactory factory = JsonFactory.builderWithJackson2Defaults()
                .streamReadConstraints(jackson2ReadConstraints().build())
                .streamWriteConstraints(jackson2WriteConstraints())
                .build();
        return jackson2MapperBuilder(factory);
    }

    /** A JSON mapper with Jackson 2 defaults. */
    public static JsonMapper jsonMapper() {
        return jsonMapperBuilder().build();
    }

    /**
     * Jackson 2 defaults with {@code java.time} values as ISO-8601 strings: what {@code JavaTimeModule} plus
     * {@code disable(WRITE_DATES_AS_TIMESTAMPS)} gave in Jackson 2.
     */
    public static JsonMapper.Builder isoDateMapperBuilder() {
        return jsonMapperBuilder().disable(DateTimeFeature.WRITE_DATES_AS_TIMESTAMPS);
    }

    /** See {@link #isoDateMapperBuilder()}. */
    public static JsonMapper isoDateMapper() {
        return isoDateMapperBuilder().build();
    }

    /**
     * Jackson 2 defaults and the large-payload string limit ({@link #maxStringLength()}), for a handler that reads
     * bodies larger than the 100 MB default when the emulator raises it (floci-az takes 512 MiB blob uploads).
     */
    public static JsonMapper.Builder largePayloadMapperBuilder() {
        return largePayloadMapperBuilder(maxStringLength());
    }

    /** {@link #largePayloadMapperBuilder()} with an explicit string limit, in bytes. */
    public static JsonMapper.Builder largePayloadMapperBuilder(int maxStringLength) {
        JsonFactory factory = JsonFactory.builderWithJackson2Defaults()
                .streamReadConstraints(largePayloadConstraints(maxStringLength))
                .streamWriteConstraints(jackson2WriteConstraints())
                .build();
        return jackson2MapperBuilder(factory);
    }

    /** A CBOR mapper builder with Jackson 2 defaults. */
    public static CBORMapper.Builder cborMapperBuilder() {
        CBORFactory factory = Jackson2Compatibility.configureCborFactory(CBORFactory.builder())
                .streamReadConstraints(jackson2ReadConstraints().build())
                .streamWriteConstraints(jackson2WriteConstraints())
                .build();
        return Jackson2Compatibility.configureMapper(CBORMapper.builder(factory));
    }

    /**
     * {@code <prefix>.jackson.max-string-length}: the longest string a large-payload mapper reads, in bytes.
     * {@link #DEFAULT_MAX_STRING_LENGTH} when unset; floci-az sets 536,870,912 (512 MiB) for blob uploads.
     */
    public static int maxStringLength() {
        return ConfigProvider.getConfig()
                .getOptionalValue(EmulatorIdentities.current().configPrefix() + ".jackson.max-string-length",
                        Integer.class)
                .orElse(DEFAULT_MAX_STRING_LENGTH);
    }

    /** Read limits with Jackson 2's nesting depth. */
    public static StreamReadConstraints.Builder jackson2ReadConstraints() {
        return StreamReadConstraints.builder().maxNestingDepth(JACKSON2_MAX_NESTING_DEPTH);
    }

    /** Write limits with Jackson 2's nesting depth. */
    public static StreamWriteConstraints jackson2WriteConstraints() {
        return StreamWriteConstraints.builder().maxNestingDepth(JACKSON2_MAX_NESTING_DEPTH).build();
    }

    /** Read limits with Jackson 2's nesting depth and the given string limit. */
    static StreamReadConstraints largePayloadConstraints(int maxStringLength) {
        return jackson2ReadConstraints().maxStringLength(maxStringLength).build();
    }

    private static JsonMapper.Builder jackson2MapperBuilder(JsonFactory factory) {
        return Jackson2Compatibility.configureMapper(JsonMapper.builder(factory));
    }
}
