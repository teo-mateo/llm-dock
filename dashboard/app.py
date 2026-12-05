#!/usr/bin/env python3
import atexit
import os
import logging
from flask import Flask, send_from_directory, abort
from flask_cors import CORS

import auth
from config import init_config, DASHBOARD_HOST, DASHBOARD_PORT, LOG_LEVEL
from page_paths import is_asset_path
from routes import (
    gpu_bp,
    services_bp,
    system_bp,
    openwebui_bp,
    metrics_bp,
    totp_bp,
    inspector_bp,
    pi_remote_bp,
)
from benchmarking.routes import benchmarks_bp, init_benchmarking
from chat.routes import chat_bp, init_chat
from inspector.supervisor import proxy_supervisor
from model_proxy.supervisor import model_proxy_supervisor
from pi_remote.supervisor import pi_remote_supervisor
from services import event_manager
from litellm_gateway.follower import gateway_follower
from service_ops.wiring import gateway_follower_deps


def create_app(config=None):
    """Application factory."""
    init_config()

    app = Flask(__name__)
    app.json.sort_keys = False
    CORS(app)

    if config:
        app.config.update(config)

    auth.install(app)

    # Store token on app config for request-time access
    from config import DASHBOARD_TOKEN, COMPOSE_FILE
    app.config.setdefault("DASHBOARD_TOKEN", DASHBOARD_TOKEN)

    # Register blueprints
    app.register_blueprint(system_bp)
    app.register_blueprint(gpu_bp)
    app.register_blueprint(services_bp)
    app.register_blueprint(openwebui_bp)
    app.register_blueprint(benchmarks_bp)
    app.register_blueprint(chat_bp)
    app.register_blueprint(metrics_bp)
    app.register_blueprint(inspector_bp)
    app.register_blueprint(pi_remote_bp)
    app.register_blueprint(totp_bp)

    # Start Docker event manager for SSE streaming
    event_manager.start()

    # Initialize benchmarking subsystem
    compose_file = app.config.get("COMPOSE_FILE", COMPOSE_FILE)
    db_path = app.config.get("BENCHMARK_DB_PATH")
    init_benchmarking(app, compose_file, db_path=db_path)

    # Initialize chat subsystem
    chat_db_path = app.config.get("CHAT_DB_PATH")
    init_chat(app, db_path=chat_db_path)

    # Initialize the inspector proxies: reconcile the running ServiceProxies
    # with services.json (only services with inspect: true bind anything).
    proxy_supervisor.configure(
        compose_path=app.config.get("COMPOSE_FILE"),
        db_path=app.config.get("INSPECTOR_DB_PATH"),
    )
    proxy_supervisor.sync()

    model_proxy_supervisor.configure(
        services_path=os.path.join(
            os.path.dirname(app.config.get("COMPOSE_FILE", COMPOSE_FILE)),
            "services.json",
        ),
    )
    model_proxy_supervisor.sync()

    pi_remote_supervisor.configure(
        socket_path=app.config.get("PI_REMOTE_SOCKET"),
        db_path=app.config.get("PI_REMOTE_DB_PATH"),
    )
    pi_remote_supervisor.start()

    if os.environ.get("LLM_DOCK_GATEWAY_FOLLOWER", "1") != "0":
        gateway_follower.start(gateway_follower_deps(app.config.get("COMPOSE_FILE", COMPOSE_FILE)), event_manager)

    @app.route("/login")
    def login():
        return auth.login_page()

    @app.route("/")
    def index():
        """Serve the frontend"""
        return send_from_directory("static", "index.html")

    @app.route("/benchmark")
    def benchmark_page():
        """Serve the benchmark page"""
        return send_from_directory("static", "benchmark.html")

    @app.route("/design-preview")
    def design_preview():
        """Serve the design preview page"""
        return send_from_directory("static", "design-preview.html")

    @app.route("/static/<path:path>")
    def serve_static(path):
        """Serve static files"""
        return send_from_directory("static", path)

    @app.after_request
    def add_security_headers(response):
        """Add security headers to all responses"""
        response.headers["X-Content-Type-Options"] = "nosniff"
        response.headers["X-Frame-Options"] = "DENY"
        response.headers["X-XSS-Protection"] = "1; mode=block"
        response.headers["Referrer-Policy"] = "no-referrer"
        return response

    @app.route("/v2")
    def serve_v2_index():
        return send_from_directory("frontend/dist", "index.html")
    
    @app.route("/v2/<path:whatever>")
    def serve_v2_static(whatever):
        dist_dir = os.path.realpath(os.path.join(app.root_path, "frontend", "dist"))
        file_path = os.path.realpath(os.path.join(dist_dir, whatever))
        if file_path.startswith(dist_dir) and os.path.isfile(file_path):
            return send_from_directory("frontend/dist", whatever)
        # Client-side routes carry no file extension, but they can still contain
        # dots (service names like 'llamacpp-glm-5.3-flash-q2kxl'), so an asset
        # request is recognized by its suffix. Asset requests must 404 so
        # browsers don't cache HTML as a JS/CSS resource after deploys.
        if is_asset_path(whatever):
            abort(404)
        return send_from_directory("frontend/dist", "index.html")

    return app


logger = logging.getLogger(__name__)

# Register cleanup on process exit
atexit.register(event_manager.stop)
atexit.register(proxy_supervisor.stop_all)
atexit.register(model_proxy_supervisor.stop_all)
atexit.register(pi_remote_supervisor.stop_all)
atexit.register(gateway_follower.stop)

if __name__ == "__main__":
    app = create_app()
    from config import DASHBOARD_HOST, DASHBOARD_PORT, LOG_LEVEL
    logger.info(f"Starting LLM Dashboard on {DASHBOARD_HOST}:{DASHBOARD_PORT}")
    app.run(host=DASHBOARD_HOST, port=DASHBOARD_PORT, debug=(LOG_LEVEL == "DEBUG"))
else:
    app = create_app()
