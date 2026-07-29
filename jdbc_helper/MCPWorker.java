import java.sql.*;
import java.util.*;
import java.io.*;

/**
 * MCP Worker - 长进程模式
 *
 * 通过 stdin/stdout 与 Python 通信，保持数据库长连接，避免反复 JVM 冷启动。
 *
 * 协议:
 *   请求: 一行 JSON, 以换行结尾
 *   响应: 多行文本, 以 "---END---" 结尾
 *
 * 请求格式:
 *   {"cmd":"query","sql":"SELECT...","max_rows":1000}
 *   {"cmd":"tables"}
 *   {"cmd":"schema","table_name":"AA01"}
 *   {"cmd":"search_tables","keyword":"AC01"}
 *   {"cmd":"indexes","table_name":"AE02"}
 *   {"cmd":"export_source","name":"PKG_X","type":"PACKAGE BODY","owner":"GIOISX"}
 *   {"cmd":"explain","sql":"SELECT..."}
 *   {"cmd":"stats","table_name":"AA01"}
 *   {"cmd":"ping"}
 *   {"cmd":"close"}
 */
public class MCPWorker {

    private Connection conn;
    private final String url, user, pass;
    private long lastQueryTime = 0;
    private static final long RECONNECT_INTERVAL = 10 * 60 * 1000L; // 10 分钟重建连接

    public MCPWorker(String url, String user, String pass) {
        this.url = url;
        this.user = user;
        this.pass = pass;
    }

    /** 初始化连接 */
    public void connect() throws Exception {
        Class.forName("com.oceanbase.jdbc.Driver");
        Properties props = new Properties();
        props.setProperty("user", user);
        props.setProperty("password", pass);
        props.setProperty("useSSL", "false");
        props.setProperty("useUnicode", "true");
        props.setProperty("characterEncoding", "utf-8");
        conn = DriverManager.getConnection(url, props);
        // 确保每次查询后自动提交/回滚事务，避免事务快照累积
        conn.setAutoCommit(true);
        // 使用读已提交隔离级别，减少快照开销
        conn.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
    }

    /** 关闭连接 */
    public void close() {
        if (conn != null) try { conn.close(); } catch (Exception ignored) {}
    }

    /** 定期重建连接，防止长时间运行后连接变"脏" */
    private void maybeReconnect() {
        long now = System.currentTimeMillis();
        if (lastQueryTime > 0 && (now - lastQueryTime) < RECONNECT_INTERVAL) return;

        try {
            // 先发一个快速 ping 测试连接是否健康
            Statement stmt = conn.createStatement();
            stmt.setQueryTimeout(3);
            stmt.executeQuery("SELECT 1 FROM DUAL").close();
            stmt.close();
            lastQueryTime = now;
        } catch (Exception e) {
            // 连接已不可用，重建
            try { conn.close(); } catch (Exception ignored) {}
            try {
                connect();
                lastQueryTime = System.currentTimeMillis();
            } catch (Exception ignored) {
                // 重建失败，等下次请求再试
            }
        }
    }

    /** 处理命令 */
    public String handleCommand(String jsonCmd) {
        try {
            // 定期重建连接，防止长时间运行后连接变"脏"
            maybeReconnect();

            // 简易 JSON 解析（避免引入第三方库）
            Map<String, String> params = parseSimpleJson(jsonCmd);
            String cmd = params.get("cmd");
            if (cmd == null) return "ERROR: 缺少 cmd 字段";

            String result;
            switch (cmd) {
                case "ping":
                    return "pong";

                case "close":
                    close();
                    return "closed";

                case "query": {
                    String sql = params.get("sql");
                    if (sql == null || sql.isEmpty()) return "ERROR: 缺少 sql 字段";
                    int maxRows = parseInt(params.get("max_rows"), QueryRunner.MAX_ROWS);
                    QueryRunner.QueryResult qr = QueryRunner.executeQuery(conn, sql, maxRows);
                    result = qr.toJson();
                    break;
                }

                case "tables":
                    result = QueryRunner.listTables(conn);
                    break;

                case "schema": {
                    String tn = params.get("table_name");
                    if (tn == null || tn.isEmpty()) return "ERROR: 缺少 table_name 字段";
                    result = QueryRunner.getSchema(conn, tn);
                    break;
                }

                case "search_tables": {
                    String kw = params.get("keyword");
                    if (kw == null || kw.isEmpty()) return "ERROR: 缺少 keyword 字段";
                    result = QueryRunner.searchTables(conn, kw);
                    break;
                }

                case "indexes": {
                    String tn = params.get("table_name");
                    if (tn == null || tn.isEmpty()) return "ERROR: 缺少 table_name 字段";
                    result = QueryRunner.getIndexes(conn, tn);
                    break;
                }

                case "export_source": {
                    String name = params.getOrDefault("name", "");
                    String type = params.getOrDefault("type", "");
                    String owner = params.getOrDefault("owner", "");
                    result = QueryRunner.exportSource(conn, name, type, owner);
                    break;
                }

                case "explain": {
                    String sql = params.get("sql");
                    if (sql == null || sql.isEmpty()) return "ERROR: 缺少 sql 字段";
                    result = QueryRunner.getExplainPlan(conn, sql);
                    break;
                }

                case "stats": {
                    String tn = params.get("table_name");
                    if (tn == null || tn.isEmpty()) return "ERROR: 缺少 table_name 字段";
                    result = QueryRunner.getTableStats(conn, tn);
                    break;
                }

                case "write": {
                    String sql = params.get("sql");
                    if (sql == null || sql.isEmpty()) return "ERROR: 缺少 sql 字段";
                    result = QueryRunner.executeUpdate(conn, sql);
                    break;
                }

                default:
                    return "ERROR: 未知命令: " + cmd;
            }

            lastQueryTime = System.currentTimeMillis();
            return result;
        } catch (IllegalArgumentException e) {
            return "ERROR: " + e.getMessage();
        } catch (SQLException e) {
            // SQL 执行错误（语法错误、表不存在等），直接返回不重试
            String msg = e.getMessage();
            if (msg != null && msg.contains("\n")) msg = msg.substring(0, msg.indexOf("\n"));
            return "ERROR: SQL 执行失败: " + (msg != null ? msg : "未知错误");
        } catch (Exception e) {
            // 连接可能断开，尝试重连一次
            if (conn != null) {
                try {
                    conn.close();
                } catch (Exception ignored) {}
                try {
                    connect();
                    return handleCommand(jsonCmd);
                } catch (Exception e2) {
                    return "ERROR: " + e2.getMessage();
                }
            }
            return "ERROR: " + e.getMessage();
        }
    }

    /** 简易 JSON 解析 */
    private Map<String, String> parseSimpleJson(String json) {
        Map<String, String> map = new LinkedHashMap<>();
        json = json.trim();
        if (!json.startsWith("{") || !json.endsWith("}")) return map;
        json = json.substring(1, json.length() - 1).trim();

        // 逐字段解析，处理带转义的字符串值
        int i = 0;
        while (i < json.length()) {
            // 跳过逗号和空白
            while (i < json.length() && (json.charAt(i) == ',' || json.charAt(i) == ' ' || json.charAt(i) == '\t' || json.charAt(i) == '\n' || json.charAt(i) == '\r')) i++;
            if (i >= json.length()) break;

            // 解析 key
            if (json.charAt(i) != '"') break;
            i++;
            StringBuilder key = new StringBuilder();
            while (i < json.length() && json.charAt(i) != '"') {
                if (json.charAt(i) == '\\') { i++; if (i < json.length()) key.append(unescapeJson(json.charAt(i))); }
                else key.append(json.charAt(i));
                i++;
            }
            if (i >= json.length()) break;
            i++; // 跳过 closing "

            // 跳过 :
            while (i < json.length() && json.charAt(i) != ':') i++;
            if (i >= json.length()) break;
            i++; // 跳过 :
            while (i < json.length() && (json.charAt(i) == ' ' || json.charAt(i) == '\t' || json.charAt(i) == '\n' || json.charAt(i) == '\r')) i++;
            if (i >= json.length()) break;

            // 解析 value
            if (json.charAt(i) == '"') {
                i++; // 跳过 opening "
                StringBuilder value = new StringBuilder();
                while (i < json.length() && json.charAt(i) != '"') {
                    if (json.charAt(i) == '\\') { i++; if (i < json.length()) value.append(unescapeJson(json.charAt(i))); }
                    else value.append(json.charAt(i));
                    i++;
                }
                if (i < json.length()) i++; // 跳过 closing "
                map.put(key.toString(), value.toString());
            } else {
                // 非字符串值 (数字, true/false, null)
                StringBuilder value = new StringBuilder();
                while (i < json.length() && json.charAt(i) != ',' && json.charAt(i) != '}' && json.charAt(i) != ' ' && json.charAt(i) != '\t') {
                    value.append(json.charAt(i));
                    i++;
                }
                map.put(key.toString(), value.toString());
            }
        }
        return map;
    }

    private char unescapeJson(char c) {
        switch (c) {
            case 'n':  return '\n';
            case 't':  return '\t';
            case 'r':  return '\r';
            case 'b':  return '\b';
            case 'f':  return '\f';
            case '/':  return '/';
            default:   return c; // 包括 '"', '\\' 保持原样
        }
    }

    private int parseInt(String s, int defaultVal) {
        if (s == null || s.isEmpty()) return defaultVal;
        try { return Integer.parseInt(s); } catch (NumberFormatException e) { return defaultVal; }
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 3) {
            System.out.println("ERROR: Usage: MCPWorker <url> <user> <pass>");
            System.out.println("---END---");
            System.exit(1);
        }

        MCPWorker worker = new MCPWorker(args[0], args[1], args[2]);
        worker.connect();

        BufferedReader reader = new BufferedReader(new InputStreamReader(System.in, "UTF-8"));
        String line;
        while ((line = reader.readLine()) != null) {
            line = line.trim();
            if (line.isEmpty()) continue;

            String result = worker.handleCommand(line);
            System.out.println(result);
            System.out.println("---END---");
            System.out.flush();

            if (result.equals("closed")) break;
        }

        worker.close();
    }
}
