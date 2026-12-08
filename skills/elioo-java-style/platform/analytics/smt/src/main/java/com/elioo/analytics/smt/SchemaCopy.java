package com.elioo.analytics.smt;

import java.util.Map;

import org.apache.kafka.connect.data.Schema;
import org.apache.kafka.connect.data.SchemaBuilder;

/** Helpers shared by the SMTs for rebuilding a struct schema with another field set. */
final class SchemaCopy {

    private SchemaCopy() {
    }

    /** A struct builder carrying over the name, version, doc, parameters and optionality of the source. */
    static SchemaBuilder structLike(Schema source) {
        SchemaBuilder builder = SchemaBuilder.struct();
        if (source.name() != null) {
            builder.name(source.name());
        }
        if (source.version() != null) {
            builder.version(source.version());
        }
        if (source.doc() != null) {
            builder.doc(source.doc());
        }
        Map<String, String> parameters = source.parameters();
        if (parameters != null) {
            builder.parameters(parameters);
        }
        if (source.isOptional()) {
            builder.optional();
        }
        return builder;
    }
}
