"""本地双系统运行管理的无副作用回归测试。"""

import contextlib
import ctypes
import io
import json
import subprocess
import tempfile
import unittest
from pathlib import Path
from unittest import mock

import local_runtime as runtime


class ServiceDefinitionTests(unittest.TestCase):
    """验证本地运行时的进程名、模块目录和可执行 JAR 使用统一产品命名。"""

    def test_definitions_use_product_prefix_and_matching_jar_names(self):
        """十三个进程必须与 Maven 坐标和部署目录一一对应。"""
        # 只替换可执行文件解析，不启动 Java、Node 或 Python 服务。
        with mock.patch.object(runtime, "executable", side_effect=lambda name: name):
            definitions = runtime.service_definitions("256m")
        # 顺序同时表达依赖启动顺序，网关必须位于八个业务域之后。
        self.assertEqual([
            "enterprise-agent-server",
            "enterprise-rag-python",
            "enterprise-agent-iam",
            "enterprise-agent-llm",
            "enterprise-agent-quota",
            "enterprise-agent-audit",
            "enterprise-agent-scheduler",
            "enterprise-agent-mcp",
            "enterprise-agent-rag",
            "enterprise-agent-core",
            "enterprise-agent-gateway",
            "enterprise-vue",
            "microservices-vue",
        ], [definition["name"] for definition in definitions])
        # 每个 Java 部署单元的 JAR 名必须等于自身 artifactId 加版本号。
        for definition in definitions:
            command = definition["command"]
            if "-jar" not in command:
                continue
            jar = Path(command[command.index("-jar") + 1])
            self.assertEqual(definition["name"] + "-1.0.0.jar", jar.name)
            expected_module = ("enterprise-agent-server" if definition["name"] == "enterprise-agent-server"
                               else "microservices/" + definition["name"])
            self.assertEqual(runtime.ROOT / expected_module / "target", jar.parent)
        # Python 边车工作目录必须指向重命名后的独立模块。
        sidecar = next(item for item in definitions if item["name"] == "enterprise-rag-python")
        self.assertEqual(runtime.ROOT / "enterprise-rag-python", sidecar["cwd"])
        # 本地网关继续关闭 Redis 限流，并明确标记为 demo 拓扑。
        gateway = next(item for item in definitions if item["name"] == "enterprise-agent-gateway")
        self.assertEqual("false", gateway["env"]["GATEWAY_RATE_LIMIT_ENABLED"])
        self.assertEqual("demo", gateway["env"]["DEPLOYMENT_MODE"])
        # 启动前检查必须识别 Python 边车入口，不能把解释器参数当作前端脚本。
        self.assertEqual(str(runtime.ROOT / "enterprise-rag-python" / "app.py"),
                         runtime.artifact_path(sidecar))

    def test_monolith_port_override_updates_frontend_proxy(self):
        """单体端口覆盖必须同时更新健康检查、Java 参数和前端代理目标。"""
        # 其他项目占用 8080 时仍可无损验证本平台，不需要终止无关进程。
        with mock.patch.object(runtime, "MONOLITH_PORT", 8081), \
                mock.patch.object(runtime, "executable", side_effect=lambda name: name):
            definitions = runtime.service_definitions("256m")
        monolith = definitions[0]
        frontend = definitions[-2]
        self.assertEqual(8081, monolith["port"])
        self.assertEqual("8081", monolith["env"]["SERVER_PORT"])
        self.assertEqual("enterprise-vue", frontend["name"])
        self.assertEqual("http://127.0.0.1:8081", frontend["env"]["BACKEND_URL"])

    def test_frontend_start_classification_uses_final_vue_names(self):
        """简短 Vue 名称必须被识别为前端，后端名称不能被误分类。"""
        # 命名重构后不能再使用 endswith(frontend)，否则两个前端会随后端提前启动。
        self.assertEqual(("enterprise-vue", "microservices-vue"), runtime.FRONTEND_NAMES)
        self.assertTrue(runtime.is_frontend({"name": "enterprise-vue"}))
        self.assertTrue(runtime.is_frontend({"name": "microservices-vue"}))
        self.assertFalse(runtime.is_frontend({"name": "enterprise-agent-server"}))
        self.assertFalse(runtime.is_frontend({"name": "enterprise-agent-gateway"}))


class NamingContractTests(unittest.TestCase):
    """验证 Maven、部署配置和运行时共享同一套产品命名。"""

    def test_rocketmq_topic_matches_initialization_script(self):
        """生产者主题与 Broker 初始化主题必须完全一致。"""
        # 直接读取源码和部署脚本，避免依赖已启动的 RocketMQ。
        event_bus = (runtime.ROOT / "microservices/enterprise-agent-framework/src/main/java/"
                     "com/railway/agent/common/event/RocketMQEventBus.java").read_text(encoding="utf-8")
        init_script = (runtime.ROOT / "deploy/microservices/rocketmq/init-topics.sh").read_text(encoding="utf-8")
        self.assertIn('TOPIC = "enterprise-agent-events"', event_bus)
        self.assertIn("-t enterprise-agent-events", init_script)

    def test_microservice_modules_match_service_definitions(self):
        """八个业务域与网关必须同时出现在聚合 POM 和本地进程定义中。"""
        # 聚合 POM 是独立微服务交付的权威模块清单。
        reactor = (runtime.ROOT / "microservices/pom.xml").read_text(encoding="utf-8")
        with mock.patch.object(runtime, "executable", side_effect=lambda name: name):
            definitions = runtime.service_definitions("256m")
        for definition in definitions:
            name = definition["name"]
            if name.startswith("enterprise-agent-") and name != "enterprise-agent-server":
                self.assertIn(f"<module>{name}</module>", reactor)

    def test_sidecar_health_uses_full_service_name(self):
        """边车健康响应必须返回与 Compose 服务名一致的产品标识。"""
        # 健康身份用于运维排查，不能继续返回缩短后的旧名称。
        app = (runtime.ROOT / "enterprise-rag-python/app.py").read_text(encoding="utf-8")
        self.assertIn('"service": "enterprise-rag-python"', app)

    def test_service_signing_defaults_match(self):
        """网关与业务服务必须共享演示签名密钥，避免内部认证被拒绝。"""
        # 网关负责签发内部身份，业务服务必须使用同一密钥验证；命名重构不能只改其中一侧。
        framework = (runtime.ROOT / "microservices/enterprise-agent-framework/src/main/resources/"
                     "microservices-default.yml").read_text(encoding="utf-8")
        gateway = (runtime.ROOT / "microservices/enterprise-agent-gateway/src/main/resources/"
                   "application.yml").read_text(encoding="utf-8")
        expected = "signing-secret: ${SERVICE_SIGNING_SECRET:enterprise-microservices-demo-secret-2026}"
        self.assertIn(expected, framework)
        self.assertIn(expected, gateway)
        self.assertNotIn("railway-microservices-demo-secret", framework)

    def test_compose_services_match_runtime_definitions(self):
        """两套 Compose 的服务键、构建目录和数据库名必须使用最终命名。"""
        # 本地进程定义是双系统服务清单，Compose 必须覆盖相同的活动服务。
        with mock.patch.object(runtime, "executable", side_effect=lambda name: name):
            definitions = runtime.service_definitions("256m")
        monolith = (runtime.ROOT / "docker-compose.yml").read_text(encoding="utf-8")
        microservices = (runtime.ROOT / "docker-compose.microservices.yml").read_text(encoding="utf-8")
        for name in ("enterprise-agent-server", "enterprise-vue", "enterprise-rag-python"):
            self.assertIn(f"  {name}:", monolith)
        for definition in definitions[2:]:
            if definition["name"] != "enterprise-vue":
                self.assertIn(f"  {definition['name']}:", microservices)
        self.assertIn("dockerfile: microservices-vue/Dockerfile", microservices)
        self.assertIn("enterprise_agent_microservices", microservices)
        for content in (monolith, microservices):
            self.assertNotIn("railway-agent", content)
            self.assertNotIn("module-", content)
            self.assertNotIn("frontend-microservices", content)

    def test_nacos_data_ids_match_service_names(self):
        """Nacos 文件名、应用名和内部服务目录必须指向同一组服务。"""
        # dataId 直接取文件名，因此文件名遗漏会让 Compose 导入错误配置。
        config_dir = runtime.ROOT / "deploy/microservices/nacos"
        expected = {
            "enterprise-agent-common.yaml",
            "enterprise-agent-gateway.yaml",
            "enterprise-agent-iam.yaml",
            "enterprise-agent-core.yaml",
            "enterprise-agent-mcp.yaml",
            "enterprise-agent-rag.yaml",
            "enterprise-agent-llm.yaml",
            "enterprise-agent-audit.yaml",
            "enterprise-agent-quota.yaml",
            "enterprise-agent-scheduler.yaml",
        }
        self.assertEqual(expected, {path.name for path in config_dir.glob("*.yaml")})
        common = (config_dir / "enterprise-agent-common.yaml").read_text(encoding="utf-8")
        for name in expected - {"enterprise-agent-common.yaml"}:
            service = name.removesuffix(".yaml")
            config = (config_dir / name).read_text(encoding="utf-8")
            self.assertIn(f"name: {service}", config)
            if service != "enterprise-agent-gateway":
                self.assertIn(f"    {service}:", common)
        self.assertNotIn("railway-agent", common)
        self.assertNotIn("enterprise-agent-model", common)

    def test_observability_targets_match_service_names(self):
        """Prometheus 与 Grafana 必须采集最终服务名并使用最终仪表盘身份。"""
        # 同时检查 job 和 target，避免只改采集任务名而保留旧 DNS。
        prometheus = (runtime.ROOT / "deploy/microservices/prometheus/prometheus.yml").read_text(encoding="utf-8")
        for service in (
            "enterprise-agent-gateway", "enterprise-agent-iam", "enterprise-agent-core",
            "enterprise-agent-mcp", "enterprise-agent-rag", "enterprise-agent-llm",
            "enterprise-agent-audit", "enterprise-agent-quota", "enterprise-agent-scheduler",
        ):
            self.assertIn(f"job_name: {service}", prometheus)
            self.assertIn(f"targets: ['{service}:", prometheus)
        dashboard_dir = runtime.ROOT / "deploy/microservices/grafana"
        provisioning = (dashboard_dir / "provisioning/dashboards/enterprise-agent.yaml").read_text(encoding="utf-8")
        dashboard = (dashboard_dir / "dashboards/enterprise-agent-microservices.json").read_text(encoding="utf-8")
        self.assertIn("folder: Enterprise Agent", provisioning)
        self.assertIn('"uid": "enterprise-agent-microservices"', dashboard)
        # SkyWalking 默认服务名也必须使用产品前缀，避免未注入环境变量时回退旧名称。
        skywalking = (runtime.ROOT / "deploy/microservices/skywalking/agent.config").read_text(encoding="utf-8")
        self.assertIn("agent.service_name=${SW_AGENT_NAME:enterprise-agent-service}", skywalking)
        self.assertNotIn("railway-agent-service", skywalking)
        self.assertNotIn("railway", prometheus)
        self.assertNotIn("railway", dashboard.lower())

    def test_frontend_package_names_match_directories(self):
        """两个活动前端目录必须使用简短且体现 Vue 的包名。"""
        # 旧依赖备份目录不参与构建，这里只校验正式交付的两个前端。
        for directory, package_name in (("enterprise-vue", "enterprise-vue"),
                                        ("microservices-vue", "microservices-vue")):
            package = json.loads((runtime.ROOT / directory / "package.json").read_text(encoding="utf-8"))
            self.assertEqual(package_name, package["name"])

    def test_frontend_type_aliases_use_active_directories(self):
        """微服务前端类型检查必须复用重命名后的单体前端源码目录。"""
        # vue-tsc 不读取 Vite 别名，因此 tsconfig 必须独立指向正式交付目录。
        config = json.loads((runtime.ROOT / "microservices-vue/tsconfig.json").read_text(encoding="utf-8"))
        self.assertEqual(["../enterprise-vue/src/*"], config["compilerOptions"]["paths"]["@platform-ui/*"])


class ProcessStatusTests(unittest.TestCase):
    """验证 Windows 三态进程查询不会把权限失败误判为退出。"""

    def test_invalid_pid_is_stopped(self):
        """非法 PID 不触发系统调用，直接视为已停止。"""
        self.assertEqual("STOPPED", runtime.process_status(None))
        self.assertEqual("STOPPED", runtime.process_status(0))

    def test_unknown_state_is_treated_as_alive(self):
        """UNKNOWN 必须按仍可能存活处理，避免停止流程跳过身份核实。"""
        with mock.patch.object(runtime, "process_status", return_value="UNKNOWN"):
            self.assertTrue(runtime.process_alive(12345))

    def test_windows_invalid_parameter_means_pid_does_not_exist(self):
        """OpenProcess 返回错误 87 时才允许认定 PID 不存在。"""
        kernel32 = mock.Mock()
        kernel32.OpenProcess.return_value = 0
        with mock.patch.object(runtime, "IS_WINDOWS", True), \
                mock.patch("ctypes.WinDLL", return_value=kernel32), \
                mock.patch("ctypes.get_last_error", return_value=87):
            self.assertEqual("STOPPED", runtime.process_status(12345))

    def test_windows_access_denied_remains_unknown(self):
        """OpenProcess 返回拒绝访问时必须保守标记 UNKNOWN。"""
        kernel32 = mock.Mock()
        kernel32.OpenProcess.return_value = 0
        with mock.patch.object(runtime, "IS_WINDOWS", True), \
                mock.patch("ctypes.WinDLL", return_value=kernel32), \
                mock.patch("ctypes.get_last_error", return_value=5):
            self.assertEqual("UNKNOWN", runtime.process_status(12345))

    def test_windows_exit_code_query_failure_remains_unknown(self):
        """GetExitCodeProcess 失败不能伪造进程已退出。"""
        kernel32 = mock.Mock()
        kernel32.OpenProcess.return_value = 123
        kernel32.GetExitCodeProcess.return_value = 0
        with mock.patch.object(runtime, "IS_WINDOWS", True), \
                mock.patch("ctypes.WinDLL", return_value=kernel32):
            self.assertEqual("UNKNOWN", runtime.process_status(12345))
            kernel32.CloseHandle.assert_called_once_with(123)

    def test_windows_still_active_and_exited_codes_are_distinguished(self):
        """退出码 259 表示存活，其他退出码表示进程已经结束。"""
        kernel32 = mock.Mock()
        kernel32.OpenProcess.return_value = 123

        def active_exit_code(_handle, pointer):
            """模拟内核写入 STILL_ACTIVE。"""
            ctypes.cast(pointer, ctypes.POINTER(ctypes.c_ulong)).contents.value = 259
            return 1

        kernel32.GetExitCodeProcess.side_effect = active_exit_code
        with mock.patch.object(runtime, "IS_WINDOWS", True), \
                mock.patch("ctypes.WinDLL", return_value=kernel32):
            self.assertEqual("ALIVE", runtime.process_status(12345))

        def exited_code(_handle, pointer):
            """模拟内核写入普通退出码。"""
            ctypes.cast(pointer, ctypes.POINTER(ctypes.c_ulong)).contents.value = 0
            return 1

        kernel32.GetExitCodeProcess.side_effect = exited_code
        with mock.patch.object(runtime, "IS_WINDOWS", True), \
                mock.patch("ctypes.WinDLL", return_value=kernel32):
            self.assertEqual("STOPPED", runtime.process_status(12345))


class StartRecordTests(unittest.TestCase):
    """验证过期 PID 不会阻止启动，同时保留端口与身份安全边界。"""

    def setUp(self):
        """构造带 Windows 身份指纹的临时运行记录。"""
        # 记录只包含启动判定所需字段，测试不读取真实进程。
        self.record = {"name": "test-service", "pid": 12345, "port": 18101,
                       "processIdentity": "windows:100"}

    def test_open_port_always_blocks_start(self):
        """即使 PID 已退出或身份过期，端口占用也必须阻止重复启动。"""
        with mock.patch.object(runtime, "port_open", return_value=True), \
                mock.patch.object(runtime, "process_status") as status, \
                mock.patch.object(runtime, "process_identity") as identity:
            # 端口检查优先完成，不应继续猜测进程身份。
            self.assertTrue(runtime.record_blocks_start(self.record))
        # 确认没有执行可能产生副作用的后续进程查询。
        status.assert_not_called()
        identity.assert_not_called()

    def test_stopped_process_with_released_port_does_not_block(self):
        """PID 明确退出且端口释放时允许覆盖旧状态。"""
        with mock.patch.object(runtime, "port_open", return_value=False), \
                mock.patch.object(runtime, "process_status", return_value="STOPPED"), \
                mock.patch.object(runtime, "process_identity") as identity:
            # 没有存活服务也不需要比较身份。
            self.assertFalse(runtime.record_blocks_start(self.record))
        # 确认已退出进程不会触发额外身份查询。
        identity.assert_not_called()

    def test_windows_matching_identity_blocks_start(self):
        """Windows 创建时间一致时保守认为原服务仍可能运行。"""
        with mock.patch.object(runtime, "IS_WINDOWS", True), \
                mock.patch.object(runtime, "port_open", return_value=False), \
                mock.patch.object(runtime, "process_status", return_value="ALIVE"), \
                mock.patch.object(runtime, "process_identity", return_value="windows:100"):
            # 同身份进程即使暂未监听端口也阻止第二套运行时。
            self.assertTrue(runtime.record_blocks_start(self.record))

    def test_windows_reused_pid_does_not_block_or_kill(self):
        """PID 已复用且端口释放时忽略旧记录，不终止当前无关进程。"""
        with mock.patch.object(runtime, "IS_WINDOWS", True), \
                mock.patch.object(runtime, "port_open", return_value=False), \
                mock.patch.object(runtime, "process_status", return_value="ALIVE"), \
                mock.patch.object(runtime, "process_identity", return_value="windows:200"), \
                mock.patch.object(runtime.subprocess, "run") as run:
            # 身份不匹配说明旧记录已过期。
            self.assertFalse(runtime.record_blocks_start(self.record))
        # 启动判定只允许只读操作，绝不能顺带 taskkill。
        run.assert_not_called()

    def test_windows_unverifiable_identity_with_released_port_is_ignored(self):
        """系统进程权限受限且端口释放时允许启动，但不猜测或终止它。"""
        with mock.patch.object(runtime, "IS_WINDOWS", True), \
                mock.patch.object(runtime, "port_open", return_value=False), \
                mock.patch.object(runtime, "process_status", return_value="UNKNOWN"), \
                mock.patch.object(runtime, "process_identity", return_value=None), \
                mock.patch.object(runtime.subprocess, "run") as run:
            # 无端口冲突的不可验证 PID 不应永久阻塞本地开发。
            self.assertFalse(runtime.record_blocks_start(self.record))
        # 确认没有执行任何终止命令。
        run.assert_not_called()

    def test_posix_live_process_still_blocks_start(self):
        """POSIX 缺少创建时间指纹时对存活 PID 保持保守。"""
        with mock.patch.object(runtime, "IS_WINDOWS", False), \
                mock.patch.object(runtime, "port_open", return_value=False), \
                mock.patch.object(runtime, "process_status", return_value="ALIVE"):
            # 不依赖平台专属身份时不允许覆盖存活记录。
            self.assertTrue(runtime.record_blocks_start(self.record))


class StopRecordTests(unittest.TestCase):
    """验证单个进程停止、身份校验和失败诊断；所有终止操作均为 mock。"""

    def setUp(self):
        """构造带 Windows 身份指纹的临时记录。"""
        self.record = {
            "name": "test-service",
            "pid": 12345,
            "port": 18101,
            "processIdentity": "windows:100",
        }

    def test_already_exited_process_is_idempotent(self):
        """PID 已退出且端口释放时返回 ALREADY_STOPPED，不执行 taskkill。"""
        with mock.patch.object(runtime, "IS_WINDOWS", True), \
                mock.patch.object(runtime, "process_status", return_value="STOPPED"), \
                mock.patch.object(runtime, "port_open", return_value=False), \
                mock.patch.object(runtime.subprocess, "run") as run:
            result = runtime.stop_record(self.record)
        self.assertEqual("ALREADY_STOPPED", result["status"])
        run.assert_not_called()

    def test_exited_pid_with_open_port_is_not_silently_successful(self):
        """记录 PID 退出但端口仍占用时禁止杀死无关监听者。"""
        with mock.patch.object(runtime, "IS_WINDOWS", True), \
                mock.patch.object(runtime, "process_status", return_value="STOPPED"), \
                mock.patch.object(runtime, "port_open", return_value=True), \
                mock.patch.object(runtime.subprocess, "run") as run:
            result = runtime.stop_record(self.record)
        self.assertEqual("FAILED", result["status"])
        self.assertIn("port is still occupied", result["error"])
        run.assert_not_called()

    def test_reused_pid_is_rejected_before_taskkill(self):
        """身份指纹不匹配时拒绝终止，避免 PID 复用误杀。"""
        with mock.patch.object(runtime, "IS_WINDOWS", True), \
                mock.patch.object(runtime, "process_status", return_value="ALIVE"), \
                mock.patch.object(runtime, "process_identity", return_value="windows:200"), \
                mock.patch.object(runtime.subprocess, "run") as run:
            result = runtime.stop_record(self.record)
        self.assertEqual("FAILED", result["status"])
        self.assertIn("reused", result["error"])
        run.assert_not_called()

    def test_missing_identity_is_rejected_before_taskkill(self):
        """旧状态文件缺少身份指纹时不能安全终止进程。"""
        record = dict(self.record)
        record["processIdentity"] = None
        with mock.patch.object(runtime, "IS_WINDOWS", True), \
                mock.patch.object(runtime, "process_status", return_value="ALIVE"), \
                mock.patch.object(runtime, "process_identity", return_value="windows:100"), \
                mock.patch.object(runtime.subprocess, "run") as run:
            result = runtime.stop_record(record)
        self.assertEqual("FAILED", result["status"])
        self.assertIn("cannot be verified", result["error"])
        run.assert_not_called()

    def test_taskkill_access_denied_is_reported(self):
        """taskkill 非零且进程仍存活时必须保留明确失败原因。"""
        completed = subprocess.CompletedProcess([], 5, stdout=b"", stderr=b"Access is denied.")
        with mock.patch.object(runtime, "IS_WINDOWS", True), \
                mock.patch.object(runtime, "process_status", return_value="ALIVE"), \
                mock.patch.object(runtime, "process_identity", return_value="windows:100"), \
                mock.patch.object(runtime.subprocess, "run", return_value=completed) as run, \
                mock.patch.object(runtime, "wait_for_stopped", return_value=False):
            result = runtime.stop_record(self.record)
        self.assertEqual("FAILED", result["status"])
        self.assertIn("taskkill exited 5", result["error"])
        self.assertIn("Access is denied", result["error"])
        run.assert_called_once_with(["taskkill", "/PID", "12345", "/T", "/F"],
                                    check=False, capture_output=True, timeout=15)

    def test_success_requires_pid_and_port_verification(self):
        """taskkill 成功仍必须同时确认 PID 退出和端口释放。"""
        completed = subprocess.CompletedProcess([], 0, stdout=b"success", stderr=b"")
        with mock.patch.object(runtime, "IS_WINDOWS", True), \
                mock.patch.object(runtime, "process_status", return_value="ALIVE"), \
                mock.patch.object(runtime, "process_identity", return_value="windows:100"), \
                mock.patch.object(runtime.subprocess, "run", return_value=completed), \
                mock.patch.object(runtime, "wait_for_stopped", return_value=True) as wait:
            result = runtime.stop_record(self.record, timeout=7)
        self.assertEqual("STOPPED", result["status"])
        wait.assert_called_once_with(self.record, 7)

    def test_failed_verification_preserves_diagnostic(self):
        """终止命令成功但复核失败时返回进程和端口状态。"""
        completed = subprocess.CompletedProcess([], 0, stdout=b"success", stderr=b"")
        with mock.patch.object(runtime, "IS_WINDOWS", True), \
                mock.patch.object(runtime, "process_status", return_value="ALIVE"), \
                mock.patch.object(runtime, "process_identity", return_value="windows:100"), \
                mock.patch.object(runtime.subprocess, "run", return_value=completed), \
                mock.patch.object(runtime, "wait_for_stopped", return_value=False), \
                mock.patch.object(runtime, "port_open", return_value=True):
            result = runtime.stop_record(self.record)
        self.assertEqual("FAILED", result["status"])
        self.assertIn("process=ALIVE", result["error"])
        self.assertIn("portOpen=True", result["error"])


class StopAllTests(unittest.TestCase):
    """验证批量停止的状态文件清理和部分失败语义。"""

    def setUp(self):
        """把状态文件重定向到临时目录，测试绝不触碰真实 .runtime。"""
        self.temporary = tempfile.TemporaryDirectory()
        self.runtime_dir = Path(self.temporary.name)
        self.state_file = self.runtime_dir / "processes.json"
        self.runtime_patch = mock.patch.multiple(runtime,
                                                 RUNTIME_DIR=self.runtime_dir,
                                                 STATE_FILE=self.state_file)
        self.runtime_patch.start()
        self.records = [
            {"name": "first", "pid": 101, "port": 1001},
            {"name": "second", "pid": 102, "port": 1002},
        ]
        runtime.save_state(self.records)

    def tearDown(self):
        """恢复模块常量并删除临时测试目录。"""
        self.runtime_patch.stop()
        self.temporary.cleanup()

    def test_partial_failure_keeps_state_and_last_stop_diagnostics(self):
        """任一进程失败时保留状态文件和每项 lastStop 结果。"""
        def fake_stop(record):
            """按进程名模拟一个成功项和一个失败项。"""
            return {"name": record["name"], "pid": record["pid"],
                    "status": "FAILED" if record["name"] == "second" else "STOPPED",
                    **({"error": "Access is denied"} if record["name"] == "second" else {})}

        output = io.StringIO()
        with mock.patch.object(runtime, "stop_record", side_effect=fake_stop), \
                contextlib.redirect_stdout(output):
            success = runtime.stop_all()

        # 部分失败必须返回 False，并保留可重复处理的现场。
        self.assertFalse(success)
        self.assertTrue(self.state_file.exists())
        saved = json.loads(self.state_file.read_text(encoding="utf-8"))
        self.assertEqual("FAILED", saved[1]["lastStop"]["status"])
        self.assertEqual("Access is denied", saved[1]["lastStop"]["error"])
        self.assertIn('"failed"', output.getvalue())

    def test_all_success_removes_state_file(self):
        """全部确认停止后才允许删除状态文件。"""
        def fake_stop(record):
            """模拟所有记录均已成功停止。"""
            return {"name": record["name"], "pid": record["pid"], "status": "STOPPED"}

        with mock.patch.object(runtime, "stop_record", side_effect=fake_stop), \
                contextlib.redirect_stdout(io.StringIO()):
            success = runtime.stop_all()

        self.assertTrue(success)
        self.assertFalse(self.state_file.exists())

    def test_repeated_stop_with_empty_state_is_idempotent(self):
        """状态文件删除后重复 stop 必须安全成功。"""
        self.state_file.unlink()
        with contextlib.redirect_stdout(io.StringIO()):
            success = runtime.stop_all()
        self.assertTrue(success)
        self.assertFalse(self.state_file.exists())


if __name__ == "__main__":
    # 直接运行测试文件时启用标准 unittest 文本输出。
    unittest.main(verbosity=2)
