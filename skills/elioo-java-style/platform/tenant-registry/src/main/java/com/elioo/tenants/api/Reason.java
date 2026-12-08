package com.elioo.tenants.api;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/** Why a tenant is suspended: 1 to 500 characters, kept with the tenant and in its history. */
record Reason(@NotBlank @Size(max = 500) String reason) {
}
