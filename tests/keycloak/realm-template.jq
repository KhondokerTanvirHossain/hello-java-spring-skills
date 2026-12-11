# Turns a partial export of the seed tenant realm into the JSON of a new tenant realm.
#   jq --arg realm t-s0007 --arg tenant s0007 --arg seed_realm t-seed --arg seed_tenant seed \
#      -f tests/keycloak/realm-template.jq seed-export.json
# The realm name and the tenant id are replaced wherever the seed's own appear (the tenant_id mapper
# value, the client redirect URIs); ids, secrets (masked in an export), keys and flows are left out,
# so Keycloak makes its own.
def swap:
  if . == $seed_realm then $realm
  elif . == $seed_tenant then $tenant
  else gsub("tenant-" + $seed_tenant + "$"; "tenant-" + $tenant)
       | gsub("/realms/" + $seed_realm + "(?<r>/|$)"; "/realms/" + $realm + "\(.r)")
  end;
del(.id, .users, .components, .authenticationFlows, .authenticatorConfig, .requiredActions,
    .browserFlow, .registrationFlow, .directGrantFlow, .resetCredentialsFlow, .clientAuthenticationFlow,
    .dockerAuthenticationFlow, .firstBrokerLoginFlow)
| walk(if type == "object" then del(.id, .containerId, .secret) else . end)
| walk(if type == "string" then swap else . end)
| .realm = $realm
| .displayName = $realm
| .enabled = true
