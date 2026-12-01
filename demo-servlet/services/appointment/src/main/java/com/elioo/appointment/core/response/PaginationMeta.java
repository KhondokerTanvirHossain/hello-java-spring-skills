package com.elioo.appointment.core.response;

import com.fasterxml.jackson.annotation.JsonInclude;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Pagination for list responses; {@code offset} is the zero-based page number.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonInclude(JsonInclude.Include.NON_NULL)
public class PaginationMeta {

    private int offset;
    private int limit;
    private long totalElements;
    private int totalPages;

    /** An unpaged list of {@code size} items: one page, or none when empty. */
    public static PaginationMeta single(int size) {
        return PaginationMeta.builder()
            .offset(0)
            .limit(size)
            .totalElements(size)
            .totalPages(size == 0 ? 0 : 1)
            .build();
    }

    /** One page of a paged read: {@code page} is zero-based, {@code total} comes from countByCriteria. */
    public static PaginationMeta of(int page, int size, long total) {
        int pages = size == 0 ? 0 : (int) Math.ceil((double) total / size);
        return PaginationMeta.builder()
            .offset(page)
            .limit(size)
            .totalElements(total)
            .totalPages(pages)
            .build();
    }
}
