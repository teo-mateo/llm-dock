# LiteLLM gateway: routes follow running models

A gateway with `"follow_running": true` in `services.json` publishes exactly the
models that are running. Starting or stopping a model re-renders its config and
recreates the gateway. Without the flag nothing changes: written routes render
whether their upstream runs or not.

## Behaviour

- **Provider routes** (`provider` + `upstream_model`) are always published.
- **Written dock routes** (`service`) are published only while that service runs.
- **Every other running chat service** gets an automatic `alias -> service`
  route. Skipped: embedding services, services without an `api_key` (ds4),
  gateways. A written route wins a model-name collision, and a service already
  targeted by a written route gets no second route.
- `routes` is still mandatory and validated as written; the running filter is
  applied after validation, so an empty running set is not an error.

## Where

- `litellm_gateway/routes.py` — `running_routes()`, the pure selection.
- `litellm_gateway/files.py` — `sync()` renders and writes only on change and
  reports it; `running_services()` lists running compose containers. Compose
  rendering uses the same path, so a rebuild and the follower never disagree.
  If Docker cannot be listed, the written routes render unfiltered.
- `litellm_gateway/follower.py` — `GatewayFollower`, registered on the Docker
  event manager in `create_app()`. Acts on `start` / `die` / `destroy` of
  non-gateway services, debounced 3 s, re-renders every following gateway under
  `SERVICES_DB_LOCK`, then recreates the ones whose files changed (only if they
  are running). One sync is scheduled at boot to catch changes made while the
  dashboard was down.

## Why a recreate, not a reload

LiteLLM reads `config.yaml` once at startup, and `gateway.env` (one
`UPSTREAM_<n>_KEY` per route, indices shift as routes change) is read only at
container creation. So any change is a `docker compose up --force-recreate`,
which drops the gateway's in-flight requests, provider routes included. The
debounce folds the stop + start of a model switch into one recreate.

## Rejected

- **Route every service always** (no restarts; stopped models listed and fail
  on call). Simpler, but `/v1/models` would not reflect what is up — the owner
  chose exact listing.
- **LiteLLM DB mode** (`/model/new`, no restarts) — needs Postgres alongside.
