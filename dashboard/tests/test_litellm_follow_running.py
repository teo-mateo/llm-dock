import os
import sys

import pytest
import yaml

sys.path.insert(0, os.path.dirname(__file__))
sys.path.insert(0, os.path.join(os.path.dirname(__file__), ".."))

import litellm_gateway
from compose_manager import ComposeManager
from litellm_gateway import check_and_resolve
from litellm_gateway.follower import GatewayFollower
from litellm_gateway.routes import running_routes
from litellm_gateway_fixtures import NO_PROVIDERS, SERVICES_DB, gateway_config, providers
from service_ops.config_checks import validate

COMPOSE = "services:\n  # <<<<<<< BEGIN DYNAMIC\n  # >>>>>>> END DYNAMIC\n\nnetworks:\n  llm-network:\n    driver: bridge\n"
PROVIDER_ROUTE = {"model": "large", "provider": "mistral", "upstream_model": "mistral-large"}
MISTRAL = providers(mistral=(None, "key-mistral"))


@pytest.fixture
def gateway_dir(tmp_path, monkeypatch):
    monkeypatch.setenv("LLM_DOCK_LITELLM_DIR", str(tmp_path / "gateway"))
    return tmp_path / "gateway"


def follower_config(routes):
    return {**gateway_config(routes), "follow_running": True}


def published(config_path):
    return [m["model_name"] for m in yaml.safe_load(config_path.read_text())["model_list"]]


class TestRunningRoutes:
    def test_running_chat_services_get_an_alias_route(self):
        routes = running_routes([PROVIDER_ROUTE], SERVICES_DB, {"vllm-model-a", "llamacpp-model-b"})
        assert routes == [
            PROVIDER_ROUTE,
            {"model": "model-b", "service": "llamacpp-model-b"},
            {"model": "model-a", "service": "vllm-model-a"},
        ]

    def test_written_route_to_a_stopped_service_is_dropped(self):
        written = [{"model": "a", "service": "vllm-model-a"}, PROVIDER_ROUTE]
        assert running_routes(written, SERVICES_DB, set()) == [PROVIDER_ROUTE]

    def test_written_route_to_a_running_service_is_not_duplicated(self):
        written = [{"model": "custom-a", "service": "vllm-model-a"}]
        assert running_routes(written, SERVICES_DB, {"vllm-model-a"}) == written

    def test_written_model_name_wins_a_collision(self):
        written = [{"model": "model-b", "provider": "mistral", "upstream_model": "x"}]
        assert running_routes(written, SERVICES_DB, {"llamacpp-model-b"}) == written

    @pytest.mark.parametrize("service", ["vllm-embeddings", "ds4-nokey", "litellm-gateway", "not-in-db"])
    def test_unroutable_running_services_get_no_route(self, service):
        assert running_routes([PROVIDER_ROUTE], SERVICES_DB, {service}) == [PROVIDER_ROUTE]

    def test_without_running_set_written_routes_resolve_as_before(self):
        written = [{"model": "a", "service": "vllm-model-a"}]
        resolved, warnings = check_and_resolve(written, SERVICES_DB, NO_PROVIDERS)
        assert [r.model for r in resolved] == ["a"] and warnings == []


class TestSync:
    def test_reports_change_only_when_the_files_change(self, gateway_dir):
        config = follower_config([PROVIDER_ROUTE])
        args = ("litellm-gateway", config, SERVICES_DB, MISTRAL)

        cfg, _, _, changed = litellm_gateway.sync(*args, running_lookup=lambda: {"vllm-model-a"})
        assert changed and published(cfg) == ["large", "model-a"]
        assert not litellm_gateway.sync(*args, running_lookup=lambda: {"vllm-model-a"})[3]

        cfg, _, _, changed = litellm_gateway.sync(*args, running_lookup=lambda: set())
        assert changed and published(cfg) == ["large"]

    def test_gateway_without_the_flag_never_asks_docker(self, gateway_dir):
        def boom():
            raise AssertionError("running lookup called")

        cfg, _, _, _ = litellm_gateway.sync(
            "litellm-gateway", gateway_config([{"model": "a", "service": "vllm-model-a"}]),
            SERVICES_DB, NO_PROVIDERS, running_lookup=boom,
        )
        assert published(cfg) == ["a"]

    def test_docker_failure_keeps_the_written_routes(self, gateway_dir):
        def down():
            raise RuntimeError("docker down")

        cfg, _, _, _ = litellm_gateway.sync(
            "litellm-gateway", follower_config([{"model": "a", "service": "vllm-model-a"}]),
            SERVICES_DB, NO_PROVIDERS, running_lookup=down,
        )
        assert published(cfg) == ["a"]


class TestFollower:
    @pytest.fixture
    def stack(self, tmp_path, gateway_dir):
        compose_file = tmp_path / "docker-compose.yml"
        compose_file.write_text(COMPOSE)
        manager = ComposeManager(str(compose_file), services_db_file=str(tmp_path / "services.json"))
        services = {k: dict(v) for k, v in SERVICES_DB.items() if k != "litellm-gateway"}
        services["litellm-gateway"] = follower_config([{"model": "a", "service": "vllm-model-a"}])
        services["plain-gateway"] = gateway_config([{"model": "b", "service": "llamacpp-model-b"}])
        manager.save_services_db(services)
        return str(compose_file)

    def make(self, compose_file, running):
        recreated = []
        follower = GatewayFollower(
            compose_file,
            lambda name: recreated.append(name) or {"restarted": True},
            running_lookup=lambda: running,
            debounce_s=3600,
        )
        return follower, recreated

    def test_recreates_only_changed_follow_running_gateways(self, stack, gateway_dir):
        running = {"vllm-model-a"}
        follower, recreated = self.make(stack, running)

        assert follower.sync_now() == ["litellm-gateway"]
        assert recreated == ["litellm-gateway"]
        assert follower.sync_now() == []

        running.add("llamacpp-model-b")
        assert follower.sync_now() == ["litellm-gateway"]
        assert published(gateway_dir / "litellm-gateway" / "config.yaml") == ["a", "model-b"]
        assert recreated == ["litellm-gateway", "litellm-gateway"]

    @pytest.mark.parametrize("event", [
        {"service_name": "vllm-model-a", "action": "create"},
        {"service_name": "litellm-gateway", "action": "start"},
        {"service_name": "plain-gateway", "action": "die"},
        {"service_name": "stranger", "action": "start"},
        {"type": "metadata-changed", "service": "vllm-model-a"},
    ])
    def test_ignored_events_schedule_nothing(self, stack, event):
        follower, _ = self.make(stack, set())
        follower.on_event(event)
        assert follower._timer is None

    @pytest.mark.parametrize("action", ["start", "die", "destroy"])
    def test_model_lifecycle_events_schedule_a_sync(self, stack, action):
        follower, _ = self.make(stack, set())
        follower.on_event({"service_name": "vllm-model-a", "action": action})
        assert follower._timer is not None
        follower._timer.cancel()

    def test_nothing_scheduled_when_no_gateway_follows(self, tmp_path, gateway_dir):
        compose_file = tmp_path / "docker-compose.yml"
        compose_file.write_text(COMPOSE)
        manager = ComposeManager(str(compose_file), services_db_file=str(tmp_path / "services.json"))
        manager.save_services_db({"vllm-model-a": dict(SERVICES_DB["vllm-model-a"])})
        follower, _ = self.make(str(compose_file), set())
        follower.on_event({"service_name": "vllm-model-a", "action": "start"})
        assert follower._timer is None


@pytest.mark.parametrize("value", ["yes", 1, None])
def test_follow_running_must_be_a_bool(value):
    data = {**gateway_config([{"model": "a", "service": "vllm-model-a"}]), "follow_running": value}
    assert validate("litellm", data) is not None


def test_follow_running_bool_is_accepted():
    assert validate("litellm", follower_config([{"model": "a", "service": "vllm-model-a"}])) is None
