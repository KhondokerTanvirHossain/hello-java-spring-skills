# firebase

Firebase as the auth provider of a system (guide §6): the same contract as Keycloak, with five
relaxations, and a small tool that manages roles.

> **What Firebase relaxes.** Read this before choosing it.
>
> - **C6, token lifetime: 1 hour, not 5 minutes.** A stolen token works for up to an hour,
>   unless the user is revoked.
> - **C7, per-request check: the Admin SDK verifies the token with a revocation check, not RFC 7662
>   introspection.** The check refuses a revoked user, but the gateway needs the service-account
>   key and a call to Google.
> - **C8, web sign-in: none through the gateway.** The web app holds the ID token and sends it as
>   a bearer token (no BFF), so anything in the browser can read it (XSS).
> - **C11, lockout: Firebase's own abuse limits.** They are Google's, and we cannot configure them.
> - **C12, sign-out: a plain sign-out does not revoke.** The last token stays valid until it
>   expires; only revoking the user ends it.
>
> If a system cannot accept these, it uses Keycloak.

## Set up a system

1. Create **one Firebase project per system and environment**. The project id is the audience.
2. Enable the sign-in providers the system wants (Google, email link, phone).
3. Web and mobile apps use the Firebase SDK and send `Authorization: Bearer <ID token>`, web
   included. There is no BFF and no login redirect through the gateway.
4. Set the four values, in every service:

   | Setting | Value |
   |---|---|
   | `spring.security.oauth2.resourceserver.jwt.issuer-uri` | `https://securetoken.google.com/<project>` |
   | `spring.security.oauth2.resourceserver.jwt.jwk-set-uri` | not set |
   | `JWT_AUDIENCE` | `<project>` |
   | `elioo.security.roles-claim` | `roles` |

   The gateway uses provider `firebase` with the project id and the service-account key.
5. Create a **service-account key** and put it in the secret store. Only the gateway and the role
   tool use it; no service, app or repository holds it.

## The role tool

`roles-tool/` is a small Java application (Gradle `application`, `firebase-admin` 9.12.0, Java 25)
that manages the custom claim `roles`. It is the whole admin surface of a Firebase system. It
reads the key from `GOOGLE_APPLICATION_CREDENTIALS`.

```
export GOOGLE_APPLICATION_CREDENTIALS=<path to the service-account key>
cd roles-tool
./gradlew run --args="set user@example.com doctor,admin"
./gradlew run --args="show user@example.com"
./gradlew run --args="revoke user@example.com"
```

| Command | What it does |
|---|---|
| `set <email> <role,role>` | Writes the claim `roles` as a list. Names are trimmed and lower-cased, duplicates dropped, each must match `[a-z][a-z0-9-]*`. Every other claim of the user is kept. |
| `show <email>` | Prints the roles, or `(none)`. |
| `revoke <email>` | Revokes the user's refresh tokens, so the gateway's revocation check refuses the tokens they hold now. It does not disable the account: the user can sign in again and get new tokens. |

Exit codes: 0 done, 1 Firebase error, unknown user or unreadable key, 2 usage (a blank email
included) or `GOOGLE_APPLICATION_CREDENTIALS` unset. Through `./gradlew run` any non-zero code shows
as a failed build; the installed app (`./gradlew installDist`) returns them as they are. On a
Firebase error it prints the error codes, never the message.

**Removing access.** `set` refuses an empty list, so the tool cannot take every role away, and
`revoke` ends only the tokens the user holds now. To keep a user out, disable the user in the
Firebase console (Authentication › Users › Disable account), then run `revoke` so the tokens they
already hold stop working too.

**When a change takes effect.** `revoke` takes effect at once. A change from `set` reaches the
user's token at its next refresh (up to 1 hour), or when the app forces one
(`getIdToken(true)`).

`./gradlew build` compiles the tool and runs its tests against mocks; it needs no Firebase project.

## Conformance

```bash
../keycloak/conformance.sh --firebase <project> --token -   # the ID token on stdin
```

It checks the token level only: the issuer's discovery document, the issuer, `aud` equal to the
project, `sub`, and `roles` present. Copy the token from the app and paste it on stdin (or redirect it from a file you delete
afterwards); a token given as `--token <id-token>` would sit in the shell history and the process
list. It needs a real project, so it is not part of the build.
