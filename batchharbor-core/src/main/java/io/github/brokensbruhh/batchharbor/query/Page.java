package io.github.brokensbruhh.batchharbor.query;

import java.util.List;

import org.jspecify.annotations.Nullable;

/**
 * One page of a list.
 *
 * @param nextCursor pass it to get the next page, null on the last page
 */
public record Page<T>(List<T> items, @Nullable Long nextCursor) {
}
