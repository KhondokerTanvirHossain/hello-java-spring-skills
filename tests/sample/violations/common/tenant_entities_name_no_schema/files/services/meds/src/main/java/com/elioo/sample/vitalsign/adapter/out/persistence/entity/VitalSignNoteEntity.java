package com.elioo.sample.vitalsign.adapter.out.persistence.entity;

import java.util.UUID;

import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.Table;

/**
 * Violation (P51): a tenant entity names its schema. Under tenancy a tenant table lives in every tenant's schema and
 * is found through the transaction's search_path, so the entity names only its table.
 */
@Table(schema = "meds", name = "vital_sign_note")
public record VitalSignNoteEntity(@Id UUID id, String note) {
}
