package io.floci.core.storage;

import io.floci.core.json.Jackson2Compatibility;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.StreamWriteConstraints;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.dataformat.cbor.CBORFactory;
import tools.jackson.dataformat.cbor.CBORMapper;

/**
 * The JSON and CBOR mappers the file storages start from: Jackson 3 configured to read and write what the
 * emulators' Jackson 2 storage code wrote.
 *
 * <p>Jackson 3 changed defaults that reach the bytes on disk: property names of getters whose name starts with
 * two capitals ({@code getETag()} is {@code ETag}, not {@code etag}), {@code void} getters as properties, dates as
 * ISO text rather than numbers, a nesting limit of 500 instead of 1000, failing on unknown properties, and the
 * CBOR encoding of negative big integers and of simple and undefined values. Every mapper here starts from
 * Jackson's own {@code configureForJackson2()} settings and adds the Jackson 2 behaviour those leave out:
 *
 * <ul>
 *   <li>stream factories: {@code configureForJackson2()} defaults (JSON through
 *       {@code builderWithJackson2Defaults()}), Jackson 2's read and write nesting limit of 1000, and no limit
 *       on the length of a string or a property name: every value storage writes must read back, however
 *       large (Cloud Storage keeps object bytes as base64 text in a store), and Jackson's limits of 20,000,000
 *       (Jackson 2) or 100,000,000 (Jackson 3) characters would leave a file that was written but cannot be
 *       read, which the next start would move aside as corrupt;</li>
 *   <li>CBOR: negative big integers read and written in Jackson 2's encoding, and simple and undefined values not
 *       read as embedded objects;</li>
 *   <li>mappers: {@code configureForJackson2()} (which among others fails on unknown properties, writes dates as
 *       timestamps unless a caller turns that off, and keeps declaration order rather than sorting properties),
 *       Jackson 2's property names for getters and setters, views that include unannotated properties,
 *       {@code void} methods that are not properties, and failing when map entries ordered by key have keys that
 *       cannot be compared.</li>
 * </ul>
 *
 * <p>{@link StorageJson} turns off {@code WRITE_DATES_AS_TIMESTAMPS} on top of these, and the file storages
 * turn on {@code INDENT_OUTPUT}. Together they write the bytes the emulators' storage code writes, which the
 * storage format fixtures pin.
 */
final class Jackson2Mappers {

    // No longest string or property name: storage reads back whatever it wrote. The files are written by the
    // emulator itself, so Jackson's guard against oversized input from elsewhere does not apply to them.
    private static final int UNLIMITED_LENGTH = Integer.MAX_VALUE;
    // Jackson 2's read and write nesting limit; Jackson 3 lowered both defaults to 500, and its
    // builderWithJackson2Defaults() / configureForJackson2() leave them at 500.
    private static final int JACKSON2_MAX_NESTING_DEPTH = 1000;

    private Jackson2Mappers() {
    }

    /** A JSON mapper builder with Jackson 2 defaults, including Jackson 2's nesting limit, and no length limit. */
    static JsonMapper.Builder jsonMapperBuilder() {
        JsonFactory factory = JsonFactory.builderWithJackson2Defaults()
                .streamReadConstraints(jackson2ReadConstraints())
                .streamWriteConstraints(jackson2WriteConstraints())
                .build();
        return Jackson2Compatibility.configureMapper(JsonMapper.builder(factory));
    }

    /** A CBOR mapper builder with Jackson 2 defaults, the format's own included. */
    static CBORMapper.Builder cborMapperBuilder() {
        CBORFactory factory = Jackson2Compatibility.configureCborFactory(CBORFactory.builder())
                .streamReadConstraints(jackson2ReadConstraints())
                .streamWriteConstraints(jackson2WriteConstraints())
                .build();
        return Jackson2Compatibility.configureMapper(CBORMapper.builder(factory));
    }

    private static StreamReadConstraints jackson2ReadConstraints() {
        return StreamReadConstraints.builder()
                .maxNestingDepth(JACKSON2_MAX_NESTING_DEPTH)
                .maxStringLength(UNLIMITED_LENGTH)
                .maxNameLength(UNLIMITED_LENGTH)
                .build();
    }

    /** Jackson's write constraints limit nothing but the nesting depth, so any string is written. */
    private static StreamWriteConstraints jackson2WriteConstraints() {
        return StreamWriteConstraints.builder().maxNestingDepth(JACKSON2_MAX_NESTING_DEPTH).build();
    }
}
