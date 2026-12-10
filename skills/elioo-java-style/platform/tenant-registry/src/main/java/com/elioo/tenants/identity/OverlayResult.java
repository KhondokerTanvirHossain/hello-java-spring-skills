package com.elioo.tenants.identity;

import java.util.List;

/**
 * What a run of the overlay did.
 *
 * @param changes how many changes it made ({@code overlay: <n> changes}); 0 means everything was there already
 * @param lines   what it printed, with anything that looks like a credential masked
 */
public record OverlayResult(int changes, List<String> lines) {

    public OverlayResult {
        lines = List.copyOf(lines);
    }
}
