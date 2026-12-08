package com.elioo.tenants.api;

import jakarta.validation.constraints.NotBlank;

/** The database alias a context's data is placed in. */
record Move(@NotBlank String database) {
}
