package io.floci.core.json;

import tools.jackson.databind.AnnotationIntrospector;
import tools.jackson.databind.BeanDescription;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.annotation.JsonPOJOBuilder;
import tools.jackson.databind.cfg.MapperBuilder;
import tools.jackson.databind.cfg.MapperConfig;
import tools.jackson.databind.introspect.AccessorNamingStrategy;
import tools.jackson.databind.introspect.AnnotatedClass;
import tools.jackson.databind.introspect.DefaultAccessorNamingStrategy;
import tools.jackson.dataformat.cbor.CBORFactoryBuilder;
import tools.jackson.dataformat.cbor.CBORReadFeature;
import tools.jackson.dataformat.cbor.CBORWriteFeature;

/**
 * Jackson 2 compatibility policy shared by request and storage mappers. Stream limits remain with each caller:
 * external requests are bounded, while storage must be able to read back every value it wrote.
 */
public final class Jackson2Compatibility {

    private Jackson2Compatibility() {
    }

    /** Jackson's standard compatibility preset plus the mapper defaults that preset leaves unchanged. */
    public static <M extends ObjectMapper, B extends MapperBuilder<M, B>> B configureMapper(B builder) {
        builder.configureForJackson2();
        return configureMapperFeatures(builder);
    }

    /**
     * Compatibility settings Quarkus does not expose as configuration. This does not reset its configured date,
     * unknown-property or other defaults, so an application's Quarkus settings and later customizers still win.
     */
    public static <M extends ObjectMapper, B extends MapperBuilder<M, B>> B configureMapperFeatures(B builder) {
        return builder.accessorNaming(new Jackson2AccessorNaming())
                .enable(MapperFeature.DEFAULT_VIEW_INCLUSION)
                .disable(MapperFeature.ALLOW_VOID_VALUED_PROPERTIES)
                .enable(SerializationFeature.FAIL_ON_ORDER_MAP_BY_INCOMPARABLE_KEY);
    }

    /** Legacy negative-bigint encoding and integer/null handling of simple and undefined CBOR values. */
    public static CBORFactoryBuilder configureCborFactory(CBORFactoryBuilder builder) {
        return builder.configureForJackson2()
                .disable(CBORReadFeature.DECODE_USING_STANDARD_NEGATIVE_BIGINT_ENCODING)
                .disable(CBORReadFeature.READ_SIMPLE_VALUE_AS_EMBEDDED_OBJECT)
                .disable(CBORReadFeature.READ_UNDEFINED_AS_EMBEDDED_OBJECT)
                .disable(CBORWriteFeature.ENCODE_USING_STANDARD_NEGATIVE_BIGINT_ENCODING);
    }

    /**
     * Jackson 2's property names for getters and setters. Jackson 3 follows the JavaBeans rule and keeps a name
     * whose first two letters are capitals as it is ({@code getETag()} is {@code ETag}); Jackson 2 lower-cased
     * the leading capitals ({@code etag}), which is the name the emulators' stored records carry.
     */
    private static final class Jackson2AccessorNaming extends DefaultAccessorNamingStrategy.Provider {

        private static final long serialVersionUID = 1L;

        @Override
        public AccessorNamingStrategy forPOJO(MapperConfig<?> config, AnnotatedClass targetClass) {
            return new Naming(config, targetClass, _setterPrefix, _getterPrefix, _isGetterPrefix, _baseNameValidator);
        }

        @Override
        public AccessorNamingStrategy forBuilder(MapperConfig<?> config, AnnotatedClass builderClass,
                                                 BeanDescription valueTypeDesc) {
            // As DefaultAccessorNamingStrategy.Provider picks the builder's mutator prefix.
            AnnotationIntrospector introspector = config.getAnnotationIntrospector();
            String mutatorPrefix = valueTypeDesc == null
                    ? null : introspector.findBuilderPrefix(config, valueTypeDesc.getClassInfo());
            if (mutatorPrefix == null) {
                JsonPOJOBuilder.Value builderConfig = introspector.findPOJOBuilderConfig(config, builderClass);
                mutatorPrefix = builderConfig != null ? builderConfig.withPrefix : _withPrefix;
            }
            return new Naming(config, builderClass, mutatorPrefix, _getterPrefix, _isGetterPrefix,
                    _baseNameValidator);
        }

        @Override
        public AccessorNamingStrategy forRecord(MapperConfig<?> config, AnnotatedClass recordClass) {
            if (config.isEnabled(MapperFeature.INFER_RECORD_GETTERS_FROM_COMPONENTS_ONLY)) {
                return super.forRecord(config, recordClass);
            }
            return new DefaultAccessorNamingStrategy.RecordNaming(config, recordClass) {
                @Override
                protected String stdManglePropertyName(String basename, int offset) {
                    return jackson2Name(basename, offset, _baseNameValidator);
                }
            };
        }

        private static final class Naming extends DefaultAccessorNamingStrategy {

            Naming(MapperConfig<?> config, AnnotatedClass forClass, String mutatorPrefix, String getterPrefix,
                   String isGetterPrefix, BaseNameValidator baseNameValidator) {
                super(config, forClass, mutatorPrefix, getterPrefix, isGetterPrefix, baseNameValidator);
            }

            @Override
            protected String stdManglePropertyName(String basename, int offset) {
                return jackson2Name(basename, offset, _baseNameValidator);
            }
        }

        /** Jackson 2's {@code legacyManglePropertyName}: every leading capital is lower-cased. */
        static String jackson2Name(String basename, int offset, DefaultAccessorNamingStrategy.BaseNameValidator validator) {
            int end = basename.length();
            if (end == offset) {
                return null;
            }
            char first = basename.charAt(offset);
            if (validator != null && !validator.accept(first, basename, offset)) {
                return null;
            }
            if (first == Character.toLowerCase(first)) {
                return basename.substring(offset);
            }
            StringBuilder name = new StringBuilder(end - offset);
            for (int i = offset; i < end; i++) {
                char c = basename.charAt(i);
                char lower = Character.toLowerCase(c);
                if (c == lower) {
                    name.append(basename, i, end);
                    break;
                }
                name.append(lower);
            }
            return name.toString();
        }
    }
}
