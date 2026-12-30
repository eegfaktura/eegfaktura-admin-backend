# eegfaktura-admin-backend

> Registration and administration backend for the eegfaktura suite.

Provides the REST API behind the superuser part of the admin web UI (`eegfaktura-admin`):
registration of renewable energy communities (EEGs) with their logins (Keycloak accounts) and the Ponton
connection, and superuser reads and updates of master data (EEGs, participants with their metering points,
grid operators). It serves HTTP only; it calls `eegfaktura-backend` and `eegfaktura-eda-xp` as a gRPC client.
(Container image: `eeg-registration-backend`.)

Part of the **eegfaktura** suite — an open-source billing and management platform
for Austrian renewable energy communities (*Erneuerbare-Energiegemeinschaften*, EEG).

## Tech stack

- **Scala 2.13**, built with **sbt**
- **Apache Pekko 1.2** — Actors, Pekko HTTP, Pekko gRPC (clients)
- **Slick 3.5** + HikariCP over **PostgreSQL**
- **Keycloak** admin client (accounts); Nimbus JOSE+JWT for token validation
- Circe (JSON), Logback
- Packaged via sbt-native-packager (base image `eclipse-temurin:17-jre`)

## Key components

- `src/main/scala/at/ourproject/`
  - `routes/` — HTTP routes (Admin, Eeg, Registration, Health) + Keycloak JWT authenticator
  - `services/` — actor-based business logic (`RegisterService`, `AdminService`)
  - `dao/` — read repositories (EEG, participants, operators, metering points)
  - `keycloak/` — Keycloak admin client (accounts of a community)
- `src/main/protobuf/` — gRPC contracts of the called services (`register.proto`, `master.proto`, `ponton.proto`)
- Entry point: `Registration.scala` (binds HTTP on `:8085`)

## Build

```bash
sbt clean compile
sbt test
```

## Run

Local:

```bash
sbt run        # HTTP/REST on 0.0.0.0:8085
```

Docker (image built via the native packager):

```bash
sbt Docker/publishLocal
docker run --rm -p 8085:8085 -v "$(pwd)/application.conf:/conf/application.conf" \
  -e KEYCLOAK_URL=... -e KEYCLOAK_REALM=... -e KEYCLOAK_AUDIENCE=... -e KEYCLOAK_ADMIN_CLI_SECRET=... \
  -e DATABASE_USER=... -e DATABASE_PASSWORD=... \
  ghcr.io/vfeeg-development/eeg-registration-backend:<version>
```

`<version>` is the tag `sbt Docker/publishLocal` prints for the image (`docker images` lists it).

The image starts with `-Dconfig.file=/conf/application.conf` itself (its `CMD`): do not add arguments after the image
name, they replace that command and the container does not start. The mounted file must exist (an empty one is
enough); the variables above are the ones the service needs to start (see Configuration).

## Configuration

The defaults are in `src/main/resources/reference.conf` and always apply. The image starts with
`-Dconfig.file=/conf/application.conf`; that file only needs the keys it changes (an empty file is enough when the
environment variables below are set). Check the zones' file (eegfaktura-gitops, ConfigMap
`registration-backend-config`) before trimming it: it sets `keycloak.url` for the admin-cli client explicitly, which
is not the value derived from `KEYCLOAK_URL`, and it sets the gRPC hosts and the database settings as literals.
HTTP/2 (`pekko.http.server.preview.enable-http2`) has no default here and is set there too.

Environment variables (names only — never commit secret values):

| Variable | Purpose |
|---|---|
| `KEYCLOAK_URL`, `KEYCLOAK_REALM` | Keycloak server and realm |
| `KEYCLOAK_AUDIENCE` | expected JWT audience |
| `KEYCLOAK_AUTHENTICATOR_JWKS_URL` | optional: URL the token keys (JWKS) are fetched from, e.g. inside the cluster; default `<KEYCLOAK_URL>/realms/<KEYCLOAK_REALM>/protocol/openid-connect/certs`. The expected issuer stays `<KEYCLOAK_URL>/realms/<KEYCLOAK_REALM>` |
| `KEYCLOAK_ADMIN_CLI_AUDIENCE`, `KEYCLOAK_ADMIN_CLI_SECRET` | admin-cli client for realm operations |
| `REGISTER_SERVICE_HOST_EEG` | gRPC host of `eegfaktura-backend` (EEG registration) |
| `REGISTER_SERVICE_HOST_PONTON` | gRPC host of `eegfaktura-eda-xp` (Ponton/KEP registration) |
| `DATABASE_HOST`, `DATABASE_PORT`, `DATABASE_DBNAME` | PostgreSQL connection (defaults: `localhost`, `4432`, `postgresdb`) |
| `DATABASE_USER`, `DATABASE_PASSWORD` (or `DB_PASSWORD`, which wins when both are set) | PostgreSQL credentials, **required, no default** (or set them in the mounted config); the start fails when one is missing |
| `LOG_LEVEL` | root log level, also for Pekko: `trace`, `debug`, `info`, `warn` (or `warning`), `error` (default `info`); empty counts as unset, an unknown value stops the start |
| `LOG_LEVEL_HTTP_CLIENT` | log level of the Keycloak admin client's HTTP stack (`org.apache.http`, `org.jboss.resteasy`; default `warn`, does not follow `LOG_LEVEL`); its raw traffic and headers are always off |
| `LOG_LEVEL_APP` | log level of the application loggers `at.ourproject.*` (default: `LOG_LEVEL`); `debug` only for troubleshooting |
| `LOG_FORMAT` | `json` (one ECS JSON object per line, default) or `text` (readable line, e.g. locally) |
| `DEPLOYMENT_ENVIRONMENT` | `deployment.environment` on every log line (`local`, `dev`, `pilot`, `prod`); unset or empty: the field is left out |
| `SERVICE_VERSION` | `service.version` in the log lines; set by the image build: `sha-<short>` of the built commit (the git tag on a tag build), otherwise `dev`; a promoted release (re-tag as `vX.Y.Z`, no rebuild) keeps the `sha-<short>` |

Every log line goes through one setup (`at.ourproject.logging`, `logback.xml`): fields `@timestamp`, `log.level`,
`log.logger`, `service.name`, `service.version`, `message`, `error.type`/`error.message`/`error.stack_trace`, and on the
access line (`event.action=http.access`, one per request except `/healthz` and `/readyz`) `http.request.method`,
`http.route`, `http.response.status_code`, `event.duration` (ns), `event.outcome`, `request.id` (`X-Request-Id`, echoed),
`trace.id`/`span.id` (`traceparent`), `tenant.id`, `client.id` (the token's `azp`). No user, e-mail, user agent, address
or query values. One exception: each change to an account (`event.action=account.create`, `link`, `remove`,
`lock`, `unlock`, `update`, `password_mail`) writes a line with `user.id` (who) and `user.target.id` (whose account),
both as Keycloak id, without name or e-mail.

Exposed port: **8085** (HTTP/REST).

## Dependencies

- **PostgreSQL** — data store (Slick)
- **Keycloak** — user/realm management and JWT validation
- **eegfaktura-backend** (gRPC) — EEG registration
- **eegfaktura-eda-xp** (gRPC) — Ponton/KEP partner registration

## License

GNU Affero General Public License v3.0 (AGPL-3.0) — see [`LICENSE`](LICENSE).
