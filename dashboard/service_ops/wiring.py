import subprocess
import time
from dataclasses import replace

import config
import tabby_keys
from compose_manager import ComposeManager
from docker_utils import (
    control_service,
    get_docker_services,
    get_service_container,
    running_container_label,
    running_service_names,
)
from key_rotation import rotate_keys_in_db
from inspector.ports import allocate_upstream_port
from inspector.supervisor import proxy_supervisor
from litellm_gateway import CONFIG_HASH_LABEL
from litellm_gateway.follower import FollowerDeps
import port_conflicts
from port_conflicts import next_free_port
from service_recreate import restart_if_running
from service_templates import generate_api_key
from openwebui_integration import (
    add_service_to_openwebui,
    is_service_registered_in_openwebui,
    remove_service_from_openwebui,
)

from .affected import AffectedState, affected_services
from .deps import Infra
from .delete import DeleteDeps
from .rename import RenameDeps
from .rotate_key import RotateKeyDeps
from .set_inspect import SetInspectDeps
from .set_public_port import SetPublicPortDeps
from .preview_key_rotation import PreviewKeyRotationDeps
from .subsystems import BenchmarkHook, GatewayFilesHook, InspectorHook, KeyFileHook, OpenWebUIHook

import litellm_gateway
from flag_metadata import GATEWAY_ENGINES


def _rename_benchmarks(old_name: str, new_name: str) -> int:
    from benchmarking.routes import rename_service

    return rename_service(old_name, new_name)


def _rewrite_gateway_routes(compose_file: str, old_name: str, new_name: str) -> list:
    compose = ComposeManager(compose_file)
    services = compose.list_services_in_db()
    changed = litellm_gateway.rename_routed_service(services, old_name, new_name)
    if changed:
        compose.save_services_db(services)
        compose.rebuild_compose_file()
    return changed


def gateway_files_hook(compose_file: str) -> GatewayFilesHook:
    return GatewayFilesHook(
        lambda old, new: _rewrite_gateway_routes(compose_file, old, new),
        lambda name: litellm_gateway.remove(name),
        lambda config: config.get("template_type") in GATEWAY_ENGINES,
    )


def _hooks(compose_file: str):
    return [
        InspectorHook(lambda old, new: proxy_supervisor.rename_service(old, new), lambda: proxy_supervisor.sync()),
        BenchmarkHook(lambda old, new: _rename_benchmarks(old, new)),
        KeyFileHook(lambda name: tabby_keys.remove(name)),
        gateway_files_hook(compose_file),
        OpenWebUIHook(
            lambda name, engine: is_service_registered_in_openwebui(name, engine),
            lambda name, engine: remove_service_from_openwebui(name, engine),
            lambda name, port, key, engine: add_service_to_openwebui(name, port, key, engine),
        ),
    ]


def _compose_run(compose_file: str, action: list[str], name: str, timeout: int):
    return subprocess.run(
        ["docker", "compose", "-f", compose_file, *action, name], capture_output=True, timeout=timeout
    )


def build_infra(compose_file: str, emit=None) -> Infra:
    if emit is None:
        from services import event_manager

        emit = lambda event: event_manager.emit(event)  # noqa: E731
    return Infra(
        compose=lambda: ComposeManager(compose_file),
        get_container=lambda name: get_service_container(name),
        remove_container=lambda name: _compose_run(compose_file, ["rm", "-f"], name, 10),
        emit=emit,
        now=time.time,
        hooks=_hooks(compose_file),
    )


def rename_deps(compose_file: str, **overrides) -> RenameDeps:
    return RenameDeps(replace(build_infra(compose_file), **overrides))


def delete_deps(compose_file: str, stop_container=None, **overrides) -> DeleteDeps:
    return DeleteDeps(
        replace(build_infra(compose_file), **overrides),
        stop_container=stop_container or (lambda name: _compose_run(compose_file, ["stop"], name, 30)),
    )


def recreate_if_running(compose_file: str, name: str, rebuild: bool = False, finish=lambda services, n: None) -> dict:
    container = get_service_container(name)
    status = container.status if container else "not-created"
    return restart_if_running(compose_file, name, status, rebuild, finish)


def set_public_port_deps(compose_file: str, next_port=None, recreate=None, **overrides) -> SetPublicPortDeps:
    return SetPublicPortDeps(
        replace(build_infra(compose_file), **overrides),
        next_free_port=next_port or (
            lambda services, used: next_free_port(services, used, *port_conflicts.PUBLIC_PORT_RANGE)
        ),
        recreate_if_running=recreate or (lambda name: recreate_if_running(compose_file, name)),
    )


def set_inspect_deps(compose_file: str, allocate=None, recreate=None, status=None, **overrides) -> SetInspectDeps:
    return SetInspectDeps(
        replace(build_infra(compose_file), **overrides),
        allocate_upstream_port=allocate or allocate_upstream_port,
        recreate_if_running=recreate or (lambda name: recreate_if_running(compose_file, name)),
        proxy_status=status or (lambda: proxy_supervisor.status()),
    )


def gateway_follower_deps(compose_file: str) -> FollowerDeps:
    return FollowerDeps(
        compose_file=compose_file,
        running=running_service_names,
        applied_hash=lambda name: running_container_label(name, CONFIG_HASH_LABEL),
        recreate=lambda name: recreate_if_running(compose_file, name),
    )


def affected_services_state(compose_file: str) -> AffectedState:
    db_names = ComposeManager(compose_file).list_services_in_db().keys()
    return affected_services(db_names, get_docker_services())


def rotate_key_deps(compose_file: str, affected=None, **overrides) -> RotateKeyDeps:
    return RotateKeyDeps(
        replace(build_infra(compose_file), **overrides),
        affected_state=affected or (lambda: affected_services_state(compose_file)),
        generate_key=lambda: generate_api_key(),
        rotate_in_db=lambda compose, key: rotate_keys_in_db(compose, key),
        commit_key=lambda key: config.set_global_api_key(key),
        stop_service=lambda name: control_service(name, "stop"),
    )


def preview_key_rotation_deps(compose_file: str, affected=None) -> PreviewKeyRotationDeps:
    return PreviewKeyRotationDeps(
        affected_state=affected or (lambda: affected_services_state(compose_file))
    )
