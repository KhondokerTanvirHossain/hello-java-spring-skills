package com.elioo.appointment.appointment.application.mapper;

import org.mapstruct.Mapper;

import com.elioo.appointment.appointment.application.port.out.dto.AppointmentAuditView;
import com.elioo.appointment.appointment.domain.Appointment;

/** Domain → audit view for Appointment (GUIDE §17, accepted: P46). An unmapped component fails the compile. */
@Mapper
public interface AppointmentAuditViewMapper {

    AppointmentAuditView toView(Appointment appointment);
}
