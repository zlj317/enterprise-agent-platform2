"""本地双系统运行管理。

使用已经构建的 JAR 和 Vite 开发服务器同时启动单体版与微服务版，
默认采用 H2 demo 数据，不依赖 Docker、MySQL、Redis、Nacos 或 RocketMQ。
脚本支持 start、status、stop，所有日志和进程记录均保存在被 Git 忽略的 .runtime/。
"""

import argparse
import json
import os
import shutil
import signal
import socket
import subprocess
import sys
import time
import urllib.error
import urllib.request
from datetime import datetime, timezone
from pathlib import Path


# 仓库根目录不受调用脚本时的工作目录影响，保证 Java 与上传文件路径稳定。
ROOT = Path(__file__).resolve().parents[1]
# 运行日志和 PID 状态属于本地临时文件，不进入版本控制。
RUNTIME_DIR = ROOT / ".runtime"
# 状态文件只记录本脚本启动的进程，stop 不会扫描或终止其他 Java/Node 进程。
STATE_FILE = RUNTIME_DIR / "processes.json"
# 本地验证默认限制每个 JVM 堆大小，避免九个 Java 进程挤占浏览器内存。
DEFAULT_HEAP = os.getenv("LOCAL_JAVA_HEAP", "384m")
# 单体端口默认保持 8080；本机被其他项目占用时可通过环境变量无损切换验证端口。
MONOLITH_PORT = int(os.getenv("MONOLITH_PORT", "8080"))
# 前端使用简短 Vue 命名，启动分类必须显式列名，不能依赖旧 frontend 后缀。
FRONTEND_NAMES = ("enterprise-vue", "microservices-vue")
# 平台分支集中为常量，既保证运行逻辑清晰，又便于无副作用地测试 Windows 失败路径。
IS_WINDOWS = os.name == "nt"


def executable(name):
    """解析当前平台可执行文件，缺失时给出明确的构建/环境提示。"""
    # Windows 的 node/java/python 通常可由 PATH 直接解析。
    path = shutil.which(name)
    # 找不到依赖时立即失败，避免状态文件记录无法启动的伪进程。
    if not path:
        raise RuntimeError(f"Missing executable: {name}")
    # 返回绝对路径，避免子进程切换工作目录后找不到命令。
    return path


def is_frontend(definition):
    """按最终前端名称分类进程，避免命名重构后遗漏启动顺序判断。"""
    # 显式白名单同时阻止未来新增后端被误判为前端。
    return definition.get("name") in FRONTEND_NAMES


def service_definitions(heap):
    """生成单体、微服务和前端的完整进程定义。"""
    # Python 解释器固定使用当前脚本运行环境，确保 FastAPI 依赖可见。
    python = sys.executable
    # Java 命令由 PATH 解析，和 README 的 JDK 17+ 要求一致。
    java = executable("java")
    # 直接调用 Vite 的 Node 入口，避免 Windows .cmd 包装进程难以停止。
    node = executable("node")
    # 所有 Java 进程共享 demo 配置和独立服务签名，不连接生产中间件。
    java_env = {
        "SPRING_PROFILES_ACTIVE": "demo",
        "SPRING_OUTPUT_ANSI_ENABLED": "never",
        "NACOS_DISCOVERY_ENABLED": "false",
        "NACOS_CONFIG_ENABLED": "false",
        "REDIS_HEALTH_ENABLED": "false",
        "RAG_SIDECAR_ENABLED": "true",
        "RAG_SIDECAR_URL": "http://127.0.0.1:18000",
        "RAG_LOCAL_DIR": str(ROOT / "data" / "microservices-rag"),
    }
    # 单体版保持原有业务包与 demo 启动方式，只覆盖本地运行端口和预览密钥。
    monolith_env = {
        "SERVER_PORT": str(MONOLITH_PORT),
        "APP_DEMO_MODE": "true",
        "PREVIEW_SIGNING_SECRET": "enterprise-demo-preview-secret",
        "RAG_SIDECAR_ENABLED": "false",
        "SPRING_OUTPUT_ANSI_ENABLED": "never",
    }
    # 九个 Java 部署单元按依赖顺序排列，名称与 Maven artifactId、Spring 服务名完全一致。
    units = [
        ("enterprise-agent-iam", 18101),
        ("enterprise-agent-llm", 18105),
        ("enterprise-agent-quota", 18107),
        ("enterprise-agent-audit", 18106),
        ("enterprise-agent-scheduler", 18108),
        ("enterprise-agent-mcp", 18103),
        ("enterprise-agent-rag", 18104),
        ("enterprise-agent-core", 18102),
        ("enterprise-agent-gateway", 18080),
    ]
    # 每个定义包含唯一名称、端口、健康路径、命令、工作目录和独立环境变量。
    definitions = [
        {
            "name": "enterprise-agent-server",
            "port": MONOLITH_PORT,
            "health": "/actuator/health",
            "command": [java, f"-Xms128m", f"-Xmx{heap}", "-jar",
                        str(ROOT / "enterprise-agent-server" / "target" / "enterprise-agent-server-1.0.0.jar")],
            "cwd": ROOT,
            "env": monolith_env,
        },
        {
            "name": "enterprise-rag-python",
            "port": 18000,
            "health": "/health",
            "command": [python, "-m", "uvicorn", "app:app", "--host", "127.0.0.1", "--port", "18000"],
            "cwd": ROOT / "enterprise-rag-python",
            "env": {"PYTHONUNBUFFERED": "1"},
        },
    ]
    # 微服务 JAR 均由根 Maven clean install 生成，缺失时说明需要先构建。
    for name, port in units:
        # 网关额外关闭 demo 限流，避免本地无 Redis 时产生不必要告警。
        unit_env = dict(java_env)
        # 网关拓扑明确标记本地 demo，不在界面伪装成 Compose 生产部署。
        if name == "enterprise-agent-gateway":
            # 本地网关仍保留限流代码路径，但 Redis 不在 demo 健康依赖中。
            unit_env["GATEWAY_RATE_LIMIT_ENABLED"] = "false"
            # 拓扑环境标识与本地 JAR 运行方式一致。
            unit_env["DEPLOYMENT_MODE"] = "demo"
        # 每个服务拥有独立 H2 内存库和固定端口，避免与单体版冲突。
        definitions.append({
            "name": name,
            "port": port,
            "health": "/actuator/health",
            "command": [java, f"-Xms96m", f"-Xmx{heap}", "-jar",
                        str(ROOT / "microservices" / name / "target" / f"{name}-1.0.0.jar")],
            "cwd": ROOT,
            "env": {**unit_env, "SERVER_PORT": str(port)},
        })
    # 两个前端复用各自锁文件和 Vite 配置，开发端口不允许自动漂移。
    for name, directory, port in [
        ("enterprise-vue", "enterprise-vue", 5173),
        ("microservices-vue", "microservices-vue", 5174),
    ]:
        # Node 直接执行项目内 Vite，进程树只包含当前验证服务器。
        definitions.append({
            "name": name,
            "port": port,
            "health": "/",
            "command": [node, str(ROOT / directory / "node_modules" / "vite" / "bin" / "vite.js"),
                        "--host", "127.0.0.1", "--port", str(port), "--strictPort"],
            "cwd": ROOT / directory,
            # 单体前端代理跟随单体端口覆盖，微服务前端仍使用自己的默认网关地址。
            "env": ({"BACKEND_URL": f"http://127.0.0.1:{MONOLITH_PORT}"}
                    if name == "enterprise-vue" else {}),
        })
    # 返回不可变语义的普通列表，调用方可以按定义顺序启动和停止。
    return definitions


def artifact_path(definition):
    """返回进程定义对应的 JAR、Python 入口或前端 Vite 入口。"""
    # Java 定义通过 -jar 指定构建产物，路径与模块 artifactId 保持一致。
    if "-jar" in definition["command"]:
        return definition["command"][definition["command"].index("-jar") + 1]
    # Python 边车以应用入口文件作为可启动性检查依据。
    if definition["name"] == "enterprise-rag-python":
        return str(Path(definition["cwd"]) / "app.py")
    # 两个前端直接执行 node_modules 内的 Vite 入口。
    return definition["command"][1]


def spawn_process(definition, environment, log_path):
    """启动独立子进程，Windows 下尽量脱离终端所属的 Job Object。"""
    # 每个服务保留独立日志，父进程只负责创建时短暂持有文件句柄。
    log_stream = log_path.open("ab")
    try:
        # 所有服务都不需要交互式标准输入，避免继承终端后阻塞或触发控制台事件。
        common_options = {
            "cwd": definition["cwd"],
            "env": environment,
            "stdin": subprocess.DEVNULL,
            "stdout": log_stream,
            "stderr": subprocess.STDOUT,
            "close_fds": True,
        }
        # POSIX 使用新会话，stop 可以按进程组优雅终止。
        if not IS_WINDOWS:
            # 子进程成为会话首领，不随调用脚本所在终端退出。
            return subprocess.Popen(definition["command"], start_new_session=True, **common_options)
        # DETACHED_PROCESS 移除控制台依赖，CREATE_NEW_PROCESS_GROUP 保持进程树边界。
        detached = getattr(subprocess, "DETACHED_PROCESS", 0x00000008)
        # CREATE_NEW_PROCESS_GROUP 在 Windows 上仍用于 taskkill /T 管理后代。
        new_group = getattr(subprocess, "CREATE_NEW_PROCESS_GROUP", 0x00000200)
        # CREATE_BREAKAWAY_FROM_JOB 防止 IDE 终端关闭 Job Object 时连带杀死服务。
        breakaway = getattr(subprocess, "CREATE_BREAKAWAY_FROM_JOB", 0x01000000)
        # 优先同时使用三项标志；不同 Windows 宿主可能禁止 breakaway，需要逐级降级。
        attempts = (detached | new_group | breakaway, detached | new_group, new_group)
        # 保留最后一次创建异常，所有标志都失败时向调用方暴露真实原因。
        last_error = None
        # 每种标志组合只尝试一次，不会重复启动同一服务。
        for flags in attempts:
            # 本次 Popen 使用独立标志，不修改 subprocess 模块或全局环境。
            try:
                # 参数列表不经过 shell，路径中的空格和特殊字符保持原样。
                return subprocess.Popen(definition["command"], creationflags=flags, **common_options)
            # 创建失败时才能安全降级；若进程已创建，Popen 不会返回可重试的半成品。
            except OSError as error:
                # 记录错误供最终失败分支使用。
                last_error = error
        # 所有组合均失败时抛出最后一次 Windows 创建错误。
        raise last_error
    finally:
        # 子进程已继承日志句柄，父进程关闭后仍可继续独立写入。
        log_stream.close()


def port_open(port):
    """检测本机端口是否已有监听者。"""
    # 使用短超时 connect_ex，避免健康检查阻塞启动流程。
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as connection:
        # 返回值 0 表示端口可连接，其他值表示当前没有服务监听。
        connection.settimeout(0.3)
        return connection.connect_ex(("127.0.0.1", port)) == 0


def healthy(definition):
    """请求健康端点并同时校验 HTTP 状态和 Spring 状态字段。"""
    # 健康地址固定使用回环，避免受到本机 hosts 或代理配置影响。
    url = f"http://127.0.0.1:{definition['port']}{definition['health']}"
    try:
        # 两秒超时足以覆盖本地健康端点，同时让失败进程尽快被报告。
        with urllib.request.urlopen(url, timeout=2) as response:
            # 读取少量响应即可判断前端或 Actuator 是否真正可用。
            payload = response.read(4096).decode("utf-8", errors="replace")
            # 非 2xx 响应不能视为健康。
            if not 200 <= response.status < 300:
                # 返回 False 让调用方继续有界轮询。
                return False
            # Actuator 返回 JSON 时必须处于 UP；静态前端只要求可访问。
            if definition["health"] == "/actuator/health":
                # 使用文本包含判断避免为健康检查引入额外 JSON 依赖。
                return '"status":"UP"' in payload.replace(" ", "")
            # Python 边车和前端入口返回任何 2xx 均表示进程已就绪。
            return True
    except (OSError, urllib.error.URLError):
        # 启动初期的连接拒绝属于正常竞争，交由上层轮询处理。
        return False


def process_status(pid):
    """返回进程状态；Windows 权限不足时保留 UNKNOWN，绝不误判为已停止。"""
    # PID 缺失或非正数时直接视为已停止。
    if not isinstance(pid, int) or pid <= 0:
        # 防止损坏的状态文件触发系统调用。
        return "STOPPED"
    # Windows 的 os.kill(pid, 0) 可能调用 TerminateProcess，必须改用只读系统 API。
    if IS_WINDOWS:
        # 仅延迟导入 Windows 专用模块，POSIX 运行时不依赖 ctypes。
        import ctypes
        # 使用 WinDLL 并声明原型，避免 64 位句柄被 ctypes 默认 int 截断。
        kernel32 = ctypes.WinDLL("kernel32", use_last_error=True)
        # OpenProcess 返回指针大小的句柄，参数使用 Windows DWORD。
        kernel32.OpenProcess.argtypes = [ctypes.c_ulong, ctypes.c_int, ctypes.c_ulong]
        # 句柄返回值必须按指针大小解释。
        kernel32.OpenProcess.restype = ctypes.c_void_p
        # GetExitCodeProcess 接收进程句柄和 DWORD 输出指针。
        kernel32.GetExitCodeProcess.argtypes = [ctypes.c_void_p, ctypes.POINTER(ctypes.c_ulong)]
        # 查询结果使用 Win32 BOOL。
        kernel32.GetExitCodeProcess.restype = ctypes.c_int
        # CloseHandle 只接收一个指针大小句柄。
        kernel32.CloseHandle.argtypes = [ctypes.c_void_p]
        # CloseHandle 返回 Win32 BOOL。
        kernel32.CloseHandle.restype = ctypes.c_int
        # PROCESS_QUERY_LIMITED_INFORMATION 足以读取退出码，不需要提权。
        handle = kernel32.OpenProcess(0x1000, False, pid)
        # 句柄为空时根据 Win32 错误码区分不存在与访问受限。
        if not handle:
            # 读取本次 API 的真实错误码。
            error = ctypes.get_last_error()
            # ERROR_INVALID_PARAMETER 表示 PID 不存在；ERROR_ACCESS_DENIED 表示进程可能仍存活。
            return "STOPPED" if error == 87 else "UNKNOWN"
        try:
            # GetExitCodeProcess 返回的 STILL_ACTIVE 表示进程仍在运行。
            exit_code = ctypes.c_ulong()
            # 查询失败时保守地标记为未知，停止流程必须继续核实而不能跳过。
            if not kernel32.GetExitCodeProcess(handle, ctypes.byref(exit_code)):
                # 不把权限或内核查询失败伪装成进程退出。
                return "UNKNOWN"
            # 259 是 Windows 定义的 STILL_ACTIVE 状态。
            return "ALIVE" if exit_code.value == 259 else "STOPPED"
        finally:
            # 每次查询都关闭内核句柄，避免长时间运行泄漏资源。
            kernel32.CloseHandle(handle)
    try:
        # POSIX 的 signal 0 只探测进程，不发送真实信号。
        os.kill(pid, 0)
        # 信号未抛出错误说明进程存在。
        return "ALIVE"
    except ProcessLookupError:
        # 进程不存在时可以安全视为停止。
        return "STOPPED"
    except PermissionError:
        # 权限拒绝说明进程存在，但当前用户无法可靠管理它。
        return "UNKNOWN"
    except OSError:
        # 其他系统错误统一按未知处理，避免误删状态文件。
        return "UNKNOWN"


def process_alive(pid):
    """兼容状态检查调用；未知状态按仍可能存活处理，避免跳过停止。"""
    # 只有明确 STOPPED 才允许调用方认为进程已经退出。
    return process_status(pid) != "STOPPED"


def record_blocks_start(record):
    """判断旧状态记录是否应阻止启动；只做只读检查，绝不终止记录中的 PID。"""
    # 端口仍是第一优先级：即使 PID 已退出或身份过期，也不能启动同端口第二套服务。
    if port_open(record.get("port")):
        # 端口冲突必须由调用方处理，不能通过覆盖状态文件掩盖。
        return True
    # PID 已明确退出且端口释放时，记录不会阻止启动。
    if process_status(record.get("pid")) == "STOPPED":
        # 没有存活进程也没有端口冲突，可以安全忽略旧记录。
        return False
    # POSIX 没有 Windows 创建时间指纹；只要 PID 仍存在就保守阻止重复启动。
    if not IS_WINDOWS:
        # 不猜测进程归属，避免同一平台上出现第二套本地运行时。
        return True
    # Windows 下比较启动时保存的创建时间，识别 PID 已被系统或其他程序复用。
    expected_identity = record.get("processIdentity")
    # 读取当前 PID 的真实创建时间；权限不足时可能为空。
    current_identity = process_identity(record.get("pid"))
    # 两侧指纹都存在且不一致，说明记录已过期，不能阻止新服务启动。
    if expected_identity and current_identity:
        # 指纹一致代表原服务进程仍可能存在，即使端口暂未监听也阻止重复启动。
        return expected_identity == current_identity
    # 无法验证身份的存活 PID 常见于系统进程；端口已释放时仅忽略记录，不执行 taskkill。
    return False


def process_identity(pid):
    """读取进程创建时间作为身份指纹，防止 PID 复用后误杀无关进程。"""
    # 非法 PID 不生成身份。
    if not isinstance(pid, int) or pid <= 0:
        # 直接返回空值供记录与停止逻辑处理。
        return None
    # Windows 使用 GetProcessTimes 读取内核创建时间，不依赖命令行文本。
    if IS_WINDOWS:
        # 延迟加载 Windows API。
        import ctypes
        # 只申请查询权限。
        kernel32 = ctypes.WinDLL("kernel32", use_last_error=True)
        # 声明进程句柄参数与返回值类型。
        kernel32.OpenProcess.argtypes = [ctypes.c_ulong, ctypes.c_int, ctypes.c_ulong]
        # 避免 64 位句柄截断。
        kernel32.OpenProcess.restype = ctypes.c_void_p
        # 声明四个 FILETIME 输出参数。
        kernel32.GetProcessTimes.argtypes = [ctypes.c_void_p] + [ctypes.POINTER(ctypes.c_ulonglong)] * 4
        # GetProcessTimes 返回 Win32 BOOL。
        kernel32.GetProcessTimes.restype = ctypes.c_int
        # 声明句柄关闭原型。
        kernel32.CloseHandle.argtypes = [ctypes.c_void_p]
        # 句柄关闭返回值类型。
        kernel32.CloseHandle.restype = ctypes.c_int
        # 打开只读进程句柄。
        handle = kernel32.OpenProcess(0x1000, False, pid)
        # 无句柄时无法确认身份。
        if not handle:
            # 返回未知身份，停止逻辑会拒绝高风险终止。
            return None
        try:
            # Windows FILETIME 使用 64 位整数表示。
            creation = ctypes.c_ulonglong()
            # 其余三个时间不参与身份比较，但仍需提供有效缓冲区。
            exit_time = ctypes.c_ulonglong()
            # 内核时间占位。
            kernel_time = ctypes.c_ulonglong()
            # 用户时间占位。
            user_time = ctypes.c_ulonglong()
            # 任一 API 失败都不能把空值当成可信身份。
            if not kernel32.GetProcessTimes(handle, ctypes.byref(creation), ctypes.byref(exit_time),
                    ctypes.byref(kernel_time), ctypes.byref(user_time)):
                # 返回未知身份。
                return None
            # 带平台前缀，避免不同系统指纹格式混淆。
            return f"windows:{creation.value}"
        finally:
            # 关闭内核句柄。
            kernel32.CloseHandle(handle)
    # Linux procfs 的第 22 个字段是进程启动时间，适合作为轻量身份指纹。
    try:
        # 进程名可能包含空格和括号，因此从最后一个右括号之后解析状态字段。
        fields = Path(f"/proc/{pid}/stat").read_text(encoding="utf-8").rsplit(")", 1)[1].split()
        # 剩余字段从 field 3 开始，索引 19 对应 field 22。
        return f"linux:{fields[19]}"
    except (OSError, IndexError):
        # 非 Linux 或 procfs 不可用时返回未知，不阻止 POSIX 按独立进程组停止。
        return None


def load_state():
    """读取本地进程状态；文件不存在时返回空列表。"""
    # 首次运行或 stop 完成后没有状态文件。
    if not STATE_FILE.exists():
        # 空状态允许 start 正常执行。
        return []
    # JSON 损坏时拒绝猜测进程，要求用户检查 .runtime 现场。
    return json.loads(STATE_FILE.read_text(encoding="utf-8"))


def save_state(records):
    """原子写入进程状态，避免 start/stop 同时执行时读到半截 JSON。"""
    # 首次创建运行目录，所有临时输出都集中在此。
    RUNTIME_DIR.mkdir(parents=True, exist_ok=True)
    # 临时文件与目标位于同一目录，replace 在 Windows 上也能原子覆盖。
    temporary = STATE_FILE.with_suffix(".tmp")
    # 状态包含 PID 和日志路径，不保存任何业务凭据。
    temporary.write_text(json.dumps(records, ensure_ascii=False, indent=2), encoding="utf-8")
    # 原子替换避免并发读取到不完整 JSON。
    temporary.replace(STATE_FILE)


def tail_log(path, lines=30):
    """读取日志末尾，启动失败时向终端返回可定位的错误。"""
    # 日志尚未创建时返回空字符串。
    log = Path(path)
    # 文件不存在常见于可执行文件解析失败。
    if not log.exists():
        # 调用方会把空日志与退出码一起展示。
        return ""
    # 只读取最后 64KB，避免大型 Spring 日志占用终端上下文。
    with log.open("rb") as stream:
        # 从文件末尾定位有限窗口。
        stream.seek(max(0, log.stat().st_size - 65536))
        # 解码时替换非法字符，Windows GBK/UTF-8 混合日志仍可阅读。
        text = stream.read().decode("utf-8", errors="replace")
    # 返回末尾若干行，聚焦真正的启动异常。
    return "\n".join(text.splitlines()[-lines:])


def wait_for_stopped(record, timeout):
    """有界等待 PID 明确退出且服务端口释放，任一条件不满足都视为失败。"""
    # 使用单调时钟，避免系统时间调整导致等待无限延长。
    deadline = time.monotonic() + max(0, timeout)
    # 首次立即检查，再按固定间隔复核。
    while True:
        # PID 必须由内核明确确认退出，UNKNOWN 不能伪装成成功。
        stopped = process_status(record.get("pid")) == "STOPPED"
        # 服务端口必须关闭，防止父进程退出但子进程仍占用端口。
        released = not port_open(record.get("port"))
        # 两个条件同时满足才允许清理状态文件。
        if stopped and released:
            # 返回明确停止结果。
            return True
        # 超过有界等待时间后保留失败现场。
        if time.monotonic() >= deadline:
            # 由调用方生成包含 PID、状态和端口的诊断信息。
            return False
        # 短暂休眠，避免高频调用 Win32 API。
        time.sleep(0.2)


def stop_record(record, timeout=15):
    """停止单个已记录进程，返回可供状态文件和命令行使用的结构化结果。"""
    # 初始化结果，所有分支都保留进程名和 PID，便于失败现场定位。
    result = {"name": record.get("name"), "pid": record.get("pid"), "status": "FAILED"}
    # 非法 PID 直接失败，绝不尝试猜测或扫描其他进程。
    pid = record.get("pid")
    # 状态文件损坏时不能继续执行 taskkill。
    if not isinstance(pid, int) or pid <= 0:
        # 写入可读错误原因。
        result["error"] = "Invalid recorded PID"
        # 保留失败结果。
        return result
    # 先读取进程状态，权限不足时也会进入后续身份核实而不是跳过。
    state = process_status(pid)
    # 已退出进程仍需检查端口，避免状态文件丢失未托管监听者。
    if state == "STOPPED":
        # 端口仍被占用时禁止杀死任意进程，只能报告冲突。
        if port_open(record.get("port")):
            # 明确说明 PID 已退出但端口存在其他监听者。
            result["error"] = "Recorded PID exited but service port is still occupied"
            # 返回失败并要求保留状态文件。
            return result
        # 重复停止保持幂等。
        result["status"] = "ALREADY_STOPPED"
        # 无需执行任何终止命令。
        return result
    # Windows 必须核对启动时保存的进程创建时间，防止 PID 复用误杀。
    if IS_WINDOWS:
        # 读取状态文件中的原始身份指纹。
        expected_identity = record.get("processIdentity")
        # 读取当前 PID 的真实身份指纹。
        current_identity = process_identity(pid)
        # 旧状态或查询失败均无法安全证明进程归属。
        if not expected_identity or not current_identity:
            # 拒绝在身份不可验证时终止进程。
            result["error"] = "Process identity cannot be verified"
            # 保留失败结果。
            return result
        # PID 已复用给其他进程时严格拒绝终止。
        if expected_identity != current_identity:
            # 说明记录已过期，需要人工检查而不是误杀。
            result["error"] = "Recorded PID was reused by another process"
            # 返回失败。
            return result
    try:
        # Windows 的 Node 与 Java 可能拥有子进程，需要按树终止。
        if IS_WINDOWS:
            # taskkill 只接收状态文件中的本脚本 PID。
            completed = subprocess.run(["taskkill", "/PID", str(pid), "/T", "/F"],
                                       check=False, capture_output=True, timeout=15)
            # 非零退出码必须保留真实原因，不能继续按成功统计。
            if completed.returncode != 0:
                # 合并标准错误和标准输出，兼容不同 Windows 语言环境。
                detail = (completed.stderr or completed.stdout or b"").decode("utf-8", errors="replace").strip()
                # 有些进程会在命令执行期间自然退出，因此先复核真实状态。
                if not wait_for_stopped(record, 1):
                    # 权限拒绝等失败必须暴露给调用方。
                    result["error"] = f"taskkill exited {completed.returncode}: {detail or 'unknown error'}"
                    # 保留失败状态文件。
                    return result
        else:
            # POSIX 启动时创建独立进程组，因此可以向整组发送终止信号。
            os.killpg(pid, signal.SIGTERM)
            # 给 Spring 优雅关闭留出时间。
            time.sleep(2)
            # 超时未退出时再强制结束整个进程组。
            if process_status(pid) != "STOPPED":
                # 第二次停止只影响本脚本创建的进程组。
                os.killpg(pid, signal.SIGKILL)
        # 终止命令返回成功仍不等于端口释放，必须进行有界复核。
        if not wait_for_stopped(record, timeout):
            # 同时报告 PID 状态和端口状态，便于判断子进程残留。
            result["error"] = (f"Stop verification failed: process={process_status(pid)} "
                               f"portOpen={port_open(record.get('port'))}")
            # 返回失败而不是静默删除状态。
            return result
        # 只有 PID 和端口都确认停止才标记成功。
        result["status"] = "STOPPED"
        # 返回完整结果。
        return result
    except (OSError, subprocess.SubprocessError) as error:
        # 进程恰好在检查与终止之间退出时仍按真实状态复核。
        if wait_for_stopped(record, 1):
            # 自然退出视为本次已停止。
            result["status"] = "STOPPED"
            # 返回成功。
            return result
        # 权限拒绝、超时等真实失败不能伪装成幂等成功。
        result["error"] = f"{type(error).__name__}: {error}"
        # 保留失败结果。
        return result


def stop_records(records):
    """按启动逆序停止全部记录，并把每项结果写回对应记录。"""
    # 汇总本次实际停止、早已停止和失败数量。
    results = []
    # 逆序通常对应前端、网关、领域服务、单体后端和边车。
    for record in reversed(records):
        # 单个进程独立终止，单个失败不阻断其余清理。
        result = stop_record(record)
        # 把结构化结果附加到原记录，支持失败后重复执行 stop。
        record["lastStop"] = result
        # 汇总结果用于命令行和状态文件。
        results.append(result)
    # 返回按停止顺序排列的结果列表。
    return results


def stop_all():
    """按启动逆序停止双系统；全部确认停止后才删除状态文件。"""
    # 空状态时 stop 仍然成功，方便重复执行清理命令。
    records = load_state()
    # 执行停止并收集每项真实结果。
    results = stop_records(records)
    # 筛选所有失败项，部分成功也属于整体失败。
    failed = [result for result in results if result["status"] == "FAILED"]
    # 统计本次明确停止和重复停止的数量。
    stopped = sum(result["status"] == "STOPPED" for result in results)
    # 统计调用前已经退出的进程。
    already_stopped = sum(result["status"] == "ALREADY_STOPPED" for result in results)
    # 只有全部成功才删除状态文件。
    if not failed and STATE_FILE.exists():
        # 仅删除本脚本拥有的状态文件。
        STATE_FILE.unlink()
    elif failed:
        # 失败时保留记录及 lastStop 诊断，下一次 stop 可以继续处理。
        save_state(records)
    # 输出简洁 JSON，便于 CI 或人工确认停止结果。
    print(json.dumps({"stopped": stopped, "alreadyStopped": already_stopped,
                      "failed": failed, "stateFile": str(STATE_FILE)}, ensure_ascii=False))
    # 命令行依据返回值决定退出码，部分失败必须非零。
    return not failed


def show_status():
    """展示所有已记录进程、身份、端口与健康端点的当前状态。"""
    # 没有状态文件表示当前不是由本脚本管理。
    records = load_state()
    # 输出数组保持与启动摘要一致的结构。
    statuses = []
    # 遍历记录并同时检查 PID、身份和真实 HTTP 健康。
    for record in records:
        # 读取三态进程状态，避免权限不足时显示为已停止。
        process_state = process_status(record.get("pid"))
        # 端口状态独立于 PID，可发现子进程或未托管监听者。
        port_state = port_open(record.get("port"))
        # 组合多项指标，避免只看到 PID 却服务尚未就绪。
        statuses.append({
            "name": record["name"],
            "pid": record.get("pid"),
            "processState": process_state,
            "alive": process_state != "STOPPED",
            "portOpen": port_state,
            "healthy": healthy(record),
            "url": f"http://127.0.0.1:{record['port']}{record.get('health', '/')}",
        })
    # 状态输出不触发重启或重连。
    print(json.dumps(statuses, ensure_ascii=False, indent=2))


def start_all(heap):
    """构建检查、端口检查、启动后端、等待健康后再启动前端。"""
    # 已有存活记录时拒绝重复启动，防止产生第二套同端口进程。
    existing = load_state()
    # 仅保留仍会阻止启动的记录；身份过期且端口释放的旧 PID 不会被终止。
    live = [record for record in existing if record_blocks_start(record)]
    # 发现任一本脚本进程存活即终止本次启动。
    if live:
        # 提示先执行 stop，而不是擅自终止用户正在观察的系统。
        raise RuntimeError("Local runtime is already running; execute stop first")
    # 构建产物缺失时给出统一错误，避免部分服务启动后才发现 JAR 不存在。
    definitions = service_definitions(heap)
    # 启动前验证所有 JAR 和 Vite 入口，保证失败时没有半成品进程树。
    for definition in definitions:
        # 统一解析各类进程的构建入口，避免边车被误判为前端。
        artifact = artifact_path(definition)
        # 文件不存在意味着用户尚未执行完整构建或 pnpm install。
        if not Path(artifact).exists():
            # 明确缺少的文件和所属服务，便于直接修复。
            raise RuntimeError(f"Missing build artifact for {definition['name']}: {artifact}")
    # 所有目标端口必须空闲，避免连接到其他项目或旧进程。
    for definition in definitions:
        # 端口监听即冲突，不尝试自动换端口。
        if port_open(definition["port"]):
            # 报错包含端口和服务名，便于用户定位。
            raise RuntimeError(f"Port {definition['port']} is already in use by {definition['name']}")
    # 日志目录在启动前创建，后续每个进程独立写文件。
    (RUNTIME_DIR / "logs").mkdir(parents=True, exist_ok=True)
    # 本次启动记录只包含成功 Popen 的进程。
    records = []
    # Popen 对象保存在当前函数中，启动失败时可统一清理。
    processes = []
    try:
        # 先启动单体后端、边车和九个微服务，前端在健康检查后启动。
        for definition in definitions:
            # 最后两个定义是前端，需要等待全部后端就绪。
            if is_frontend(definition):
                # 延迟前端启动，避免后端初始化期间浏览器持续报错。
                continue
            # 子进程环境在继承系统环境后叠加服务专属变量。
            environment = {**os.environ, **definition["env"]}
            # 每个服务使用独立日志，便于按 traceId 和模块排查。
            log_path = RUNTIME_DIR / "logs" / f"{definition['name']}.log"
            # 统一进程创建策略，确保终端命令退出后服务仍能独立运行。
            process = spawn_process(definition, environment, log_path)
            # 记录启动时间用于诊断本地环境。
            started_at = datetime.now(timezone.utc).isoformat()
            # 启动时保存进程创建时间，后续 stop 可识别 PID 复用。
            process_identity_value = process_identity(process.pid)
            # 状态记录足以支持后续 status/stop。
            record = {**definition, "cwd": str(definition["cwd"]),
                      "pid": process.pid, "startedAt": started_at, "log": str(log_path),
                      "processIdentity": process_identity_value}
            # 加入本次记录并立即持久化，异常退出时也能 stop 清理。
            records.append(record)
            # 保存 Popen 引用以检测启动早期崩溃。
            processes.append((definition, process, log_path))
            # 原子更新状态文件，避免启动一半时无法清理。
            save_state(records)
            # 输出已启动进程，用户可实时观察进度。
            print(f"started {definition['name']} pid={process.pid} port={definition['port']}", flush=True)
        # 后端全部启动后进行有界健康轮询。
        for definition, process, log_path in processes:
            # 单个服务最多等待三分钟，慢速 Windows 首次初始化也能完成。
            deadline = time.time() + 180
            # 每 0.5 秒探测一次，兼顾响应速度和日志噪音。
            while time.time() < deadline:
                # 进程提前退出时无需继续等待健康超时。
                if process.poll() is not None:
                    # 抛出日志末尾，直接暴露绑定端口或配置错误。
                    raise RuntimeError(f"{definition['name']} exited with {process.returncode}\n{tail_log(log_path)}")
                # 健康端点可用后进入下一个服务。
                if healthy(definition):
                    # 输出就绪状态，形成完整启动证据。
                    print(f"ready {definition['name']} port={definition['port']}", flush=True)
                    # 结束当前服务轮询。
                    break
                # 未就绪时短暂等待。
                time.sleep(0.5)
            else:
                # 超时错误附带日志末尾，避免只报告一个不可定位的健康失败。
                raise RuntimeError(f"Health timeout for {definition['name']}\n{tail_log(log_path)}")
        # 后端就绪后再启动两个前端，保证浏览器首次加载即可登录。
        for definition in definitions:
            # 只处理后端定义中之前跳过的前端。
            if not is_frontend(definition):
                # 非前端不重复启动。
                continue
            # 沿用与后端相同的环境与进程组配置。
            environment = {**os.environ, **definition["env"]}
            # 前端同样写独立日志，并复用后端已验证的脱离策略。
            log_path = RUNTIME_DIR / "logs" / f"{definition['name']}.log"
            # 直接执行 Vite JS，不依赖 shell 或 pnpm 包装脚本。
            process = spawn_process(definition, environment, log_path)
            # 记录前端 PID、端口和进程身份。
            records.append({**definition, "cwd": str(definition["cwd"]), "pid": process.pid,
                            "startedAt": datetime.now(timezone.utc).isoformat(),
                            "log": str(log_path), "processIdentity": process_identity(process.pid)})
            # 持久化前端状态。
            save_state(records)
            # 前端通常秒级就绪，使用统一有界轮询。
            deadline = time.time() + 60
            # 等待 Vite 编译并监听固定端口。
            while time.time() < deadline:
                # 前端进程崩溃时立即报告。
                if process.poll() is not None:
                    # 输出 Vite 错误日志。
                    raise RuntimeError(f"{definition['name']} exited with {process.returncode}\n{tail_log(log_path)}")
                # 首页返回 2xx 即可认为前端可用。
                if healthy(definition):
                    # 完成前端健康检查。
                    break
                # 未就绪时继续轮询。
                time.sleep(0.5)
            else:
                # 前端超时同样保留诊断日志。
                raise RuntimeError(f"Health timeout for {definition['name']}\n{tail_log(log_path)}")
            # 输出前端访问地址，便于用户立即打开预览。
            print(f"ready {definition['name']} url=http://127.0.0.1:{definition['port']}", flush=True)
        # 启动摘要只包含公开地址和 PID，不输出环境变量或凭据。
        summary = [{"name": record["name"], "pid": record["pid"], "port": record["port"]}
                   for record in records]
        # JSON 摘要可作为 README 验证记录或 CI 输出。
        print(json.dumps({"processes": summary, "runtimeDir": str(RUNTIME_DIR)}, ensure_ascii=False, indent=2))
    except Exception:
        # 启动失败时按逆序停止本次已创建进程，避免遗留半套系统。
        cleanup_results = stop_records(records)
        # 任一清理失败都必须保留状态文件，支持下一次 stop 继续处理。
        cleanup_failed = [result for result in cleanup_results if result["status"] == "FAILED"]
        # 根据真实清理结果决定是否删除不完整状态。
        if cleanup_failed:
            # 保留 PID、身份和失败原因，禁止静默丢失现场。
            save_state(records)
        elif STATE_FILE.exists():
            # 全部清理成功时才删除本脚本状态。
            STATE_FILE.unlink()
        # 继续抛出原始异常；清理失败同时输出到 stderr，避免调用方只看到启动错误。
        if cleanup_failed:
            # 把失败清单附加到启动异常，退出码仍为非零。
            print(f"runtime cleanup failed: {json.dumps(cleanup_failed, ensure_ascii=False)}", file=sys.stderr)
        # 保留原始异常类型和堆栈。
        raise


def main():
    """解析 start/status/stop 命令并执行对应生命周期操作。"""
    # 命令行只暴露运行管理所需参数，不提供破坏性文件操作。
    parser = argparse.ArgumentParser(description="Run both local editions with H2 demo data")
    # 子命令让误输入参数时立即显示帮助并退出。
    parser.add_argument("action", choices=["start", "status", "stop"])
    # 堆大小可通过环境变量或命令行覆盖，适配不同内存机器。
    parser.add_argument("--heap", default=DEFAULT_HEAP, help="Maximum heap per Java service")
    # 解析用户参数。
    arguments = parser.parse_args()
    try:
        # 启动操作执行完整依赖与健康检查。
        if arguments.action == "start":
            # 使用指定堆大小启动双系统。
            start_all(arguments.heap)
        elif arguments.action == "status":
            # 状态操作只读，不改变任何进程。
            show_status()
        else:
            # 停止操作按记录逆序清理进程，返回 False 时 main 必须非零退出。
            if not stop_all():
                # 明确失败退出码，状态文件已由 stop_all 保留。
                return 1
    except Exception as error:
        # 错误统一输出到 stderr，便于 PowerShell 和 CI 识别。
        print(f"local runtime error: {error}", file=sys.stderr)
        # 非零退出码保证自动化流程不会把失败当成成功。
        return 1
    # 所有命令成功返回零。
    return 0


if __name__ == "__main__":
    # 模块入口将 main 返回值交给 Python 进程退出码。
    raise SystemExit(main())
