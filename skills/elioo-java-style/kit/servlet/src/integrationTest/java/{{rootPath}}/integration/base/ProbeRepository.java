package {{root}}.integration.base;

import {{root}}.core.base.OwnedRepository;

/** The probe's repository, the way a slice declares one (GUIDE §9). Test-only. */
public interface ProbeRepository extends OwnedRepository<ProbeEntity> {
}
