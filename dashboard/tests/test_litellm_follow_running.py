import os
import sys

import pytest
import yaml

sys.path.insert(0, os.path.dirname(__file__))
sys.path.insert(0, os.path.join(os.path.dirname(__file__), ".."))

import litellm_gateway
from compose_manager import ComposeManager
from litellm_gateway import check_and_resolve
from litellm_gateway.follower import FollowerDeps, GatewayFollower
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
        routes, skipped = running_routes([PROVIDER_ROUTE], SERVICES_DB, {"vllm-model-a", "llamacpp-model-b"})
        assert skipped == []
        assert routes == [
            PROVIDER_ROUTE,
            {"model": "model-b", "service": "llamacpp-model-b"},
            {"model": "model-a", "service": "vllm-model-a"},
        ]

    def test_written_route_to_a_stopped_service_is_dropped(self):
        written = [{"model": "a", "service": "vllm-model-a"}, PROVIDER_ROUTE]
        assert running_routes(written, SERVICES_DB, set()) == ([PROVIDER_ROUTE], [])

    def test_written_route_to_a_running_service_is_not_duplicated(self):
        written = [{"model": "custom-a", "service": "vllm-model-a"}]
        assert running_routes(written, SERVICES_DB, {"vllm-model-a"}) == (written, [])

    def test_written_model_name_wins_a_collision(self):
        written = [{"model": "model-b", "provider": "mistral", "upstream_model": "x"}]
        routes, skipped = running_routes(written, SERVICES_DB, {"llamacpp-model-b"})
        assert routes == written
        assert skipped == ["skipped automatic route for 'llamacpp-model-b': model name 'model-b' is already published"]

    @pytest.mark.parametrize("service", ["vllm-embeddings", "ds4-nokey", "litellm-gateway", "not-in-db"])
    def test_unroutable_running_services_get_no_route(self, service):
        assert running_routes([PROVIDER_ROUTE], SERVICES_DB, {service}) == ([PROVIDER_ROUTE], [])

    def test_without_running_set_written_routes_resolve_as_before(self):
        written = [{"model": "a", "service": "vllm-model-a"}]
        resolved, warnings = check_and_resolve(written, SERVICES_DB, NO_PROVIDERS)
        assert [r.model for r in resolved] == ["a"] and warnings == []


class TestRenderReadsTheSnapshot:
    def render(self, config):
        return litellm_gateway.ensure("litellm-gateway", config, SERVICES_DB, MISTRAL)[0]

    def test_follow_running_renders_the_snapshot(self, gateway_dir):
        config = follower_config([PROVIDER_ROUTE])
        assert litellm_gateway.write_running_snapshot("litellm-gateway", {"vllm-model-a"})
        assert published(self.render(config)) == ["large", "model-a"]
        assert not litellm_gateway.write_running_snapshot("litellm-gateway", {"vllm-model-a"})

        assert litellm_gateway.write_running_snapshot("litellm-gateway", set())
        assert published(self.render(config)) == ["large"]

    def test_no_snapshot_keeps_the_written_routes(self, gateway_dir):
        config = follower_config([{"model": "a", "service": "vllm-model-a"}])
        assert published(self.render(config)) == ["a"]

    def test_gateway_without_the_flag_ignores_the_snapshot(self, gateway_dir):
        litellm_gateway.write_running_snapshot("litellm-gateway", set())
        config = gateway_config([{"model": "a", "service": "vllm-model-a"}])
        assert published(self.render(config)) == ["a"]

    def test_render_never_talks_to_docker(self, gateway_dir, monkeypatch):
        import docker

        def refuse():
            raise AssertionError("render asked Docker")

        monkeypatch.setattr(docker, "from_env", refuse)
        litellm_gateway.write_running_snapshot("litellm-gateway", {"vllm-model-a"})
        litellm_gateway.compose_context("litellm-gateway", follower_config([PROVIDER_ROUTE]), SERVICES_DB)

    def test_hash_follows_the_rendered_files(self, gateway_dir):
        config = follower_config([PROVIDER_ROUTE])
        litellm_gateway.write_running_snapshot("litellm-gateway", set())
        self.render(config)
        before = litellm_gateway.config_hash("litellm-gateway")
        litellm_gateway.write_running_snapshot("litellm-gateway", {"vllm-model-a"})
        self.render(config)
        assert litellm_gateway.config_hash("litellm-gateway") != before


class FakeScheduler:
    def __init__(self):
        self.pending = []

    def __call__(self, delay, fn):
        entry = [fn]
        self.pending.append(entry)
        return lambda: entry.clear()

    def fire(self):
        live = [e[0] for e in self.pending if e]
        self.pending = []
        for fn in live:
            fn()

    @property
    def armed(self):
        return sum(1 for e in self.pending if e)


class FakeEvents:
    def __init__(self):
        self.callbacks = []

    def register_callback(self, cb):
        self.callbacks.append(cb)

    def unregister_callback(self, cb):
        self.callbacks.remove(cb)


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
        manager.rebuild_compose_file()
        return str(compose_file)

    def make(self, compose_file, running, applied=None):
        """`applied` maps gateway -> container label; a running container that
        was recreated takes the label of the files it was created from."""
        recreated = []
        applied = {"litellm-gateway": "", "plain-gateway": ""} if applied is None else applied

        def recreate(name):
            recreated.append(name)
            applied[name] = litellm_gateway.config_hash(name)
            return {"restarted": True}

        deps = FollowerDeps(
            compose_file=compose_file,
            running=lambda: running,
            applied_hash=lambda name: applied.get(name),
            recreate=recreate,
            schedule=FakeScheduler(),
        )
        follower = GatewayFollower()
        follower.start(deps, FakeEvents())
        deps.schedule.pending.clear()
        return follower, deps, recreated

    def test_recreates_only_when_the_container_is_behind(self, stack, gateway_dir):
        running = {"vllm-model-a"}
        follower, _, recreated = self.make(stack, running)

        assert follower.sync_now() == ["litellm-gateway"]
        assert follower.sync_now() == []

        running.add("llamacpp-model-b")
        assert follower.sync_now() == ["litellm-gateway"]
        assert published(gateway_dir / "litellm-gateway" / "config.yaml") == ["a", "model-b"]
        assert recreated == ["litellm-gateway", "litellm-gateway"]

    def test_a_rebuild_inside_the_debounce_is_still_applied(self, stack, gateway_dir):
        running = {"vllm-model-a"}
        follower, _, recreated = self.make(stack, running)
        follower.sync_now()

        running.add("llamacpp-model-b")
        litellm_gateway.write_running_snapshot("litellm-gateway", running)
        ComposeManager(stack).rebuild_compose_file()
        assert follower.sync_now() == ["litellm-gateway"]

    def test_a_stopped_gateway_is_never_recreated(self, stack, gateway_dir):
        follower, _, recreated = self.make(stack, {"vllm-model-a"}, applied={})
        assert follower.sync_now() == [] and recreated == []
        assert published(gateway_dir / "litellm-gateway" / "config.yaml") == ["a"]

    def test_compose_label_carries_the_config_hash(self, stack, gateway_dir):
        follower, _, _ = self.make(stack, {"vllm-model-a"})
        follower.sync_now()
        rendered = yaml.safe_load(open(stack).read())["services"]["litellm-gateway"]["labels"]
        assert rendered[litellm_gateway.CONFIG_HASH_LABEL] == litellm_gateway.config_hash("litellm-gateway")

    def test_a_failed_rebuild_is_retried_on_the_next_sync(self, stack, gateway_dir, monkeypatch):
        running = {"vllm-model-a"}
        follower, _, recreated = self.make(stack, running)
        real_rebuild = ComposeManager.rebuild_compose_file

        def broken(self):
            raise RuntimeError("compose config failed")

        monkeypatch.setattr(ComposeManager, "rebuild_compose_file", broken)
        with pytest.raises(RuntimeError):
            follower.sync_now()
        assert litellm_gateway.read_running_snapshot("litellm-gateway") is None

        monkeypatch.setattr(ComposeManager, "rebuild_compose_file", real_rebuild)
        assert follower.sync_now() == ["litellm-gateway"]
        assert litellm_gateway.read_running_snapshot("litellm-gateway") == running

    def test_one_broken_gateway_does_not_block_another(self, stack, gateway_dir, monkeypatch):
        manager = ComposeManager(stack)
        services = manager.list_services_in_db()
        services["second-gateway"] = {**follower_config([PROVIDER_ROUTE]), "port": 3378}
        manager.save_services_db(services)
        manager.rebuild_compose_file()
        follower, _, recreated = self.make(
            stack, {"vllm-model-a"}, applied={"litellm-gateway": "", "second-gateway": ""}
        )
        (gateway_dir / "litellm-gateway" / "gateway.env").unlink()
        monkeypatch.setattr(ComposeManager, "rebuild_compose_file", lambda self: None)
        assert follower.sync_now() == ["second-gateway"]

    def test_service_writes_schedule_a_sync(self, monkeypatch):
        import routes.services as services_route
        from types import SimpleNamespace

        calls = []
        monkeypatch.setattr(services_route.gateway_follower, "schedule", lambda: calls.append(1))
        outcome = SimpleNamespace(
            name="x", port=1, api_key="k", configured_image="i", warnings=[], restarted=False, recreate_error=None,
            old_name="x", new_name="y",
        )
        monkeypatch.setattr(services_route.service_ops, "create", lambda deps, data: outcome)
        monkeypatch.setattr(services_route.service_ops, "update", lambda deps, name, data: outcome)
        monkeypatch.setattr(services_route.service_ops, "delete", lambda deps, name: outcome)
        monkeypatch.setattr(services_route.service_ops, "rename", lambda deps, name, new: outcome)
        monkeypatch.setenv("DASHBOARD_TOKEN", "t")
        from app import create_app

        client = create_app(config={"TESTING": True, "DASHBOARD_TOKEN": "t"}).test_client()
        auth = {"Authorization": "Bearer t"}
        assert client.post("/api/services", json={"a": 1}, headers=auth).status_code == 201
        assert client.put("/api/services/x", json={"a": 1}, headers=auth).status_code == 200
        assert client.delete("/api/services/x", headers=auth).status_code == 200
        assert client.post("/api/services/x/rename", json={"new_name": "y"}, headers=auth).status_code == 200
        assert len(calls) == 4


    @pytest.mark.parametrize("event", [
        {"service_name": "vllm-model-a", "action": "create"},
        {"service_name": "litellm-gateway", "action": "start"},
        {"service_name": "plain-gateway", "action": "die"},
        {"service_name": "stranger", "action": "start"},
        {"type": "metadata-changed", "service": "vllm-model-a"},
    ])
    def test_ignored_events_schedule_nothing(self, stack, event):
        follower, deps, _ = self.make(stack, set())
        follower.on_event(event)
        assert deps.schedule.armed == 0

    @pytest.mark.parametrize("action", ["start", "die", "destroy"])
    def test_model_lifecycle_events_debounce_into_one_sync(self, stack, action):
        follower, deps, recreated = self.make(stack, {"vllm-model-a"})
        follower.on_event({"service_name": "vllm-model-a", "action": action})
        follower.on_event({"service_name": "llamacpp-model-b", "action": action})
        assert deps.schedule.armed == 1
        deps.schedule.fire()
        assert recreated == ["litellm-gateway"]

    def test_stop_unregisters_and_cancels(self, stack):
        follower, deps, _ = self.make(stack, set())
        events = follower._event_manager
        follower.schedule()
        follower.stop()
        assert events.callbacks == [] and deps.schedule.armed == 0
        follower.on_event({"service_name": "vllm-model-a", "action": "start"})
        assert deps.schedule.armed == 0

    def test_nothing_scheduled_when_no_gateway_follows(self, tmp_path, gateway_dir):
        compose_file = tmp_path / "docker-compose.yml"
        compose_file.write_text(COMPOSE)
        manager = ComposeManager(str(compose_file), services_db_file=str(tmp_path / "services.json"))
        manager.save_services_db({"vllm-model-a": dict(SERVICES_DB["vllm-model-a"])})
        follower, deps, _ = self.make(str(compose_file), set())
        follower.on_event({"service_name": "vllm-model-a", "action": "start"})
        assert deps.schedule.armed == 0


@pytest.mark.parametrize("value", ["yes", 1, None])
def test_follow_running_must_be_a_bool(value):
    data = {**gateway_config([{"model": "a", "service": "vllm-model-a"}]), "follow_running": value}
    assert validate("litellm", data) is not None


def test_follow_running_bool_is_accepted():
    assert validate("litellm", follower_config([{"model": "a", "service": "vllm-model-a"}])) is None
