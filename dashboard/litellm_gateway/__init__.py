"""LiteLLM gateway for `template_type: "litellm"`: routes published model names
to dock services or provider models behind one Anthropic `/v1/messages` port.

`routes` is the pure core; `files` writes config.yaml (no secrets) and the 0600
gateway.env during compose rendering, the one seam every name/port/key change
passes through. Design: issue #507.
"""

from .files import (
    CONFIG_HASH_LABEL,
    compose_context,
    config_hash,
    ensure,
    provider_lookup,
    read_running_snapshot,
    remove,
    route_warnings,
    routes_dir,
    service_dir,
    write_running_snapshot,
)
from .routes import (
    ProviderCreds,
    ResolvedRoute,
    check_and_resolve,
    follows_running,
    rename_routed_service,
    running_routes,
    render_config,
    render_env,
    resolve_routes,
    validate_routes,
)

__all__ = [
    "CONFIG_HASH_LABEL",
    "config_hash",
    "read_running_snapshot",
    "ProviderCreds",
    "ResolvedRoute",
    "check_and_resolve",
    "compose_context",
    "ensure",
    "follows_running",
    "provider_lookup",
    "remove",
    "rename_routed_service",
    "render_config",
    "render_env",
    "resolve_routes",
    "route_warnings",
    "routes_dir",
    "running_routes",
    "service_dir",
    "write_running_snapshot",
    "validate_routes",
]
