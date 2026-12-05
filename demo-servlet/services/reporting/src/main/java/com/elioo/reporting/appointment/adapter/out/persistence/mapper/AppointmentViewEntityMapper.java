package com.elioo.reporting.appointment.adapter.out.persistence.mapper;

import org.mapstruct.Mapper;
import org.mapstruct.Mapping;

import com.elioo.reporting.appointment.adapter.out.persistence.entity.AppointmentViewEntity;
import com.elioo.reporting.appointment.domain.AppointmentView;

/**
 * Domain → entity for the Appointment copy (GUIDE §9, decided: D9). The domain's version is the row's
 * {@code source_version}; a copy written from the domain is live. Nothing reads a single copy back
 * (the report counts them in SQL), so there is no entity → domain direction.
 */
@Mapper
public interface AppointmentViewEntityMapper {

    @Mapping(target = "sourceVersion", source = "version")
    @Mapping(target = "deleted", constant = "false")
    AppointmentViewEntity toEntity(AppointmentView view);
}
