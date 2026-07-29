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
    }

    /** 关闭连接 */
    public void close() {
        if (conn != null) try { conn.close(); } catch (Exception ignored) {}
    }

    /** 处理命令 */
    public String handleCommand(String jsonCmd) {
        try {
            // 简易 JSON 解析（避免引入第三方库）
            Map<String, String> params = parseSimpleJson(jsonCmd);
            String cmd = params.get("cmd");
            if (cmd == null) return "ERROR: 缺少 cmd 字段";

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
                    return qr.toJson();
                }

                case "tables":
                    return QueryRunner.listTables(conn);

                case "schema": {
                    String tn = params.get("table_name");
                    if (tn == null || tn.isEmpty()) return "ERROR: 缺少 table_name 字段";
                    return QueryRunner.getSchema(conn, tn);
                }

                case "search_tables": {
                    String kw = params.get("keyword");
                    if (kw == null || kw.isEmpty()) return "ERROR: 缺少 keyword 字段";
                    return QueryRunner.searchTables(conn, kw);
                }

                case "indexes": {
                    String tn = params.get("table_name");
                    if (tn == null || tn.isEmpty()) return "ERROR: 缺少 table_name 字段";
                    return QueryRunner.getIndexes(conn, tn);
                }

                case "export_source": {
                    String name = params.getOrDefault("name", "");
                    String type = params.getOrDefault("type", "");
                    String owner = params.getOrDefault("owner", "");
                    return QueryRunner.exportSource(conn, name, type, owner);
                }

                case "explain": {
                    String sql = params.get("sql");
                    if (sql == null || sql.isEmpty()) return "ERROR: 缺少 sql 字段";
                    return QueryRunner.getExplainPlan(conn, sql);
                }

                case "stats": {
                    String tn = params.get("table_name");
                    if (tn == null || tn.isEmpty()) return "ERROR: 缺少 table_name 字段";
                    return QueryRunner.getTableStats(conn, tn);
                }

                default:
                    return "ERROR: 未知命令: " + cmd;
            }
        } catch (IllegalArgumentException e) {
            return "ERROR: " + e.getMessage();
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
                if (json.charAt(i) == '\\') { i++; if (i < json.length()) key.append(json.charAt(i)); }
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
                    if (json.charAt(i) == '\\') { i++; if (i < json.length()) value.append(json.charAt(i)); }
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
