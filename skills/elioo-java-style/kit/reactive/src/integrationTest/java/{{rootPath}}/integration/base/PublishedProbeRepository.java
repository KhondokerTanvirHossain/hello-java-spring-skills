package {{root}}.integration.base;

import {{root}}.core.base.OwnedRepository;

/** The published probe's repository, the way a slice declares one (GUIDE §9). Test-only. */
public interface PublishedProbeRepository extends OwnedRepository<PublishedProbeEntity> {
}
