import com.mongodb.client.*;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.ReplaceOptions;
import org.bson.Document;
import org.bson.types.Decimal128;

import java.math.BigDecimal;
import java.net.URI;
import java.net.http.*;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.*;

public class Loader {
    static final HttpClient HTTP = HttpClient.newHttpClient();

    public static void main(String[] args) throws Exception {
        String token = accessToken();
        try (MongoClient client = MongoClients.create("mongodb://127.0.0.1:27017")) {
            MongoDatabase db = client.getDatabase("nimbudesk");
            // Watermark: where the last successful run started.
            MongoCollection<Document> state = db.getCollection("sync_state");
            Document last = state.find(Filters.eq("_id", "zoho")).first();
            String since = last == null ? null : last.getString("since");
            // 5 minutes of overlap covers clock differences; upserts make repeats harmless.
            String next = OffsetDateTime.now(ZoneId.of("Asia/Kolkata"))
                    .minusMinutes(5).truncatedTo(ChronoUnit.SECONDS).toString();
            System.out.println(since == null ? "Full load" : "Changes since " + since);

            load(db, token, since, "Accounts", "companies",
                 "Account_Name,Website,Billing_City,Description,Modified_Time");
            load(db, token, since, "Contacts", "contacts",
                 "First_Name,Last_Name,Email,Phone,Account_Name,Description,Modified_Time");
            load(db, token, since, "Deals", "deals",
                 "Deal_Name,Stage,Amount,Closing_Date,Account_Name,Contact_Name,Description,Modified_Time");
            // Saved only if all three modules loaded without errors.
            state.replaceOne(Filters.eq("_id", "zoho"),
                    new Document("_id", "zoho").append("since", next),
                    new ReplaceOptions().upsert(true));
            reconcile(db);
        }
    }

    // A refresh token buys a new one-hour access token.
    static String accessToken() throws Exception {
        String body = "grant_type=refresh_token"
                + "&client_id=" + env("ZOHO_CLIENT_ID")
                + "&client_secret=" + env("ZOHO_CLIENT_SECRET")
                + "&refresh_token=" + env("ZOHO_REFRESH_TOKEN");
        HttpRequest req = HttpRequest.newBuilder(URI.create("https://accounts.zoho.in/oauth/v2/token"))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        Document res = Document.parse(HTTP.send(req, HttpResponse.BodyHandlers.ofString()).body());
        String token = res.getString("access_token");
        if (token == null) throw new IllegalStateException("Token error: " + res.getString("error"));
        return token;
    }

    static String env(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) throw new IllegalStateException("Set " + name);
        return value.trim();
    }

    // Extract one page, transform it, load it, repeat. O(n) for n records.
    static void load(MongoDatabase db, String token, String since, String module, String collection, String fields)
            throws Exception {
        MongoCollection<Document> target = db.getCollection(collection);
        String pageToken = null;
        int total = 0;
        do {
            String url = "https://www.zohoapis.in/crm/v8/" + module + "?fields=" + fields + "&per_page=25"
                    + (pageToken == null ? "" : "&page_token=" + pageToken);
            HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url))
                    .header("Authorization", "Zoho-oauthtoken " + token);
            if (since != null) builder.header("If-Modified-Since", since);
            HttpRequest req = builder.build();
            HttpResponse<String> res = HTTP.send(req, HttpResponse.BodyHandlers.ofString());
            if (res.statusCode() == 204 || res.statusCode() == 304) break; // nothing to fetch
            if (res.statusCode() != 200) throw new IllegalStateException(module + ": " + res.body());

            Document page = Document.parse(res.body());
            for (Document source : page.getList("data", Document.class)) {
                Document doc = transform(source);
                // Upsert by Zoho ID: running again updates instead of duplicating.
                target.replaceOne(Filters.eq("_id", doc.get("_id")), doc,
                        new ReplaceOptions().upsert(true));
                total++;
            }
            Document info = page.get("info", Document.class);
            pageToken = info.getBoolean("more_records") ? info.getString("next_page_token") : null;
        } while (pageToken != null);
        System.out.println(module + " loaded: " + total);
    }

    static Document transform(Document source) {
        Document out = new Document("_id", source.getString("id"));
        for (Map.Entry<String, Object> e : source.entrySet()) {
            String key = e.getKey();
            Object value = e.getValue();
            if (key.equals("id") || key.startsWith("$")) continue;

            if (key.equals("Account_Name") && !(value instanceof String)) {
                out.append("company_id", refId(value));       // reference (contacts, deals)
            } else if (key.equals("Account_Name")) {
                out.append("name", value);                    // the company's own name
            } else if (key.equals("Contact_Name")) {
                out.append("contact_id", refId(value));       // reference
            } else if (key.equals("Amount") && value != null) {
                out.append("amount", new Decimal128(new BigDecimal(value.toString())));
            } else if (key.equals("Closing_Date") && value != null) {
                out.append("closing_date", LocalDate.parse((String) value));
            } else if (key.equals("Modified_Time") && value != null) {
                out.append("modified_time", Date.from(OffsetDateTime.parse((String) value).toInstant()));
            } else {
                out.append(key.toLowerCase(), value);
            }
        }
        return out;
    }

    static String refId(Object value) {
        return value instanceof Document d ? d.getString("id") : null;
    }

    static void reconcile(MongoDatabase db) {
        Set<String> companies = ids(db, "companies");
        Set<String> contacts = ids(db, "contacts");
        BigDecimal sum = BigDecimal.ZERO, won = BigDecimal.ZERO;
        int brokenLinks = 0, deals = 0;

        for (Document c : db.getCollection("contacts").find()) {
            if (!companies.contains(c.getString("company_id"))) brokenLinks++;
        }
        for (Document d : db.getCollection("deals").find()) {
            deals++;
            if (!companies.contains(d.getString("company_id"))) brokenLinks++;
            if (!contacts.contains(d.getString("contact_id"))) brokenLinks++;
            Decimal128 amount = d.get("amount", Decimal128.class);
            if (amount == null) continue;
            sum = sum.add(amount.bigDecimalValue());
            if ("Closed Won".equals(d.getString("stage"))) won = won.add(amount.bigDecimalValue());
        }
        System.out.println("In MongoDB: " + companies.size() + " companies, " + contacts.size()
                + " contacts, " + deals + " deals");
        System.out.println("Deal total: " + sum.toPlainString() + " | Closed Won: " + won.toPlainString());
        System.out.println("Broken links: " + brokenLinks);
    }

    static Set<String> ids(MongoDatabase db, String collection) {
        Set<String> ids = new HashSet<>();
        for (Document d : db.getCollection(collection).find()) ids.add(d.getString("_id"));
        return ids;
    }
}