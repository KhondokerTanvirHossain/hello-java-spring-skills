package com.elioo.sample.vitalsign.application.port.out;

import java.time.Instant;
import java.util.List;

import com.elioo.sample.vitalsign.domain.VitalSign;

/** Sample fixture: the outbound port behind the remote client adapter template. */
public interface DeviceHubClientPort {

    List<VitalSign> fetchSince(String patientId, Instant since);
}
