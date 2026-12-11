package org.loculus.backend.service.query

import org.loculus.backend.types.QueryNode

interface QueryParser<T> {
    fun parse(input: T): QueryNode
}
