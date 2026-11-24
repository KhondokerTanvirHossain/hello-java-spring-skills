# sample

Inputs for `scripts/build-sample.sh`, which renders the kit and templates into a real service
under `build/sample/` and builds it.

- `values.env`: the placeholder values.
- `error-codes.txt`: the codes `templates/README.md` says to add to `ErrorCode`.
- `fixtures/`: what the templates expect to exist and do not provide: the owner slice
  (`patient`), the remote client behind `{{Remote}}ClientAdapter`, and (functional mode only)
  `RouteNames`. Paths are relative to the sample root.
- `violations/<rule>/`: one deliberate violation per Enforced rule. `files/` is copied over the
  sample, `apply.sh` (optional) runs in it, and `EXPECT` holds the text the failing build must
  print. `build-sample.sh --violation <rule>` succeeds only when the build fails with it.
  `TASKS` (optional) replaces the Gradle arguments (default `check -x integrationTest`), for a rule
  that fires only when the app starts, such as `route_role_not_configured`.
