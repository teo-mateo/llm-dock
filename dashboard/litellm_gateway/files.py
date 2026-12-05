import logging
import os
import shutil
import tempfile
from pathlib import Path
from typing import Any, Callable, Dict, List, Optional, Set, Tuple

import docker

from chat import providers as chat_providers
from config import COMPOSE_PROJECT

from .routes import ProviderCreds, ProviderLookup, check_and_resolve, follows_running, render_config, render_env

logger = logging.getLogger(__name__)

_DEFAULT_DIR = Path(__file__).resolve().parent.parent / "litellm"


def routes_dir() -> Path:
    override = os.environ.get("LLM_DOCK_LITELLM_DIR")
    return Path(override) if override else _DEFAULT_DIR


def service_dir(service_name: str) -> Path:
    return routes_dir() / service_name


def provider_lookup(provider_id: str) -> Optional[ProviderCreds]:
    entry = chat_providers.get_provider(provider_id)
    if entry is None:
        return None
    return ProviderCreds(entry.get("base_url"), chat_providers.api_key(entry) or "")


RunningLookup = Callable[[], Set[str]]


def running_services() -> Set[str]:
    containers = docker.from_env().containers.list(
        filters={"label": [f"com.docker.compose.project={COMPOSE_PROJECT}"], "status": "running"}
    )
    return {c.labels.get("com.docker.compose.service") for c in containers} - {None}


def _running_for(config: Dict[str, Any], running_lookup: RunningLookup) -> Optional[Set[str]]:
    if not follows_running(config):
        return None
    try:
        return running_lookup()
    except Exception as e:
        logger.warning(f"litellm follow_running: cannot list running services, keeping written routes: {e}")
        return None


def route_warnings(config: Dict[str, Any], services_db: Dict[str, Any]) -> List[str]:
    return check_and_resolve(config.get("routes"), services_db, provider_lookup)[1]


def _atomic_write(path: Path, body: str, mode: int) -> bool:
    try:
        if path.read_text() == body and (path.stat().st_mode & 0o777) == mode:
            return False
    except OSError:
        pass
    path.parent.mkdir(parents=True, exist_ok=True)
    fd, tmp = tempfile.mkstemp(dir=path.parent, prefix=".tmp-")
    try:
        with os.fdopen(fd, "w") as handle:
            handle.write(body)
        os.chmod(tmp, mode)
        os.replace(tmp, path)
    except Exception:
        if os.path.exists(tmp):
            os.unlink(tmp)
        raise
    return True


def sync(
    service_name: str,
    config: Dict[str, Any],
    services_db: Dict[str, Any],
    lookup: ProviderLookup = provider_lookup,
    running_lookup: RunningLookup = running_services,
) -> Tuple[Path, Path, List[str], bool]:
    """Returns whether either file changed: the running gateway reads both
    only at container creation, so a change means a recreate."""
    running = _running_for(config, running_lookup)
    resolved, warnings = check_and_resolve(config.get("routes"), services_db, lookup, running)
    directory = service_dir(service_name)
    changed = _atomic_write(directory / "config.yaml", render_config(resolved), 0o644)
    # gateway.env holds the master key and every upstream key.
    changed = _atomic_write(directory / "gateway.env", render_env(config["api_key"], resolved), 0o600) or changed
    if changed:
        logger.info(
            f"Wrote LiteLLM gateway config for '{service_name}' "
            f"({len(resolved)} routes, {len(warnings)} skipped)"
        )
    return directory / "config.yaml", directory / "gateway.env", warnings, changed


def ensure(
    service_name: str,
    config: Dict[str, Any],
    services_db: Dict[str, Any],
    lookup: ProviderLookup = provider_lookup,
    running_lookup: RunningLookup = running_services,
) -> Tuple[Path, Path, List[str]]:
    return sync(service_name, config, services_db, lookup, running_lookup)[:3]


def compose_context(service_name: str, config: Dict[str, Any], services_db: Dict[str, Any]) -> Dict[str, Any]:
    gateway_config, gateway_env, warnings = ensure(service_name, config, services_db)
    for warning in warnings:
        logger.warning(f"litellm '{service_name}': {warning}")
    return {
        "alias": config["alias"],
        "api_key": config["api_key"],
        "gateway_config": str(gateway_config),
        "gateway_env": str(gateway_env),
    }


def remove(service_name: str) -> Optional[Path]:
    directory = service_dir(service_name)
    if not directory.is_dir():
        return None
    shutil.rmtree(directory)
    logger.info(f"Removed LiteLLM gateway config for '{service_name}'")
    return directory
