# Nimbu Loader Migration

This project migrates CRM data from **Zoho CRM** into **MongoDB** and then
copies the normalized records into **PostgreSQL**.

The migration pipeline is:

```text
Zoho CRM Accounts, Contacts, and Deals
                |
                | Zoho OAuth and CRM REST API
                v
MongoDB database: nimbudesk
  collections: companies, contacts, deals, sync_state
                |
                | Transactional upsert
                v
Local PostgreSQL database: nimbudesk
  tables: companies, contacts, deals
                |
                | pg_dump / pg_restore
                v
Neon cloud PostgreSQL database: nimbudesk
  tables: companies, contacts, deals
```

MongoDB is the intermediate migration store. PostgreSQL is the first durable
target, and Neon PostgreSQL is the cloud production target.

## What is migrated

| Zoho module | MongoDB collection | PostgreSQL table | Required/primary identifiers |
|---|---|---|---|
| Accounts | `companies` | `companies` | Zoho Account ID stored as `_id` / `id` |
| Contacts | `contacts` | `contacts` | Zoho Contact ID; `company_id` points to an Account |
| Deals | `deals` | `deals` | Zoho Deal ID; `company_id` and `contact_id` point to parent records |

The `sync_state` MongoDB collection stores the Zoho loader watermark. Its
`zoho` document contains the `_id: "zoho"` and `since` fields.

### Field mapping

| Zoho field | MongoDB field | PostgreSQL column |
|---|---|---|
| `id` | `_id` | `id` |
| `Account_Name` on an Account | `name` | `name` |
| `Account_Name` on a Contact or Deal | `company_id` | `company_id` |
| `Contact_Name` on a Deal | `contact_id` | `contact_id` |
| `First_Name` | `first_name` | `first_name` |
| `Last_Name` | `last_name` | `last_name` |
| `Email` | `email` | `email` |
| `Phone` | `phone` | `phone` |
| `Deal_Name` | `deal_name` | `deal_name` |
| `Stage` | `stage` | `stage` |
| `Amount` | `amount` as BSON `Decimal128` | `amount NUMERIC(12,2)` |
| `Closing_Date` | `closing_date` as a UTC date | `closing_date DATE` |
| `Modified_Time` | `modified_time` as UTC `Date` | `modified_time TIMESTAMPTZ` |
| `Website` | `website` | `website` |
| `Billing_City` | `billing_city` | `billing_city` |
| `Description` | `description` | `description` |

## Project layout

- `src/main/java/Loader.java` - loads Zoho CRM data into MongoDB.
- `src/main/java/Migrator.java` - copies MongoDB collections into PostgreSQL.
- `pom.xml` - Java dependencies and the default `Loader` entry point.
- `pom-crm-to-mongo.xml` - MongoDB-only Maven profile for the Zoho loader.
- `python/loader.py` - Python implementation of the Zoho-to-MongoDB loader.
- `python/requirements.txt` - Python loader dependencies.
- `python/README.md` - short Python-specific usage notes.
- `schema.sql` - PostgreSQL target schema.
- `nimbu.dump` - PostgreSQL custom-format database dump containing the local
  target database schema and data.
- `target/` - generated Maven class files and build output.

## Prerequisites

### Services

- MongoDB running on `127.0.0.1:27017`
- PostgreSQL running on `127.0.0.1:5433`
- A PostgreSQL database named `nimbudesk`
- Network access to the India Zoho OAuth and CRM endpoints

The applications use fixed local service addresses:

- MongoDB: `mongodb://127.0.0.1:27017`
- PostgreSQL: `jdbc:postgresql://127.0.0.1:5433/nimbudesk`
- PostgreSQL user: `postgres`

### Java loader

- JDK 17 or newer
- Maven

The Maven configuration builds Java 17 bytecode and includes:

- MongoDB Sync Driver `5.2.1`
- PostgreSQL JDBC Driver `42.7.4`
- Exec Maven Plugin `3.5.0`

### Python loader

- Python 3.10 or newer
- PyMongo `>=4.6,<5`

```bash
python -m pip install -r python/requirements.txt
```

## Zoho credentials

Create or obtain an India-region Zoho OAuth refresh token for the CRM account.
The loader uses:

- `https://accounts.zoho.in/oauth/v2/token`
- `https://www.zohoapis.in/crm/v8`

Set these environment variables before running the loader:

```bash
export ZOHO_CLIENT_ID="<zoho-client-id>"
export ZOHO_CLIENT_SECRET="<zoho-client-secret>"
export ZOHO_REFRESH_TOKEN="<zoho-refresh-token>"
```

On Windows PowerShell:

```powershell
$env:ZOHO_CLIENT_ID="<zoho-client-id>"
$env:ZOHO_CLIENT_SECRET="<zoho-client-secret>"
$env:ZOHO_REFRESH_TOKEN="<zoho-refresh-token>"
```

These values are secrets. Do not commit them to source control or put them in
the POM files.

The Java and Python loaders use the refresh token to obtain a one-hour access
token. The access token is not stored.

## PostgreSQL setup

Choose one of the following methods.

### Option A: restore the project dump

`nimbu.dump` is a PostgreSQL custom-format dump generated for the
`nimbudesk` database and uses PostgreSQL 17 dump format.

To create and restore it on a PostgreSQL server listening on port `5433`:

```bash
createdb --host=127.0.0.1 --port=5433 --username=postgres nimbudesk
pg_restore \
  --host=127.0.0.1 \
  --port=5433 \
  --username=postgres \
  --dbname=nimbudesk \
  --no-owner \
  nimbu.dump
```

If a database dump needs to be restored with database creation enabled:

```bash
PGPASSWORD="<postgres-password>" pg_restore \
  --host=127.0.0.1 \
  --port=5433 \
  --username=postgres \
  --dbname=postgres \
  --create \
  --clean \
  --if-exists \
  --no-owner \
  nimbu.dump
```

Password handling varies by environment. PostgreSQL tools support
`PGPASSWORD`; the Java migrator separately expects `PGPASS`.

### Option B: create an empty target schema

Use `schema.sql` when the PostgreSQL database should be created without
restoring the sample data in `nimbu.dump`:

```bash
psql --host=127.0.0.1 --port=5433 --username=postgres \
  --dbname=nimbudesk --file=schema.sql
```

The schema creates:

- `companies(id PRIMARY KEY, ...)`
- `contacts(id PRIMARY KEY, company_id REFERENCES companies(id), ...)`
- `deals(id PRIMARY KEY, company_id REFERENCES companies(id),
  contact_id REFERENCES contacts(id), ...)`

The schema includes uniqueness for contact email and a non-negative constraint
for deal amounts.

## Migrating PostgreSQL to Neon

Neon is the cloud PostgreSQL target for the migration. This section covers
creating a Neon account and project, securing a database connection, backing up
the local `nimbudesk` database, restoring it into Neon, and verifying the
cloud copy.

### 1. Create a Neon account

1. Open <https://console.neon.tech> and sign up or sign in.
2. Create or select an organization if Neon asks for one.
3. Create a project and provide a project name, for example `nimbu-loader`.
4. Select a region close to the application's deployment region.
5. Choose PostgreSQL 17 to match the source dump and the project's PostgreSQL
   tooling.
6. Neon creates a default database and role. Keep the role and password safe.

Neon may create a database with a name such as `neondb` instead of
`nimbudesk`. The database name can match the source, but it is not required.
Before restoring, create a target database named `nimbudesk` or record the
actual target database name.

To create `nimbudesk` in the Neon Console:

1. Open the Neon project.
2. Open **Branches** and select the `main` branch.
3. Open **Databases**.
4. Select **Create database**.
5. Enter `nimbudesk` as the database name.
6. Select an owner role that is allowed to restore database objects.

Neon roles created in the console are members of the `neon_superuser` role.
They can own and manage database objects but are not Unix-style PostgreSQL
superusers. Using `--no-owner` avoids ownership statements that may fail when
source objects have different owners.

### 2. Get the Neon connection details

In the Neon Console:

1. Select **Connect** for the `nimbudesk` project.
2. Select the `main` branch, the target database, and the target role.
3. Disable **Connection pooling** and copy the direct connection string for
   `pg_dump` and `pg_restore`.
4. Use the direct endpoint, not a `-pooler` endpoint, for migration tools.

A direct Neon connection string normally looks like:

```text
postgresql://<role>:<password>@<hostname>/<database>?sslmode=require&channel_binding=require
```

Neon uses PostgreSQL port `5432` and requires SSL/TLS. The exact hostname,
role, password, and query parameters are project-specific.

Store the string in an environment variable. On Linux or macOS:

```bash
export NEON_DATABASE_URL="postgresql://<role>:<password>@<hostname>/nimbudesk?sslmode=require&channel_binding=require"
```

On Windows PowerShell:

```powershell
$env:NEON_DATABASE_URL="postgresql://<role>:<password>@<hostname>/nimbudesk?sslmode=require&channel_binding=require"
```

Do not commit `NEON_DATABASE_URL`, Neon passwords, or the dump file to Git.
The existing `.gitignore` is intended to exclude local environment and secret
files, but database dumps should also be stored outside the repository or in
encrypted storage.

### 3. Back up the local PostgreSQL database

Before migration, create a custom-format dump of the live local database.
This is the recommended backup for `pg_restore` and allows selective or
parallel restore operations:

```bash
export PGPASSWORD="<local-postgres-password>"

pg_dump \
  -h 127.0.0.1 \
  -p 5433 \
  -U postgres \
  -d nimbudesk \
  -Fc \
  -v \
  -f nimbudesk-neon-backup.dump
```

On Windows PowerShell:

```powershell
$env:PGPASSWORD="<local-postgres-password>"

pg_dump `
  -h 127.0.0.1 `
  -p 5433 `
  -U postgres `
  -d nimbudesk `
  -Fc `
  -v `
  -f nimbudesk-neon-backup.dump
```

The project also includes `nimbu.dump`, which can be used as a backup instead:

```bash
pg_restore --list nimbu.dump
```

However, a fresh dump from the running local database is preferable because it
includes the latest migrated records.

Check the source tools and dump:

```bash
pg_dump --version
pg_restore --version
ls -lh nimbudesk-neon-backup.dump
pg_restore --list nimbudesk-neon-backup.dump
```

Use the latest PostgreSQL client tools available. Neon supports PostgreSQL
14, 15, 16, and 17; PostgreSQL 17 tools match this project.

### 4. Test the Neon connection

Before restoring, verify direct connectivity and SSL:

```bash
psql "$NEON_DATABASE_URL" -c "SELECT version(), current_database();"
```

PowerShell:

```powershell
psql $env:NEON_DATABASE_URL -c "SELECT version(), current_database();"
```

If the connection succeeds, stop writes to the local PostgreSQL database and
create one final dump to avoid losing records changed during cutover.

### 5. Restore the backup into Neon

Restore without source ownership statements:

```bash
pg_restore \
  -v \
  -O \
  -d "$NEON_DATABASE_URL" \
  nimbudesk-neon-backup.dump
```

PowerShell:

```powershell
pg_restore -v -O `
  -d $env:NEON_DATABASE_URL `
  nimbudesk-neon-backup.dump
```

`-O` means `--no-owner`. It avoids ownership changes where Neon roles differ
from the local PostgreSQL `postgres` role. It does not skip tables or data.

To restore one or more tables selectively:

```bash
pg_restore --list nimbudesk-neon-backup.dump

pg_restore -v -O \
  -d "$NEON_DATABASE_URL" \
  --table=companies \
  --table=contacts \
  --table=deals \
  nimbudesk-neon-backup.dump
```

Selective restore is useful for diagnostics but is not the normal first-time
migration because parent and child objects must be considered together.

For a small database, an alternative direct pipe is available:

```bash
PGPASSWORD="<local-postgres-password>" \
pg_dump -h 127.0.0.1 -p 5433 -U postgres -d nimbudesk -Fc -v \
| pg_restore -v -O -d "$NEON_DATABASE_URL"
```

Use a separate dump and restore for large databases or if the source and target
PostgreSQL versions are not compatible. Neon specifically requires direct,
unpooled connection strings for migration tools.

### 6. Verify the Neon migration

Run the same structural and reconciliation checks against Neon:

```bash
psql "$NEON_DATABASE_URL" <<'SQL'
SELECT COUNT(*) AS companies FROM companies;
SELECT COUNT(*) AS contacts FROM contacts;
SELECT COUNT(*) AS deals FROM deals;

SELECT COALESCE(SUM(amount), 0) AS deal_total FROM deals;
SELECT COALESCE(SUM(amount), 0) AS closed_won_total
FROM deals
WHERE stage = 'Closed Won';

SELECT COUNT(*) AS orphan_contacts
FROM contacts c
LEFT JOIN companies p ON p.id = c.company_id
WHERE p.id IS NULL;

SELECT COUNT(*) AS orphan_deals
FROM deals d
LEFT JOIN companies c ON c.id = d.company_id
LEFT JOIN contacts co ON co.id = d.contact_id
WHERE c.id IS NULL OR co.id IS NULL;
SQL
```

For PowerShell, run the SQL using a file or individual `psql -c` commands:

```powershell
psql $env:NEON_DATABASE_URL -c "SELECT COUNT(*) FROM companies;"
psql $env:NEON_DATABASE_URL -c "SELECT COUNT(*) FROM contacts;"
psql $env:NEON_DATABASE_URL -c "SELECT COUNT(*) FROM deals;"
psql $env:NEON_DATABASE_URL -c "SELECT COALESCE(SUM(amount), 0) FROM deals;"
```

Compare the results with the local PostgreSQL database:

```sql
SELECT COUNT(*) FROM companies;
SELECT COUNT(*) FROM contacts;
SELECT COUNT(*) FROM deals;
SELECT COALESCE(SUM(amount), 0) FROM deals;
SELECT COALESCE(SUM(amount), 0) FROM deals WHERE stage = 'Closed Won';
```

The migration is complete only when:

- All three table counts match.
- The deal amount totals match exactly.
- Closed Won totals match.
- Orphan Contact and Deal references are zero.
- All sample application queries return the expected data.
- Foreign-key constraints and indexes exist in Neon.

Check constraints and relationships in Neon:

```bash
psql "$NEON_DATABASE_URL" -c "\d companies"
psql "$NEON_DATABASE_URL" -c "\d contacts"
psql "$NEON_DATABASE_URL" -c "\d deals"
```

### 7. Cut over applications

After verification:

1. Stop or pause the migration/writer processes that update local PostgreSQL.
2. Take the final local dump.
3. Restore the final dump into Neon.
4. Update applications to use `NEON_DATABASE_URL` or equivalent Neon
   `PGHOST`, `PGPORT`, `PGDATABASE`, `PGUSER`, and `PGPASSWORD` variables.
5. Test read and write workflows against Neon.
6. Keep the local PostgreSQL database available as a rollback target until the
   Neon cutover is accepted.

For a pooled application connection, Neon can provide a `-pooler` endpoint.
Do not use a pooled endpoint for `pg_dump` or `pg_restore`; those migration
tools should use the direct, unpooled endpoint.

### 8. Neon backup and rollback

Neon provides project and branch recovery features. Create a Neon branch or
snapshot point before the cutover when using features available on the selected
plan.

In the Neon Console:

1. Open **Branches**.
2. Create a branch from `main` after migration, or from a known migration
   checkpoint.
3. Use the branch connection string for testing without changing `main`.

Keep `nimbudesk-neon-backup.dump` as an independent restore artifact and secure
it according to data-retention requirements.

For rollback, restore the final local PostgreSQL dump to the local database or
restore the Neon dump to another PostgreSQL target. Do not switch application
traffic back without first verifying source and target totals:

```bash
pg_restore --list nimbudesk-neon-backup.dump
```

## Running the migration

Run the stages in order:

```text
1. Prepare MongoDB
2. Load Zoho into MongoDB
3. Prepare PostgreSQL
4. Copy MongoDB into PostgreSQL
5. Verify local PostgreSQL reconciliation totals
6. Back up local PostgreSQL
7. Restore the backup into Neon
8. Verify and cut over to Neon
```

### 1. Start MongoDB and PostgreSQL

Both local connections must be reachable before the migration starts.

### 2. Load Zoho data into MongoDB

#### Java implementation

Build and run the default `Loader` entry point:

```bash
mvn clean compile exec:java
```

For a dedicated Maven setup that contains only the MongoDB dependency:

```bash
mvn -f pom-crm-to-mongo.xml clean compile exec:java
```

Set the three Zoho environment variables before this command.

#### Python implementation

From the project root:

```bash
export ZOHO_CLIENT_ID="<zoho-client-id>"
export ZOHO_CLIENT_SECRET="<zoho-client-secret>"
export ZOHO_REFRESH_TOKEN="<zoho-refresh-token>"
python python/loader.py
```

Or activate a virtual environment and run `loader.py` from `python/`:

```bash
cd python
python -m pip install -r requirements.txt
python loader.py
```

Do not run the Java and Python loaders concurrently.

### 3. Copy MongoDB to PostgreSQL

Set the Java migrator password:

```bash
export PGPASS="<postgres-password>"
mvn clean compile exec:java -Dexec.mainClass=Migrator
```

On Windows PowerShell:

```powershell
$env:PGPASS="<postgres-password>"
mvn clean compile exec:java "-Dexec.mainClass=Migrator"
```

The migrator must run after the Zoho loader has populated MongoDB.

## Incremental migration behavior

The loader reads the last successful MongoDB watermark:

```javascript
db.sync_state.findOne({ _id: "zoho" })
```

Rules:

- If no watermark exists, the loader performs a full load.
- If a watermark exists, the loader sends `If-Modified-Since` for subsequent
  API requests.
- The next watermark is set to the current India-time value minus five minutes.
- The five-minute overlap covers clock differences and repeated or late updates.
- Records are replaced by their Zoho ID, making reruns update rather than
  duplicate records.
- The watermark is updated only after Accounts, Contacts, and Deals all finish
  successfully.
- No watermark is saved if a module or API request fails.

The Zoho API requests use 25 records per page and follow `next_page_token`
when `more_records` is true.

## Idempotency and reruns

Both migration stages are designed for repeat execution:

### Zoho to MongoDB

- MongoDB `_id` equals the Zoho record ID.
- `replaceOne(..., upsert=true)` or the equivalent bulk `ReplaceOne` operation
  updates an existing record.
- Running a successful incremental load again is harmless for the same data.
- Existing MongoDB records are not automatically deleted when a Zoho record is
  deleted upstream.

### MongoDB to PostgreSQL

- PostgreSQL `id` equals the MongoDB `_id`.
- The migrator uses `INSERT ... ON CONFLICT (id) DO UPDATE`.
- Parent tables are copied before child tables:
  `companies`, `contacts`, then `deals`.
- All table copies are inside one PostgreSQL transaction.
- Any exception triggers rollback, so an incomplete batch is not committed.
- Running the migrator again updates existing rows rather than duplicating
  primary keys.
- The migrator does not delete PostgreSQL rows absent from MongoDB.

## Full reload

To force a complete Zoho load, remove the MongoDB watermark and run the loader:

```javascript
use nimbudesk
db.sync_state.deleteOne({ _id: "zoho" })
```

For a completely clean MongoDB-to-PostgreSQL target, recreate or truncate the
PostgreSQL tables before rerunning the migrator. Truncate in child-to-parent
order if foreign key enforcement requires it:

```sql
TRUNCATE TABLE deals, contacts, companies;
```

Do not do this against production data without a backup.

## Reconciliation and verification

The loaders print reconciliation information.

### Zoho to MongoDB

`Loader.java` and `python/loader.py` report:

- Company, contact, and deal counts
- Sum of all deal amounts
- Sum of deals where `stage` is `Closed Won`
- Broken company or contact links

A broken link count of `0` indicates that all Contact and Deal foreign reference
IDs exist in MongoDB. It does not verify the contents of fields beyond these
relationships.

### MongoDB to PostgreSQL

`Migrator.java` compares the exact `amount` total:

- Sum of deal amounts in MongoDB
- Sum of deal amounts in PostgreSQL
- `MATCH` or `MISMATCH`

Additional PostgreSQL checks:

```sql
SELECT COUNT(*) FROM companies;
SELECT COUNT(*) FROM contacts;
SELECT COUNT(*) FROM deals;

SELECT COALESCE(SUM(amount), 0) AS deal_total
FROM deals;

SELECT COALESCE(SUM(amount), 0) AS closed_won_total
FROM deals
WHERE stage = 'Closed Won';

SELECT COUNT(*) AS orphan_contacts
FROM contacts c
LEFT JOIN companies p ON p.id = c.company_id
WHERE p.id IS NULL;

SELECT COUNT(*) AS orphan_deals
FROM deals d
LEFT JOIN companies c ON c.id = d.company_id
LEFT JOIN contacts co ON co.id = d.contact_id
WHERE c.id IS NULL OR co.id IS NULL;
```

## Migration transformations

### Amounts

- MongoDB stores Zoho deal amounts as BSON `Decimal128`.
- PostgreSQL stores them as `NUMERIC(12,2)`.
- PostgreSQL rejects negative amounts through the `deals_amount_check`
  constraint.
- The Java migrator compares MongoDB and PostgreSQL totals after conversion.

### Dates

- `Closing_Date` is parsed as a calendar date and written to PostgreSQL
  `closing_date`.
- `Modified_Time` is converted to UTC for both MongoDB and PostgreSQL.
- PostgreSQL `TIMESTAMPTZ` retains timezone semantics; its display timezone
  depends on the PostgreSQL session setting.

### References

- Zoho reference objects are reduced to their Zoho `id` value.
- Account references become `company_id`.
- Deal Contact references become `contact_id`.
- Missing or malformed parent references can result in `null` values or broken
  relationship counts.
- PostgreSQL schema constraints may reject `null` or orphan Contact and Deal
  parent IDs, so the MongoDB reconciliation should be checked first.

## Troubleshooting

### `Set ZOHO_CLIENT_ID`, `Set ZOHO_CLIENT_SECRET`, or `Set ZOHO_REFRESH_TOKEN`

The matching environment variable is missing or empty. Export it in the same
shell in which Maven or Python is launched.

### `Token error`

Check:

- OAuth client ID and secret
- Refresh token region and validity
- That the refresh token belongs to the intended Zoho account
- Zoho application and CRM API permissions

### HTTP errors from the CRM API

The loader prints the Zoho HTTP status and response body. Check module names,
field names, API permissions, Zoho region, and access-token scope.

### MongoDB connection failure

Verify MongoDB is listening on `127.0.0.1:27017` and that the database process
is reachable from the loader host.

### PostgreSQL connection failure

Verify:

- PostgreSQL listens on `127.0.0.1:5433`
- Database `nimbudesk` exists
- User `postgres` can authenticate
- `PGPASS` is set for `Migrator.java`

### Foreign-key or non-null constraint errors

Load Accounts before Contacts and Deals. For the Java migrator, this order is
built into `Migrator.copy(...)`. Restore or create MongoDB parent records
before rerunning PostgreSQL migration.

### `Deal total ... MISMATCH`

Investigate rounding, invalid amount values, or failed PostgreSQL row copies.
The migrator rolls back the PostgreSQL transaction on copy exceptions.

## Security and operational notes

- Store OAuth and database credentials in environment variables or a secret
  manager, not in source files.
- Restrict PostgreSQL and MongoDB to trusted networks.
- Back up PostgreSQL before restoring `nimbu.dump` or truncating tables.
- The loader can expose the Zoho API response in HTTP error messages; keep
  application logs secure.
- Running a full load may temporarily leave stale MongoDB or PostgreSQL records
  if deletion handling is not applied.
- The project has no scheduled job or automatic restart mechanism; run the
  pipeline with an external scheduler or deployment workflow.
