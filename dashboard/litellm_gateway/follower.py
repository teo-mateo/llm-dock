import logging
import threading
from typing import Callable, Dict, List, Optional

from compose_manager import ComposeManager
from db_lock import SERVICES_DB_LOCK
from flag_metadata import GATEWAY_ENGINES

from .files import running_services, sync
from .routes import follows_running

logger = logging.getLogger(__name__)

TRIGGER_ACTIONS = frozenset({"start", "die", "destroy"})
DEBOUNCE_S = 3.0

Recreate = Callable[[str], dict]


class GatewayFollower:
    """Re-renders every `follow_running` gateway when a model container starts
    or stops, and recreates the gateways whose files changed.

    Debounced because switching models is a stop plus a start, and each
    recreate drops the gateway's in-flight requests."""

    def __init__(
        self,
        compose_file: str,
        recreate: Recreate,
        running_lookup=running_services,
        debounce_s: float = DEBOUNCE_S,
    ):
        self._compose_file = compose_file
        self._recreate = recreate
        self._running_lookup = running_lookup
        self._debounce_s = debounce_s
        self._timer: Optional[threading.Timer] = None
        self._timer_lock = threading.Lock()

    def on_event(self, event: Dict) -> None:
        if event.get("action") not in TRIGGER_ACTIONS:
            return
        name = event.get("service_name")
        services = ComposeManager(self._compose_file).list_services_in_db()
        target = services.get(name)
        if target is None or target.get("template_type") in GATEWAY_ENGINES:
            return
        if not any(_is_follower(cfg) for cfg in services.values()):
            return
        self.schedule()

    def schedule(self) -> None:
        with self._timer_lock:
            if self._timer is not None:
                self._timer.cancel()
            self._timer = threading.Timer(self._debounce_s, self._run)
            self._timer.daemon = True
            self._timer.start()

    def _run(self) -> None:
        try:
            self.sync_now()
        except Exception:
            logger.exception("litellm follow_running sync failed")

    def sync_now(self) -> List[str]:
        """Returns the gateways whose files changed."""
        with SERVICES_DB_LOCK:
            services = ComposeManager(self._compose_file).list_services_in_db()
            changed = [
                name for name, cfg in services.items()
                if _is_follower(cfg)
                and sync(name, cfg, services, running_lookup=self._running_lookup)[3]
            ]
        for name in changed:
            result = self._recreate(name)
            logger.info(f"litellm '{name}' routes follow running models: {result}")
        return changed


def _is_follower(cfg: Dict) -> bool:
    return cfg.get("template_type") in GATEWAY_ENGINES and follows_running(cfg)
