package com.elioo.tenants.api;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/** Why a tenant is suspended, or its export skipped: 1 to 500 characters, kept in its history. */
record Reason(@NotBlank @Size(max = 500) String reason) {
}
