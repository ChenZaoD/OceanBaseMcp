import java.sql.*;
import java.util.*;
import java.io.*;

/**
 * JDBC SQL 执行器 - 提供静态 API 方法供 CLI 和 MCPWorker 共同调用
 *
 * CLI 用法:
 *   java -cp .;oceanbase-client.jar QueryRunner <url> <user> <pass> <command> [args...]
 *
 * 命令:
 *   query                        - 从 stdin 读取 SQL 并执行 SELECT 查询
 *   tables                       - 列出所有表和视图
 *   schema <table_name>          - 获取指定表结构
 *   search_tables <keyword>      - 按关键词搜索表/视图
 *   indexes <table_name>         - 获取表的索引信息
 *   export_source <name> [type]  - 导出 PL/SQL 源码
 *   explain                      - 从 stdin 读取 SQL 并生成执行计划
 *   stats <table_name>           - 获取表的统计信息
 */
public class QueryRunner {

    public static final int MAX_ROWS = 1000;
    public static final int QUERY_TIMEOUT = 15; // 所有查询超时秒数
    public static final String[] BLOCKED_KEYWORDS = {
        "INSERT", "UPDATE", "DELETE", "DROP", "ALTER",
        "TRUNCATE", "MERGE", "GRANT", "REVOKE", "COMMIT",
        "ROLLBACK", "CREATE", "EXECUTE", "EXEC"
    };

    public static void main(String[] args) throws Exception {
        if (args.length < 4) {
            System.out.println("ERROR: Usage: QueryRunner <url> <user> <pass> <command> [args...]");
            System.exit(1);
        }

        String url = args[0];
        String user = args[1];
        String pass = args[2];
        String command = args[3];

        Connection conn = null;
        try {
            Class.forName("com.oceanbase.jdbc.Driver");
            Properties props = new Properties();
            props.setProperty("user", user);
            props.setProperty("password", pass);
            props.setProperty("useSSL", "false");
            props.setProperty("useUnicode", "true");
            props.setProperty("characterEncoding", "utf-8");
            conn = DriverManager.getConnection(url, props);

            String result;
            switch (command) {
                case "query": {
                    String sql = (args.length >= 5 && !args[4].isEmpty()) ? args[4] : readStdin();
                    QueryResult qr = executeQuery(conn, sql, MAX_ROWS);
                    result = qr.toJson();
                    break;
                }
                case "tables":
                    result = listTables(conn);
                    break;
                case "schema": {
                    if (args.length < 5) { System.out.println("ERROR: schema requires table name"); System.exit(1); }
                    result = getSchema(conn, args[4]);
                    break;
                }
                case "search_tables": {
                    if (args.length < 5) { System.out.println("ERROR: search_tables requires keyword"); System.exit(1); }
                    result = searchTables(conn, args[4]);
                    break;
                }
                case "indexes": {
                    if (args.length < 5) { System.out.println("ERROR: indexes requires table name"); System.exit(1); }
                    result = getIndexes(conn, args[4]);
                    break;
                }
                case "export_source": {
                    String objName = (args.length >= 5) ? args[4] : "";
                    String objType = (args.length >= 6) ? args[5] : "";
                    String objOwner = (args.length >= 7) ? args[6] : "";
                    result = exportSource(conn, objName, objType, objOwner);
                    break;
                }
                case "explain": {
                    String explainSql = readStdin();
                    result = getExplainPlan(conn, explainSql);
                    break;
                }
                case "stats": {
                    if (args.length < 5) { System.out.println("ERROR: stats requires table name"); System.exit(1); }
                    result = getTableStats(conn, args[4]);
                    break;
                }
                default:
                    System.out.println("ERROR: Unknown command: " + command);
                    System.exit(1);
                    return;
            }
            System.out.println(result);
        } catch (Exception e) {
            System.out.println("ERROR: " + e.getMessage());
            System.exit(1);
        } finally {
            if (conn != null) try { conn.close(); } catch (Exception ignored) {}
        }
    }

    // ── 共享 API 方法 ──────────────────────────────────────────

    /** 查询结果包装 */
    public static class QueryResult {
        public final String columns;
        public final String rows;
        public final int rowCount;
        public final boolean truncated;

        public QueryResult(String columns, String rows, int rowCount, boolean truncated) {
            this.columns = columns;
            this.rows = rows;
            this.rowCount = rowCount;
            this.truncated = truncated;
        }

        public String toJson() {
            return "{\"columns\":" + columns + ",\"row_count\":" + rowCount
                + ",\"truncated\":" + truncated + ",\"rows\":[" + rows + "]}";
        }
    }

    /** 执行 SELECT 查询 */
    public static QueryResult executeQuery(Connection conn, String sql, int maxRows) throws Exception {
        String upper = sql.trim().toUpperCase();
        if (!upper.startsWith("SELECT")) {
            throw new IllegalArgumentException("仅支持 SELECT 语句");
        }
        for (String kw : BLOCKED_KEYWORDS) {
            if (upper.contains(kw) && upper.matches(".*\\b" + kw + "\\b.*")) {
                throw new IllegalArgumentException("拒绝执行：仅允许 SELECT 查询，不允许写操作");
            }
        }

        Statement stmt = null;
        ResultSet rs = null;
        try {
            stmt = conn.createStatement();
            stmt.setFetchSize(maxRows);
            stmt.setQueryTimeout(QUERY_TIMEOUT);
            rs = stmt.executeQuery(sql);

            ResultSetMetaData meta = rs.getMetaData();
            int colCount = meta.getColumnCount();

            StringBuilder cols = new StringBuilder("[");
            for (int i = 1; i <= colCount; i++) {
                if (i > 1) cols.append(",");
                cols.append("\"").append(escapeJson(meta.getColumnLabel(i))).append("\"");
            }
            cols.append("]");

            List<String> rows = new ArrayList<>();
            int rowCount = 0;
            boolean truncated = false;
            while (rs.next()) {
                if (rowCount >= maxRows) {
                    truncated = true;
                    break;
                }
                StringBuilder row = new StringBuilder("[");
                for (int i = 1; i <= colCount; i++) {
                    if (i > 1) row.append(",");
                    Object val = rs.getObject(i);
                    if (val == null) {
                        row.append("null");
                    } else if (val instanceof Number || val instanceof Boolean) {
                        row.append(val);
                    } else {
                        row.append("\"").append(escapeJson(val.toString())).append("\"");
                    }
                }
                row.append("]");
                rows.add(row.toString());
                rowCount++;
            }
            return new QueryResult(cols.toString(), String.join(",", rows), rowCount, truncated);
        } finally {
            if (rs != null) try { rs.close(); } catch (Exception ignored) {}
            if (stmt != null) try { stmt.close(); } catch (Exception ignored) {}
        }
    }

    /** 执行写操作（INSERT/UPDATE/DELETE/CREATE 等） */
    public static String executeUpdate(Connection conn, String sql) throws Exception {
        String upper = sql.trim().toUpperCase();
        if (upper.startsWith("SELECT")) {
            throw new IllegalArgumentException("executeUpdate 不支持 SELECT 语句");
        }

        Statement stmt = null;
        try {
            stmt = conn.createStatement();
            stmt.setQueryTimeout(QUERY_TIMEOUT);
            int affected = stmt.executeUpdate(sql);
            return "{\"affected_rows\":" + affected + "}";
        } finally {
            if (stmt != null) try { stmt.close(); } catch (Exception ignored) {}
        }
    }

    /** 列出所有表和视图 */
    public static String listTables(Connection conn) throws Exception {
        DatabaseMetaData meta = conn.getMetaData();
        String schema = getSchemaName(meta);
        ResultSet tables = meta.getTables(null, schema, "%", new String[]{"TABLE", "VIEW"});
        List<String> result = new ArrayList<>();
        while (tables.next()) {
            result.add(tables.getString("TABLE_NAME") + " (" + tables.getString("TABLE_TYPE") + ")");
        }
        tables.close();
        return result.isEmpty() ? "(空) 当前用户下无表或视图" : String.join("\n", result);
    }

    /** 获取表结构 */
    public static String getSchema(Connection conn, String tableName) throws Exception {
        DatabaseMetaData meta = conn.getMetaData();
        String schema = getSchemaName(meta);
        ResultSet cols = meta.getColumns(null, schema, tableName.toUpperCase(), "%");
        List<String> result = new ArrayList<>();
        while (cols.next()) {
            String colName = cols.getString("COLUMN_NAME");
            String typeName = cols.getString("TYPE_NAME");
            int colSize = cols.getInt("COLUMN_SIZE");
            int decimalDigits = cols.getInt("DECIMAL_DIGITS");
            String nullable = cols.getInt("NULLABLE") == DatabaseMetaData.columnNullable ? "Y" : "N";
            String defaultValue = cols.getString("COLUMN_DEF");
            String details = colName + "|" + typeName + "(" + colSize + ")|" + nullable;
            if (decimalDigits > 0) {
                details = colName + "|" + typeName + "(" + colSize + "," + decimalDigits + ")|" + nullable;
            }
            if (defaultValue != null) {
                details += "|默认值:" + defaultValue;
            }
            result.add(details);
        }
        cols.close();
        return result.isEmpty() ? "表不存在: " + tableName : String.join("\n", result);
    }

    /** 搜索表 */
    public static String searchTables(Connection conn, String keyword) throws Exception {
        DatabaseMetaData meta = conn.getMetaData();
        String schema = getSchemaName(meta);
        ResultSet tables = meta.getTables(null, schema, "%" + keyword.toUpperCase() + "%", new String[]{"TABLE", "VIEW"});
        List<String> result = new ArrayList<>();
        while (tables.next()) {
            result.add(tables.getString("TABLE_NAME") + " (" + tables.getString("TABLE_TYPE") + ")");
        }
        tables.close();
        if (result.isEmpty()) {
            return "(空) 未找到匹配 \"" + keyword + "\" 的表或视图";
        }
        return "找到 " + result.size() + " 个匹配 \"" + keyword + "\" 的对象:\n" + String.join("\n", result);
    }

    /** 获取索引信息 */
    public static String getIndexes(Connection conn, String tableName) throws Exception {
        DatabaseMetaData meta = conn.getMetaData();
        String schema = getSchemaName(meta);
        ResultSet idxInfo = meta.getIndexInfo(null, schema, tableName.toUpperCase(), false, false);
        LinkedHashMap<String, List<String>> indexMap = new LinkedHashMap<>();
        LinkedHashMap<String, String> indexTypeMap = new LinkedHashMap<>();
        LinkedHashMap<String, String> indexUniqueMap = new LinkedHashMap<>();

        while (idxInfo.next()) {
            String idxName = idxInfo.getString("INDEX_NAME");
            if (idxName == null) continue;
            String colName = idxInfo.getString("COLUMN_NAME");
            short type = idxInfo.getShort("TYPE");
            boolean nonUnique = idxInfo.getBoolean("NON_UNIQUE");
            indexMap.computeIfAbsent(idxName, k -> new ArrayList<>()).add(colName != null ? colName : "?");
            String typeStr;
            switch (type) {
                case DatabaseMetaData.tableIndexClustered: typeStr = "CLUSTERED"; break;
                case DatabaseMetaData.tableIndexHashed:    typeStr = "HASHED"; break;
                case DatabaseMetaData.tableIndexOther:     typeStr = "BTREE"; break;
                default: typeStr = "OTHER";
            }
            indexTypeMap.put(idxName, typeStr);
            indexUniqueMap.put(idxName, nonUnique ? "N" : "Y");
        }
        idxInfo.close();

        if (indexMap.isEmpty()) return "表 " + tableName + " 无索引";
        List<String> result = new ArrayList<>();
        for (Map.Entry<String, List<String>> entry : indexMap.entrySet()) {
            result.add(entry.getKey() + "|" + indexTypeMap.get(entry.getKey())
                + "|UNIQUE=" + indexUniqueMap.get(entry.getKey())
                + "|(" + String.join(", ", entry.getValue()) + ")");
        }
        return "表 " + tableName + " 的索引 (" + indexMap.size() + " 个):\n" + String.join("\n", result);
    }

    /** 导出 PL/SQL 源码 */
    public static String exportSource(Connection conn, String objName, String objType, String objOwner) throws Exception {
        StringBuilder sql = new StringBuilder();
        sql.append("SELECT NAME, TYPE, LINE, TEXT FROM ALL_SOURCE WHERE 1=1");
        List<String> params = new ArrayList<>();

        if (!objOwner.isEmpty()) {
            sql.append(" AND OWNER = ?");
            params.add(objOwner.toUpperCase());
        } else {
            sql.append(" AND OWNER = ?");
            params.add(getSchemaName(conn.getMetaData()));
        }
        if (!objName.isEmpty()) {
            sql.append(" AND NAME = ?");
            params.add(objName.toUpperCase());
        }
        if (!objType.isEmpty()) {
            sql.append(" AND TYPE = ?");
            params.add(objType.toUpperCase());
        }
        sql.append(" ORDER BY NAME, TYPE, LINE");

        PreparedStatement ps = conn.prepareStatement(sql.toString());
        ps.setQueryTimeout(QUERY_TIMEOUT);
        for (int i = 0; i < params.size(); i++) ps.setString(i + 1, params.get(i));
        ResultSet rs = ps.executeQuery();

        LinkedHashMap<String, StringBuilder> sourceMap = new LinkedHashMap<>();
        LinkedHashMap<String, String> objInfo = new LinkedHashMap<>();
        int totalLines = 0;
        while (rs.next()) {
            String name = rs.getString("NAME");
            String type = rs.getString("TYPE");
            String text = rs.getString("TEXT");
            String key = name + "|" + type;
            sourceMap.computeIfAbsent(key, k -> new StringBuilder()).append(text != null ? text : "");
            objInfo.putIfAbsent(key, name + " (" + type + ")");
            totalLines++;
        }
        rs.close(); ps.close();

        if (sourceMap.isEmpty()) {
            String hint = objName.isEmpty() ? "" : ": " + objName;
            return "(空) 未找到 PL/SQL 源码" + hint;
        }

        // 用 JSON 格式返回，方便 Python 解析
        StringBuilder json = new StringBuilder();
        json.append("{\"count\":").append(sourceMap.size()).append(",\"total_lines\":").append(totalLines);
        json.append(",\"objects\":[");
        boolean first = true;
        for (Map.Entry<String, StringBuilder> entry : sourceMap.entrySet()) {
            if (!first) json.append(",");
            first = false;
            String[] parts = entry.getKey().split("\\|", 2);
            String source = entry.getValue().toString();
            json.append("{\"name\":\"").append(escapeJson(parts[0])).append("\"");
            json.append(",\"type\":\"").append(escapeJson(parts[1])).append("\"");
            json.append(",\"lines\":").append(parts[1].contains("BODY") ? source.split("\n", -1).length : 0);
            json.append(",\"source\":\"").append(escapeJson(source)).append("\"");
            json.append("}");
        }
        json.append("]}");
        return json.toString();
    }

    /** 获取执行计划 */
    public static String getExplainPlan(Connection conn, String sql) throws Exception {
        if (sql.isEmpty()) return "ERROR: SQL 不能为空";
        Statement stmt = null;
        ResultSet rs = null;
        try {
            stmt = conn.createStatement();
            stmt.setQueryTimeout(QUERY_TIMEOUT);
            rs = stmt.executeQuery("EXPLAIN " + sql);
            List<String> lines = new ArrayList<>();
            while (rs.next()) {
                String line = null;
                try { line = rs.getString("PLAN"); } catch (Exception ignored) {}
                if (line == null) { try { line = rs.getString("QUERY_PLAN"); } catch (Exception ignored) {} }
                if (line == null) line = rs.getString(1);
                if (line != null) lines.add(line);
            }
            return lines.isEmpty() ? "(空) 无法生成执行计划" : String.join("\n", lines);
        } finally {
            if (rs != null) try { rs.close(); } catch (Exception ignored) {}
            if (stmt != null) try { stmt.close(); } catch (Exception ignored) {}
        }
    }

    /** 获取表统计信息 */
    public static String getTableStats(Connection conn, String tableName) throws Exception {
        String schema = getSchemaName(conn.getMetaData());
        String tn = tableName.toUpperCase();
        List<String> result = new ArrayList<>();

        // 1. ALL_TABLES 统计信息（不使用 COUNT(*)，避免大表全表扫描）
        try {
            PreparedStatement ps = conn.prepareStatement(
                "SELECT NUM_ROWS, AVG_ROW_LEN, BLOCKS, LAST_ANALYZED FROM ALL_TABLES WHERE OWNER = ? AND TABLE_NAME = ?");
            ps.setQueryTimeout(QUERY_TIMEOUT);
            ps.setString(1, schema); ps.setString(2, tn);
            ResultSet rs = ps.executeQuery();
            if (rs.next()) {
                long numRows = rs.getLong("NUM_ROWS");
                long avgRowLen = rs.getLong("AVG_ROW_LEN");
                long blocks = rs.getLong("BLOCKS");
                Timestamp lastAnalyzed = rs.getTimestamp("LAST_ANALYZED");
                result.add("行数 (统计信息): " + formatNumber(numRows > 0 ? numRows : 0));
                result.add("平均行长度: " + (avgRowLen > 0 ? avgRowLen + " 字节" : "无"));
                result.add("块数: " + (blocks > 0 ? formatNumber(blocks) : "无"));
                result.add(lastAnalyzed != null ? "最后分析时间: " + lastAnalyzed.toString() : "最后分析时间: (未分析)");
            } else {
                result.add("统计信息: 未在 ALL_TABLES 中找到");
            }
            rs.close(); ps.close();
        } catch (Exception e) {
            result.add("统计信息查询失败: " + e.getMessage());
        }

        // 2. 实时行数（仅当表行数较少时执行，避免大表全表扫描）
        try {
            PreparedStatement ps = conn.prepareStatement(
                "SELECT NUM_ROWS FROM ALL_TABLES WHERE OWNER = ? AND TABLE_NAME = ?");
            ps.setQueryTimeout(QUERY_TIMEOUT);
            ps.setString(1, schema); ps.setString(2, tn);
            ResultSet rs = ps.executeQuery();
            long statsRows = 0;
            if (rs.next()) statsRows = rs.getLong("NUM_ROWS");
            rs.close(); ps.close();

            // 统计信息行数 < 10 万时，才执行实时 COUNT(*) 确认
            if (statsRows >= 0 && statsRows < 100000) {
                Statement stmt = conn.createStatement();
                stmt.setQueryTimeout(QUERY_TIMEOUT);
                try {
                    rs = stmt.executeQuery("SELECT COUNT(*) AS ROW_COUNT FROM " + tn);
                    if (rs.next()) result.add("行数 (实时): " + formatNumber(rs.getLong(1)));
                } catch (Exception e2) {
                    // 带引号再试一次（处理大小写敏感的表）
                    try {
                        rs = stmt.executeQuery("SELECT COUNT(*) AS ROW_COUNT FROM \"" + tn + "\"");
                        if (rs.next()) result.add("行数 (实时): " + formatNumber(rs.getLong(1)));
                    } catch (Exception e3) {
                        result.add("行数 (实时): 查询失败 (" + e3.getMessage() + ")");
                    }
                } finally {
                    if (rs != null) try { rs.close(); } catch (Exception ignored) {}
                }
                rs.close(); stmt.close();
            } else if (statsRows > 0) {
                result.add("行数 (实时): 大表跳过实时计数，以统计信息为准");
            }
        } catch (Exception e) {
            // 静默忽略，统计信息已经足够了
        }

        // 3. 列数
        try {
            DatabaseMetaData meta = conn.getMetaData();
            ResultSet rs = meta.getColumns(null, schema, tn, "%");
            int colCount = 0;
            while (rs.next()) colCount++;
            rs.close();
            result.add("列数: " + colCount);
        } catch (Exception e) {
            result.add("列数: 查询失败");
        }

        return "表 " + tableName + " 统计信息:\n" + String.join("\n", result);
    }

    // ── 工具方法 ──────────────────────────────────────────────

    static String readStdin() throws IOException {
        BufferedReader reader = new BufferedReader(new InputStreamReader(System.in, "UTF-8"));
        StringBuilder sb = new StringBuilder();
        char[] buf = new char[8192];
        int n;
        while ((n = reader.read(buf, 0, buf.length)) != -1) sb.append(buf, 0, n);
        return sb.toString().trim();
    }

    static String getSchemaName(DatabaseMetaData meta) throws Exception {
        return meta.getUserName().split("@")[0].toUpperCase();
    }

    static String escapeJson(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '\\': sb.append("\\\\"); break;
                case '"':  sb.append("\\\""); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                case '\b': sb.append("\\b"); break;
                case '\f': sb.append("\\f"); break;
                default:
                    if (c < 0x20 || c == 0x7F) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
            }
        }
        return sb.toString();
    }

    static String formatNumber(long n) {
        return String.format("%,d", n);
    }
}
