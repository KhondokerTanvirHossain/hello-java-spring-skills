package com.elioo.tenants.api;

import jakarta.validation.constraints.Size;

/** The confirmation that an export was handed over: an optional note of 0 to 500 characters, kept in the tenant's history. */
record Handover(@Size(max = 500) String note) {
}
