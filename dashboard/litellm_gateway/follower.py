import logging
import threading
from dataclasses import dataclass
from typing import Callable, Dict, List, Optional, Set

from compose_manager import ComposeManager
from db_lock import SERVICES_DB_LOCK
from flag_metadata import GATEWAY_ENGINES

from .files import config_hash, read_running_snapshot, restore_running_snapshot, write_running_snapshot
from .routes import follows_running

logger = logging.getLogger(__name__)

TRIGGER_ACTIONS = frozenset({"start", "die", "destroy"})
DEBOUNCE_S = 3.0

Cancel = Callable[[], None]
Schedule = Callable[[float, Callable[[], None]], Cancel]


def timer_schedule(delay: float, fn: Callable[[], None]) -> Cancel:
    timer = threading.Timer(delay, fn)
    timer.daemon = True
    timer.start()
    return timer.cancel


@dataclass(frozen=True)
class FollowerDeps:
    compose_file: str
    running: Callable[[], Set[str]]
    applied_hash: Callable[[str], Optional[str]]
    recreate: Callable[[str], dict]
    schedule: Schedule = timer_schedule
    debounce_s: float = DEBOUNCE_S


class GatewayFollower:
    """Keeps every `follow_running` gateway's routes equal to the running
    models. It alone asks Docker what runs and records it as the gateway's
    running snapshot; rendering reads the snapshot. A gateway is recreated when
    its container's config label differs from the rendered files, whoever
    rendered them. Debounced: a model switch is a stop plus a start, and each
    recreate drops the gateway's in-flight requests."""

    def __init__(self):
        self._deps: Optional[FollowerDeps] = None
        self._cancel: Optional[Cancel] = None
        self._lock = threading.Lock()

    def start(self, deps: FollowerDeps, event_manager) -> None:
        """Idempotent: a second start only replaces the deps."""
        with self._lock:
            first = self._deps is None
            self._deps = deps
            self._event_manager = event_manager
        if first:
            event_manager.register_callback(self.on_event)
        self.schedule()

    def stop(self) -> None:
        with self._lock:
            if self._deps is None:
                return
            self._deps = None
            if self._cancel is not None:
                self._cancel()
                self._cancel = None
        self._event_manager.unregister_callback(self.on_event)

    def on_event(self, event: Dict) -> None:
        deps = self._deps
        if deps is None or event.get("action") not in TRIGGER_ACTIONS:
            return
        services = ComposeManager(deps.compose_file).list_services_in_db()
        target = services.get(event.get("service_name"))
        if target is None or target.get("template_type") in GATEWAY_ENGINES:
            return
        if any(_is_follower(cfg) for cfg in services.values()):
            self.schedule()

    def schedule(self) -> None:
        with self._lock:
            deps = self._deps
            if deps is None:
                return
            if self._cancel is not None:
                self._cancel()
            self._cancel = deps.schedule(deps.debounce_s, self._run)

    def _run(self) -> None:
        try:
            self.sync_now()
        except Exception:
            logger.exception("litellm follow_running sync failed")

    def sync_now(self) -> List[str]:
        """Returns the gateways it recreated. A failed rebuild restores the
        previous snapshots, so the change is retried on the next sync instead
        of counting as applied."""
        deps = self._deps
        if deps is None:
            return []
        with SERVICES_DB_LOCK:
            manager = ComposeManager(deps.compose_file)
            followers = [n for n, cfg in manager.list_services_in_db().items() if _is_follower(cfg)]
            if not followers:
                return []
            running = deps.running()
            previous = {name: read_running_snapshot(name) for name in followers}
            changed = [name for name in followers if write_running_snapshot(name, running)]
            if changed:
                try:
                    manager.rebuild_compose_file()
                except Exception:
                    for name in changed:
                        restore_running_snapshot(name, previous[name])
                    raise
            stale = [n for n in followers if _needs_recreate(deps, n)]
        for name in stale:
            result = deps.recreate(name)
            if result.get("error"):
                logger.warning(f"litellm '{name}': recreate to follow running models failed: {result['error']}")
            else:
                logger.info(f"litellm '{name}' recreated to follow running models")
        return stale


def _needs_recreate(deps: FollowerDeps, name: str) -> bool:
    try:
        applied = deps.applied_hash(name)
        return applied is not None and applied != config_hash(name)
    except Exception:
        logger.exception(f"litellm '{name}': cannot compare the applied config")
        return False


def _is_follower(cfg: Dict) -> bool:
    return cfg.get("template_type") in GATEWAY_ENGINES and follows_running(cfg)


gateway_follower = GatewayFollower()

