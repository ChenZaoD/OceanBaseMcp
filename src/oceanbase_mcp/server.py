"""
OceanBase Oracle Mode MCP Server
- 长进程模式，通过 Java JDBC 连接 OceanBase（Oracle 模式）
- 只读查询 + 结构浏览 + 源码导出
"""

import json
import os
import re
import subprocess
import time
import uuid
from pathlib import Path

from mcp.server import Server
from mcp.types import TextContent, Tool

import mcp.server.stdio
import anyio

# ── 路径 ─────────────────────────────────────────────────────
_PACKAGE_DIR = Path(__file__).parent
JDBC_HELPER_DIR = str(_PACKAGE_DIR / "jdbc_helper")
OB_JAR = str(_PACKAGE_DIR / "jdbc_helper" / "oceanbase-client.jar")

# ── 环境变量配置 ──────────────────────────────────────────────
OB_HOST = os.getenv("OB_HOST", "127.0.0.1")
OB_PORT = os.getenv("OB_PORT", "2883")
OB_USER = os.getenv("OB_USER", "user")
OB_PASS = os.getenv("OB_PASS", "password")

JDBC_URL = (
    f"jdbc:oceanbase://{OB_HOST}:{OB_PORT}"
    f"?useSSL=false&useUnicode=true&characterEncoding=utf-8"
)

# ── 默认备份目录 ────────────────────────────────────────────
DEFAULT_BACKUP_DIR = os.getenv(
    "OB_BACKUP_DIR",
    r"D:\project\projectbak\OceanbaseBak",
)

# ── 长进程管理 ──────────────────────────────────────────────


class JavaProcess:
    """管理 Java MCPWorker 长进程"""

    def __init__(self):
        self._process: subprocess.Popen | None = None
        self._last_error: str = ""

    def _ensure_running(self):
        if self._process is not None and self._process.poll() is None:
            return

        # 旧进程已退出，清理并读取残留 stderr
        if self._process is not None:
            try:
                err = self._process.stderr.read() if self._process.stderr else ""
                if err.strip():
                    self._last_error = err.strip()
            except Exception:
                pass
            self._process = None

        java_cmd = [
            "java",
            "-Duser.timezone=Asia/Shanghai",
            "-Dfile.encoding=UTF-8",
            "-cp",
            f".{os.pathsep}{OB_JAR}",
            "MCPWorker",
            JDBC_URL,
            OB_USER,
            OB_PASS,
        ]
        try:
            self._process = subprocess.Popen(
                java_cmd,
                stdin=subprocess.PIPE,
                stdout=subprocess.PIPE,
                stderr=subprocess.PIPE,
                cwd=JDBC_HELPER_DIR,
                encoding="utf-8",
                errors="replace",
            )
        except FileNotFoundError:
            raise RuntimeError("未找到 java 命令，请确保 Java 已安装且在 PATH 中")

        # 给 Java 进程一点时间初始化，检查是否立即崩溃
        time.sleep(1)
        if self._process.poll() is not None:
            err = ""
            try:
                err = self._process.stderr.read() if self._process.stderr else ""
            except Exception:
                pass
            self._process = None
            # 只取最后一行错误（通常是根因）
            err_lines = [l for l in err.splitlines() if l.strip()]
            root_cause = err_lines[-1] if err_lines else "未知错误"
            raise RuntimeError(f"Java 进程启动失败: {root_cause}\n完整错误:\n{err}")

    def send(self, cmd: dict, timeout: int = 15) -> str:
        self._ensure_running()

        cmd_json = json.dumps(cmd, ensure_ascii=False)
        assert self._process is not None and self._process.stdin is not None
        self._process.stdin.write(cmd_json + "\n")
        self._process.stdin.flush()

        deadline = time.monotonic() + timeout
        lines = []
        assert self._process.stdout is not None
        while time.monotonic() < deadline:
            line = self._process.stdout.readline()
            if not line:
                raise RuntimeError(
                    f"Java 进程异常退出 (rc={self._process.poll()})"
                )
            line = line.rstrip("\n\r")
            if line == "---END---":
                return "\n".join(lines)
            lines.append(line)

        # 超时：杀掉 Java 进程（数据库查询也会被终止），下次自动重建
        self._kill()
        raise TimeoutError(f"查询超时 ({timeout}秒)，已终止查询。请尝试简化 SQL 或检查数据库状态。")

    def _kill(self):
        """强制杀掉 Java 进程"""
        if self._process is not None:
            try:
                self._process.kill()
                self._process.wait(timeout=5)
            except Exception:
                pass
            self._process = None

    def close(self):
        if self._process is not None and self._process.poll() is None:
            try:
                assert self._process.stdin is not None
                self._process.stdin.write('{"cmd":"close"}\n')
                self._process.stdin.flush()
            except Exception:
                pass
            try:
                self._process.wait(timeout=5)
            except Exception:
                self._kill()
        self._process = None


_java_proc = JavaProcess()


# ── Schema 元数据缓存 ──────────────────────────────────────────
_schema_cache: dict = {"data": None, "ts": 0.0}
_SCHEMA_TTL = 300

# ── 写操作令牌管理 ────────────────────────────────────────────
_pending_ops: dict[str, dict] = {}
_TOKEN_TTL = 300  # 5 分钟过期


def _get_cached_tables(force_refresh: bool = False) -> str:
    now = time.time()
    if not force_refresh and _schema_cache["data"] is not None and (now - _schema_cache["ts"]) < _SCHEMA_TTL:
        return _schema_cache["data"]

    result = _java_proc.send({"cmd": "tables"})
    _schema_cache["data"] = result
    _schema_cache["ts"] = now
    return result


# ── SQL 安全拦截 ──────────────────────────────────────────────
_BLOCKED_KEYWORDS = (
    "INSERT", "UPDATE", "DELETE", "DROP", "ALTER",
    "TRUNCATE", "MERGE", "GRANT", "REVOKE", "COMMIT",
    "ROLLBACK", "CREATE", "EXECUTE", "EXEC",
)

_WRITE_PATTERN = re.compile(
    r"\b(" + "|".join(_BLOCKED_KEYWORDS) + r")\b", re.IGNORECASE
)


def _validate_sql(sql: str) -> str | None:
    stripped = sql.strip()
    if not stripped:
        return "SQL 不能为空"
    if not stripped.upper().startswith("SELECT"):
        return "仅支持 SELECT 语句"
    if _WRITE_PATTERN.search(stripped):
        return "拒绝执行：仅允许 SELECT 查询，不允许写操作"
    return None


# ── SQL 解析工具 ────────────────────────────────────────────────


_SQL_TYPE_PATTERN = re.compile(r"^\s*(INSERT|UPDATE|DELETE|CREATE|ALTER|DROP|TRUNCATE|MERGE)\b", re.IGNORECASE)
_TABLE_NAME_PATTERN = re.compile(
    r"(?:INSERT\s+INTO|UPDATE|DELETE\s+FROM|CREATE\s+(?:TABLE|INDEX)\s+|ALTER\s+TABLE\s+|DROP\s+TABLE\s+|TRUNCATE\s+TABLE\s+)\s+(\w+)",
    re.IGNORECASE,
)


def _parse_sql_type(sql: str) -> str:
    """提取 SQL 操作类型"""
    m = _SQL_TYPE_PATTERN.match(sql)
    return m.group(1).upper() if m else "UNKNOWN"


def _extract_table_name(sql: str) -> str:
    """提取 SQL 中操作的目标表名"""
    m = _TABLE_NAME_PATTERN.search(sql)
    return m.group(1).upper() if m else "(无法识别)"


def _validate_write_sql(sql: str) -> str | None:
    """验证写操作 SQL 的基本合法性"""
    stripped = sql.strip()
    if not stripped:
        return "SQL 不能为空"
    sql_type = _parse_sql_type(stripped)
    if sql_type == "UNKNOWN":
        return f"无法识别的 SQL 类型: {stripped[:50]}"
    return None


# ── 工具定义 ──────────────────────────────────────────────────
TOOLS = [
    Tool(
        name="query_db",
        description=(
            "执行只读 SELECT 查询，自动限制结果集大小（最多 1000 行）。"
            "生成 SQL 时请使用 Oracle 方言（NVL, TO_CHAR, SYSDATE, ROWNUM 等）。"
            "当前连接的是 OceanBase Oracle 模式，不支持 MySQL 语法。"
        ),
        inputSchema={
            "type": "object",
            "properties": {
                "sql": {
                    "type": "string",
                    "description": "SELECT SQL 语句（Oracle 方言）",
                },
                "max_rows": {
                    "type": "number",
                    "description": "最大返回行数（默认 1000，最大 10000）",
                },
            },
            "required": ["sql"],
        },
    ),
    Tool(
        name="list_tables",
        description="列出当前用户可访问的所有表和视图（缓存 5 分钟）。传 refresh=true 强制刷新缓存。",
        inputSchema={
            "type": "object",
            "properties": {
                "refresh": {
                    "type": "boolean",
                    "description": "设为 true 强制刷新缓存",
                },
            },
        },
    ),
    Tool(
        name="get_table_schema",
        description="获取指定表的列信息（列名、数据类型、长度、是否可空）。table_name 为大写表名。",
        inputSchema={
            "type": "object",
            "properties": {
                "table_name": {
                    "type": "string",
                    "description": "Oracle 表名（大写）",
                }
            },
            "required": ["table_name"],
        },
    ),
    Tool(
        name="search_tables",
        description="按关键词搜索表和视图名称，返回匹配的结果列表。",
        inputSchema={
            "type": "object",
            "properties": {
                "keyword": {
                    "type": "string",
                    "description": "搜索关键词（不区分大小写）",
                }
            },
            "required": ["keyword"],
        },
    ),
    Tool(
        name="get_table_indexes",
        description="获取指定表的索引信息（索引名、类型、唯一性、包含列）。",
        inputSchema={
            "type": "object",
            "properties": {
                "table_name": {
                    "type": "string",
                    "description": "Oracle 表名（大写）",
                }
            },
            "required": ["table_name"],
        },
    ),
    Tool(
        name="export_source",
        description="导出 PL/SQL 源码（存储过程、函数、包等）并保存到文件。不传 name 则列出所有源码对象。",
        inputSchema={
            "type": "object",
            "properties": {
                "name": {
                    "type": "string",
                    "description": "对象名称（大写，可选，不传则列出所有）",
                },
                "type": {
                    "type": "string",
                    "description": "对象类型: PACKAGE / PACKAGE BODY / FUNCTION / PROCEDURE（可选，不传则返回全部类型）",
                },
                "owner": {
                    "type": "string",
                    "description": "Schema 所有者（大写，可选，默认当前用户）",
                },
                "output_dir": {
                    "type": "string",
                    "description": "备份目录（可选，默认由 OB_BACKUP_DIR 环境变量或 D:\\project\\projectbak\\OceanbaseBak）",
                },
            },
        },
    ),
    Tool(
        name="explain_plan",
        description="查看 SQL 的执行计划（EXPLAIN），帮助分析查询性能。",
        inputSchema={
            "type": "object",
            "properties": {
                "sql": {
                    "type": "string",
                    "description": "要分析执行计划的 SQL 语句",
                }
            },
            "required": ["sql"],
        },
    ),
    Tool(
        name="get_table_stats",
        description="获取表的统计信息：实时行数、统计信息行数、平均行长度、块数、列数、最后分析时间。",
        inputSchema={
            "type": "object",
            "properties": {
                "table_name": {
                    "type": "string",
                    "description": "Oracle 表名（大写）",
                }
            },
            "required": ["table_name"],
        },
    ),
    Tool(
        name="preview_write",
        description=(
            "【两阶段确认 - 第一步】预览写操作（INSERT/UPDATE/DELETE/CREATE/ALTER/DROP/TRUNCATE）的影响，"
            "返回预览信息和一次性确认令牌 token。此工具不执行实际写入。"
            "LLM 必须在执行 confirm_write 之前将预览结果展示给用户，获得用户确认后才能继续。"
        ),
        inputSchema={
            "type": "object",
            "properties": {
                "sql": {
                    "type": "string",
                    "description": "要预览的 SQL 语句",
                },
            },
            "required": ["sql"],
        },
    ),
    Tool(
        name="confirm_write",
        description=(
            "【两阶段确认 - 第二步】确认并执行写操作。需要传入 preview_write 返回的 token。"
            "执行后 token 立即失效，不可重复使用。"
        ),
        inputSchema={
            "type": "object",
            "properties": {
                "token": {
                    "type": "string",
                    "description": "preview_write 返回的一次性确认令牌",
                },
            },
            "required": ["token"],
        },
    ),
]


# ── MCP Server ────────────────────────────────────────────────
server = Server("oceanbase-oracle-mcp")


@server.list_tools()
async def list_tools() -> list[Tool]:
    return TOOLS


@server.call_tool()
async def call_tool(name: str, arguments: dict) -> list[TextContent]:
    try:
        if name == "query_db":
            return await _query_db(arguments["sql"], arguments.get("max_rows", 1000))
        elif name == "list_tables":
            return await _list_tables(arguments.get("refresh", False))
        elif name == "get_table_schema":
            return await _get_table_schema(arguments["table_name"])
        elif name == "search_tables":
            return await _search_tables(arguments["keyword"])
        elif name == "get_table_indexes":
            return await _get_table_indexes(arguments["table_name"])
        elif name == "export_source":
            return await _export_source(
                arguments.get("name", ""),
                arguments.get("type", ""),
                arguments.get("owner", ""),
                arguments.get("output_dir", ""),
            )
        elif name == "explain_plan":
            return await _explain_plan(arguments["sql"])
        elif name == "get_table_stats":
            return await _get_table_stats(arguments["table_name"])
        elif name == "preview_write":
            return await _preview_write(arguments["sql"])
        elif name == "confirm_write":
            return await _confirm_write(arguments["token"])
        else:
            return [TextContent(type="text", text=f"未知工具: {name}")]
    except TimeoutError as e:
        return [TextContent(type="text", text=f"ERROR: {e}")]
    except RuntimeError as e:
        return [TextContent(type="text", text=f"ERROR: {e}")]


async def _query_db(sql: str, max_rows: int = 1000) -> list[TextContent]:
    err = _validate_sql(sql)
    if err:
        return [TextContent(type="text", text=f"ERROR: {err}")]

    max_rows = max(1, min(max_rows, 10000))
    result = _java_proc.send({"cmd": "query", "sql": sql, "max_rows": max_rows})
    if result.startswith("ERROR:"):
        return [TextContent(type="text", text=result)]

    try:
        parsed = json.loads(result)
        formatted = json.dumps(parsed, ensure_ascii=False, indent=2)
        truncated = parsed.get("truncated", False)
        row_count = parsed.get("row_count", 0)
        if truncated:
            formatted += f"\n\n\u26a0\ufe0f 结果已截断，仅显示前 {row_count} 行。如需更多数据请使用 max_rows 参数或 WHERE ROWNUM 条件。"
        return [TextContent(type="text", text=formatted)]
    except json.JSONDecodeError:
        return [TextContent(type="text", text=result)]


async def _list_tables(refresh: bool = False) -> list[TextContent]:
    result = _get_cached_tables(force_refresh=refresh)
    if result.startswith("ERROR:"):
        return [TextContent(type="text", text=result)]
    label = " (已刷新)" if refresh else " (缓存)"
    return [TextContent(type="text", text=result + label)]


async def _get_table_schema(table_name: str) -> list[TextContent]:
    result = _java_proc.send({"cmd": "schema", "table_name": table_name.upper()})
    if result.startswith("ERROR:"):
        return [TextContent(type="text", text=result)]
    return [TextContent(type="text", text=result)]


async def _search_tables(keyword: str) -> list[TextContent]:
    result = _java_proc.send({"cmd": "search_tables", "keyword": keyword.upper()})
    if result.startswith("ERROR:"):
        return [TextContent(type="text", text=result)]
    return [TextContent(type="text", text=result)]


async def _get_table_indexes(table_name: str) -> list[TextContent]:
    result = _java_proc.send({"cmd": "indexes", "table_name": table_name.upper()})
    if result.startswith("ERROR:"):
        return [TextContent(type="text", text=result)]
    return [TextContent(type="text", text=result)]


async def _export_source(name: str = "", obj_type: str = "", owner: str = "", output_dir: str = "") -> list[TextContent]:
    cmd = {"cmd": "export_source"}
    if name:
        cmd["name"] = name.upper()
    if obj_type:
        cmd["type"] = obj_type.upper()
    if owner:
        cmd["owner"] = owner.upper()

    result = _java_proc.send(cmd)
    if result.startswith("ERROR:"):
        return [TextContent(type="text", text=result)]

    try:
        parsed = json.loads(result)
    except json.JSONDecodeError:
        return [TextContent(type="text", text=result)]

    if parsed.get("count", 0) == 0:
        return [TextContent(type="text", text=result)]

    save_dir = Path(output_dir) if output_dir else Path(DEFAULT_BACKUP_DIR)
    try:
        save_dir.mkdir(parents=True, exist_ok=True)
    except OSError as e:
        return [TextContent(
            type="text",
            text=f"ERROR: 无法创建备份目录 '{save_dir}': {e}\n"
                 f"请检查 OB_BACKUP_DIR 环境变量是否正确，或通过 output_dir 参数指定其他目录。"
        )]

    saved_files = []
    for obj in parsed.get("objects", []):
        obj_name = obj.get("name", "")
        obj_type_val = obj.get("type", "")
        source = obj.get("source", "")
        type_clean = obj_type_val.replace(" ", "_")
        effective_owner = owner if owner else ""
        if effective_owner:
            filename = f"{effective_owner}.{obj_name}.{type_clean}.sql"
        else:
            filename = f"{obj_name}.{type_clean}.sql"
        file_path = save_dir / filename
        try:
            # 统一换行为 \n，让 write_text 的文本模式自动转为平台原生换行
            clean_source = source.replace("\r\n", "\n")
            file_path.write_text(clean_source, encoding="utf-8")
        except OSError as e:
            return [TextContent(
                type="text",
                text=f"ERROR: 无法写入文件 '{file_path}': {e}"
            )]
        saved_files.append(f"{obj_name} ({obj_type_val})")

    summary = f"已导出 {len(saved_files)} 个对象到: {save_dir}\n"
    for f in saved_files:
        summary += f"  - {f}\n"
    return [TextContent(type="text", text=summary)]


async def _explain_plan(sql: str) -> list[TextContent]:
    if not sql.strip():
        return [TextContent(type="text", text="ERROR: SQL 不能为空")]
    result = _java_proc.send({"cmd": "explain", "sql": sql})
    if result.startswith("ERROR:"):
        return [TextContent(type="text", text=result)]
    return [TextContent(type="text", text=result)]


async def _get_table_stats(table_name: str) -> list[TextContent]:
    result = _java_proc.send({"cmd": "stats", "table_name": table_name.upper()})
    if result.startswith("ERROR:"):
        return [TextContent(type="text", text=result)]
    return [TextContent(type="text", text=result)]


async def _preview_write(sql: str) -> list[TextContent]:
    err = _validate_write_sql(sql)
    if err:
        return [TextContent(type="text", text=f"ERROR: {err}")]

    sql_type = _parse_sql_type(sql)
    table_name = _extract_table_name(sql)

    lines = []
    lines.append(f"操作类型: {sql_type}")
    lines.append(f"目标表: {table_name}")
    lines.append("")

    if sql_type in ("UPDATE", "DELETE"):
        # 自动生成 SELECT 预览受影响的数据
        preview_sql = _build_preview_select(sql, sql_type)
        if preview_sql:
            lines.append("--- 将影响的数据预览 ---")
            try:
                result = _java_proc.send({"cmd": "query", "sql": preview_sql, "max_rows": 10})
                if result.startswith("ERROR:"):
                    lines.append(f"(无法预览数据: {result})")
                else:
                    try:
                        parsed = json.loads(result)
                        row_count = parsed.get("row_count", 0)
                        lines.append(f"预览行数: {row_count}（最多显示 10 行）")
                        if row_count > 0:
                            lines.append(json.dumps(parsed, ensure_ascii=False, indent=2))
                    except json.JSONDecodeError:
                        lines.append(result)
            except Exception as e:
                lines.append(f"(预览数据失败: {e})")

    elif sql_type == "INSERT":
        # 显示目标表结构
        try:
            schema_result = _java_proc.send({"cmd": "schema", "table_name": table_name})
            if schema_result.startswith("ERROR:"):
                lines.append(f"(获取表结构失败: {schema_result})")
            else:
                lines.append("--- 目标表结构 ---")
                lines.append(schema_result)
        except Exception as e:
            lines.append(f"(获取表结构失败: {e})")
        lines.append("")
        lines.append("--- 待插入数据 ---")
        lines.append(f"SQL: {sql}")

    else:
        # DDL（CREATE/ALTER/DROP/TRUNCATE）
        lines.append("⚠️  高危操作警告!")
        lines.append(f"完整 DDL: {sql}")
        lines.append("请仔细确认此操作的影响范围。")

    # 生成一次性令牌
    token = str(uuid.uuid4())
    _pending_ops[token] = {
        "sql": sql,
        "type": sql_type,
        "table": table_name,
        "timestamp": time.time(),
    }

    lines.append("")
    lines.append(f"--- 确认令牌 ---")
    lines.append(f"token: {token}")
    lines.append(f"有效期: {_TOKEN_TTL} 秒")
    lines.append("")
    lines.append("请在确认无误后，使用 confirm_write 工具并传入上述 token 来执行此操作。")
    lines.append("【重要】token 一次有效，过期或使用后即失效。")

    return [TextContent(type="text", text="\n".join(lines))]


def _build_preview_select(sql: str, sql_type: str) -> str | None:
    """将 UPDATE/DELETE 转换为 SELECT 预览语句"""
    if sql_type == "UPDATE":
        # UPDATE table SET col=val WHERE condition
        # → SELECT * FROM table WHERE condition
        m = re.match(
            r"UPDATE\s+(\w+)\s+SET\s+.*?(?:WHERE\s+(.*))?$",
            sql,
            re.IGNORECASE | re.DOTALL,
        )
        if m:
            table = m.group(1)
            where = m.group(2)
            if where and where.strip():
                return f"SELECT * FROM {table} WHERE {where} AND ROWNUM <= 10"
            else:
                # 没有 WHERE 子句 = 全表更新，很危险
                return f"SELECT COUNT(*) AS TOTAL_ROWS FROM {table}"
        return None

    elif sql_type == "DELETE":
        # DELETE FROM table WHERE condition
        m = re.match(
            r"DELETE\s+(?:FROM\s+)?(\w+)(?:\s+WHERE\s+(.*))?$",
            sql,
            re.IGNORECASE | re.DOTALL,
        )
        if m:
            table = m.group(1)
            where = m.group(2)
            if where and where.strip():
                return f"SELECT * FROM {table} WHERE {where} AND ROWNUM <= 10"
            else:
                # 没有 WHERE = 全表删除，极危险
                return f"SELECT COUNT(*) AS TOTAL_ROWS FROM {table}"
        return None

    return None


async def _confirm_write(token: str) -> list[TextContent]:
    op = _pending_ops.pop(token, None)
    if op is None:
        return [TextContent(type="text", text="ERROR: token 无效或已过期。请重新执行 preview_write 获取新令牌。")]

    elapsed = time.time() - op["timestamp"]
    if elapsed > _TOKEN_TTL:
        return [TextContent(
            type="text",
            text=f"ERROR: token 已过期（{elapsed:.0f} 秒 > {_TOKEN_TTL} 秒）。请重新执行 preview_write 获取新令牌。",
        )]

    sql = op["sql"]
    result = _java_proc.send({"cmd": "write", "sql": sql})
    if result.startswith("ERROR:"):
        return [TextContent(type="text", text=result)]

    try:
        parsed = json.loads(result)
        affected = parsed.get("affected_rows", 0)
        return [TextContent(
            type="text",
            text=f"执行成功！影响行数: {affected}\nSQL: {sql}",
        )]
    except json.JSONDecodeError:
        return [TextContent(type="text", text=result)]


async def _run_server():
    try:
        async with mcp.server.stdio.stdio_server() as (read_stream, write_stream):
            init_options = server.create_initialization_options()
            await server.run(read_stream, write_stream, init_options)
    finally:
        _java_proc.close()


def main():
    try:
        anyio.run(_run_server)
    except KeyboardInterrupt:
        _java_proc.close()


if __name__ == "__main__":
    main()
