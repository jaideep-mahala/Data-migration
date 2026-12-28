import com.mongodb.client.*;
import org.bson.Document;
import org.bson.types.Decimal128;

import java.math.BigDecimal;
import java.sql.*;
import java.time.ZoneOffset;
import java.util.Date;

public class Migrator {
    public static void main(String[] args) throws Exception {
        String password = System.getenv("PGPASS");
        if (password == null) throw new IllegalStateException("Set PGPASS");

        try (MongoClient mongo = MongoClients.create("mongodb://127.0.0.1:27017");
             Connection pg = DriverManager.getConnection(
                     "jdbc:postgresql://127.0.0.1:5433/nimbudesk", "postgres", password)) {
            MongoDatabase db = mongo.getDatabase("nimbudesk");
            pg.setAutoCommit(false); // one transaction: all rows or none

            try {
                // Parents before children, or the foreign keys fail.
                copy(db, pg, "companies",
                        "name", "website", "billing_city", "description", "modified_time");
                copy(db, pg, "contacts",
                        "company_id", "first_name", "last_name", "email", "phone",
                        "description", "modified_time");
                copy(db, pg, "deals",
                        "company_id", "contact_id", "deal_name", "stage", "amount",
                        "closing_date", "description", "modified_time");
                pg.commit();
            } catch (Exception e) {
                pg.rollback();
                throw e;
            }
            checkTotals(db, pg);
        }
    }

    static void copy(MongoDatabase db, Connection pg, String table, String... columns)
            throws SQLException {
        StringBuilder names = new StringBuilder("id");
        StringBuilder marks = new StringBuilder("?");
        StringBuilder updates = new StringBuilder();
        for (String c : columns) {
            names.append(", ").append(c);
            marks.append(", ?");
            if (updates.length() > 0) updates.append(", ");
            updates.append(c).append(" = EXCLUDED.").append(c);
        }
        // Upsert: running again updates rows instead of duplicating them.
        String sql = "INSERT INTO " + table + " (" + names + ") VALUES (" + marks + ")"
                + " ON CONFLICT (id) DO UPDATE SET " + updates;

        int count = 0;
        try (PreparedStatement st = pg.prepareStatement(sql)) {
            for (Document doc : db.getCollection(table).find()) {
                st.setObject(1, doc.getString("_id"));
                for (int i = 0; i < columns.length; i++) {
                    st.setObject(i + 2, convert(columns[i], doc.get(columns[i])));
                }
                st.executeUpdate();
                count++;
            }
        }
        System.out.println(table + " copied: " + count);
    }

    // MongoDB types -> types PostgreSQL understands.
    static Object convert(String column, Object value) {
        if (value instanceof Decimal128 d) return d.bigDecimalValue();
        if (value instanceof Date date) {
            var utc = date.toInstant().atOffset(ZoneOffset.UTC);
            return column.equals("closing_date") ? utc.toLocalDate() : utc;
        }
        return value;
    }

    static void checkTotals(MongoDatabase db, Connection pg) throws SQLException {
        BigDecimal mongoSum = BigDecimal.ZERO;
        for (Document d : db.getCollection("deals").find()) {
            Decimal128 amount = d.get("amount", Decimal128.class);
            if (amount != null) mongoSum = mongoSum.add(amount.bigDecimalValue());
        }
        try (Statement st = pg.createStatement();
             ResultSet rs = st.executeQuery("SELECT COALESCE(SUM(amount), 0) FROM deals")) {
            rs.next();
            BigDecimal pgSum = rs.getBigDecimal(1);
            System.out.println("Deal total - MongoDB: " + mongoSum.toPlainString()
                    + " | PostgreSQL: " + pgSum.toPlainString()
                    + (mongoSum.compareTo(pgSum) == 0 ? " | MATCH" : " | MISMATCH"));
        }
    }
}