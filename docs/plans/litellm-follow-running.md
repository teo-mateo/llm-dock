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

## Where — one owner per fact

- **What runs**: `GatewayFollower` (`litellm_gateway/follower.py`) is the only
  code that asks Docker (`docker_utils.running_service_names`). It records the
  answer as the gateway's `running.json` next to its config.
- **What is rendered**: `files.ensure()`, called by every compose rebuild,
  renders `config.yaml` + `gateway.env` from `services.json` and that
  snapshot, never from Docker. No snapshot yet means the written routes render
  unfiltered. `running_routes()` in `routes.py` is the pure selection.
- **What the container runs**: the template stamps
  `llm-dock.litellm-config=<hash of both files>` on the gateway container. The
  follower recreates a running gateway whose label differs from the current
  files, so it does not matter who rendered them: a compose rebuild landing
  inside the debounce is still applied (the review of #513 caught the earlier
  "recreate only if *my* write changed the file" rule losing exactly that).
- **Lifecycle**: `gateway_follower` is a module singleton, started in
  `create_app()` next to the other supervisors and stopped at exit. It acts on
  `start` / `die` / `destroy` of non-gateway services, debounced 3 s, and runs
  once at boot to catch changes made while the dashboard was down.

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
