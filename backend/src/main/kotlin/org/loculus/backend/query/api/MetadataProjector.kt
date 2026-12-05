package org.loculus.backend.query.api

import org.loculus.backend.query.schema.FieldType

object MetadataProjector {
    /** converts a text value (Postgres `->>` text of a stored record) to the LAPIS-typed value */
    fun convertText(text: String?, type: FieldType?): Any? {
        if (text == null) return null
        return when (type) {
            FieldType.INT -> text.toLongOrNull() ?: text.toDoubleOrNull()?.toLong() ?: text
            FieldType.FLOAT -> text.toDoubleOrNull() ?: text
            FieldType.BOOLEAN -> text.toBooleanStrictOrNull() ?: text
            else -> text
        }
    }
}
