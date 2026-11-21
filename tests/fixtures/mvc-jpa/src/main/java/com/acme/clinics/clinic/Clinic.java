package com.acme.clinics.clinic;

import java.util.UUID;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import lombok.Getter;
import lombok.NoArgsConstructor;

@Entity
@Table(name = "clinic")
@Getter
@NoArgsConstructor
public class Clinic {

    @Id
    private UUID id;

    private String name;

    private String city;
}
