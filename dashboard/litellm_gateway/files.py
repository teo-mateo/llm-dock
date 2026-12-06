import hashlib
import json
import logging
import os
import shutil
import tempfile
from pathlib import Path
from typing import Any, Dict, List, Optional, Set, Tuple

from chat import providers as chat_providers

from .routes import ProviderCreds, ProviderLookup, check_and_resolve, follows_running, render_config, render_env

logger = logging.getLogger(__name__)

_DEFAULT_DIR = Path(__file__).resolve().parent.parent / "litellm"

CONFIG_HASH_LABEL = "llm-dock.litellm-config"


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


def route_warnings(config: Dict[str, Any], services_db: Dict[str, Any]) -> List[str]:
    return check_and_resolve(config.get("routes"), services_db, provider_lookup)[1]


def _atomic_write(path: Path, body: str, mode: int) -> None:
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


def _snapshot_path(service_name: str) -> Path:
    return service_dir(service_name) / "running.json"


def read_running_snapshot(service_name: str) -> Optional[Set[str]]:
    try:
        return set(json.loads(_snapshot_path(service_name).read_text()))
    except (OSError, ValueError, TypeError):
        return None


def write_running_snapshot(service_name: str, running: Set[str]) -> bool:
    """The follower is the only writer; rendering only reads it, so a compose
    rebuild never needs Docker. Returns whether the snapshot changed."""
    if read_running_snapshot(service_name) == running:
        return False
    _atomic_write(_snapshot_path(service_name), json.dumps(sorted(running)), 0o644)
    return True


def restore_running_snapshot(service_name: str, previous: Optional[Set[str]]) -> None:
    if previous is None:
        _snapshot_path(service_name).unlink(missing_ok=True)
    else:
        _atomic_write(_snapshot_path(service_name), json.dumps(sorted(previous)), 0o644)


def config_hash(service_name: str) -> str:
    directory = service_dir(service_name)
    digest = hashlib.sha256()
    for name in ("config.yaml", "gateway.env"):
        digest.update((directory / name).read_bytes())
    return digest.hexdigest()[:16]


def ensure(
    service_name: str,
    config: Dict[str, Any],
    services_db: Dict[str, Any],
    lookup: ProviderLookup = provider_lookup,
) -> Tuple[Path, Path, List[str]]:
    running = read_running_snapshot(service_name) if follows_running(config) else None
    resolved, warnings = check_and_resolve(config.get("routes"), services_db, lookup, running)
    directory = service_dir(service_name)
    _atomic_write(directory / "config.yaml", render_config(resolved), 0o644)
    # gateway.env holds the master key and every upstream key.
    _atomic_write(directory / "gateway.env", render_env(config["api_key"], resolved), 0o600)
    logger.info(
        f"Wrote LiteLLM gateway config for '{service_name}' "
        f"({len(resolved)} routes, {len(warnings)} skipped)"
    )
    return directory / "config.yaml", directory / "gateway.env", warnings


def compose_context(service_name: str, config: Dict[str, Any], services_db: Dict[str, Any]) -> Dict[str, Any]:
    gateway_config, gateway_env, warnings = ensure(service_name, config, services_db)
    for warning in warnings:
        logger.warning(f"litellm '{service_name}': {warning}")
    return {
        "alias": config["alias"],
        "api_key": config["api_key"],
        "gateway_config": str(gateway_config),
        "gateway_env": str(gateway_env),
        "config_label": CONFIG_HASH_LABEL,
        "config_hash": config_hash(service_name),
    }


def remove(service_name: str) -> Optional[Path]:
    directory = service_dir(service_name)
    if not directory.is_dir():
        return None
    shutil.rmtree(directory)
    logger.info(f"Removed LiteLLM gateway config for '{service_name}'")
    return directory
