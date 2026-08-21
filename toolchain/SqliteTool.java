import java.sql.*;

/**
 * Tiny sqlite tool used for the HCUnlock build/dev workflow.
 *   dump   <db>                             - print schema and all rows of every table
 *   add    <db> <pkg> <apkPath> [userId]    - insert module row into `modules` table
 *   enable <db> <pkg> <scopePkg> [userId]   - insert modules_state(enabled=1) + scope rows
 *
 * Run with:  jbang --deps org.xerial:sqlite-jdbc:3.46.1.3 SqliteTool.java ...
 */
public class SqliteTool {

    public static void main(String[] args) throws Exception {
        if (args.length < 2) {
            System.err.println("usage: dump <db> | add <db> <pkg> <apkPath> [userId] | enable <db> <pkg> <scopePkg> [userId]");
            System.exit(2);
        }
        String op = args[0];
        String db = args[1];
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + db)) {
            if (op.equals("dump")) {
                dump(c);
            } else if (op.equals("add")) {
                add(c, args[2], args[3], args.length > 4 ? Integer.parseInt(args[4]) : 0);
            } else if (op.equals("enable")) {
                enable(c, args[2], args[3], args.length > 4 ? Integer.parseInt(args[4]) : 0);
            } else {
                System.err.println("unknown op " + op);
                System.exit(2);
            }
        }
    }

    static void dump(Connection c) throws Exception {
        try (Statement s = c.createStatement()) {
            try (ResultSet rs = s.executeQuery(
                    "SELECT name, sql FROM sqlite_master WHERE type IN ('table','index') ORDER BY name")) {
                while (rs.next()) {
                    System.out.println("== " + rs.getString(1) + " ==\n" + rs.getString(2));
                }
            }
            try (ResultSet rs = s.executeQuery(
                    "SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%'")) {
                while (rs.next()) {
                    String t = rs.getString(1);
                    try (Statement s2 = c.createStatement();
                         ResultSet rows = s2.executeQuery("SELECT * FROM \"" + t + "\"")) {
                        ResultSetMetaData md = rows.getMetaData();
                        int n = md.getColumnCount();
                        StringBuilder hdr = new StringBuilder();
                        for (int i = 1; i <= n; i++) {
                            if (i > 1) hdr.append(" | ");
                            hdr.append(md.getColumnName(i)).append(":").append(md.getColumnTypeName(i));
                        }
                        System.out.println("-- table " + t + " cols: " + hdr);
                        int count = 0;
                        while (rows.next()) {
                            StringBuilder line = new StringBuilder();
                            for (int i = 1; i <= n; i++) {
                                if (i > 1) line.append(" | ");
                                line.append(String.valueOf(rows.getObject(i)));
                            }
                            System.out.println("  " + line);
                            count++;
                        }
                        System.out.println("-- rows: " + count);
                    }
                }
            }
        }
    }

    static void add(Connection c, String pkg, String apkPath, int userId) throws Exception {
        try (Statement s = c.createStatement();
             ResultSet rs = s.executeQuery(
                     "SELECT sql FROM sqlite_master WHERE type='table' AND name='modules'")) {
            if (!rs.next()) {
                System.err.println("no `modules` table in db");
                System.exit(2);
            }
        }
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO modules(package_name, apk_path, enabled, user_id) VALUES(?,?,1,?)")) {
            ps.setString(1, pkg);
            ps.setString(2, apkPath);
            ps.setInt(3, userId);
            ps.executeUpdate();
        }
        System.out.println("INSERTED module: " + pkg);
    }

    static void enable(Connection c, String pkg, String scopePkg, int userId) throws Exception {
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT OR IGNORE INTO modules_state(module_pkg_name, user_id, enabled, scope_request_blocked) VALUES(?,?,1,0)")) {
            ps.setString(1, pkg);
            ps.setInt(2, userId);
            ps.executeUpdate();
        }
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT OR IGNORE INTO scope(module_pkg_name, app_pkg_name, user_id) VALUES(?,?,?)")) {
            ps.setString(1, pkg);
            ps.setString(2, scopePkg);
            ps.setInt(3, userId);
            ps.executeUpdate();
        }
        System.out.println("ENABLED module " + pkg + " for scope " + scopePkg + " (user " + userId + ")");
    }
}